import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let projectPath = "/api/workspaces/team/projects/WEB"
private let taskPath = "\(projectPath)/tasks/WEB-1"
private let web = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")

/// The statuses that make the transport throw: no answer, and no way out of the device.
private let timeout = 599
private let offline = 598

private let todo = TaskColumn(id: "0190f5c4-0000-7000-b000-000000000001", name: "To do", category: "TODO")
private let review = TaskColumn(id: "0190f5c4-0000-7000-b000-000000000003", name: "QA", category: "REVIEW")

/// The task on the server. Its JSON is what a read, a PATCH and a 409 carry.
private struct ServerTask: Sendable {
    var version = 3
    var title = "A"
    var description = "Text"
    var column = todo
    var assignee: String?
    var priority = "MEDIUM"
    var due: String?
    var source = ""

    var json: String {
        let person = assignee.map { #"{"id":"\#($0)","name":"\#($0 == ada ? "Ada" : "Grace")"}"# } ?? "null"
        let dueAt = due.map { "\"\($0)\"" } ?? "null"
        return
            #"{"id":"0190f5c4-0000-7000-a000-000000000001","key":"WEB-1","number":1,"title":"\#(title)","description":"\#(description)","status":"\#(column.category)","column":{"id":"\#(column.id)","name":"\#(column.name)","category":"\#(column.category)"},"author":{"id":"\#(ada)","name":"Ada"},"assignee":\#(person),"version":\#(version),"createdAt":"2026-12-10T10:00:00.000Z","priority":"\#(priority)","dueAt":\#(dueAt),"blockedReason":null\#(source)}"#
    }

    func with(_ change: (inout ServerTask) -> Void) -> ServerTask {
        var copy = self
        change(&copy)
        return copy
    }

    /// 200 with the task.
    var ok: (Int, String) { (200, json) }
    /// `task.version_conflict` with the task.
    var conflict: (Int, String) {
        (409, #"{"statusCode":409,"code":"task.version_conflict","message":"No","error":"Conflict","task":\#(json)}"#)
    }
}

private func refusal(_ status: Int, _ code: String) -> (Int, String) {
    (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"No"}"#)
}

private actor EditServer {
    /// Of a read of the card.
    var card = ServerTask().ok
    /// Of the PATCHes, one after another; the last one stays.
    var patches: [(Int, String)] = [refusal(500, "server.internal")]
    /// Nil: the list has the task the card has.
    var list: (Int, String)?
    var columns = (200, "[\(EditServer.json(todo)),\(EditServer.json(review))]")
    var people = (200, #"[{"id":"\#(ada)","name":"Ada"},{"id":"\#(grace)","name":"Grace"}]"#)
    var projects = #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Web","key":"WEB","description":"","canCreateChannel":true}]"#
    private var held: [String: [(arrived: Flag, release: Flag)]] = [:]

    static func json(_ column: TaskColumn) -> String {
        #"{"id":"\#(column.id)","name":"\#(column.name)","category":"\#(column.category)"}"#
    }

    func update(_ change: @Sendable (isolated EditServer) -> Void) { change(self) }

    /// Holds the next request of [key], a path or "PATCH"; several are held in the order of the calls.
    func hold(_ key: String) -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        held[key, default: []].append(gate)
        return gate
    }

    func answer(_ path: String, _ body: String) async -> (Int, String) {
        let key = path == taskPath && !body.isEmpty ? "PATCH" : path
        // Read before the wait: a held answer says what was true when it was asked.
        let answer: (Int, String)
        switch key {
        case "PATCH": answer = patches.count > 1 ? patches.removeFirst() : patches[0]
        case taskPath: answer = card
        case "\(projectPath)/tasks": answer = list ?? (card.0 == 200 ? (200, "[\(card.1)]") : card)
        case "\(projectPath)/columns": answer = columns
        case "\(projectPath)/assignees": answer = people
        case "/api/workspaces/team/projects": answer = (200, projects)
        case "/api/auth/refresh": answer = (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
        case "\(projectPath)/channels":
            answer = (
                200,
                #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
            )
        default: answer = (200, "[]")
        }
        if let gate = held[key]?.first {
            held[key]?.removeFirst()
            await gate.arrived.raise()
            await gate.release.untilRaised()
        }
        return answer
    }
}

private struct Failing: ClientTransport {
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

extension TaskItem {
    fileprivate init(version: Int, title: String) {
        self.init(
            id: "1", key: "WEB-1", number: 1, title: title, description: "", column: todo, authorID: ada,
            authorName: "Ada", assignee: nil, priority: "LOW", dueAt: nil, createdAt: .now, version: version)
    }
}

@MainActor
private struct EditWorld {
    let server = EditServer()
    let transport: ScriptedTransport
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let directory: ChannelDirectory
    let realtime: RealtimeStore
    let store: TaskStore
    let view = UUID()
    let window = UUID()

    /// The card of WEB-1 is open and everything is read.
    init(_ task: ServerTask = ServerTask(), listed: Bool = true) async throws {
        let server = server
        transport = ScriptedTransport { path, _, body in await server.answer(path, body) }
        directory = ChannelDirectory(client: client(Failing(base: transport), tokens), clock: ManualClock())
        realtime = RealtimeStore(
            apiBaseURL: configuration.apiBaseURL, directory: directory, currentUserID: { ada },
            token: { nil }, refreshToken: {})
        await server.update { $0.card = task.ok }
        await directory.load(workspace: "team")
        store = try #require(directory.tasks)
        if listed { await store.readList("WEB").value }
        store.show(web, in: view, window: window)
        store.open(web)
        await quiet()
        try #require(store.item(web) != nil)
    }

    /// No read is out.
    func quiet() async {
        #expect(await until { !store.isReading })
    }

    /// No save and no read is out.
    func settled() async {
        #expect(await until { !store.isReading && !TaskField.allCases.contains { store.edit(of: $0, web)?.isSaving == true } })
        // The end of a save starts a read.
        await quiet()
    }

    var shown: TaskItem? { store.item(web) }

    /// The bodies of the PATCHes.
    func patches() async -> [String] {
        await transport.sent.filter { $0.path == taskPath && !$0.body.isEmpty }.map(\.body)
    }

    func reads(_ path: String = taskPath) async -> Int {
        await transport.sent.filter { $0.path == path && $0.body.isEmpty }.count
    }

    func save(_ value: TaskFieldValue) throws {
        store.save(value, of: web, seen: try #require(shown))
    }

    func retry(_ field: TaskField) throws {
        store.retry(field, of: web, seen: try #require(shown))
    }

    func updated() async {
        await realtime.handle(
            SocketEvent(
                payload:
                    #"["task:updated",{"workspaceSlug":"team","task":{"key":"WEB-1","projectKey":"WEB","title":"t","status":"DONE"},"version":9}]"#
            )!)
    }
}

/// A field with somebody else's value, mine, and what mine is in the body of a PATCH.
struct EditCase: Sendable, CustomTestStringConvertible {
    let mine: TaskFieldValue
    let sent: String
    fileprivate let apply: @Sendable (inout ServerTask) -> Void
    fileprivate let other: @Sendable (inout ServerTask) -> Void
    var field: TaskField { mine.field }
    var testDescription: String { "\(field)" }

    static let all: [EditCase] = [
        .init(mine: .title("B"), sent: #""title":"B""#, apply: { $0.title = "B" }, other: { $0.title = "X" }),
        .init(
            mine: .description(""), sent: #""description":"""#, apply: { $0.description = "" },
            other: { $0.description = "X" }),
        .init(
            mine: .status(review), sent: #""columnId":"\#(review.id)""#, apply: { $0.column = review },
            other: { $0.column = TaskColumn(id: "0190f5c4-0000-7000-b000-000000000009", name: "Done", category: "DONE") }),
        .init(
            mine: .assignee(TaskPerson(id: grace, name: "Grace")), sent: #""assigneeId":"\#(grace)""#,
            apply: { $0.assignee = grace }, other: { $0.assignee = ada }),
        .init(
            mine: .priority("HIGH"), sent: #""priority":"HIGH""#, apply: { $0.priority = "HIGH" },
            other: { $0.priority = "LOW" }),
        .init(
            mine: .due(Date(timeIntervalSince1970: 1_798_761_600)), sent: #""dueAt":"2027-01-01T00:00:00.000Z""#,
            apply: { $0.due = "2027-01-01T00:00:00.000Z" }, other: { $0.due = "2027-02-01T00:00:00.000Z" }),
    ]
}

@MainActor
struct TaskEditingTests {
    // MARK: one save

    @Test(arguments: EditCase.all)
    func aValueIsShownAtOnceAndTheAnswerReplacesIt(edit: EditCase) async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        let saved = ServerTask().with {
            edit.apply(&$0)
            $0.version = 4
        }
        await world.server.update {
            $0.patches = [saved.ok]
            $0.card = saved.ok
        }
        try world.save(edit.mine)
        #expect(world.shown?.value(of: edit.field).isSame(as: edit.mine) == true)
        #expect(world.store.rows("WEB")?.first == world.shown)
        #expect(world.store.server(web)?.value(of: edit.field).isSame(as: edit.mine) == false)
        #expect(world.store.edit(of: edit.field, web)?.isSaving == true)
        await gate.arrived.untilRaised()
        let reads = await world.reads()
        await gate.release.raise()
        await world.settled()
        let bodies = await world.patches()
        #expect(bodies.count == 1)
        // Only the field and the version.
        #expect(bodies == ["{\(edit.sent),\"version\":3}"] || bodies == ["{\"version\":3,\(edit.sent)}"])
        #expect(world.shown?.version == 4)
        #expect(world.store.lists["WEB"]?.items?.first?.version == 4)
        #expect(world.shown?.value(of: edit.field).isSame(as: edit.mine) == true)
        #expect(world.store.edit(of: edit.field, web) == nil)
        // Files and the checklist have no version: the card is read once more.
        #expect(await world.reads() == reads + 1)
    }

    @Test func aClearedFieldIsSentAsNull() async throws {
        let world = try await EditWorld(ServerTask(assignee: grace, due: "2027-01-01T00:00:00.000Z"))
        try world.save(.assignee(nil))
        try world.save(.due(nil))
        #expect(world.shown?.assignee == nil)
        #expect(world.shown?.dueAt == nil)
        await world.settled()
        let bodies = await world.patches()
        #expect(bodies.contains { $0.contains(#""assigneeId":null"#) && !$0.contains("dueAt") })
        #expect(bodies.contains { $0.contains(#""dueAt":null"#) && !$0.contains("assigneeId") })
    }

    @Test(arguments: EditCase.all)
    func anUnchangedValueSendsNothingAndSettlesTheFailure(edit: EditCase) async throws {
        let world = try await EditWorld()
        try world.save(edit.mine)
        await world.settled()
        #expect(world.store.edit(of: edit.field, web)?.trouble == .failed(.unavailable))
        try world.save(try #require(world.shown).value(of: edit.field))
        #expect(world.store.edit(of: edit.field, web) == nil)
        #expect(await world.patches().count == 1)
    }

    @Test func oneFieldHasOneSaveAtATime() async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [ServerTask(version: 4, title: "B").ok] }
        try world.save(.title("B"))
        try world.save(.title("C"))
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        #expect(world.store.draft(of: .title, web) == nil)
        #expect(world.shown?.title == "B")
        await gate.release.raise()
        await world.settled()
        #expect(await world.patches().count == 1)
    }

    @Test func twoFieldsSavedAtOnceKeepEachOthersValue() async throws {
        let world = try await EditWorld()
        let first = await world.server.hold("PATCH")
        let second = await world.server.hold("PATCH")
        let titled = ServerTask(version: 4, title: "B")
        await world.server.update { $0.patches = [titled.ok, titled.conflict, titled.with { $0.version = 5; $0.priority = "HIGH" }.ok] }
        try world.save(.title("B"))
        await first.arrived.untilRaised()
        try world.save(.priority("HIGH"))
        await second.arrived.untilRaised()
        await world.server.update { $0.card = titled.ok }
        await first.release.raise()
        #expect(await until { world.store.edit(of: .title, web) == nil })
        await world.quiet()
        #expect(world.shown?.title == "B")
        #expect(world.shown?.priority == "HIGH")
        #expect(world.store.rows("WEB")?.first?.priority == "HIGH")
        #expect(world.store.server(web)?.priority == "MEDIUM")
        await world.server.update { $0.card = titled.with { $0.version = 5; $0.priority = "HIGH" }.ok }
        await second.release.raise()
        await world.settled()
        #expect(world.shown?.version == 5)
        #expect(world.store.edit(of: .priority, web) == nil)
    }

    // MARK: 409

    /// The answers to a save carry the source as a read does: without ids when its channel cannot be read.
    @Test func anAnswerWhoseSourceIsHiddenIsReadLikeAnyOther() async throws {
        let hidden =
            #","sourceMessage":{"messageId":null,"channelId":null,"channelReadable":false,"deleted":false,"authorName":null,"preview":null}"#
        let world = try await EditWorld()
        let theirs = ServerTask(version: 5, priority: "URGENT", source: hidden)
        let saved = ServerTask(version: 6, priority: "HIGH", source: hidden)
        await world.server.update {
            $0.patches = [theirs.conflict, saved.ok]
            $0.card = theirs.ok
        }
        try world.save(.priority("HIGH"))
        await world.settled()
        #expect(world.store.edit(of: .priority, web)?.trouble == .conflict)
        #expect(world.shown?.priority == "URGENT")
        await world.server.update { $0.card = saved.ok }
        try world.retry(.priority)
        await world.settled()
        #expect(world.store.edit(of: .priority, web) == nil)
        #expect(world.shown?.version == 6)
        #expect(world.store.source(web) != nil)
        #expect(world.store.source(web)?.place == nil)
    }

    @Test(arguments: EditCase.all)
    func aConflictOfAnotherFieldIsSentAgainAtTheNewerVersion(edit: EditCase) async throws {
        let world = try await EditWorld()
        // The description for a title, else the title.
        let other = ServerTask(version: 5).with {
            if edit.field == .title { $0.description = "X" } else { $0.title = "X" }
        }
        let saved = other.with {
            edit.apply(&$0)
            $0.version = 6
        }
        await world.server.update {
            $0.patches = [other.conflict, saved.ok]
            $0.card = saved.ok
        }
        try world.save(edit.mine)
        await world.settled()
        let bodies = await world.patches()
        #expect(bodies.count == 2)
        #expect(bodies.last?.contains(#""version":5"#) == true)
        #expect(bodies.last?.contains(edit.sent) == true)
        #expect(world.store.edit(of: edit.field, web) == nil)
        #expect(world.shown?.version == 6)
    }

    @Test(arguments: EditCase.all)
    func aConflictThatHasMyValueIsASuccess(edit: EditCase) async throws {
        let world = try await EditWorld()
        let landed = ServerTask(version: 4).with(edit.apply)
        await world.server.update {
            $0.patches = [landed.conflict]
            $0.card = landed.ok
        }
        try world.save(edit.mine)
        await world.settled()
        #expect(await world.patches().count == 1)
        #expect(world.store.edit(of: edit.field, web) == nil)
        #expect(world.shown?.version == 4)
    }

    @Test(arguments: EditCase.all)
    func anotherValueIsAConflictAndRetrySavesMineOverIt(edit: EditCase) async throws {
        let world = try await EditWorld()
        let theirs = ServerTask(version: 5).with(edit.other)
        await world.server.update {
            $0.patches = [theirs.conflict]
            $0.card = theirs.ok
        }
        try world.save(edit.mine)
        await world.settled()
        let kept = try #require(world.store.edit(of: edit.field, web))
        #expect(kept.trouble == .conflict)
        #expect(kept.canRetry)
        #expect(kept.value.isSame(as: edit.mine))
        #expect(world.shown?.version == 5)
        #expect(world.shown?.value(of: edit.field).isSame(as: edit.mine) == false)
        #expect(world.store.rows("WEB")?.first == world.shown)

        let mine = theirs.with {
            edit.apply(&$0)
            $0.version = 6
        }
        let gate = await world.server.hold("PATCH")
        await world.server.update {
            $0.patches = [mine.ok]
            $0.card = mine.ok
        }
        try world.retry(edit.field)
        // The box keeps its place while the retry is out.
        #expect(world.store.edit(of: edit.field, web)?.trouble == .conflict)
        #expect(world.store.edit(of: edit.field, web)?.isSaving == true)
        await gate.release.raise()
        await world.settled()
        #expect(await world.patches().last?.contains(#""version":5"#) == true)
        #expect(world.store.edit(of: edit.field, web) == nil)
        #expect(world.shown?.value(of: edit.field).isSame(as: edit.mine) == true)
    }

    @Test func dismissKeepsTheirs() async throws {
        let world = try await EditWorld()
        let theirs = ServerTask(version: 5, title: "X")
        await world.server.update {
            $0.patches = [theirs.conflict]
            $0.card = theirs.ok
        }
        try world.save(.title("B"))
        await world.settled()
        world.store.dismiss(.title, of: web)
        #expect(world.store.edit(of: .title, web) == nil)
        #expect(world.shown?.title == "X")
    }

    @Test func sendingAgainAfterAConflictHasALimit() async throws {
        let world = try await EditWorld()
        await world.server.update {
            $0.patches = (4...20).map { ServerTask(version: $0).conflict }
            $0.card = ServerTask(version: 20).ok
        }
        try world.save(.title("B"))
        await world.settled()
        #expect(await world.patches().count == 1 + TaskFieldSave.maxRepeats)
        // The title is as it was: nobody is said to have changed it.
        #expect(world.store.edit(of: .title, web)?.trouble == .failed(.taskChanged))
        #expect(world.shown?.title == "A")
    }

    @Test func aConflictWithoutAReadableTaskIsAFailure() async throws {
        let world = try await EditWorld()
        await world.server.update { $0.patches = [refusal(409, "task.version_conflict")] }
        try world.save(.title("B"))
        await world.settled()
        #expect(world.store.edit(of: .title, web)?.trouble == .failed(.unavailable))
        #expect(world.shown?.title == "A")
    }

    /// Longer than what is read of other error bodies would need.
    @Test func aConflictWithAFullChecklistIsRead() async throws {
        let item =
            #"{"id":"0190f5c4-0000-7000-a000-000000000001","text":"\#(String(repeating: "Ж", count: 300))","done":false,"position":"a"}"#
        let checklist = #","checklist":[\#(Array(repeating: item, count: 100).joined(separator: ","))]"#
        let world = try await EditWorld()
        let theirs = ServerTask(version: 5, title: "X", source: checklist)
        await world.server.update {
            $0.patches = [theirs.conflict]
            $0.card = (500, "{}")
        }
        try world.save(.title("B"))
        await world.settled()
        #expect(world.store.edit(of: .title, web)?.trouble == .conflict)
        #expect(world.shown?.title == "X")
    }

    /// My lost B was there, C went out over it, and then A is back: somebody put it there.
    @Test func afterAConflictOnlyItsValueCountsAsSeen() async throws {
        let world = try await EditWorld()
        await world.server.update { $0.patches = [(timeout, "")] }
        try world.save(.title("B"))
        await world.settled()
        await world.server.update {
            $0.patches = [ServerTask(version: 4, title: "B").conflict, ServerTask(version: 5, title: "A").conflict]
            $0.card = ServerTask(version: 5, title: "A").ok
        }
        try world.save(.title("C"))
        await world.settled()
        #expect(await world.patches().count == 3)
        #expect(world.store.edit(of: .title, web)?.trouble == .conflict)
    }

    // MARK: whose a value on the server is

    /// A sheet opened at version 3; Jan was saved from the other window, a read showed Feb, and Jan is back.
    @Test(arguments: [true, false])
    func aValueSeenReplacedIsNoLongerMine(lost: Bool) async throws {
        let world = try await EditWorld()
        let seen = try #require(world.shown)
        let january = ServerTask(version: 4, due: "2027-01-01T00:00:00.000Z")
        await world.server.update { ($0.patches, $0.card) = ([lost ? (timeout, "") : january.ok], january.ok) }
        try world.save(EditCase.all[5].mine)
        await world.settled()
        #expect(world.store.edit(of: .due, web) == nil)
        await world.server.update { $0.card = january.with { $0.version = 5; $0.due = "2027-02-01T00:00:00.000Z" }.ok }
        await world.updated()
        await world.quiet()
        let back = january.with { $0.version = 6 }
        await world.server.update { ($0.patches, $0.card) = ([back.conflict], back.ok) }
        world.store.save(.due(Date(timeIntervalSince1970: 1_803_859_200)), of: web, seen: seen)
        await world.settled()
        #expect(await world.patches().count == 2)
        #expect(world.store.edit(of: .due, web)?.trouble == .conflict)
    }

    /// The first save was stored, its answer lost, and a read found the value.
    @Test func aLostAnswerFoundByAReadLeavesTheValueMine() async throws {
        let world = try await EditWorld()
        let seen = try #require(world.shown)
        let first = ServerTask(version: 4, due: "2027-01-01T00:00:00.000Z")
        await world.server.update { ($0.patches, $0.card) = ([(timeout, "")], first.ok) }
        try world.save(EditCase.all[5].mine)
        await world.settled()
        #expect(world.store.edit(of: .due, web) == nil)
        let second = first.with { $0.due = "2027-03-01T00:00:00.000Z"; $0.version = 5 }
        await world.server.update { ($0.patches, $0.card) = ([first.conflict, second.ok], second.ok) }
        world.store.save(.due(Date(timeIntervalSince1970: 1_803_859_200)), of: web, seen: seen)
        await world.settled()
        #expect(world.store.edit(of: .due, web) == nil)
        #expect(await world.patches().count == 3)
    }

    /// B was lost and stored. C went out over it and was lost too. Then somebody put A back.
    @Test func aRetryKeepsWhatTheConflictShowed() async throws {
        let world = try await EditWorld()
        await world.server.update { ($0.patches, $0.card) = ([(timeout, "")], (500, "{}")) }
        try world.save(.title("B"))
        await world.settled()
        await world.server.update { $0.patches = [ServerTask(version: 4, title: "B").conflict, (timeout, "")] }
        try world.save(.title("C"))
        await world.settled()
        #expect(world.store.edit(of: .title, web)?.trouble == .failed(.noAnswer))
        let back = ServerTask(version: 5, title: "A")
        await world.server.update { ($0.patches, $0.card) = ([back.conflict], back.ok) }
        try world.retry(.title)
        await world.settled()
        #expect(await world.patches().count == 4)
        #expect(world.store.edit(of: .title, web)?.trouble == .conflict)
    }

    /// The edit began on A, a read showed X, and somebody put A back.
    @Test func aValueThatWentAndCameBackIsAConflict() async throws {
        let world = try await EditWorld()
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        world.store.type("B", in: .title, of: web)
        await world.server.update { $0.card = ServerTask(version: 4, title: "X").ok }
        await world.updated()
        await world.quiet()
        let back = ServerTask(version: 5, title: "A")
        await world.server.update { ($0.patches, $0.card) = ([back.conflict], back.ok) }
        world.store.saveTyped(.title, of: web)
        await world.settled()
        #expect(await world.patches().count == 1)
        #expect(world.store.edit(of: .title, web)?.trouble == .conflict)
    }

    /// B is on the server afterwards. Only the attempt that may have arrived can have put it there.
    @Test(arguments: [offline, timeout])
    func anAttemptThatNeverLeftProvesNothing(status: Int) async throws {
        let world = try await EditWorld()
        await world.server.update { ($0.patches, $0.card) = ([(status, "")], (500, "{}")) }
        try world.save(.title("B"))
        await world.settled()
        let theirs = ServerTask(version: 4, title: "B")
        let mine = ServerTask(version: 5, title: "C")
        await world.server.update { $0.patches = [theirs.conflict, mine.ok] }
        try world.save(.title("C"))
        await world.settled()
        #expect(await world.patches().count == (status == offline ? 2 : 3))
        #expect(world.store.edit(of: .title, web)?.trouble == (status == offline ? .conflict : nil))
    }

    /// A task just made, no read of which succeeded.
    @Test func aLostAnswerCountsForATaskThatWasNeverRead() async throws {
        let world = try await EditWorld()
        world.directory.reset()
        await world.directory.load(workspace: "team")
        let store = try #require(world.directory.tasks)
        await world.server.update {
            ($0.card, $0.list) = ((500, "{}"), (500, "{}"))
            $0.patches = [(timeout, ""), ServerTask(version: 4, title: "B").conflict, ServerTask(version: 5, title: "C").ok]
        }
        store.add(TaskItem(version: 3, title: "A"), to: "WEB", asked: 0)
        await store.save(.title("B"), of: web, seen: try #require(store.item(web)))?.value
        #expect(store.edit(of: .title, web)?.trouble == .failed(.noAnswer))
        await store.save(.title("C"), of: web, seen: try #require(store.item(web)))?.value
        #expect(await world.patches().count == 3)
        #expect(store.edit(of: .title, web) == nil)
        #expect(store.item(web)?.title == "C")
        #expect(await until { !store.isReading })
    }

    @Test func theAnswerToTheCreationDoesNotReplaceANewerRead() async throws {
        let world = try await EditWorld(ServerTask(version: 4, title: "X"), listed: false)
        world.store.add(TaskItem(version: 3, title: "A"), to: "WEB", asked: 0)
        #expect(world.shown?.title == "X")
    }

    /// The 409 had my value, so nothing of mine was stored: for an older sheet it is somebody else's.
    @Test func aValueSomebodyElseWasFirstWithIsNotMine() async throws {
        let world = try await EditWorld()
        let seen = try #require(world.shown)
        let theirs = ServerTask(version: 4, title: "B")
        await world.server.update { ($0.patches, $0.card) = ([theirs.conflict], theirs.ok) }
        try world.save(.title("B"))
        await world.settled()
        #expect(world.store.edit(of: .title, web) == nil)
        world.store.save(.title("C"), of: web, seen: seen)
        await world.settled()
        #expect(await world.patches().count == 2)
        #expect(world.store.edit(of: .title, web)?.trouble == .conflict)
    }

    /// My B was stored and replaced before its late answer came: B on the server later is somebody's.
    @Test func aStoredValueReplacedBeforeItsAnswerIsNotMine() {
        var sightings = TaskSightings(TaskItem(version: 3, title: "A"))
        sightings.note(TaskItem(version: 5, title: "X"))
        sightings.mayHaveStored(.title("B"), sentFor: 3)
        sightings.note(TaskItem(version: 6, title: "B"))
        #expect(!sightings.isNoChange(.title("B"), since: .init(version: 3, value: .title("A"))))
    }

    /// An answer older than what is known can also tell that the value was another one in between.
    @Test func anOlderAnswerCountsToo() {
        func task(_ version: Int, _ title: String) -> TaskItem { TaskItem(version: version, title: title) }
        let base = TaskFieldSave.Base(version: 3, value: .title("A"))
        var sightings = TaskSightings(task(3, "A"))
        sightings.note(task(6, "A"))
        #expect(sightings.isNoChange(.title("A"), since: base))
        sightings.note(task(5, "X"))
        #expect(sightings.newest.version == 6)
        #expect(!sightings.isNoChange(.title("A"), since: base))
        #expect(sightings.isNoChange(.title("A"), since: .init(version: 5, value: .title("A"))))
    }

    /// An answer from before all that is known does not make a later change of the value forgotten.
    @Test func aMuchOlderAnswerDoesNotHideALaterChange() {
        func task(_ version: Int, _ title: String) -> TaskItem { TaskItem(version: version, title: title) }
        var sightings = TaskSightings(task(6, "A"))
        sightings.note(task(8, "X"))
        sightings.note(task(10, "A"))
        let base = TaskFieldSave.Base(version: 6, value: .title("A"))
        #expect(!sightings.isNoChange(.title("A"), since: base))
        sightings.note(task(4, "Y"))
        #expect(!sightings.isNoChange(.title("A"), since: base))
        #expect(sightings.isNoChange(.title("A"), since: .init(version: 8, value: .title("A"))))
    }

    @Test func aRenamedColumnOrPersonIsTheSameValue() {
        let renamed = TaskColumn(id: review.id.uppercased(), name: "Checks", category: "REVIEW")
        #expect(TaskFieldValue.status(review).isSame(as: .status(renamed)))
        #expect(!TaskFieldValue.status(review).isSame(as: .status(todo)))
        #expect(
            TaskFieldValue.assignee(TaskPerson(id: ada, name: "Ada")).isSame(
                as: .assignee(TaskPerson(id: ada, name: "Ada L."))))
        #expect(!TaskFieldValue.assignee(nil).isSame(as: .assignee(TaskPerson(id: ada, name: "Ada"))))
        #expect(!TaskFieldValue.due(nil).isSame(as: .due(.now)))
    }

    // MARK: failures

    @Test(arguments: [
        (400, "task.assignee_not_member", TaskSaveFailure.notAMember, false),
        (400, "task.column_not_in_project", .noSuchColumn, false),
        (400, "validation.failed", .invalid, false),
        (403, "task.write_forbidden", .forbidden, false),
        (408, "", .noAnswer, true),
        (429, "request.rate_limited", .tooMany, true),
        (500, "server.internal", .unavailable, true),
        (timeout, "", .noAnswer, true),
        (offline, "", .offline, true),
    ])
    func aFailureRollsBackAndKeepsTheValue(status: Int, code: String, failure: TaskSaveFailure, canRetry: Bool)
        async throws
    {
        let world = try await EditWorld()
        let (reads, columns, people) = (
            await world.reads(), await world.reads("\(projectPath)/columns"), await world.reads("\(projectPath)/assignees")
        )
        await world.server.update { $0.patches = [refusal(status, code)] }
        try world.save(.priority("HIGH"))
        #expect(world.shown?.priority == "HIGH")
        await world.settled()
        let kept = try #require(world.store.edit(of: .priority, web))
        #expect(kept.trouble == .failed(failure))
        #expect(kept.value == .priority("HIGH"))
        #expect(kept.canRetry == canRetry)
        #expect(world.shown?.priority == "MEDIUM")
        #expect(world.store.hasUnsaved("WEB-1"))
        // What never left cannot have changed anything.
        #expect(await world.reads() == reads + (failure == .offline ? 0 : 1))
        // A 403 is of the project, so all of it was read again.
        #expect(await world.reads("\(projectPath)/columns") == columns + ([.noSuchColumn, .forbidden].contains(failure) ? 1 : 0))
        #expect(await world.reads("\(projectPath)/assignees") == people + ([.notAMember, .forbidden].contains(failure) ? 1 : 0))
        try world.retry(.priority)
        await world.settled()
        #expect(await world.patches().count == (canRetry ? 2 : 1))
    }

    @Test func aLostAnswerThatWasStoredIsSettledByTheRead() async throws {
        let world = try await EditWorld()
        await world.server.update {
            $0.patches = [(timeout, "")]
            $0.card = ServerTask(version: 4, title: "B").ok
        }
        try world.save(.title("B"))
        await world.settled()
        #expect(world.store.edit(of: .title, web) == nil)
        #expect(world.shown?.title == "B")
    }

    @Test func aListThatShowsTheValueSettlesItToo() async throws {
        let world = try await EditWorld()
        await world.server.update { $0.patches = [(timeout, "")] }
        try world.save(.title("B"))
        await world.settled()
        await world.server.update { $0.list = (200, "[\(ServerTask(version: 4, title: "B").json)]") }
        await world.store.readList("WEB").value
        #expect(world.store.edit(of: .title, web) == nil)
    }

    @Test func aRetryAfterALostAnswerUsesTheSameBase() async throws {
        let world = try await EditWorld()
        await world.server.update {
            $0.patches = [(timeout, "")]
            // Somebody else's, meanwhile.
            $0.card = ServerTask(version: 4, title: "X").ok
        }
        try world.save(.title("B"))
        await world.settled()
        #expect(world.store.edit(of: .title, web)?.trouble == .failed(.noAnswer))
        #expect(world.shown?.title == "X")
        await world.server.update { $0.patches = [ServerTask(version: 4, title: "X").conflict] }
        try world.retry(.title)
        await world.settled()
        #expect(await world.patches().last?.contains(#""version":3"#) == true)
        #expect(world.store.edit(of: .title, web)?.trouble == .conflict)
        #expect(world.shown?.title == "X")
    }

    /// A → B with the answer lost, then C. B on the server is mine, X is not.
    @Test(arguments: ["B", "X"], [timeout, 408, 500])
    func myOwnUnconfirmedValueIsNoConflict(onServer: String, lost: Int) async throws {
        let world = try await EditWorld()
        await world.server.update { $0.patches = [(lost, "{}")] }
        try world.save(.title("B"))
        await world.settled()
        await world.server.update {
            $0.patches = [ServerTask(version: 4, title: onServer).conflict, ServerTask(version: 5, title: "C").ok]
            $0.card = onServer == "B" ? ServerTask(version: 5, title: "C").ok : ServerTask(version: 4, title: "X").ok
        }
        try world.save(.title("C"))
        await world.settled()
        #expect(await world.patches().count == (onServer == "B" ? 3 : 2))
        #expect(world.store.edit(of: .title, web)?.trouble == (onServer == "B" ? nil : .conflict))
        #expect(world.shown?.title == (onServer == "B" ? "C" : "X"))
    }

    /// The card is past the version B was sent at and has no B: B did not land, and B later is somebody's.
    @Test func anUnconfirmedValueThatDidNotLandNoLongerCounts() async throws {
        let world = try await EditWorld()
        await world.server.update {
            $0.patches = [(timeout, "")]
            $0.card = ServerTask(version: 4, title: "X").ok
        }
        try world.save(.title("B"))
        await world.settled()
        await world.server.update {
            $0.patches = [ServerTask(version: 5, title: "B").conflict]
            $0.card = ServerTask(version: 5, title: "B").ok
        }
        try world.save(.title("C"))
        await world.settled()
        #expect(await world.patches().count == 2)
        #expect(world.store.edit(of: .title, web)?.trouble == .conflict)
    }

    // MARK: reads and events around a save

    @Test func anEventDuringASaveBringsTheOtherFieldsAndLeavesTheSave() async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [ServerTask(version: 5, title: "B", description: "X").ok] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        await world.server.update { $0.card = ServerTask(version: 4, description: "X").ok }
        await world.updated()
        await world.quiet()
        #expect(world.shown?.description == "X")
        #expect(world.shown?.title == "B")
        #expect(world.store.rows("WEB")?.first?.title == "B")
        #expect(world.store.edit(of: .title, web)?.isSaving == true)
        await gate.release.raise()
        await world.settled()
    }

    @Test func anEventAfterAFailureLeavesTheKeptValue() async throws {
        let world = try await EditWorld()
        try world.save(.title("B"))
        await world.settled()
        await world.server.update { $0.card = ServerTask(version: 4, title: "X").ok }
        await world.updated()
        await world.quiet()
        #expect(world.shown?.title == "X")
        #expect(world.store.edit(of: .title, web)?.value == .title("B"))
    }

    /// The same read as the one that settles a failure, while the answer is still awaited.
    @Test func aReadThatShowsTheValueDoesNotEndTheSave() async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        let saved = ServerTask(version: 4, title: "B")
        await world.server.update {
            $0.patches = [saved.ok]
            $0.card = saved.ok
        }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        await world.updated()
        await world.quiet()
        #expect(world.store.server(web)?.title == "B")
        #expect(world.store.edit(of: .title, web)?.isSaving == true)
        await gate.release.raise()
        await world.settled()
        #expect(world.store.edit(of: .title, web) == nil)
    }

    /// Without the other of the two, which would hide an older one.
    @Test(arguments: [true, false])
    func aReadAskedBeforeTheSaveDoesNotTakeItBack(list: Bool) async throws {
        let world = try await EditWorld(listed: false)
        let gate = await world.server.hold(list ? "\(projectPath)/tasks" : taskPath)
        if list { world.store.readList("WEB") } else { world.store.readCard(web) }
        await gate.arrived.untilRaised()
        let saved = ServerTask(version: 4, title: "B")
        // Every later read fails: only the held one could change something.
        await world.server.update {
            $0.patches = [saved.ok]
            $0.card = (500, "{}")
            $0.list = (500, "{}")
        }
        try world.save(.title("B"))
        #expect(await until { world.store.edit(of: .title, web) == nil })
        await gate.release.raise()
        await world.settled()
        #expect(world.shown?.title == "B")
        #expect(world.store.server(web)?.version == 4)
        #expect(world.store.lists["WEB"]?.items?.first?.title == (list ? "B" : nil))
    }

    @Test(arguments: [true, false])
    func whatIsNewerThanTheAnswerIsNotReplaced(listed: Bool) async throws {
        let world = try await EditWorld(listed: listed)
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [ServerTask(version: 4, title: "B").ok] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        await world.server.update { $0.card = ServerTask(version: 5, title: "X").ok }
        await world.updated()
        await world.quiet()
        #expect(world.shown?.title == "B")
        await world.server.update {
            $0.card = (500, "{}")
            $0.list = (500, "{}")
        }
        await gate.release.raise()
        await world.settled()
        #expect(world.shown?.title == "X")
        #expect(world.store.lists["WEB"]?.items?.first?.version == (listed ? 5 : nil))
        #expect(world.store.edit(of: .title, web) == nil)
    }

    // MARK: the card goes away and comes back

    @Test func aFailureAndADraftOutliveTheClosedCard() async throws {
        let world = try await EditWorld()
        try world.save(.title("B"))
        await world.settled()
        world.store.beginTyping(.description, of: web, seen: try #require(world.shown))
        world.store.type("Half a sen", in: .description, of: web)
        world.store.show(nil, in: world.view, window: world.window)
        #expect(world.store.hasUnsaved("WEB-1"))
        world.store.show(web, in: UUID(), window: world.window)
        world.store.open(web)
        await world.quiet()
        #expect(world.store.edit(of: .title, web)?.trouble == .failed(.unavailable))
        #expect(world.store.draft(of: .description, web)?.text == "Half a sen")
    }

    @Test func anEditorNothingWasTypedInClosesWithTheLastCard() async throws {
        let world = try await EditWorld()
        let other = UUID()
        world.store.show(web, in: other, window: UUID())
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        world.store.show(nil, in: other, window: UUID())
        #expect(world.store.draft(of: .title, web) != nil)
        world.store.show(nil, in: world.view, window: world.window)
        #expect(world.store.draft(of: .title, web) == nil)
        #expect(!world.store.hasUnsaved("WEB-1"))
    }

    enum Loss: CaseIterable { case project, task, list, event }

    /// The save's answer comes after the task was taken away.
    @Test(arguments: Loss.allCases, [true, false])
    func aLateAnswerDoesNotBringARefusedTaskBack(loss: Loss, saved: Bool) async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [saved ? ServerTask(version: 4, title: "B").ok : (500, "{}")] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        try await lose(world, loss)
        #expect(world.shown == nil)
        // The later reads say nothing.
        await world.server.update {
            $0.card = (500, "{}")
            $0.list = (500, "{}")
        }
        await gate.release.raise()
        await world.settled()
        #expect(world.shown == nil)
        #expect(world.store.server(web) == nil)
        #expect(world.store.edit(of: .title, web) == nil)
        // Typed and not stored: kept, unseen, until the task can be read.
        #expect(world.store.hasUnsavedText("WEB-1") == !saved)
        await world.server.update {
            $0.list = nil
            $0.card = ServerTask().ok
        }
        await world.store.readList("WEB").value
        await world.store.readCard(web).value
        #expect(world.shown?.title == "A")
        #expect(world.store.draft(of: .title, web)?.text == (saved ? nil : "B"))
    }

    @Test(arguments: Loss.allCases)
    func whatWasKeptOfARefusedTask(loss: Loss) async throws {
        let world = try await EditWorld()
        try world.save(.title("B"))
        try world.save(.priority("HIGH"))
        await world.settled()
        world.store.beginTyping(.description, of: web, seen: try #require(world.shown))
        world.store.type("Mine", in: .description, of: web)
        try await lose(world, loss)
        #expect(world.store.edit(of: .title, web) == nil)
        #expect(world.store.edit(of: .priority, web) == nil)
        #expect(world.store.draft(of: .title, web)?.text == "B")
        #expect(world.store.draft(of: .description, web)?.text == "Mine")
        await world.quiet()
        // Still from the base of the first edit: a change made meanwhile is a conflict.
        await world.server.update {
            $0.list = nil
            $0.card = ServerTask(version: 7, title: "X").ok
            $0.patches = [ServerTask(version: 7, title: "X").conflict]
        }
        await world.store.readList("WEB").value
        await world.store.readCard(web).value
        world.store.saveTyped(.title, of: web)
        await world.settled()
        #expect(await world.patches().last?.contains(#""version":3"#) == true)
        #expect(world.store.edit(of: .title, web)?.trouble == .conflict)
    }

    /// Takes the task away and leaves the server refusing it.
    private func lose(_ world: EditWorld, _ loss: Loss) async throws {
        switch loss {
        case .project:
            await world.server.update { $0.card = refusal(403, "task.read_forbidden") }
            await world.store.readCard(web).value
        case .task:
            await world.server.update { $0.card = refusal(404, "task.not_found") }
            await world.store.readCard(web).value
        case .list:
            await world.server.update { $0.card = refusal(404, "project.not_found") }
            await world.store.readList("WEB").value
        case .event:
            await world.server.update {
                $0.card = (500, "{}")
                $0.list = (500, "{}")
            }
            await world.realtime.handle(
                SocketEvent(payload: #"["project:removed",{"workspaceSlug":"team","projectKey":"WEB"}]"#)!)
        }
        await world.quiet()
    }

    @Test func aRefusedSaveKeepsItsFieldLockedAndItsValueOff() async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [ServerTask(version: 4, title: "B").conflict] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        await world.realtime.handle(
            SocketEvent(payload: #"["project:removed",{"workspaceSlug":"team","projectKey":"WEB"}]"#)!)
        await world.quiet()
        #expect(world.shown?.title == "A")
        try world.save(.title("C"))
        #expect(await world.patches().count == 1)
        await world.server.update { $0.card = (500, "{}") }
        await gate.release.raise()
        await world.settled()
        // Asked before the loss: what the task is now is for a read to say.
        #expect(world.shown?.title == "A")
        #expect(world.store.edit(of: .title, web) == nil)
    }

    /// Not sent again for a task that was taken away since.
    @Test func aConflictIsNotAnsweredForARefusedTask() async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [ServerTask(version: 4, description: "X").conflict] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        try await lose(world, .project)
        await gate.release.raise()
        await world.settled()
        #expect(await world.patches().count == 1)
        #expect(world.store.hasUnsavedText("WEB-1"))
    }

    /// It was stored: nothing of it is left to save.
    @Test func aConflictWithMyValueLeavesNoTextOfARefusedTask() async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [ServerTask(version: 4, title: "B").conflict] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        try await lose(world, .project)
        await gate.release.raise()
        await world.settled()
        #expect(!world.store.hasUnsaved("WEB-1"))
    }

    @Test func aRefusalLeavesTheTextThatIsTypedAfterAFailure() async throws {
        let world = try await EditWorld()
        try world.save(.title("B"))
        await world.settled()
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        world.store.type("Better", in: .title, of: web)
        try await lose(world, .project)
        #expect(world.store.draft(of: .title, web)?.text == "Better")
    }

    enum End: CaseIterable { case otherWorkspace, signOut, otherSignIn }

    /// The answer is a conflict that would be sent again, or a success.
    @Test(arguments: End.allCases, [true, false])
    func afterTheSignInOrTheWorkspaceNothingIsSentOrChanged(end: End, conflict: Bool) async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        let other = ServerTask(version: 4, description: "X")
        await world.server.update { $0.patches = [conflict ? other.conflict : other.ok] }
        world.store.beginTyping(.description, of: web, seen: try #require(world.shown))
        world.store.type("Mine", in: .description, of: web)
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await gate.arrived.untilRaised()
        let sent = await world.transport.sent.count
        switch end {
        case .otherWorkspace: await world.directory.load(workspace: "other")
        case .signOut: world.directory.reset()
        // Without any word to the directory.
        case .otherSignIn: world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
        }
        await gate.release.raise()
        await save?.value
        await world.quiet()
        #expect(await world.patches().count == 1)
        #expect(world.store.server(web)?.version != 4)
        if end == .otherSignIn { #expect(await world.transport.sent.count == sent) }
        // Not lost with the workspace: the next visit has it (below).
        if end == .signOut {
            #expect(world.store.edits.isEmpty)
            #expect(world.store.drafts.isEmpty)
        }
    }

    // MARK: a save that waits to leave

    /// The token ran out: the PATCH waits for the refresh. The card is lost meanwhile.
    @Test(arguments: Loss.allCases, [true, false])
    func nothingThatWaitsLeavesAfterARefusal(loss: Loss, isRepeat: Bool) async throws {
        let world = try await EditWorld()
        let refresh = await world.server.hold("/api/auth/refresh")
        let other = ServerTask(version: 4, description: "X")
        await world.server.update {
            $0.patches = (isRepeat ? [other.conflict] : []) + [(401, "{}"), ServerTask(version: 5, title: "B").ok]
        }
        try world.save(.title("B"))
        await refresh.arrived.untilRaised()
        let sent = await world.patches().count
        try await lose(world, loss)
        // Back by a later read: the save was begun before all the same.
        await world.server.update { ($0.list, $0.card) = (nil, other.ok) }
        await world.store.readList("WEB").value
        await world.store.readCard(web).value
        await refresh.release.raise()
        await world.settled()
        #expect(await world.patches().count == sent)
        #expect(world.store.edit(of: .title, web) == nil)
        #expect(world.store.draft(of: .title, web)?.text == "B")
        #expect(world.shown?.title == "A")
    }

    /// The repeat is not the person's own act: it does not go out behind their back.
    @Test func aRepeatThatWaitsDoesNotLeaveAfterASwitch() async throws {
        let world = try await EditWorld()
        let refresh = await world.server.hold("/api/auth/refresh")
        let other = ServerTask(version: 4, description: "X")
        await world.server.update { ($0.patches, $0.card) = ([other.conflict, (401, "{}")], other.ok) }
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await refresh.arrived.untilRaised()
        await world.directory.load(workspace: "other")
        await refresh.release.raise()
        await save?.value
        #expect(await world.patches().count == 2)
        await world.directory.load(workspace: "team")
        let store = try #require(world.directory.tasks)
        await store.readCard(web).value
        #expect(store.edit(of: .title, web)?.trouble == .failed(.taskChanged))
        #expect(store.edit(of: .title, web)?.canRetry == true)
        // It never went out, so the same value on the server later is somebody else's.
        let seen = try #require(store.item(web))
        store.dismiss(.title, of: web)
        await world.server.update { ($0.patches, $0.card) = ([other.with { ($0.version, $0.title) = (5, "B") }.conflict], (500, "{}")) }
        await store.save(.title("C"), of: web, seen: seen)?.value
        #expect(store.edit(of: .title, web)?.trouble == .conflict)
        #expect(await world.patches().count == 3)
    }

    @Test func aRepeatThatWasHeldBackIsSavedByRetry() async throws {
        let world = try await EditWorld()
        let refresh = await world.server.hold("/api/auth/refresh")
        let other = ServerTask(version: 4, description: "X")
        let saved = other.with { ($0.version, $0.title) = (5, "B") }
        await world.server.update { ($0.patches, $0.card) = ([other.conflict, (401, "{}"), saved.ok], other.ok) }
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await refresh.arrived.untilRaised()
        await world.directory.load(workspace: "other")
        await refresh.release.raise()
        await save?.value
        await world.directory.load(workspace: "team")
        let store = try #require(world.directory.tasks)
        await store.readCard(web).value
        store.retry(.title, of: web, seen: try #require(store.item(web)))
        #expect(await until { store.edit(of: .title, web) == nil })
        #expect(store.item(web)?.title == "B")
    }

    /// The person pressed Save for it.
    @Test func aFirstSaveThatWaitsLeavesAfterASwitch() async throws {
        let world = try await EditWorld()
        let refresh = await world.server.hold("/api/auth/refresh")
        await world.server.update { $0.patches = [(401, "{}"), ServerTask(version: 4, title: "B").ok] }
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await refresh.arrived.untilRaised()
        await world.directory.load(workspace: "other")
        await refresh.release.raise()
        await save?.value
        #expect(await world.patches().count == 2)
        #expect(world.store.edits["WEB-1"]?.isEmpty != false)
    }

    // MARK: a late 409

    enum Late: CaseIterable { case theirs, minePlusOtherField, base }

    /// The 409 is of version 4. A read showed version 5 before it came.
    @Test(arguments: Late.allCases)
    func aLateConflictIsJudgedByTheNewestVersionKnown(newest: Late) async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        let answered = ServerTask(version: 4, title: newest == .base ? "A" : "B", description: "Y")
        let now =
            switch newest {
            case .theirs: ServerTask(version: 5, title: "X")
            case .minePlusOtherField: ServerTask(version: 5, title: "B", priority: "LOW")
            case .base: ServerTask(version: 5, title: "A", priority: "LOW")
            }
        let saved = now.with { ($0.version, $0.title) = (6, "B") }
        await world.server.update { $0.patches = [answered.conflict, saved.ok] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        await world.server.update { $0.card = now.ok }
        await world.store.readCard(web).value
        await world.server.update { $0.card = (500, "{}") }
        await gate.release.raise()
        await world.settled()
        switch newest {
        case .theirs:
            #expect(world.store.edit(of: .title, web)?.trouble == .conflict)
            #expect(world.store.edit(of: .title, web)?.value == .title("B"))
            #expect(world.shown?.title == "X")
        case .minePlusOtherField:
            #expect(world.store.edit(of: .title, web) == nil)
            #expect(world.shown?.version == 5)
        case .base:
            #expect(world.store.edit(of: .title, web) == nil)
            // At once at the version known, not at the one of the late answer.
            #expect(await world.patches().last?.contains(#""version":5"#) == true)
            #expect(world.shown?.version == 6)
        }
    }

    /// The task was taken away and is back with somebody else's title: the typed text is not saved.
    @Test func aLateConflictOfARefusedSaveDoesNotLoseTheText() async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [ServerTask(version: 4, title: "B").conflict] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        try await lose(world, .project)
        await world.server.update { $0.card = ServerTask(version: 5, title: "X").ok }
        await world.store.readList("WEB").value
        await world.store.readCard(web).value
        await gate.release.raise()
        await world.settled()
        #expect(world.shown?.title == "X")
        #expect(world.store.draft(of: .title, web)?.text == "B")
    }

    /// The 409 of another field told of version 5 and was answered by a repeat, so nothing showed it. The late 409
    /// of this field is of version 4; what decides is what is shown. Every later read fails.
    @Test(arguments: EditCase.all, [true, false])
    func theTaskThatDecidedIsTheOneShown(edit: EditCase, saved: Bool) async throws {
        let world = try await EditWorld()
        let late = await world.server.hold("PATCH")
        let other = await world.server.hold("PATCH")
        let again = await world.server.hold("PATCH")
        let fourth = ServerTask(version: 4).with { if saved { edit.other(&$0) } }
        let fifth = ServerTask(version: 5).with(saved ? edit.apply : edit.other)
        await world.server.update {
            $0.patches = [fourth.conflict, fifth.conflict, (500, "{}")]
            ($0.card, $0.list) = ((500, "{}"), (500, "{}"))
        }
        try world.save(edit.mine)
        await late.arrived.untilRaised()
        try world.save(edit.field == .title ? .description("Side") : .title("Side"))
        await other.arrived.untilRaised()
        await other.release.raise()
        await again.arrived.untilRaised()
        await late.release.raise()
        #expect(await until { world.store.edit(of: edit.field, web)?.isSaving != true })
        #expect(world.store.edit(of: edit.field, web)?.trouble == (saved ? nil : .conflict))
        #expect(world.store.server(web)?.version == 5)
        #expect(world.shown?.value(of: edit.field).isSame(as: edit.mine) == saved)
        #expect(world.store.lists["WEB"]?.items?.first?.version == 5)
        await again.release.raise()
        await world.settled()
    }

    enum Gone: String, CaseIterable { case task = "task.not_found", project = "project.not_found" }

    /// The server does not have the task for the person. The reads that follow fail.
    @Test(arguments: Gone.allCases, [true, false])
    func aSaveThatFindsNoTaskTakesItOffTheScreen(gone: Gone, away: Bool) async throws {
        let world = try await EditWorld()
        let task = ServerTask().json
        let other = task.replacingOccurrences(of: "WEB-1", with: "WEB-2").replacingOccurrences(of: "0001\"", with: "0002\"")
        await world.server.update { $0.list = (200, "[\(task),\(other)]") }
        await world.store.readList("WEB").value
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [refusal(404, gone.rawValue)] }
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await gate.arrived.untilRaised()
        // A failed text of another task of the project.
        let second = TaskRoute(projectKey: "WEB", taskKey: "WEB-2")
        await world.store.save(.title("C"), of: second, seen: try #require(world.shown))?.value
        #expect(world.store.edit(of: .title, second)?.trouble == .failed(.unavailable))
        if away { await world.directory.load(workspace: "other") }
        await world.server.update { ($0.card, $0.list) = ((500, "{}"), (500, "{}")) }
        await gate.release.raise()
        await save?.value
        await world.quiet()
        if away { await world.directory.load(workspace: "team") }
        let store = try #require(world.directory.tasks)
        #expect(store.item(web) == nil)
        #expect(store.rows("WEB")?.contains { $0.key == "WEB-1" } != true)
        #expect(store.edit(of: .title, web) == nil)
        #expect(store.draft(of: .title, web)?.text == "B")
        #expect((store.edit(of: .title, second) == nil) == (gone == .project))
        #expect(store.draft(of: .title, second)?.text == (gone == .project ? "C" : nil))
        if !away { #expect(store.cards["WEB-1"]?.failure == (gone == .task ? .taskGone : .projectGone)) }

        await world.server.update { ($0.card, $0.list) = (ServerTask().ok, nil) }
        await store.readList("WEB").value
        await store.readCard(web).value
        #expect(store.item(web)?.title == "A")
        #expect(store.draft(of: .title, web)?.text == "B")
    }

    /// The card was asked before the 404: its answer shows nothing, and the card is asked once more.
    @Test(arguments: Gone.allCases, [true, false])
    func aSaveThatFindsNoTaskAsksAgain(gone: Gone, back: Bool) async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [refusal(404, gone.rawValue)] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        let (older, later) = (await world.server.hold(taskPath), await world.server.hold(taskPath))
        world.store.readCard(web)
        await older.arrived.untilRaised()
        let lists = await world.reads("\(projectPath)/tasks")
        await gate.release.raise()
        // Not `shown == nil`: the list's answer can bring the row back before a poll sees it gone.
        #expect(await until { await world.reads("\(projectPath)/tasks") == lists + 1 })
        await world.server.update { if !back { ($0.card, $0.list) = ((500, "{}"), (500, "{}")) } }
        await older.release.raise()
        await later.arrived.untilRaised()
        #expect(world.store.cards["WEB-1"]?.item == nil)
        await later.release.raise()
        await world.quiet()
        #expect((world.store.cards["WEB-1"]?.item != nil) == back)
        #expect(await world.reads("\(projectPath)/tasks") == lists + 1)
    }

    /// The 404 is older than the read that brought the task back: it takes nothing.
    @Test func aLate404OfARefusedSaveTakesNothing() async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [refusal(404, "task.not_found")] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        try await lose(world, .task)
        await world.server.update { ($0.card, $0.list) = (ServerTask().ok, nil) }
        await world.store.readCard(web).value
        await world.store.readList("WEB").value
        await world.server.update { ($0.card, $0.list) = ((500, "{}"), (500, "{}")) }
        await gate.release.raise()
        await world.settled()
        #expect(world.shown?.title == "A")
        #expect(world.store.rows("WEB")?.count == 1)
        #expect(world.store.draft(of: .title, web)?.text == "B")
    }

    /// The editor of the refused text is open, and what it holds is the server's text again.
    @Test func aRefusalKeepsTheFailedTextOverAnEditorWithoutAChange() async throws {
        let world = try await EditWorld()
        try world.save(.title("B"))
        await world.settled()
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        world.store.type("A", in: .title, of: web)
        try await lose(world, .project)
        #expect(world.store.draft(of: .title, web)?.text == "B")
    }

    /// The server trims as JavaScript does: U+FEFF goes, U+0085 stays.
    @Test func aTypedTextIsTrimmedAsTheServerTrimsIt() async throws {
        let world = try await EditWorld()
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        world.store.type("A\u{FEFF}", in: .title, of: web)
        #expect(!world.store.hasUnsavedText("WEB-1"))
        world.store.type("\u{FEFF}", in: .title, of: web)
        world.store.saveTyped(.title, of: web)
        #expect(world.store.draft(of: .title, web)?.problem == .titleRequired)
        world.store.type("A\u{85}", in: .title, of: web)
        #expect(world.store.hasUnsavedText("WEB-1"))
    }

    /// The 409 is newer than the read that brought the task back, but was asked before the task was taken away.
    @Test func aRefusedSaveTeachesNothingOfTheTask() async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [ServerTask(version: 9, title: "Z").conflict] }
        try world.save(.title("B"))
        await gate.arrived.untilRaised()
        try await lose(world, .project)
        await world.server.update { $0.card = ServerTask(version: 4, title: "X").ok }
        await world.store.readList("WEB").value
        await gate.release.raise()
        await world.settled()
        await world.store.readCard(web).value
        #expect(world.shown?.title == "X")
        #expect(world.shown?.version == 4)
    }

    // MARK: another workspace and back

    /// Leaves the workspace and comes back: another store, whose card was not read yet.
    private func revisit(_ world: EditWorld) async throws -> TaskStore {
        await world.directory.load(workspace: "other")
        await world.directory.load(workspace: "team")
        let store = try #require(world.directory.tasks)
        #expect(store !== world.store)
        #expect(store.item(web) == nil)
        return store
    }

    @Test func aTypedTextOutlivesAVisitToAnotherWorkspace() async throws {
        let world = try await EditWorld()
        world.store.beginTyping(.description, of: web, seen: try #require(world.shown))
        world.store.type("Mine", in: .description, of: web)
        // Nothing typed in this one.
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        await world.directory.load(workspace: "other")
        #expect(world.directory.tasks?.hasUnsaved("WEB-1") == false)
        await world.directory.load(workspace: "team")
        let store = try #require(world.directory.tasks)
        #expect(store.item(web) == nil)
        let theirs = ServerTask(version: 4, description: "X")
        await world.server.update {
            $0.card = theirs.ok
            $0.patches = [theirs.conflict]
        }
        await store.readCard(web).value
        #expect(store.draft(of: .description, web)?.text == "Mine")
        #expect(store.draft(of: .title, web) == nil)
        // From the base it was begun on.
        store.saveTyped(.description, of: web)
        #expect(await until { store.edit(of: .description, web)?.trouble == .conflict })
        #expect(await world.patches().first?.contains(#""version":3"#) == true)
    }

    enum Answer: CaseIterable { case saved, lostButStored, failed, refused, theirs, otherField }

    /// The PATCH is answered while the other workspace is shown, or after the return.
    @Test(arguments: Answer.allCases, [true, false])
    func aSaveThatWasOutOverASwitchEndsWithItsAnswer(answer: Answer, away: Bool) async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        let saved = ServerTask(version: 4, title: "B")
        let theirs = ServerTask(version: 4, title: "X")
        let other = ServerTask(version: 4, priority: "LOW")
        await world.server.update {
            switch answer {
            case .saved: ($0.patches, $0.card) = ([saved.ok], saved.ok)
            case .lostButStored: ($0.patches, $0.card) = ([(timeout, "")], saved.ok)
            case .failed: $0.patches = [(500, "{}")]
            case .refused: $0.patches = [refusal(403, "task.write_forbidden")]
            case .theirs: ($0.patches, $0.card) = ([theirs.conflict], theirs.ok)
            case .otherField:
                $0.patches = [other.conflict, other.with { $0.title = "B"; $0.version = 5 }.ok]
                $0.card = other.ok
            }
        }
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await gate.arrived.untilRaised()
        let store: TaskStore
        if away {
            await world.directory.load(workspace: "other")
            await gate.release.raise()
            await save?.value
            await world.directory.load(workspace: "team")
            store = try #require(world.directory.tasks)
            await store.readCard(web).value
        } else {
            store = try await revisit(world)
            await store.readCard(web).value
            #expect(store.edit(of: .title, web)?.isSaving == true)
            #expect(store.item(web)?.title == "B")
            // One save of a field at a time, whichever store began it.
            #expect(store.save(.title("C"), of: web, seen: try #require(store.item(web))) == nil)
            await gate.release.raise()
            await save?.value
        }
        #expect(await until { !store.isReading })
        let again = answer == .otherField && !away
        #expect(await world.patches().count == (again ? 2 : 1))
        let trouble: TaskEdit.Trouble? =
            switch answer {
            case .saved, .lostButStored: nil
            case .failed: .failed(.unavailable)
            case .refused: .failed(.forbidden)
            case .theirs: .conflict
            case .otherField: away ? .failed(.taskChanged) : nil
            }
        #expect(store.edit(of: .title, web)?.trouble == trouble)
        #expect((store.edit(of: .title, web) == nil) == (trouble == nil))
        #expect(store.item(web)?.title == (trouble == nil ? "B" : answer == .theirs ? "X" : "A"))
        guard trouble != nil else { return }
        #expect(store.edit(of: .title, web)?.value == .title("B"))
        #expect(store.hasUnsaved("WEB-1"))
        guard answer == .otherField else { return }
        // Nobody else touched the title: Retry just saves it.
        store.retry(.title, of: web, seen: try #require(store.item(web)))
        #expect(await until { store.edit(of: .title, web) == nil })
        #expect(store.item(web)?.title == "B")
    }

    /// The store of the second visit has not read the task, or was refused it.
    @Test(arguments: [true, false], [true, false])
    func theAnswerOfAnEarlierVisitShowsNoTask(refused: Bool, saved: Bool) async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [saved ? ServerTask(version: 4, title: "B").ok : (500, "{}")] }
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await gate.arrived.untilRaised()
        let store = try await revisit(world)
        await world.server.update { $0.card = refused ? refusal(404, "task.not_found") : (500, "{}") }
        await store.readCard(web).value
        await gate.release.raise()
        await save?.value
        #expect(await until { !store.isReading })
        #expect(store.item(web) == nil)
        #expect(store.edit(of: .title, web)?.trouble == (saved || refused ? nil : .failed(.unavailable)))
        #expect(store.draft(of: .title, web)?.text == (!saved && refused ? "B" : nil))
    }

    /// The answer is in before the first read of the next visit, which was asked before the save was stored.
    @Test(arguments: [true, false])
    func aSaveAnsweredBeforeTheFirstReadIsNotTakenBack(list: Bool) async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        let saved = ServerTask(version: 4, title: "B")
        await world.server.update { $0.patches = [saved.ok] }
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await gate.arrived.untilRaised()
        let store = try await revisit(world)
        let read = await world.server.hold(list ? "\(projectPath)/tasks" : taskPath)
        let first = list ? store.readList("WEB") : store.readCard(web)
        await read.arrived.untilRaised()
        // Every later read fails.
        await world.server.update { ($0.card, $0.list) = ((500, "{}"), (500, "{}")) }
        await gate.release.raise()
        await save?.value
        #expect(store.item(web) == nil)
        await read.release.raise()
        await first.value
        #expect(await until { !store.isReading })
        #expect(store.item(web)?.title == "B")
        #expect(store.item(web)?.version == 4)
    }

    /// The conflict ends in the store on screen, not in the one the save began in.
    @Test func aConflictAfterTheReturnShowsTheirsAtOnce() async throws {
        let world = try await EditWorld()
        let gate = await world.server.hold("PATCH")
        await world.server.update { $0.patches = [ServerTask(version: 4, title: "X").conflict] }
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await gate.arrived.untilRaised()
        let store = try await revisit(world)
        await store.readCard(web).value
        await world.server.update { $0.card = (500, "{}") }
        await gate.release.raise()
        await save?.value
        #expect(await until { !store.isReading })
        #expect(store.edit(of: .title, web)?.trouble == .conflict)
        #expect(store.item(web)?.title == "X")
    }

    /// Removed from the only workspace and added again, without a sign-out.
    @Test(arguments: [true, false])
    func unsavedTextOutlivesTheLastWorkspace(saving: Bool) async throws {
        let world = try await EditWorld()
        world.store.beginTyping(.description, of: web, seen: try #require(world.shown))
        world.store.type("Mine", in: .description, of: web)
        let gate = await world.server.hold("PATCH")
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await gate.arrived.untilRaised()
        if !saving {
            await gate.release.raise()
            await save?.value
            await world.quiet()
        }
        world.directory.leaveWorkspace()
        #expect(world.directory.tasks == nil)
        await gate.release.raise()
        await save?.value
        await world.directory.load(workspace: "team")
        let store = try #require(world.directory.tasks)
        await store.readCard(web).value
        #expect(store.draft(of: .description, web)?.text == "Mine")
        #expect(store.edit(of: .title, web)?.trouble == .failed(.unavailable))
        #expect(await world.patches().count == 1)
    }

    @Test func aProjectLostMeanwhileTakesThePickedValuesOnly() async throws {
        let world = try await EditWorld()
        try world.save(.title("B"))
        try world.save(.priority("HIGH"))
        await world.settled()
        await world.server.update { $0.projects = "[]" }
        let store = try await revisit(world)
        #expect(store.edits["WEB-1"]?.isEmpty != false)
        #expect(store.draft(of: .title, web)?.text == "B")
    }

    /// The screen can still hold the store that was left.
    @Test func savingInTheStoreThatWasLeftKeepsTheText() async throws {
        let world = try await EditWorld()
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        world.store.type("B", in: .title, of: web)
        let store = try await revisit(world)
        world.store.saveTyped(.title, of: web)
        #expect(store.draft(of: .title, web)?.text == "B")
        #expect(await world.patches().isEmpty)
    }

    /// With a word to the directory, and without.
    @Test(arguments: [true, false])
    func anotherSignInFindsNothingOfTheLastOne(reset: Bool) async throws {
        let world = try await EditWorld()
        try world.save(.priority("HIGH"))
        await world.settled()
        let gate = await world.server.hold("PATCH")
        let save = world.store.save(.title("B"), of: web, seen: try #require(world.shown))
        await gate.arrived.untilRaised()
        world.store.beginTyping(.description, of: web, seen: try #require(world.shown))
        world.store.type("Mine", in: .description, of: web)
        if reset { world.directory.reset() }
        world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
        let store = try await revisit(world)
        await gate.release.raise()
        await save?.value
        await store.readCard(web).value
        #expect(store.item(web)?.title == "A")
        #expect(store.edits.isEmpty)
        #expect(store.drafts.isEmpty)
        #expect(world.store.drafts.isEmpty)
    }

    // MARK: two windows

    /// A due sheet opened before the other window saved a date. That date is no change by somebody else.
    @Test(arguments: [true, false])
    func aSheetOpenedBeforeMyOwnSaveIsNoConflict(mine: Bool) async throws {
        let world = try await EditWorld()
        let seen = try #require(world.shown)
        let first = ServerTask(version: 4, due: "2027-01-01T00:00:00.000Z")
        await world.server.update { ($0.patches, $0.card) = ([first.ok], first.ok) }
        try world.save(.due(Date(timeIntervalSince1970: 1_798_761_600)))
        await world.settled()
        let onServer = mine ? first : first.with { $0.due = "2027-02-01T00:00:00.000Z"; $0.version = 5 }
        let second = onServer.with { $0.due = "2027-03-01T00:00:00.000Z"; $0.version += 1 }
        await world.server.update { ($0.patches, $0.card) = ([onServer.conflict, second.ok], mine ? second.ok : onServer.ok) }
        world.store.save(.due(Date(timeIntervalSince1970: 1_803_859_200)), of: web, seen: seen)
        await world.settled()
        #expect(world.store.edit(of: .due, web)?.trouble == (mine ? nil : .conflict))
        #expect(await world.patches().count == (mine ? 3 : 2))
    }

    // MARK: typing

    @Test func aTypedTextIsTrimmedAndCheckedAndStaysWhenItCannotBeSaved() async throws {
        let world = try await EditWorld()
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        #expect(world.store.draft(of: .title, web)?.text == "A")
        world.store.type("  ", in: .title, of: web)
        #expect(world.store.draft(of: .title, web)?.problem == nil)
        world.store.saveTyped(.title, of: web)
        #expect(world.store.draft(of: .title, web)?.problem == .titleRequired)
        world.store.type(String(repeating: "t", count: 81), in: .title, of: web)
        #expect(world.store.draft(of: .title, web)?.problem == .titleTooLong)
        world.store.saveTyped(.title, of: web)
        world.store.beginTyping(.description, of: web, seen: try #require(world.shown))
        world.store.type(String(repeating: "d", count: 1001), in: .description, of: web)
        world.store.saveTyped(.description, of: web)
        #expect(world.store.draft(of: .description, web)?.problem == .descriptionTooLong)
        #expect(await world.patches().isEmpty)

        world.store.type(" B \n", in: .title, of: web)
        world.store.saveTyped(.title, of: web)
        #expect(world.store.draft(of: .title, web) == nil)
        #expect(world.shown?.title == "B")
        await world.settled()
        #expect(await world.patches().first?.contains(#""title":"B""#) == true)
    }

    /// The old card is on the screen until the next frame, and Save is pressed on it (UL-642).
    @Test(arguments: [TaskFailure.taskGone, .forbidden, .projectGone])
    func aSaveOnTheCardOfALostTaskKeepsTheTextAndSendsNothing(loss: TaskFailure) async throws {
        let world = try await EditWorld()
        let seen = try #require(world.shown)
        world.store.beginTyping(.title, of: web, seen: seen)
        world.store.type("B", in: .title, of: web)
        world.store.takeAway(web, loss)
        world.store.saveTyped(.title, of: web)
        world.store.save(.priority("HIGH"), of: web, seen: seen)
        #expect(world.store.draft(of: .title, web)?.text == "B")
        #expect(world.store.edit(of: .title, web) == nil && world.store.edit(of: .priority, web) == nil)
        await world.settled()
        #expect(await world.patches().isEmpty)

        // The task is read again: Save works.
        await world.store.readList("WEB").value
        await world.store.readCard(web).value
        let saved = ServerTask(version: 4, title: "B")
        await world.server.update { ($0.patches, $0.card) = ([saved.ok], saved.ok) }
        world.store.saveTyped(.title, of: web)
        await world.settled()
        #expect(await world.patches().count == 1)
        #expect(world.shown?.title == "B")
    }

    @Test func anUnchangedTextSendsNothing() async throws {
        let world = try await EditWorld()
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        world.store.type(" A ", in: .title, of: web)
        world.store.saveTyped(.title, of: web)
        #expect(world.store.draft(of: .title, web) == nil)
        await world.settled()
        #expect(await world.patches().isEmpty)
    }

    /// The base is what was on screen when typing began, not when it was saved.
    @Test func aChangeWhileTypingIsAConflict() async throws {
        let world = try await EditWorld()
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        world.store.type("B", in: .title, of: web)
        let theirs = ServerTask(version: 4, title: "X")
        await world.server.update {
            $0.card = theirs.ok
            $0.patches = [theirs.conflict]
        }
        await world.updated()
        await world.quiet()
        #expect(world.store.draft(of: .title, web)?.text == "B")
        world.store.saveTyped(.title, of: web)
        await world.settled()
        #expect(await world.patches().first?.contains(#""version":3"#) == true)
        #expect(world.store.edit(of: .title, web)?.trouble == .conflict)
    }

    @Test func editingAfterAFailureStartsFromTheKeptTextAndCancelBringsTheFailureBack() async throws {
        let world = try await EditWorld()
        try world.save(.title("B"))
        await world.settled()
        world.store.beginTyping(.title, of: web, seen: try #require(world.shown))
        #expect(world.store.draft(of: .title, web)?.text == "B")
        world.store.cancelTyping(.title, of: web)
        #expect(world.store.draft(of: .title, web) == nil)
        #expect(world.store.edit(of: .title, web)?.value == .title("B"))
    }

    // MARK: what the pickers offer

    @Test func theTasksOwnColumnAndPersonAreAlwaysOffered() async throws {
        let world = try await EditWorld(ServerTask(column: review, assignee: grace))
        await world.server.update {
            $0.columns = (200, "[\(EditServer.json(todo))]")
            $0.people = (200, #"[{"id":"\#(ada)","name":"Ada"}]"#)
        }
        world.store.open(web)
        await world.quiet()
        let task = try #require(world.shown)
        #expect(world.store.columnChoices(for: task, in: "WEB").map(\.id) == [todo.id, review.id])
        #expect(world.store.peopleChoices(for: task, in: "WEB").map(\.name) == ["Ada", "Grace"])
        // Not twice.
        #expect(world.store.columnChoices(for: task.with(.status(todo)), in: "WEB") == [todo])
    }

    @Test func choicesThatFailedAreToldAndAskedAgain() async throws {
        let world = try await EditWorld()
        await world.server.update {
            $0.columns = (timeout, "")
            $0.people = refusal(403, "task.read_forbidden")
        }
        world.store.open(web)
        await world.quiet()
        // The people were refused, and all of the project with them until the card was read again. Refused again, it is
        // about them alone.
        #expect(world.store.columns["WEB"]?.items == nil)
        #expect(world.store.columns["WEB"]?.failure == .offline)
        #expect(world.store.people["WEB"]?.items == nil)
        #expect(world.shown != nil)
        await world.server.update { $0.people = (200, "[]") }
        await world.store.readPeople("WEB").value
        #expect(world.store.people["WEB"] == TaskChoices(items: []))
    }

    @Test func choicesOfALostProjectGoAndAreBackWithIt() async throws {
        let world = try await EditWorld()
        try await lose(world, .project)
        #expect(world.store.columns["WEB"] == nil)
        #expect(world.store.people["WEB"] == nil)
        await world.server.update { $0.card = ServerTask().ok }
        await world.store.readCard(web).value
        await world.quiet()
        #expect(world.store.columns["WEB"]?.items?.count == 2)
        #expect(world.store.people["WEB"]?.items?.count == 2)
    }

    // MARK: left over from the read-only card (gate of UL-634)

    @Test func aCardWhoseSourceWasDroppedIsAskedAgain() async throws {
        let source =
            #","sourceMessage":{"messageId":"0190f5c4-0000-7000-9000-000000000001","channelId":"\#(channel)","channelReadable":true,"deleted":false,"authorName":"Grace","preview":"Ship it"}"#
        let world = try await EditWorld(ServerTask(source: source))
        world.store.show(nil, in: world.view, window: world.window)
        let gate = await world.server.hold(taskPath)
        let reads = await world.reads()
        let read = world.store.readCard(web)
        await gate.arrived.untilRaised()
        // Nothing shows the card and its source is not kept: only the read itself can ask again.
        world.directory.forget(channels: [channel])
        await gate.release.raise()
        await read.value
        #expect(await world.reads() == reads + 2)
        #expect(world.store.source(web)?.preview == "Ship it")
    }

    @Test func aCardAloneIsEnoughToAskAnewForAProjectThatIsGone() async throws {
        let world = try await EditWorld(listed: false)
        #expect(world.store.lists["WEB"] == nil)
        await world.server.update {
            $0.projects = "[]"
            $0.card = (500, "{}")
        }
        await world.directory.load(workspace: "team")
        #expect(world.shown == nil)
        await world.quiet()
        #expect(world.shown == nil)
    }

    // MARK: the due date

    @Test(arguments: ["America/Chicago", "Europe/Moscow"])
    func aPickedMinuteKeepsItsWallClock(zone: String) throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try #require(TimeZone(identifier: zone))
        let picked = try #require(
            calendar.date(from: DateComponents(year: 2027, month: 3, day: 14, hour: 9, minute: 30, second: 42)))
        let due = TaskDueInput.due(picked: picked, stored: nil)
        #expect(calendar.dateComponents([.hour, .minute, .second], from: due) == DateComponents(hour: 9, minute: 30, second: 0))
        // Both half past ones of the night the clocks go back stay apart.
        #expect(TaskDueInput.due(picked: due + 3600, stored: due) == due + 3600)
        // The same minute is the stored instant, seconds included.
        #expect(TaskDueInput.due(picked: due, stored: due + 17) == due + 17)
        #expect(TaskDueInput.start(stored: nil, now: picked, calendar: calendar) == due + 1800)
        #expect(TaskDueInput.start(stored: due + 17, now: picked, calendar: calendar) == due + 17)
    }
}
