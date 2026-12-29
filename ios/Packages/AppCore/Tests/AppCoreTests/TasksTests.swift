import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let me = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let projectsPath = "/api/workspaces/team/projects"
private let listPath = "/api/workspaces/team/projects/WEB/tasks"
private func cardPath(_ key: String) -> String { "\(listPath)/\(key)" }
private let web = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")

/// The status that makes the transport throw: the answer never comes.
private let timeout = 599
/// The request cannot leave the device.
private let offline = 598

private func taskJSON(
    _ number: Int, title: String = "Fix it", description: String = "", author: String = me, version: Int = 1,
    status: String = "TODO", column: String = "To do", priority: String = "MEDIUM", extra: String = ""
) -> String {
    #"{"id":"0190f5c4-0000-7000-a000-\#(String(format: "%012d", number))","key":"WEB-\#(number)","number":\#(number),"title":"\#(title)","description":"\#(description)","status":"\#(status)","column":{"id":"0190f5c4-0000-7000-b000-000000000001","name":"\#(column)","category":"\#(status)"},"author":{"id":"\#(author)","name":"Ada"},"assignee":null,"version":\#(version),"createdAt":"2026-12-10T10:00:00.000Z","priority":"\#(priority)","dueAt":null,"blockedReason":null\#(extra)}"#
}

private func list(_ tasks: String...) -> String { "[\(tasks.joined(separator: ","))]" }

private let source =
    #","sourceMessage":{"messageId":"0190f5c4-0000-7000-9000-000000000001","channelId":"\#(channel)","channelReadable":true,"deleted":false,"authorName":"Grace","preview":"Ship it"}"#

/// Of a message whose channel the reader cannot read.
private let hiddenSource =
    #","sourceMessage":{"messageId":null,"channelId":null,"channelReadable":false,"deleted":false,"authorName":null,"preview":null}"#

private func refusal(_ status: Int, _ code: String) -> (Int, String) {
    (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"No"}"#)
}

/// What the server says next; a held request waits until the test lets it go.
private actor TaskServer {
    var tasks = (200, list(taskJSON(1)))
    var card = (200, taskJSON(1, extra: source))
    var create = (201, taskJSON(2, title: "New one"))
    var projects = #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Web","key":"WEB","description":"","canCreateChannel":false}]"#
    var channels = #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
    /// Becomes the list once a POST arrives, as if the server had made the task.
    var afterCreate: (Int, String)?
    private var held: [String: (arrived: Flag, release: Flag)] = [:]

    func update(_ change: @Sendable (isolated TaskServer) -> Void) { change(self) }

    /// Holds the next request named [key]: a path, or "POST".
    func hold(_ key: String) -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        held[key] = gate
        return gate
    }

    func answer(_ path: String, _ body: String) async -> (Int, String) {
        let key = path == listPath && !body.isEmpty ? "POST" : path
        // Read before the wait: a held answer says what was true when it was asked.
        let answer: (Int, String)
        switch key {
        case "POST":
            answer = create
            if let afterCreate { tasks = afterCreate }
        case listPath: answer = tasks
        case projectsPath: answer = (200, projects)
        case "\(projectsPath)/WEB/channels": answer = (200, channels)
        case _ where path.hasPrefix(listPath): answer = card
        case _ where path.hasSuffix("direct-messages"), _ where path.hasSuffix("group-conversations"),
            "/api/workspaces/other/projects":
            answer = (200, "[]")
        default: answer = refusal(404, "workspace.not_found")
        }
        if let gate = held.removeValue(forKey: key) {
            await gate.arrived.raise()
            await gate.release.untilRaised()
        }
        return answer
    }
}

private struct TimingOut: ClientTransport {
    let base: ScriptedTransport

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let (response, answer) = try await base.send(request, body: body, baseURL: baseURL, operationID: operationID)
        if response.status.code == timeout { throw URLError(.timedOut) }
        if response.status.code == offline { throw URLError(.notConnectedToInternet) }
        return (response, answer)
    }
}

@MainActor
private struct TaskWorld {
    let server = TaskServer()
    let transport: ScriptedTransport
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let session: SessionClient
    let directory: ChannelDirectory
    let navigation = AppNavigation()
    let realtime: RealtimeStore
    /// Of the sheet's POST only.
    let clock = ManualClock()

    init() {
        let server = server
        transport = ScriptedTransport { path, _, body in await server.answer(path, body) }
        session = client(TimingOut(base: transport), tokens)
        directory = ChannelDirectory(client: session, clock: ManualClock())
        realtime = RealtimeStore(
            apiBaseURL: configuration.apiBaseURL, directory: directory, currentUserID: { me },
            token: { nil }, refreshToken: {})
    }

    func store() async throws -> TaskStore {
        await directory.load(workspace: "team")
        return try #require(directory.tasks)
    }

    /// The store with WEB's list read.
    func loaded() async throws -> TaskStore {
        let store = try await store()
        await store.readList("WEB").value
        return store
    }

    func reads(_ path: String) async -> Int {
        await transport.sent.filter { $0.path == path && $0.body.isEmpty }.count
    }

    func posts() async -> Int {
        await transport.sent.filter { $0.path == listPath && !$0.body.isEmpty }.count
    }

    func event(_ name: String, workspace: String = "team", task: String = "WEB-1") async {
        let payload =
            name == "task:updated"
            ? #"{"workspaceSlug":"\#(workspace)","task":{"key":"\#(task)","projectKey":"WEB","title":"t","status":"DONE"},"version":2}"#
            : #"{"workspaceSlug":"\#(workspace)","projectKey":"WEB"}"#
        await realtime.handle(SocketEvent(payload: #"["\#(name)",\#(payload)]"#)!)
    }

    /// Somebody else's first message of the channel.
    func message() async {
        let payload =
            #"{"message":{"id":"0190f5c4-0000-7000-9000-000000000009","seq":"1","channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"0190f5c4-0000-7000-9000-00000000000a","body":"hi","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}}"#
        await realtime.handle(SocketEvent(payload: #"["message:new",\#(payload)]"#)!)
    }

    func sheet(_ store: TaskStore, title: String, details: String = "") -> NewTask {
        let model = NewTask(store: store, projectKey: "WEB", currentUserID: { me }, clock: clock)
        model.title = title
        model.details = details
        return model
    }
}

@MainActor
struct TasksTests {
    @Test func valuesOfALaterVersionAreNeutralAndTheExtraPartsMayBeAbsent() async throws {
        let world = TaskWorld()
        await world.server.update {
            $0.tasks = (200, list(taskJSON(1, status: "PARKED", column: "Parked", priority: "WHENEVER")))
        }
        let store = try await world.loaded()
        let task = try #require(store.item(web))
        #expect(task.statusKind == .unknown)
        #expect(task.priorityKind == .unknown)
        #expect(!task.column.hasBaseName)
    }

    @Test func aBaseColumnIsKnownByItsSeededNameAndItsCategory() async throws {
        let world = TaskWorld()
        await world.server.update {
            $0.tasks = (200, list(taskJSON(1), taskJSON(2, status: "REVIEW", column: "QA"), taskJSON(3, column: "Done")))
        }
        let store = try await world.loaded()
        #expect(store.lists["WEB"]?.items?.map(\.column.hasBaseName) == [true, false, false])
    }

    @Test func twoThousandTasksDecode() async throws {
        let world = TaskWorld()
        let many = "[\((1...2000).map { taskJSON($0) }.joined(separator: ","))]"
        await world.server.update { $0.tasks = (200, many) }
        let store = try await world.loaded()
        #expect(store.lists["WEB"]?.items?.count == 2000)
    }

    @Test func overdueIsAPassedInstantOfAnUnfinishedTask() {
        let now = Date(timeIntervalSince1970: 1_000_000)
        func task(_ due: Date?, _ category: String) -> TaskItem {
            TaskItem(
                id: "1", key: "WEB-1", number: 1, title: "t", description: "",
                column: TaskColumn(id: "c", name: "c", category: category), authorID: me, authorName: "Ada",
                assignee: nil, priority: "LOW", dueAt: due, createdAt: now, version: 1)
        }
        #expect(task(now - 1, "TODO").isOverdue(now: now))
        #expect(!task(now - 1, "DONE").isOverdue(now: now))
        #expect(!task(nil, "TODO").isOverdue(now: now))
        #expect(!task(now, "TODO").isOverdue(now: now))
    }

    @Test func aFailedRefreshKeepsTheRowsAndAFailedFirstReadHasNone() async throws {
        let world = TaskWorld()
        await world.server.update { $0.tasks = refusal(500, "server.internal") }
        let store = try await world.loaded()
        #expect(store.lists["WEB"]?.items == nil)
        #expect(store.lists["WEB"]?.failure == .unavailable)

        await world.server.update { $0.tasks = (200, list(taskJSON(1))) }
        await store.readList("web").value
        #expect(store.lists["WEB"]?.failure == nil)

        await world.server.update { $0.tasks = (timeout, "") }
        await store.readList("WEB").value
        #expect(store.lists["WEB"]?.items?.map(\.key) == ["WEB-1"])
        #expect(store.lists["WEB"]?.failure == .offline)
    }

    @Test func aRefusedListShowsNothingUntilAReadSucceeds() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await store.readCard(web).value
        await world.server.update { $0.tasks = refusal(403, "task.read_forbidden") }
        await store.readList("WEB").value
        #expect(store.lists["WEB"]?.failure == .forbidden)
        #expect(store.lists["WEB"]?.items == nil)
        #expect(store.item(web) == nil)
        #expect(store.source(web) == nil)

        await world.server.update { $0.tasks = (500, "{}") }
        await store.readList("WEB").value
        #expect(store.item(web) == nil)

        await world.server.update { $0.tasks = (200, list(taskJSON(1))) }
        await store.readList("WEB").value
        #expect(store.lists["WEB"]?.items?.count == 1)
    }

    @Test func aMissingTaskAndAMissingProjectAreTold() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.card = refusal(404, "task.not_found") }
        await store.readCard(web).value
        #expect(store.cards["WEB-1"]?.failure == .taskGone)
        #expect(store.item(web) == nil)
        #expect(store.lists["WEB"]?.items == [])

        let listedProjects = await world.reads(projectsPath)
        await world.server.update { $0.tasks = refusal(404, "project.not_found") }
        await store.readList("WEB").value
        #expect(store.lists["WEB"]?.failure == .projectGone)
        // The projects are read again, so that it leaves the picker.
        #expect(await until { await world.reads(projectsPath) > listedProjects })
    }

    @Test func aTaskNotFoundStaysAwayThoughAListStillHasIt() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.card = refusal(404, "task.not_found") }
        await store.readCard(web).value
        await store.readList("WEB").value
        #expect(store.lists["WEB"]?.items?.count == 1)
        #expect(store.item(web) == nil)
    }

    /// The other rows of that answer are taken, and the list is read once more: only that says what is there now.
    @Test(arguments: [true, false])
    func aListAskedBeforeTheTaskWasGoneDoesNotBringItsRowBack(back: Bool) async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.tasks = (200, list(taskJSON(1), taskJSON(2))) }
        let early = await world.server.hold(listPath)
        let held = store.readList("WEB")
        await early.arrived.untilRaised()
        await world.server.update { $0.card = refusal(404, "task.not_found") }
        await store.readCard(web).value
        await world.server.update { $0.tasks = (200, back ? list(taskJSON(1), taskJSON(2)) : list(taskJSON(2))) }
        let later = await world.server.hold(listPath)
        let before = await world.reads(listPath)
        await early.release.raise()
        #expect(await until { store.lists["WEB"]?.items?.map(\.key) == ["WEB-2"] })
        #expect(store.item(web) == nil)
        #expect(await until { await world.reads(listPath) == before + 1 })
        await later.release.raise()
        await held.value
        #expect(store.lists["WEB"]?.items?.map(\.key) == (back ? ["WEB-1", "WEB-2"] : ["WEB-2"]))
        #expect(await world.reads(listPath) == before + 1)
    }

    @Test func aCardKeepsItsSourceAndItsNewerHeadOverAList() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.card = (200, taskJSON(1, title: "Newer", version: 3, extra: source)) }
        await store.readCard(web).value
        #expect(store.lists["WEB"]?.items?.first?.title == "Newer")

        await world.server.update { $0.tasks = (200, list(taskJSON(1, title: "Older", version: 2))) }
        await store.readList("WEB").value
        #expect(store.item(web)?.title == "Newer")
        #expect(store.source(web)?.preview == "Ship it")
    }

    enum Loss: CaseIterable { case event, list }

    @Test(arguments: Loss.allCases)
    func theSourceOfALostChannelWaitsForALaterRead(loss: Loss) async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await store.readCard(web).value
        await world.server.update {
            $0.card = (500, "{}")
            $0.channels = "[]"
        }
        switch loss {
        case .event: world.directory.forget(channels: [channel.uppercased()])
        case .list: await world.directory.load(workspace: "team")
        }
        #expect(store.source(web) == nil)
        #expect(store.item(web) != nil)

        // Listed again: that alone brings nothing back.
        await world.server.update {
            $0.channels = #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
        }
        await world.directory.load(workspace: "team")
        await store.readCard(web).value
        #expect(store.source(web) == nil)

        await world.server.update { $0.card = (200, taskJSON(1, extra: source)) }
        await store.readCard(web).value
        #expect(store.source(web)?.preview == "Ship it")
    }

    @Test func aShownCardIsReadAgainAfterItsChannelWasLost() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        store.show(web, in: UUID(), window: UUID())
        await store.readCard(web).value
        world.directory.forget(channels: [channel])
        #expect(await until { store.source(web) != nil && !store.isReading })
        #expect(await world.reads(cardPath("WEB-1")) == 2)
    }

    @Test func anAnswerAskedBeforeTheChannelWasLostBringsNoWords() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let gate = await world.server.hold(cardPath("WEB-1"))
        let held = store.readCard(web)
        await gate.arrived.untilRaised()
        await world.server.update { $0.card = (500, "{}") }
        world.directory.forget(channels: [channel])
        await gate.release.raise()
        await held.value
        #expect(store.source(web) == nil)
        #expect(store.item(web) != nil)
    }

    @Test func aSourceInAChannelTheReaderCannotReadHasNoPlace() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await store.readCard(web).value
        #expect(store.source(web)?.place?.channelID == channel)
        #expect(store.source(web)?.place?.messageID == "0190f5c4-0000-7000-9000-000000000001")

        await world.server.update { $0.card = (200, taskJSON(1, title: "Hidden", version: 2, extra: hiddenSource)) }
        await store.readCard(web).value
        #expect(store.item(web)?.title == "Hidden")
        let hidden = try #require(store.source(web))
        #expect(hidden.place == nil)
        #expect(hidden.authorName == nil && hidden.preview == nil && !hidden.deleted)

        // An older server still sends the ids.
        let withIDs = source.replacingOccurrences(of: #""channelReadable":true"#, with: #""channelReadable":false"#)
        await world.server.update { $0.card = (200, taskJSON(1, version: 3, extra: withIDs)) }
        await store.readCard(web).value
        #expect(store.source(web) != nil)
        #expect(store.source(web)?.place == nil)
    }

    /// The answer asked before the loss has the ids, the one asked after it has none.
    @Test func idsThatWentWithTheChannelAreNotBroughtBackByAnOlderAnswer() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let first = await world.server.hold(cardPath("WEB-1"))
        let read = store.readCard(web)
        await first.arrived.untilRaised()
        await world.server.update { $0.card = (200, taskJSON(1, extra: hiddenSource)) }
        let second = await world.server.hold(cardPath("WEB-1"))
        world.directory.forget(channels: [channel])
        await first.release.raise()
        await second.arrived.untilRaised()
        #expect(store.item(web) != nil)
        #expect(store.source(web) == nil)
        await second.release.raise()
        await read.value
        #expect(store.source(web) != nil)
        #expect(store.source(web)?.place == nil)
        #expect(await world.reads(cardPath("WEB-1")) == 2)

        // Losing a channel says nothing of a source that names none.
        world.directory.forget(channels: [channel])
        #expect(store.source(web) != nil)
    }

    @Test func aProjectTheListNoLongerHasLeavesTheCard() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        store.show(web, in: UUID(), window: UUID())
        await store.readCard(web).value
        await world.server.update {
            $0.projects = "[]"
            $0.tasks = (500, "{}")
            $0.card = (500, "{}")
        }
        await world.directory.load(workspace: "team")
        #expect(store.item(web) == nil)
        #expect(store.source(web) == nil)
        #expect(await until { !store.isReading })
        #expect(store.item(web) == nil)
        #expect(store.lists["WEB"]?.items == nil)
    }

    @Test func aCardAskedBeforeTheProjectLeftTheListIsDropped() async throws {
        let world = TaskWorld()
        let store = try await world.store()
        let gate = await world.server.hold(cardPath("WEB-1"))
        let held = store.readCard(web)
        await gate.arrived.untilRaised()
        await world.server.update {
            $0.projects = "[]"
            $0.card = (500, "{}")
        }
        await world.directory.load(workspace: "team")
        await gate.release.raise()
        await held.value
        #expect(store.item(web) == nil)
    }

    @Test func aListNeverPutsAnOlderVersionOverANewerRow() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.card = (200, taskJSON(1, title: "Newer", version: 3)) }
        await store.readCard(web).value
        await world.server.update { $0.tasks = (200, list(taskJSON(1, title: "Older", version: 2))) }
        await store.readList("WEB").value
        #expect(store.lists["WEB"]?.items?.map(\.title) == ["Newer"])

        await world.server.update { $0.tasks = (200, list(taskJSON(2))) }
        await store.readList("WEB").value
        #expect(store.lists["WEB"]?.items?.map(\.key) == ["WEB-2"])
    }

    @Test(arguments: [(404, "task.not_found"), (403, "task.read_forbidden"), (404, "project.not_found")])
    func aFailedRetryDoesNotTakeBackARefusal(status: Int, code: String) async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.card = refusal(status, code) }
        await store.readCard(web).value
        let refused = try #require(store.cards["WEB-1"]?.failure)
        // A list asked before the task went: its row is back.
        await world.server.update { $0.card = (timeout, "") }
        if refused == .taskGone { await store.readList("WEB").value }
        await store.readCard(web).value
        #expect(store.cards["WEB-1"]?.failure == refused)
        #expect(store.item(web) == nil)
    }

    @Test func aFailedRetryDoesNotTakeBackARefusedList() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.tasks = refusal(403, "task.read_forbidden") }
        await store.readList("WEB").value
        await world.server.update { $0.tasks = (timeout, "") }
        await store.readList("WEB").value
        #expect(store.lists["WEB"]?.failure == .forbidden)
    }

    @Test func tasksMadeInEitherOrderAreListedByNumber() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        for number in [3, 2] {
            await world.server.update { $0.create = (201, taskJSON(number, title: "New one")) }
            #expect(await world.sheet(store, title: "New one").submit(opening: world.navigation))
        }
        #expect(store.lists["WEB"]?.items?.map(\.number) == [1, 2, 3])
    }

    @Test func createTrimsAndChecksTheLengthsBeforeSending() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let model = world.sheet(store, title: "  \n ")
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .titleRequired)
        model.title = String(repeating: "a", count: 81)
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .titleTooLong)
        model.title = "a"
        model.details = String(repeating: "d", count: 1001)
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .descriptionTooLong)
        #expect(await world.posts() == 0)

        model.title = "  " + String(repeating: "a", count: 80) + "  "
        model.details = " d "
        #expect(await model.submit(opening: world.navigation))
        let sent = await world.transport.sent.first { $0.path == listPath && !$0.body.isEmpty }
        #expect(sent?.body == #"{"description":"d","title":"\#(String(repeating: "a", count: 80))"}"#)
    }

    @Test func aMadeTaskIsAddedAndOpened() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        #expect(await world.sheet(store, title: "New one").submit(opening: world.navigation))
        #expect(store.lists["WEB"]?.items?.map(\.key) == ["WEB-1", "WEB-2"])
        #expect(world.navigation.section == .tasks)
        #expect(world.navigation.tasksPath == [TaskRoute(projectKey: "WEB", taskKey: "WEB-2")])
    }

    @Test func aClosedSheetOpensNothing() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let model = world.sheet(store, title: "New one")
        model.close()
        #expect(await model.submit(opening: world.navigation))
        #expect(world.navigation.tasksPath.isEmpty)
    }

    /// The list cannot say which request made a task: the same one can come from another device.
    @Test func withoutAnAnswerTheListIsReadOnceAndATaskLikeItEndsNothing() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update {
            $0.create = (timeout, "")
            $0.afterCreate = (200, list(taskJSON(1), taskJSON(2, title: "New one", description: "d")))
        }
        let before = await world.reads(listPath)
        let model = world.sheet(store, title: "New one ", details: "d")
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .mayHaveBeenCreated)
        #expect(model.lookalike == "WEB-2")
        #expect(model.title == "New one ")
        #expect(model.details == "d")
        #expect(world.navigation.tasksPath.isEmpty)
        #expect(await world.reads(listPath) == before + 1)
        #expect(await world.posts() == 1)
    }

    @Test(arguments: [
        // An older task of the same title.
        list(taskJSON(1, title: "New one")),
        // Two of them: neither is named.
        list(taskJSON(1), taskJSON(2, title: "New one"), taskJSON(3, title: "New one")),
        list(taskJSON(1), taskJSON(2, title: "New one", author: grace)),
        list(taskJSON(1), taskJSON(2, title: "Another")),
        list(taskJSON(1), taskJSON(2, title: "New one", description: "other")),
    ])
    func anotherTaskIsNotTakenForTheNewOne(after: String) async throws {
        let world = TaskWorld()
        await world.server.update { $0.tasks = (200, list(taskJSON(1, title: "New one"))) }
        let store = try await world.loaded()
        await world.server.update {
            $0.create = (502, "{}")
            $0.afterCreate = (200, after)
        }
        let model = world.sheet(store, title: "New one")
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .mayHaveBeenCreated)
        #expect(model.lookalike == nil)
        #expect(world.navigation.tasksPath.isEmpty)
        #expect(await world.posts() == 1)
    }

    /// An edit takes the name back, not the doubt; the next press takes both.
    @Test func aNamedTaskIsOfTheTextThatWasSent() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update {
            $0.create = (timeout, "")
            $0.afterCreate = (200, list(taskJSON(1), taskJSON(2, title: "New one")))
        }
        let model = world.sheet(store, title: "New one")
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.lookalike == "WEB-2")
        model.details = "More"
        #expect(model.lookalike == nil)
        #expect(model.failure == .mayHaveBeenCreated)
        model.details = ""
        await world.server.update { $0.create = refusal(403, "task.write_forbidden") }
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.lookalike == nil)
        #expect(model.failure == .forbidden)
    }

    /// A press that is not sent ends the search of the one before as well.
    @Test(arguments: [true, false])
    func aPressWithoutATitleNamesNoTask(searching: Bool) async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update {
            $0.create = (timeout, "")
            $0.afterCreate = (200, list(taskJSON(1), taskJSON(2, title: "New one")))
        }
        let read = await world.server.hold(listPath)
        let model = world.sheet(store, title: "New one")
        let first = Task { await model.submit(opening: world.navigation) }
        await read.arrived.untilRaised()
        #expect(await until { !model.submitting })
        if !searching {
            await read.release.raise()
            _ = await first.value
            #expect(model.lookalike == "WEB-2")
        }
        model.title = ""
        #expect(await model.submit(opening: world.navigation) == false)
        await read.release.raise()
        _ = await first.value
        model.title = "New one"
        #expect(model.failure == .titleRequired)
        #expect(model.lookalike == nil)
    }

    /// The server's own trim: the task it made has no U+FEFF, which the form still holds.
    @Test func aTaskIsNamedThoughTheServerTrimmedItsText() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update {
            $0.create = (timeout, "")
            $0.afterCreate = (200, list(taskJSON(1), taskJSON(2, title: "New one")))
        }
        let model = world.sheet(store, title: "New one\u{FEFF}")
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.lookalike == "WEB-2")
    }

    enum Wait: CaseIterable { case read, typed, emptied, closed, switched, refused, failed, silent }

    /// The project was lost while the sheet was open and its list is asked again: the press waits for it.
    @Test(arguments: Wait.allCases)
    func aPressBeforeTheListWaitsForIt(wait: Wait) async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let model = world.sheet(store, title: "New one")
        let gate = await world.server.hold(listPath)
        await world.server.update {
            if wait == .refused { $0.tasks = refusal(403, "task.read_forbidden") }
            if wait == .failed { $0.tasks = (500, "{}") }
        }
        await world.event("project:removed")
        #expect(store.lists["WEB"]?.items == nil)
        await gate.arrived.untilRaised()
        let sent = Task { await model.submit(opening: world.navigation) }
        #expect(await until { model.waiting && world.clock.waiting == 1 })
        // Nothing went out yet, so the sheet can be closed.
        #expect(!model.submitting)
        #expect(await model.submit(opening: world.navigation) == false)
        switch wait {
        case .typed: model.title = "Another"
        case .emptied: model.title = " "
        case .closed: model.close()
        case .switched: await world.directory.load(workspace: "other")
        case .silent: world.clock.advance(by: .seconds(30))
        case .read, .refused, .failed: break
        }
        if wait == .silent {
            #expect(await until { !model.waiting })
            await gate.release.raise()
            #expect(await sent.value == false)
        } else {
            await gate.release.raise()
            #expect(await sent.value == (wait == .read || wait == .typed))
        }
        #expect(!model.waiting)
        #expect(await world.posts() == (wait == .read || wait == .typed ? 1 : 0))
        if wait == .typed { #expect(await world.transport.sent.contains { $0.body.contains(#""title":"Another""#) }) }
        let failure: NewTask.Failure? =
            switch wait {
            case .read, .typed, .closed, .switched: nil
            case .emptied: .titleRequired
            case .refused: .forbidden
            case .failed, .silent: .refused
            }
        #expect(model.failure == failure)
    }

    /// The read after an unclear press never answers: the press ends all the same.
    @Test func theSearchForTheTaskHasALimit() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.create = (timeout, "") }
        let read = await world.server.hold(listPath)
        let model = world.sheet(store, title: "New one")
        let ended = Flag()
        let sent = Task {
            defer { Task { await ended.raise() } }
            return await model.submit(opening: world.navigation)
        }
        await read.arrived.untilRaised()
        #expect(await until { !model.submitting && world.clock.waiting == 1 })
        world.clock.advance(by: .seconds(30))
        #expect(await until { await ended.raised == 1 })
        #expect(model.failure == .mayHaveBeenCreated)
        #expect(model.title == "New one")
        #expect(await world.posts() == 1)
        await read.release.raise()
        #expect(await sent.value == false)
    }

    @Test func aRefusedCreateSaysSoAndReadsNothing() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.create = refusal(403, "task.write_forbidden") }
        let before = await world.reads(listPath)
        let model = world.sheet(store, title: "New one")
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .forbidden)
        #expect(await world.reads(listPath) == before)
    }

    @Test func openingATaskSwitchesTheSectionAndAnotherWorkspaceCloses() {
        let navigation = AppNavigation()
        let moves = navigation.moves
        navigation.open(task: TaskRoute(projectKey: "web", taskKey: "web-12"))
        #expect(navigation.section == .tasks)
        #expect(navigation.tasksPath == [TaskRoute(projectKey: "WEB", taskKey: "WEB-12")])
        #expect(navigation.moves > moves)
        navigation.workspaceChanged()
        #expect(navigation.tasksPath.isEmpty)
    }

    @Test func aPickedProjectCountsOnlyWhileItIsListed() {
        let navigation = AppNavigation()
        navigation.taskProjects["team"] = "MOB"
        #expect(navigation.taskProject(in: "team", of: ["WEB", "MOB"]) == "MOB")
        #expect(navigation.taskProject(in: "team", of: ["WEB"]) == "WEB")
        #expect(navigation.taskProject(in: "other", of: ["WEB", "MOB"]) == "WEB")
        #expect(navigation.taskProject(in: "team", of: []) == nil)
    }

    @Test func eventsDuringAReadCauseOneMore() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let gate = await world.server.hold(listPath)
        await world.event("task:updated")
        await gate.arrived.untilRaised()
        await world.event("task:updated")
        await world.event("task:updated")
        await world.event("task:updated")
        await gate.release.raise()
        await store.readList("WEB").value
        // The first read, the held one, and one for everything that came while it was out (the call
        // above joins it).
        #expect(await world.reads(listPath) == 3)
    }

    @Test func anEventReadsOnlyWhatIsHere() async throws {
        let world = TaskWorld()
        let store = try await world.store()
        await world.event("task:updated")
        #expect(!store.isReading)
        #expect(store.lists["WEB"] == nil)
        await store.readList("WEB").value

        await world.event("task:updated", workspace: "other")
        #expect(!store.isReading)
        #expect(await world.reads(cardPath("WEB-1")) == 0)

        let view = UUID()
        store.show(web, in: view, window: view)
        await world.event("task:updated", task: "WEB-9")
        #expect(await world.reads(cardPath("WEB-1")) == 0)
        await world.event("task:updated")
        #expect(await until { store.cards["WEB-1"]?.item != nil })
        #expect(await world.reads(cardPath("WEB-1")) == 1)

        #expect(await until { !store.isReading })
        store.show(nil, in: view, window: view)
        await world.event("task:updated")
        await store.readList("WEB").value
        #expect(await world.reads(cardPath("WEB-1")) == 1)
    }

    @Test func aReconnectReadsTheListsAndTheShownCardsAgain() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        store.show(web, in: UUID(), window: UUID())
        await world.realtime.connect()
        #expect(await until { await world.reads(listPath) == 2 && store.cards["WEB-1"]?.item != nil })
        #expect(await world.reads(cardPath("WEB-1")) == 1)
    }

    @Test func aRemovalFromTheProjectHidesItUntilTheServerAnswers() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        store.show(web, in: UUID(), window: UUID())
        await store.readCard(web).value
        await world.server.update {
            $0.tasks = refusal(403, "task.read_forbidden")
            $0.card = refusal(403, "task.read_forbidden")
        }
        let gate = await world.server.hold(listPath)
        await world.event("project:removed")
        #expect(store.item(web) == nil)
        #expect(store.lists["WEB"]?.items == nil)
        await gate.release.raise()
        await store.readList("WEB").value
        #expect(store.lists["WEB"]?.failure == .forbidden)
        #expect(store.item(web) == nil)
    }

    @Test func anAnswerAskedBeforeTheLossIsDropped() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let gate = await world.server.hold(listPath)
        let held = store.readList("WEB")
        await gate.arrived.untilRaised()
        await world.server.update {
            $0.card = refusal(403, "task.read_forbidden")
            // What the list says once it is asked again.
            $0.tasks = refusal(403, "task.read_forbidden")
        }
        await store.readCard(web).value
        await gate.release.raise()
        await held.value
        #expect(store.lists["WEB"]?.items == nil)
        #expect(store.lists["WEB"]?.failure == .forbidden)
    }

    @Test func aReaderWhoWentElsewhereIsNotTakenToTheNewTask() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let gate = await world.server.hold("POST")
        let model = world.sheet(store, title: "New one")
        let sent = Task { await model.submit(opening: world.navigation) }
        await gate.arrived.untilRaised()
        world.navigation.section = .search
        await gate.release.raise()
        #expect(await sent.value)
        #expect(world.navigation.section == .search)
        #expect(world.navigation.tasksPath.isEmpty)
    }

    @Test func aTaskMadeAsTheProjectWasLostIsNotKept() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let gate = await world.server.hold("POST")
        let model = world.sheet(store, title: "New one")
        let sent = Task { await model.submit(opening: world.navigation) }
        await gate.arrived.untilRaised()
        await world.server.update { $0.card = refusal(403, "task.read_forbidden") }
        await store.readCard(web).value
        await gate.release.raise()
        #expect(await sent.value)
        #expect(store.cards["WEB-2"] == nil)
        #expect(world.navigation.tasksPath.isEmpty)
    }

    @Test func aListAskedBeforeTheTaskWasMadeIsReadAgain() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.afterCreate = (200, list(taskJSON(1), taskJSON(2, title: "New one"))) }
        let gate = await world.server.hold(listPath)
        let held = store.readList("WEB")
        await gate.arrived.untilRaised()
        #expect(await world.sheet(store, title: "New one").submit(opening: world.navigation))
        await gate.release.raise()
        await held.value
        #expect(store.lists["WEB"]?.items?.map(\.key) == ["WEB-1", "WEB-2"])
    }

    @Test func theLimitsCountUTF16UnitsAsTheServerDoes() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let model = world.sheet(store, title: String(repeating: "\u{1F600}", count: 41))
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .titleTooLong)
        model.title = "a"
        model.details = String(repeating: "\u{1F600}", count: 501)
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .descriptionTooLong)
        #expect(await world.posts() == 0)
    }

    @Test func aRequestThatCouldNotLeaveMayNotHaveMadeATask() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.create = (offline, "") }
        let before = await world.reads(listPath)
        let model = world.sheet(store, title: "New one")
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .offline)
        #expect(await world.reads(listPath) == before)
    }

    @Test func aProxyThatGaveUpIsNoRefusal() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update { $0.create = refusal(408, "request.timeout") }
        let before = await world.reads(listPath)
        let model = world.sheet(store, title: "New one")
        #expect(await model.submit(opening: world.navigation) == false)
        #expect(model.failure == .mayHaveBeenCreated)
        #expect(await world.reads(listPath) == before + 1)
    }

    @Test func aSilentPostFreesTheSheetBeforeTheListIsRead() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let post = await world.server.hold("POST")
        let read = await world.server.hold(listPath)
        let model = world.sheet(store, title: "New one")
        let sent = Task { await model.submit(opening: world.navigation) }
        await post.arrived.untilRaised()
        #expect(await until { world.clock.waiting == 1 })
        #expect(model.submitting)
        world.clock.advance(by: .seconds(30))
        await read.arrived.untilRaised()
        #expect(await until { !model.submitting })
        #expect(model.failure == .mayHaveBeenCreated)
        #expect(model.title == "New one")
        #expect(await read.release.raised == 0)
        await read.release.raise()
        #expect(await sent.value == false)
        #expect(await world.posts() == 1)
        await post.release.raise()
    }

    @Test func anEarlierPressHasNoSayOnceThereIsALaterOne() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update {
            $0.create = (timeout, "")
            $0.afterCreate = (200, list(taskJSON(1), taskJSON(2, title: "New one")))
        }
        let read = await world.server.hold(listPath)
        let model = world.sheet(store, title: "New one")
        let first = Task { await model.submit(opening: world.navigation) }
        await read.arrived.untilRaised()
        #expect(await until { !model.submitting })
        await world.server.update { $0.create = refusal(403, "task.write_forbidden") }
        #expect(await model.submit(opening: world.navigation) == false)
        await read.release.raise()
        #expect(await first.value == false)
        #expect(model.lookalike == nil)
        #expect(model.failure == .forbidden)
        #expect(world.navigation.tasksPath.isEmpty)
    }

    @Test func aListDroppedByALaterLossIsAskedAgain() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let gate = await world.server.hold(listPath)
        let held = store.readList("WEB")
        await gate.arrived.untilRaised()
        // The card's refusal is of a membership that the list, asked again, no longer speaks of.
        await world.server.update { $0.card = refusal(403, "task.read_forbidden") }
        await store.readCard(web).value
        await gate.release.raise()
        await held.value
        #expect(store.lists["WEB"]?.failure == nil)
        #expect(store.lists["WEB"]?.items?.map(\.key) == ["WEB-1"])
    }

    @Test(arguments: ["project:added", "project:removed"])
    func aProjectEventReadsTheProjectsAgain(event: String) async throws {
        let world = TaskWorld()
        _ = try await world.store()
        let before = await world.reads(projectsPath)
        await world.event(event, workspace: "other")
        #expect(!world.directory.wantsReload)
        await world.event(event)
        await world.event(event)
        #expect(await until { await world.reads(projectsPath) == before + 1 && !world.directory.wantsReload })
    }

    @Test func aProjectListThatDoesNotAnswerHoldsNoMessage() async throws {
        let world = TaskWorld()
        _ = try await world.store()
        let gate = await world.server.hold(projectsPath)
        // One after another, as the socket hands them over.
        let handled = Task {
            await world.event("project:added")
            await world.message()
        }
        #expect(await until { world.directory.unread(for: channel)?.unreadCount == 1 })
        await gate.arrived.untilRaised()
        #expect(await gate.release.raised == 0)
        await gate.release.raise()
        await handled.value
    }

    @Test func aListThatReadsAgainTakesTheRefusalOffItsCards() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        store.show(web, in: UUID(), window: UUID())
        let gate = await world.server.hold(cardPath("WEB-1"))
        let held = store.readCard(web)
        await gate.arrived.untilRaised()
        // An older refusal of the list drops the card's answer on its way.
        await world.server.update { $0.tasks = refusal(403, "task.read_forbidden") }
        await store.readList("WEB").value
        await gate.release.raise()
        await held.value
        #expect(store.cards["WEB-1"]?.failure == .forbidden)

        await world.server.update { $0.tasks = (200, list(taskJSON(1))) }
        await store.readList("WEB").value
        #expect(await until { !store.isReading })
        #expect(store.cards["WEB-1"]?.failure == nil)
        #expect(store.source(web)?.preview == "Ship it")
    }

    enum Typed: CaseIterable { case title, details }

    @Test(arguments: Typed.allCases)
    func whatWasTypedWhileTheTaskWasLookedForStays(typed: Typed) async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update {
            $0.create = (502, "{}")
            $0.afterCreate = (200, list(taskJSON(1), taskJSON(2, title: "New one")))
        }
        let read = await world.server.hold(listPath)
        let model = world.sheet(store, title: "New one")
        let sent = Task { await model.submit(opening: world.navigation) }
        await read.arrived.untilRaised()
        #expect(await until { !model.submitting })
        switch typed {
        case .title: model.title = "Something else"
        case .details: model.details = "More"
        }
        await read.release.raise()
        #expect(await sent.value == false)
        #expect(model.failure == .mayHaveBeenCreated)
        #expect(typed == .title ? model.title == "Something else" : model.details == "More")
        #expect(world.navigation.tasksPath.isEmpty)
    }

    @Test(arguments: [false, true])
    func whatWasTypedWhileThePostWasOutStays(projectLost: Bool) async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let gate = await world.server.hold("POST")
        let model = world.sheet(store, title: "New one")
        let sent = Task { await model.submit(opening: world.navigation) }
        await gate.arrived.untilRaised()
        if projectLost {
            await world.server.update { $0.card = refusal(403, "task.read_forbidden") }
            await store.readCard(web).value
        }
        model.title = "Something else"
        await gate.release.raise()
        #expect(await sent.value == false)
        #expect(model.failure == .mayHaveBeenCreated)
        #expect(model.title == "Something else")
        #expect(world.navigation.tasksPath.isEmpty)
    }

    @Test func aSecondPressWhileTheFirstIsLookedForMakesItsOwnTask() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        await world.server.update {
            $0.create = (502, "{}")
            $0.afterCreate = (200, list(taskJSON(1), taskJSON(2, title: "New one")))
        }
        let read = await world.server.hold(listPath)
        let model = world.sheet(store, title: "New one")
        let first = Task { await model.submit(opening: world.navigation) }
        await read.arrived.untilRaised()
        #expect(await until { !model.submitting })
        model.title = "Another"
        await world.server.update { $0.create = (201, taskJSON(3, title: "Another")) }
        #expect(await model.submit(opening: world.navigation))
        await read.release.raise()
        #expect(await first.value == false)
        #expect(world.navigation.tasksPath == [TaskRoute(projectKey: "WEB", taskKey: "WEB-3")])
        #expect(await world.posts() == 2)
    }

    @Test func aClosedWindowsCardIsNotReadAgain() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let window = UUID()
        store.show(web, in: UUID(), window: window)
        world.directory.windowClosed(window)
        await world.event("task:updated")
        #expect(await until { !store.isReading })
        #expect(await world.reads(cardPath("WEB-1")) == 0)
    }

    enum End: CaseIterable { case otherWorkspace, signOut, otherSignIn }

    @Test(arguments: End.allCases)
    func aLateAnswerChangesNothing(end: End) async throws {
        let world = TaskWorld()
        let store = try await world.store()
        let gate = await world.server.hold(listPath)
        let held = store.readList("WEB")
        await gate.arrived.untilRaised()
        switch end {
        case .otherWorkspace: await world.directory.load(workspace: "other")
        case .signOut: world.directory.reset()
        // Without any word to the directory.
        case .otherSignIn: world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
        }
        await gate.release.raise()
        await held.value
        #expect(store.lists["WEB"]?.items == nil)
        if end != .otherSignIn { #expect(world.directory.tasks !== store) }
    }

    @Test func aTaskReadThatDoesNotAnswerHoldsNoMessage() async throws {
        let world = TaskWorld()
        let store = try await world.loaded()
        let gate = await world.server.hold(listPath)
        // One after another, as the socket hands them over.
        let handled = Task {
            await world.event("task:updated")
            await world.message()
        }
        await gate.arrived.untilRaised()
        #expect(await until { world.directory.unread(for: channel)?.unreadCount == 1 })
        // Still out: the handler did not wait for it.
        #expect(await gate.release.raised == 0)
        await gate.release.raise()
        await handled.value
        await store.readList("WEB").value
    }
}
