import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let me = "00000000-0000-4000-8000-000000000001"
private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let other = "0190f5c4-0000-7000-8000-0000000000c2"
/// Of the project API.
private let third = "0190f5c4-0000-7000-8000-0000000000c3"
private let direct = "0190f5c4-0000-7000-8000-0000000000d1"
private let group = "0190f5c4-0000-7000-8000-0000000000e1"
private let root = "0190f5c4-0000-7000-9000-0000000000f0"
private let base = "/api/workspaces/team"
private let tasksPath = "\(base)/my-tasks"
private let mentionsPath = "\(base)/my-mentions"
private let olderPath = "\(mentionsPath)?cursor=next"

private func uuid(_ number: Int) -> String { "0190f5c4-0000-7000-a000-\(String(format: "%012d", number))" }

private func taskJSON(
    _ project: String, _ number: Int, status: String = "TODO", due: String = "null", title: String = "Fix it"
) -> String {
    #"{"id":"\#(uuid(number + (project == "API" ? 100 : 0)))","key":"\#(project)-\#(number)","number":\#(number),"title":"\#(title)","status":"\#(status)","column":{"id":"\#(uuid(900))","name":"To do","category":"\#(status)"},"priority":"MEDIUM","dueAt":\#(due),"project":{"key":"\#(project)","name":"\#(project) project"}}"#
}

private func mentionJSON(
    _ number: Int, channelID: String = channel, type: String = "PUBLIC", kind: String = "USER", seq: String? = "7",
    thread: String? = nil, excerpt: String = "hi @Ada"
) -> String {
    let seqJSON = seq.map { "\"\($0)\"" } ?? "null"
    let threadJSON = thread.map { "\"\($0)\"" } ?? "null"
    return #"{"id":"\#(uuid(500 + number))","kind":"\#(kind)","createdAt":"2026-12-10T10:00:00.000Z","message":{"id":"\#(uuid(700 + number))","channelId":"\#(channelID)","seq":\#(seqJSON),"threadRootId":\#(threadJSON),"excerpt":"\#(excerpt)","author":{"id":"\#(me)","name":"Grace"}},"channel":{"id":"\#(channelID)","name":"general","type":"\#(type)"}}"#
}

private func channelJSON(_ id: String, isArchived: Bool = false) -> String {
    #"{"id":"\#(id)","name":"general","description":"","type":"PUBLIC","archivedAt":\#(isArchived ? "\"2026-12-10T10:00:00.000Z\"" : "null"),"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
}

private let directJSON = #"[{"channelId":"\#(direct)","peer":{"userId":"\#(uuid(1))","name":"Grace","active":false},"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
private let groupJSON = #"[{"channelId":"\#(group)","participants":[],"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#

private func json(_ rows: String...) -> String { "[\(rows.joined(separator: ","))]" }

private func pageJSON(_ rows: [String], next: String? = nil) -> String {
    #"{"items":[\#(rows.joined(separator: ","))],"nextCursor":\#(next.map { "\"\($0)\"" } ?? "null")}"#
}

private func refusal(_ status: Int) -> (Int, String) {
    (status, #"{"statusCode":\#(status),"code":"workspace.not_found","message":"No"}"#)
}

private func projectRefusal(_ status: Int) -> (Int, String) {
    (status, #"{"statusCode":\#(status),"code":"\#(status == 403 ? "task.read_forbidden" : "project.not_found")","message":"No"}"#)
}

private actor WorkServer {
    var tasks = (200, json(taskJSON("API", 1), taskJSON("WEB", 1), taskJSON("WEB", 2)))
    var mentions = (200, pageJSON([mentionJSON(1)]))
    var older = (200, pageJSON([]))
    var channels = [channel, other]
    var projects = ["WEB", "API"]
    /// What the lists of the workspace are refused with.
    var listsRefusal: (Int, String)?
    var directRefusal: (Int, String)?
    /// The reader sees these as a workspace admin, without being in them.
    var outside: Set<String> = []
    /// Of every request with a body.
    var writes: (Int, String)?
    /// Of any path, without its query.
    var others: [String: (Int, String)] = [:]
    /// Of the task list of the project WEB.
    var webTasks = projectRefusal(404)
    private var held: [String: (arrived: Flag, release: Flag)] = [:]

    func update(_ change: @Sendable (isolated WorkServer) -> Void) { change(self) }

    func hold(_ path: String) -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        held[path] = gate
        return gate
    }

    func answer(_ path: String, isWrite: Bool = false) async -> (Int, String) {
        if isWrite, let writes { return writes }
        let answer: (Int, String)
        switch path {
        case _ where others[String(path.prefix { $0 != "?" })] != nil: answer = others[String(path.prefix { $0 != "?" })]!
        case tasksPath: answer = tasks
        case mentionsPath: answer = mentions
        case olderPath: answer = older
        case "\(base)/projects/WEB/tasks": answer = webTasks
        case "\(base)/direct-messages" where directRefusal != nil: answer = directRefusal!
        case _ where path.hasPrefix(base) && listsRefusal != nil: answer = listsRefusal!
        case "\(base)/projects":
            let rows = projects.enumerated().map {
                #"{"id":"\#(uuid(800 + $0.offset))","name":"\#($0.element)","key":"\#($0.element)","description":"","canCreateChannel":\#(!outside.contains($0.element))}"#
            }
            answer = (200, "[\(rows.joined(separator: ","))]")
        case "\(base)/projects/API/channels": answer = (200, json(channelJSON(third, isArchived: true)))
        case "\(base)/direct-messages": answer = (200, directJSON)
        case "\(base)/group-conversations": answer = (200, groupJSON)
        case "\(base)/projects/WEB/channels":
            let rows = channels.map { channelJSON($0) }
            answer = (200, "[\(rows.joined(separator: ","))]")
        case _ where path.hasSuffix("direct-messages"), _ where path.hasSuffix("group-conversations"),
            "/api/workspaces/other/projects":
            answer = (200, "[]")
        default: answer = refusal(404)
        }
        if let gate = held.removeValue(forKey: path) {
            await gate.arrived.raise()
            await gate.release.untilRaised()
        }
        return answer
    }
}

@MainActor
private struct WorkWorld {
    let server = WorkServer()
    let transport: ScriptedTransport
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let session: SessionClient
    let directory: ChannelDirectory
    let navigation = AppNavigation()
    let realtime: RealtimeStore
    let clock = ManualClock()
    /// Of the directory and its lists.
    let listClock = ManualClock()

    init() {
        let server = server
        transport = ScriptedTransport { path, _, body in await server.answer(path, isWrite: !body.isEmpty) }
        session = client(transport, tokens)
        directory = ChannelDirectory(client: session, clock: listClock)
        realtime = RealtimeStore(
            apiBaseURL: configuration.apiBaseURL, directory: directory, currentUserID: { me },
            token: { nil }, refreshToken: {})
    }

    func store() async throws -> MyWorkStore {
        await directory.load(workspace: "team")
        let store = try #require(directory.tasks).myWork
        store.clock = clock
        return store
    }

    func opened() async throws -> MyWorkStore {
        let store = try await store()
        await store.refresh().value
        return store
    }

    func reads(_ path: String) async -> Int { await transport.count(path) }

    /// `message:updated`, `message:deleted`.
    func messageEvent(_ name: String, _ number: Int) async {
        await event(
            name,
            #"{"message":{"id":"\#(uuid(700 + number))","channelId":"\#(channel)","seq":"7","authorId":"\#(me)","clientMsgId":"\#(uuid(600))","body":"new","createdAt":"2026-12-10T10:00:00.000Z","editedAt":null,"deletedAt":null,"deletedByModerator":false,"version":2}}"#)
    }

    /// `thread:reply:updated`, `thread:reply:deleted`.
    func replyEvent(_ name: String, _ number: Int) async {
        await event(
            name,
            #"{"reply":{"id":"\#(uuid(700 + number))","parentId":"\#(root)","threadSeq":1,"channelId":"\#(channel)","authorId":"\#(me)","clientMsgId":"\#(uuid(600))","body":"new","createdAt":"2026-12-10T10:00:00.000Z","editedAt":null,"deletedAt":null,"deletedByModerator":false,"version":2}}"#)
    }

    func event(_ name: String, _ payload: String) async {
        await realtime.handle(SocketEvent(payload: #"["\#(name)",\#(payload)]"#)!)
    }

    func taskEvent(_ name: String = "task:updated", workspace: String = "team") async {
        await event(
            name,
            #"{"workspaceSlug":"\#(workspace)","task":{"key":"WEB-1","projectKey":"WEB","title":"t","status":"DONE"},"version":2}"#)
    }
}

private func keys(_ store: MyWorkStore) async -> [String]? { await MainActor.run { store.tasks?.map(\.key) } }

@MainActor
struct MyWorkTests {
    @Test func tasksAreGroupedByProjectInTheServersOrder() async throws {
        let store = try await WorkWorld().opened()
        let groups = try #require(store.groups)
        #expect(groups.map(\.projectKey) == ["API", "WEB"])
        #expect(groups.map(\.projectName) == ["API project", "WEB project"])
        #expect(groups.map { $0.tasks.map(\.key) } == [["API-1"], ["WEB-1", "WEB-2"]])
    }

    @Test func overdueIsThatOfTheLists() async throws {
        let world = WorkWorld()
        let past = "\"2026-01-01T00:00:00.000Z\""
        await world.server.update {
            $0.tasks = (200, json(taskJSON("WEB", 1, due: past), taskJSON("WEB", 2, status: "DONE", due: past), taskJSON("WEB", 3)))
        }
        let store = try await world.opened()
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        #expect(store.tasks?.map { $0.isOverdue(now: now) } == [true, false, false])
        #expect(store.tasks?.map { $0.isOverdue(now: .distantPast) } == [false, false, false])
    }

    @Test func anExcerptOfTheFullLengthIsMarkedAsCut() async throws {
        let world = WorkWorld()
        // 140 code points, 139 characters: the accent is a code point of its own.
        let full = String(repeating: "a", count: 138) + "e\u{301}"
        let short = String(repeating: "a", count: 137) + "👍"
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1, excerpt: full), mentionJSON(2, excerpt: short)]))
        }
        let store = try await world.opened()
        #expect(store.shownMentions?.map(\.shownExcerpt) == [full + "…", short])
    }

    @Test func aLaterKindIsAPlainMention() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1, kind: "HERE"), mentionJSON(2, kind: "TEAM")]))
        }
        let store = try await world.opened()
        #expect(store.shownMentions?.map(\.isHere) == [true, false])
    }

    @Test func aTaskOpensItsCardOnceAndKeepsTheSegment() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let navigation = world.navigation
        navigation.section = .tasks
        let task = try #require(store.tasks?.last)
        store.open(task, in: navigation)
        store.open(task, in: navigation)
        #expect(navigation.tasksPath == [TaskRoute(projectKey: "WEB", taskKey: "WEB-2")])
        #expect(navigation.tasksSegment == .myWork)
    }

    @Test func aTaskOpenedFromElsewhereShowsItsProjectOnBack() {
        let navigation = AppNavigation()
        #expect(navigation.tasksSegment == .myWork)
        navigation.open(task: TaskRoute(projectKey: "WEB", taskKey: "WEB-1"))
        #expect(navigation.tasksSegment == .projects)
    }

    @Test func aChannelMessageOpensAroundItsNumberOnce() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let navigation = world.navigation
        navigation.section = .tasks
        let mention = try #require(store.shownMentions?.first)
        store.open(mention, in: navigation, userID: me)
        let target = navigation.messageTarget
        store.open(mention, in: navigation, userID: me)
        #expect(navigation.section == .chats)
        #expect(navigation.channelID == channel)
        #expect(navigation.messageTarget == target)
        #expect(target?.seq == 7 && target?.messageID == mention.messageID)
    }

    @Test func aReplyOpensItsThreadAndAMessageWithoutANumberItsChannel() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1, seq: nil, thread: root), mentionJSON(2, seq: nil)]))
        }
        let store = try await world.opened()
        let navigation = world.navigation
        let mentions = try #require(store.shownMentions)
        navigation.section = .tasks
        store.open(mentions[0], in: navigation, userID: me)
        #expect(navigation.thread == ThreadTarget(channelID: channel, rootID: root))
        // The shell takes the thread only of a channel with a feed.
        #expect(world.directory.showThread(navigation.thread, in: navigation.windowID))
        navigation.section = .tasks
        store.open(mentions[1], in: navigation, userID: me)
        #expect(navigation.channelID == channel)
        #expect(navigation.thread == nil)
        #expect(navigation.messageTarget == nil)
    }

    @Test func aTaskEventReadsTheTasksAgainButNotTheMentions() async throws {
        let world = WorkWorld()
        let store = try await world.store()
        // Nobody has read here.
        await world.taskEvent()
        #expect(!store.isReading)
        #expect(await world.reads(tasksPath) == 0)
        await store.refresh().value
        await world.taskEvent(workspace: "elsewhere")
        #expect(!store.isReading)
        let gate = await world.server.hold(tasksPath)
        await world.taskEvent()
        await gate.arrived.untilRaised()
        await world.taskEvent("task:created")
        await world.taskEvent()
        await gate.release.raise()
        #expect(await until { !store.isReading })
        // The one of the opening, the held one and one more for the two that came meanwhile.
        #expect(await world.reads(tasksPath) == 3)
        #expect(await world.reads(mentionsPath) == 1)
    }

    @Test func aReconnectReadsBothAgain() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        world.directory.tasks?.connected()
        #expect(await until { !store.isReading })
        #expect(await world.reads(tasksPath) == 2)
        #expect(await world.reads(mentionsPath) == 2)
    }

    @Test func olderPagesAreAppendedOnceAndReadAgainWithTheFirst() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1), mentionJSON(2)], next: "next"))
            $0.older = (200, pageJSON([mentionJSON(2), mentionJSON(3)]))
        }
        let store = try await world.opened()
        #expect(store.hasMore)
        await store.showOlder().value
        #expect(store.shownMentions?.map(\.id) == [1, 2, 3].map { uuid(500 + $0) })
        #expect(!store.hasMore && !store.loadingMore)
        await store.refresh().value
        #expect(store.shownMentions?.map(\.id) == [1, 2, 3].map { uuid(500 + $0) })
        #expect(await world.reads(olderPath) == 2)
    }

    @Test func aFailedOlderPageKeepsTheRowsAndTheButton() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1)], next: "next"))
            $0.older = (503, "{}")
        }
        let store = try await world.opened()
        await store.showOlder().value
        #expect(store.moreFailed && store.hasMore && !store.loadingMore)
        #expect(store.shownMentions?.count == 1)
    }

    @Test func oneFailedHalfDoesNotHideTheOther() async throws {
        let world = WorkWorld()
        await world.server.update { $0.tasks = (503, "{}") }
        let store = try await world.opened()
        #expect(store.tasks == nil && store.tasksFailure == .unavailable)
        #expect(store.shownMentions?.count == 1 && store.mentionsFailure == nil)
        await world.server.update {
            $0.tasks = (200, json(taskJSON("WEB", 1)))
            $0.mentions = (503, "{}")
        }
        await store.refresh().value
        #expect(store.tasks?.count == 1 && store.tasksFailure == nil)
        #expect(store.shownMentions?.count == 1 && store.mentionsFailure == .unavailable)
    }

    @Test(arguments: [403, 404], [tasksPath, mentionsPath])
    func aRefusalShowsNothingUntilALaterReadSucceeds(status: Int, path: String) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let refused = refusal(status)
        await world.server.update {
            if path == tasksPath { $0.tasks = refused } else { $0.mentions = refused }
        }
        await store.refresh().value
        #expect(await until { !store.isReading })
        #expect(store.isRefused && store.tasks == nil && store.mentions == nil)
        await world.server.update {
            $0.tasks = (503, "{}")
            $0.mentions = (503, "{}")
        }
        await store.refresh().value
        #expect(store.isRefused && store.tasks == nil && store.mentions == nil)
        #expect(store.tasksFailure == nil && store.mentionsFailure == nil)
        await world.server.update {
            $0.tasks = (200, json(taskJSON("WEB", 1)))
            $0.mentions = (200, pageJSON([mentionJSON(1)]))
        }
        await store.refresh().value
        #expect(!store.isRefused && store.tasks?.count == 1 && store.mentions?.count == 1)
    }

    @Test func aSuccessAloneBringsTheOtherHalfBack() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let refused = refusal(404)
        await world.server.update { $0.tasks = refused }
        await store.refresh().value
        #expect(await until { !store.isReading })
        await world.server.update { $0.tasks = (200, json(taskJSON("WEB", 1))) }
        await world.taskEvent()
        #expect(await until { !store.isReading })
        #expect(!store.isRefused && store.tasks?.count == 1 && store.mentions?.count == 1)
        // The mentions stand under the names of their channels, and only the lists bring those back (UL-1099).
        #expect(store.shownMentions?.isEmpty == true)
        #expect(await world.directory.load(workspace: "team"))
        #expect(await until { !store.isReading && store.shownMentions?.count == 1 })
    }

    @Test func anAnswerAskedBeforeTheRefusalBringsNothing() async throws {
        let world = WorkWorld()
        let store = try await world.store()
        let gate = await world.server.hold(tasksPath)
        let tasks = store.readTasks()
        await gate.arrived.untilRaised()
        let refused = refusal(404)
        await world.server.update { $0.mentions = refused }
        await store.readMentions().value
        #expect(store.isRefused)
        await gate.release.raise()
        await tasks.value
        #expect(store.isRefused && store.tasks == nil)
    }

    @Test func aRefusalOlderThanAnAnswerInUseIsAskedAboutOnce() async throws {
        let world = WorkWorld()
        let store = try await world.store()
        let refused = refusal(404)
        await world.server.update { $0.mentions = refused }
        let gate = await world.server.hold(mentionsPath)
        let mentions = store.readMentions()
        await gate.arrived.untilRaised()
        await store.readTasks().value
        await world.server.update { $0.mentions = (200, pageJSON([mentionJSON(1)])) }
        await gate.release.raise()
        await mentions.value
        #expect(await until { !store.isReading })
        #expect(!store.isRefused && store.tasks?.count == 3 && store.mentions?.count == 1)
        #expect(await world.reads(tasksPath) == 2)
        #expect(await world.reads(mentionsPath) == 2)
        // An old one of the lists is no answer to these reads: it is asked about each time.
        store.listsRefused(askedAt: 0)
        #expect(store.isRefused)
        #expect(await until { !store.isReading })
        #expect(!store.isRefused && store.tasks?.count == 3)
    }

    @Test func aRefusalOlderThanTheListsSaysNothingToAScreenNeverOpened() async throws {
        let world = WorkWorld()
        let store = try await world.store()
        store.listsRefused(askedAt: 0)
        #expect(!store.isRefused && !store.isReading)
        #expect(await world.reads(tasksPath) == 0)
    }

    @Test func aRemovedChannelTakesItsMentionsAndALaterListDoesNotBringThemBack() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1), mentionJSON(2, channelID: other)]))
        }
        let store = try await world.opened()
        await world.server.update {
            $0.channels = [other]
            $0.mentions = (200, pageJSON([mentionJSON(2, channelID: other)]))
        }
        await world.event("channel:removed", #"{"channelIds":["\#(channel)"]}"#)
        #expect(await until { !store.isReading })
        #expect(store.shownMentions?.map(\.channelID) == [other])
        // Back in the channel: the old rows stay away until the mentions are read.
        await world.server.update { $0.channels = [channel, other] }
        await world.directory.load(workspace: "team")
        #expect(store.shownMentions?.map(\.channelID) == [other])
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1), mentionJSON(2, channelID: other)]))
        }
        await store.refresh().value
        #expect(store.shownMentions?.count == 2)
    }

    @Test func aChannelThatTheListsNoLongerHaveTakesItsMentions() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        await world.server.update { $0.channels = [other] }
        await world.directory.load(workspace: "team")
        #expect(store.shownMentions?.isEmpty == true)
    }

    @Test func aRefusedChannelHidesItsMentions() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let mention = try #require(store.shownMentions?.first)
        world.directory.noteRefused(channel, askedAt: SavedOrder.next())
        #expect(store.shownMentions?.isEmpty == true)
        world.navigation.section = .tasks
        store.open(mention, in: world.navigation, userID: me)
        #expect(world.navigation.channelID == nil)
    }

    @Test func anAnswerAskedBeforeTheChannelWasLostBringsNoWordsOfIt() async throws {
        let world = WorkWorld()
        let store = try await world.store()
        let gate = await world.server.hold(mentionsPath)
        let held = store.readMentions()
        await gate.arrived.untilRaised()
        await world.event("channel:removed", #"{"channelIds":["\#(channel)"]}"#)
        await world.server.update { $0.mentions = (503, "{}") }
        await gate.release.raise()
        await held.value
        // Not even hidden: nothing of it is kept, and the list is asked for again.
        #expect(store.mentions?.isEmpty == true)
        #expect(await world.reads(mentionsPath) == 2)
    }

    @Test func aLostProjectTakesItsTasksAndTheMentionsAreReadAgain() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.tasks = (503, "{}")
            $0.mentions = (503, "{}")
        }
        await world.event("project:removed", #"{"workspaceSlug":"team","projectKey":"WEB"}"#)
        #expect(await until { !store.isReading })
        #expect(store.tasks?.map(\.key) == ["API-1"])
        #expect(store.mentions == [] && store.mentionsFailure == .unavailable && store.mentionsNote == nil)
    }

    @Test func aProjectListAskedBeforeItsLossBringsNoRow() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let gate = await world.server.hold(tasksPath)
        let held = store.readTasks()
        await gate.arrived.untilRaised()
        await world.event("project:removed", #"{"workspaceSlug":"team","projectKey":"WEB"}"#)
        await world.server.update { $0.tasks = (503, "{}") }
        await gate.release.raise()
        await held.value
        #expect(await until { !store.isReading })
        #expect(store.tasks?.map(\.key) == ["API-1"])
    }

    @Test func aProjectThatTheListNoLongerHasTakesItsRows() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        await world.server.update {
            $0.projects = ["WEB"]
            $0.tasks = (503, "{}")
        }
        await world.directory.load(workspace: "team")
        #expect(await until { !store.isReading })
        #expect(store.tasks?.map(\.key) == ["WEB-1", "WEB-2"])
    }

    /// The project list names every project to an admin of the workspace, the tasks are of those they are in.
    @Test func aProjectThatAnAdminIsNoLongerInTakesItsTasks() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        await world.server.update {
            ($0.outside, $0.channels) = (["WEB"], [])
            ($0.tasks, $0.mentions) = ((503, "{}"), (503, "{}"))
        }
        #expect(await world.directory.load(workspace: "team"))
        #expect(await until { !store.isReading })
        #expect(world.directory.projects.map(\.key) == ["WEB", "API"])
        #expect(await keys(store) == ["API-1"])
        #expect(store.shownMentions?.isEmpty == true)
        // Let in again: a later read has the rows.
        await world.server.update {
            ($0.outside, $0.channels) = ([], [channel, other])
            $0.tasks = (200, json(taskJSON("API", 1), taskJSON("WEB", 1)))
        }
        #expect(await world.directory.load(workspace: "team"))
        await store.readTasks().value
        #expect(await keys(store) == ["API-1", "WEB-1"])
    }

    /// It was lost after the project list was read: its channels are not found.
    @Test func aProjectWhoseChannelListIsNotFoundTakesItsTasks() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let gone = (404, #"{"statusCode":404,"code":"project.not_found","message":"No"}"#)
        await world.server.update {
            $0.others["\(base)/projects/WEB/channels"] = gone
            $0.tasks = (503, "{}")
        }
        #expect(await world.directory.load(workspace: "team"))
        #expect(await until { !store.isReading })
        #expect(await keys(store) == ["API-1"])
    }

    @Test(arguments: [false, true])
    func aProjectWhoseChannelListFailsKeepsItsTasks(givenUp: Bool) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let path = "\(base)/projects/WEB/channels"
        await world.server.update { $0.others[givenUp ? "\(base)/direct-messages" : path] = (503, "{}") }
        let gate = givenUp ? await world.server.hold(path) : nil
        let load = Task { await world.directory.load(workspace: "team") }
        if let gate {
            await gate.arrived.untilRaised()
            #expect(await until { world.listClock.waiting == 1 })
            world.listClock.advance(by: RestOfLists.limit)
        }
        #expect(await load.value == false)
        await gate?.release.raise()
        #expect(await until { !store.isReading })
        #expect(await keys(store) == ["API-1", "WEB-1", "WEB-2"])
    }

    enum Refused: CaseIterable { case columns, people, creation, save, channel }

    /// Whatever the project was asked for, a refusal is of the whole project.
    @Test(arguments: Refused.allCases, [403, 404])
    func aRefusalOfAnythingInAProjectTakesItsTasks(what: Refused, status: Int) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let tasks = try #require(world.directory.tasks)
        let project = "\(base)/projects/WEB"
        let no = (status, #"{"statusCode":\#(status),"code":"\#(status == 403 ? "task.write_forbidden" : "project.not_found")","message":"No"}"#)
        await world.server.update {
            for path in ["columns", "assignees"] { $0.others["\(project)/\(path)"] = no }
            // What is read again after a refused write fails, and tells nothing.
            for path in ["tasks", "tasks/WEB-1"] { $0.others["\(project)/\(path)"] = (503, "{}") }
            $0.writes = no
            $0.tasks = (503, "{}")
        }
        switch what {
        case .columns: await tasks.readColumns("WEB").value
        case .people: await tasks.readPeople("WEB").value
        case .creation:
            let form = NewTask(store: tasks, projectKey: "WEB", clock: world.clock)
            form.title = "New"
            #expect(await form.submit(opening: world.navigation) == false)
        case .save:
            let shown = TaskItem(
                id: uuid(1), key: "WEB-1", number: 1, title: "Fix it", description: "",
                column: TaskColumn(id: uuid(900), name: "To do", category: "TODO"), authorID: me, authorName: "Ada",
                assignee: nil, priority: "MEDIUM", dueAt: nil, createdAt: .distantPast, version: 1)
            let route = TaskRoute(projectKey: "WEB", taskKey: "WEB-1")
            tasks.add(shown, to: "WEB", asked: tasks.unsaved.ledger.tick())
            await tasks.save(.title("New"), of: route, seen: shown)?.value
        case .channel: await world.directory.creationRefused("WEB", status == 403 ? .forbidden : .gone, askedAt: SavedOrder.next())
        }
        #expect(await until { !store.isReading })
        #expect(await keys(store) == ["API-1"])
    }

    enum Asked: CaseIterable {
        case saved, savedNames, search, authors, presence, people, role

        var path: String {
            switch self {
            case .saved: "\(base)/saved-messages"
            case .search: "\(base)/search/messages"
            case .presence: "\(base)/presence"
            case .savedNames, .authors, .people: "\(base)/members"
            case .role: base
            }
        }
    }

    /// Reads of the workspace beside the lists. What else they read fails, and tells nothing.
    @Test(arguments: Asked.allCases, [403, 404])
    func aRefusalOfTheWorkspaceToAnotherReadClosesBothHalves(what: Asked, status: Int) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        // "Projects" hears the same (UL-1092).
        let projects = try #require(world.directory.tasks)
        await world.server.update { $0.webTasks = (200, "[]") }
        await projects.readList("WEB").value
        #expect(projects.rows("WEB") != nil)
        await world.server.update { $0.webTasks = (503, "{}") }
        await ask(what, refusal(status), world)
        #expect(await until { store.isRefused })
        #expect(store.tasks == nil && store.mentions == nil)
        #expect(projects.isRefused && projects.rows("WEB") == nil)
        await store.refresh().value
        #expect(!projects.isRefused)
        #expect(!store.isRefused && store.tasks?.count == 3 && store.mentions?.count == 1)
    }

    /// Every read of the workspace fails, and that of [what] with [no].
    private func ask(_ what: Asked, _ no: (Int, String), _ world: WorkWorld) async {
        await world.server.update {
            for one in Asked.allCases { $0.others[one.path] = (503, "{}") }
            $0.others[what.path] = no
        }
        switch what {
        case .saved, .savedNames: await world.directory.savedMessages()?.load()
        case .search:
            let search = world.directory.search!
            search.text = "hello"
            await search.submit()?.value
        case .authors: await world.directory.search?.loadMembers()?.value
        case .presence: world.directory.followPresence()
        case .people:
            let form = NewConversation(directory: world.directory, currentSlug: { "team" }, currentUserID: { me })
            await form?.load()
        case .role: world.directory.feed(for: direct, authorID: me)?.changes.refreshModeration()
        }
    }

    /// A 403 of the account is of no workspace.
    @Test(arguments: Asked.allCases, ["auth.email_not_verified", "platform.blocked", "impersonation.read_only"])
    func aRefusalOfTheAccountToAnotherReadClosesNothing(what: Asked, code: String) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        func asked() async -> Int { await world.transport.sent.count { $0.path.prefix { $0 != "?" } == what.path } }
        let before = await asked()
        await ask(what, (403, #"{"statusCode":403,"code":"\#(code)","message":"No"}"#), world)
        #expect(await until { await asked() > before })
        await quiet()
        #expect(!store.isRefused && store.tasks?.count == 3 && store.mentions?.count == 1)
        #expect(world.directory.tasks?.isRefused == false)
        #expect(await asked() <= before + 2)
    }

    /// Only the workspace's own code is of the reader; the others are of the people picked.
    @Test(
        arguments: [1, 2],
        [(404, "workspace.not_found"), (404, "workspace.member_not_found"), (403, "channel.dm_self")])
    func aRefusedNewConversationClosesBothHalvesOnlyForTheWorkspace(others: Int, answer: (status: Int, code: String)) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let people = (1...2).map { #"{"userId":"\#(uuid($0))","role":"MEMBER","name":"P\#($0)"}"# }
        await world.server.update { $0.others[Asked.people.path] = (200, "[\(people.joined(separator: ","))]") }
        let form = try #require(
            NewConversation(directory: world.directory, currentSlug: { "team" }, currentUserID: { me }))
        await form.load()
        for person in (form.people ?? []).prefix(others) { form.toggle(person.id) }
        #expect(form.picked.count == others)
        await world.server.update {
            $0.others[Asked.people.path] = (503, "{}")
            $0.writes = (answer.status, #"{"statusCode":\#(answer.status),"code":"\#(answer.code)","message":"No"}"#)
        }
        #expect(await form.submit(opening: world.navigation) == false)
        #expect(await until { !store.isReading })
        let isWorkspace = answer.code == "workspace.not_found"
        #expect(store.isRefused == isWorkspace)
        #expect((store.tasks == nil) == isWorkspace && (store.mentions == nil) == isWorkspace)
        #expect(world.directory.tasks?.isRefused == isWorkspace)
    }

    @Test func aRefusalForASheetThatWentAwayCountsInItsOwnWorkspaceOnly() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let no = refusal(404)
        await world.server.update { $0.others[Asked.people.path] = no }
        let gate = await world.server.hold(Asked.people.path)
        let form = try #require(
            NewConversation(directory: world.directory, currentSlug: { "team" }, currentUserID: { me }))
        let load = Task { await form.load() }
        await gate.arrived.untilRaised()
        form.close()
        await gate.release.raise()
        await load.value
        #expect(store.isRefused)

        let ticket = try #require(world.directory.requestTicket())
        await world.server.update {
            $0.others["/api/workspaces/other/my-tasks"] = (200, "[]")
            $0.others["/api/workspaces/other/my-mentions"] = (200, pageJSON([]))
        }
        #expect(await world.directory.load(workspace: "other"))
        let next = try #require(world.directory.tasks).myWork
        await next.refresh().value
        world.directory.workspaceRefused(to: ticket, askedAt: SavedOrder.next())
        #expect(!next.isRefused && next.tasks != nil)
    }

    @Test func aTaskThatItsOwnReadDidNotFindLeavesTheList() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let tasks = try #require(world.directory.tasks)
        tasks.takeAway(TaskRoute(projectKey: "WEB", taskKey: "WEB-1"), .taskGone)
        #expect(store.tasks?.map(\.key) == ["API-1", "WEB-2"])
    }

    @Test func aTaskListAskedBeforeItsOwnReadDidNotFindItBringsNoRow() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let gate = await world.server.hold(tasksPath)
        let held = store.readTasks()
        await gate.arrived.untilRaised()
        world.directory.tasks?.takeAway(TaskRoute(projectKey: "WEB", taskKey: "WEB-1"), .taskGone)
        await world.server.update { $0.tasks = (503, "{}") }
        await gate.release.raise()
        await held.value
        #expect(store.tasks?.map(\.key) == ["API-1", "WEB-2"])
    }

    /// An older page is on its way when the project is lost: it does not bring back what was cut, so the pages are read.
    @Test func aLossDuringAnOlderPageReadsThePagesAgain() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1)], next: "next"))
            $0.older = (200, pageJSON([]))
        }
        let store = try await world.opened()
        let before = await world.reads(mentionsPath)
        let gate = await world.server.hold(olderPath)
        let held = store.showOlder()
        await gate.arrived.untilRaised()
        await world.event("project:removed", #"{"workspaceSlug":"team","projectKey":"WEB"}"#)
        #expect(store.mentions == [])
        await gate.release.raise()
        await held.value
        #expect(await until { !store.isReading && store.shownMentions?.count == 1 })
        // Once for the loss, and once for the lists that have the project all the same.
        #expect(await until { !store.isReading && world.directory.tasks?.block(of: "WEB") == nil })
        #expect((1...2).contains(await world.reads(mentionsPath) - before))
    }

    /// A read is out when the project is lost: one more is asked for what the loss has cut, whatever that one brings. An
    /// answer without the project may be older than the reader's return to it. None when it was asked after the loss.
    @Test(arguments: [tasksPath, mentionsPath], [503, 200])
    func aReadFromBeforeALossIsAskedAgain(path: String, status: Int) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let isTasks = path == tasksPath
        func read() -> Task<Void, Never> { isTasks ? store.readTasks() : store.readMentions() }
        for isAskedAfter in [false, true] {
            await world.server.update {
                $0.projects = ["API"]
                if isTasks { $0.tasks = (status, status == 200 ? json(taskJSON("API", 1)) : "{}") } else {
                    $0.mentions = (status, status == 200 ? pageJSON([]) : "{}")
                }
            }
            let before = await world.reads(path)
            let gate = await world.server.hold(path)
            var held: Task<Void, Never>?
            if !isAskedAfter {
                held = read()
                await gate.arrived.untilRaised()
            }
            // As for a refused save: "My work" is asked after the project's own reads.
            store.projectLost("WEB", rereads: false)
            #expect(isTasks ? store.tasks?.map(\.key) == ["API-1"] : store.mentions == [])
            if isAskedAfter {
                held = read()
                await gate.arrived.untilRaised()
            }
            store.readDue()
            #expect(await world.reads(path) == before + 1)
            await world.server.update {
                ($0.tasks, $0.mentions) = ((200, json(taskJSON("API", 1))), (200, pageJSON([])))
            }
            await gate.release.raise()
            await held?.value
            #expect(await until { !store.isReading })
            #expect(await world.reads(path) == before + (isAskedAfter ? 1 : 2))
            let isCut = isTasks ? store.tasksAreCut : store.mentionsNote == .reading
            #expect(isCut == (status == 503 && isAskedAfter && isTasks))
            #expect((isTasks ? store.tasksFailure : store.mentionsFailure) == (status == 503 && isAskedAfter ? .unavailable : nil))
            // Both are here again for the second round.
            await world.server.update {
                $0.projects = ["WEB", "API"]
                ($0.tasks, $0.mentions) = ((200, json(taskJSON("API", 1), taskJSON("WEB", 1))), (200, pageJSON([mentionJSON(1)])))
            }
            await store.refresh().value
            #expect(store.tasks?.count == 2 && store.mentions?.count == 1)
        }
    }

    /// The reads go on failing: it ends.
    @Test(arguments: [tasksPath, mentionsPath])
    func aRecoveryThatFailsTooEnds(path: String) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        await world.server.update { ($0.tasks, $0.mentions) = ((503, "{}"), (503, "{}")) }
        let before = await world.reads(path)
        let gate = await world.server.hold(path)
        let held = path == tasksPath ? store.readTasks() : store.readMentions()
        await gate.arrived.untilRaised()
        store.projectLost("WEB", rereads: false)
        store.readDue()
        await gate.release.raise()
        await held.value
        #expect(await until { !store.isReading })
        await quiet()
        #expect(await world.reads(path) == before + 2)
        #expect((path == tasksPath ? store.tasksFailure : store.mentionsFailure) == .unavailable)
    }

    /// The workspace is refused to the read that is out: what was owed before goes with the rows.
    @Test(arguments: [tasksPath, mentionsPath])
    func aRefusedWorkspaceOwesNothing(path: String) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        await world.server.update { ($0.tasks, $0.mentions) = (refusal(404), refusal(404)) }
        let before = await world.reads(path)
        let gate = await world.server.hold(path)
        let held = path == tasksPath ? store.readTasks() : store.readMentions()
        await gate.arrived.untilRaised()
        store.projectLost("WEB", rereads: false)
        await gate.release.raise()
        await held.value
        #expect(await until { !store.isReading })
        await quiet()
        #expect(store.isRefused)
        #expect(await world.reads(path) == before + 1)
    }

    @Test(arguments: [false, true])
    func mentionsAskedBeforeAProjectWasLostAreNotUsed(older: Bool) async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1)], next: "next"))
            $0.older = (200, pageJSON([mentionJSON(2)]))
        }
        let store = older ? try await world.opened() : try await world.store()
        let gate = await world.server.hold(older ? olderPath : mentionsPath)
        let held = older ? store.showOlder() : store.readMentions()
        await gate.arrived.untilRaised()
        await world.server.update {
            $0.mentions = (503, "{}")
            $0.tasks = (503, "{}")
        }
        await world.event("project:removed", #"{"workspaceSlug":"team","projectKey":"WEB"}"#)
        await gate.release.raise()
        await held.value
        #expect(await until { !store.isReading })
        #expect(store.mentions == [] && store.mentionsNote == nil && !store.loadingMore)
    }

    @Test func aSecondPressOfShowOlderAsksNothingMore() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1)], next: "next"))
            $0.older = (200, pageJSON([mentionJSON(2)], next: "after"))
        }
        let store = try await world.opened()
        let gate = await world.server.hold(olderPath)
        let held = store.showOlder()
        await gate.arrived.untilRaised()
        store.showOlder()
        await gate.release.raise()
        await held.value
        #expect(await world.reads(olderPath) == 1)
        #expect(await world.reads("\(mentionsPath)?cursor=after") == 0)
    }

    enum End: CaseIterable { case otherWorkspace, signOut, otherSignIn }

    @Test(arguments: End.allCases)
    func aLateAnswerChangesNothing(end: End) async throws {
        let world = WorkWorld()
        let store = try await world.store()
        let tasksGate = await world.server.hold(tasksPath)
        let mentionsGate = await world.server.hold(mentionsPath)
        let held = store.refresh()
        await tasksGate.arrived.untilRaised()
        await mentionsGate.arrived.untilRaised()
        switch end {
        case .otherWorkspace: await world.directory.load(workspace: "other")
        case .signOut: world.directory.reset()
        case .otherSignIn: world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
        }
        await tasksGate.release.raise()
        await mentionsGate.release.raise()
        await held.value
        #expect(store.tasks == nil && store.mentions == nil)
    }

    @Test(arguments: [true, false])
    func whatWasShownGoesWithTheWorkspaceAndTheSignIn(signsOut: Bool) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        if signsOut { world.directory.reset() } else { await world.directory.load(workspace: "other") }
        #expect(store.tasks == nil && store.mentions == nil)
    }

    @Test func aReadThatDoesNotAnswerEndsAfterTheLimit() async throws {
        let world = WorkWorld()
        let store = try await world.store()
        let gate = await world.server.hold(tasksPath)
        let held = store.refresh()
        await gate.arrived.untilRaised()
        // The answered half has taken its timer back: the one that waits is the other's.
        #expect(await until { store.mentions != nil && world.clock.waiting == 1 })
        world.clock.advance(by: MyWorkStore.limit)
        await held.value
        #expect(store.tasks == nil && store.tasksFailure == .offline)
        #expect(store.shownMentions?.count == 1)
        // What comes after the limit is not used.
        await gate.release.raise()
        await store.refresh().value
        #expect(store.tasks?.count == 3)
    }

    /// The first page takes 20 of the 30 seconds, so the next one has 10.
    @Test func allPagesOfARefreshShareTheLimit() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1)], next: "next"))
            $0.older = (200, pageJSON([mentionJSON(2)]))
        }
        let store = try await world.opened()
        await store.showOlder().value
        #expect(await until { world.clock.waiting == 0 })
        let first = await world.server.hold(mentionsPath)
        let held = store.readMentions()
        await first.arrived.untilRaised()
        #expect(await until { world.clock.waiting == 1 })
        world.clock.advance(by: .seconds(20))
        let refused = refusal(404)
        await world.server.update { $0.older = refused }
        let second = await world.server.hold(olderPath)
        await first.release.raise()
        await second.arrived.untilRaised()
        #expect(await until { world.clock.waiting == 1 })
        world.clock.advance(by: .seconds(10))
        #expect(await until { !store.isReading })
        #expect(store.mentionsFailure == .offline && store.mentions?.count == 2 && !store.isRefused)
        await second.release.raise()
        await held.value
        #expect(await until { store.isRefused })
        #expect(store.mentions == nil && store.tasks == nil)
    }

    @Test func aRefusalAfterTheLimitStillCounts() async throws {
        let world = WorkWorld()
        let store = try await world.store()
        let refused = refusal(404)
        await world.server.update { $0.tasks = refused }
        let gate = await world.server.hold(tasksPath)
        let held = store.readTasks()
        await gate.arrived.untilRaised()
        #expect(await until { world.clock.waiting > 0 })
        world.clock.advance(by: MyWorkStore.limit)
        await held.value
        #expect(!store.isRefused)
        await gate.release.raise()
        #expect(await until { store.isRefused })
        #expect(world.directory.tasks?.isRefused == true)
    }

    // MARK: the lists of the directory

    @Test func aLateTaskAnswerBringsNothingOfAProjectThatTheListsLack() async throws {
        let world = WorkWorld()
        let store = try await world.store()
        let gate = await world.server.hold(tasksPath)
        let held = store.readTasks()
        await gate.arrived.untilRaised()
        await world.server.update {
            $0.projects = ["WEB"]
            $0.tasks = (503, "{}")
        }
        #expect(await world.directory.load(workspace: "team"))
        await gate.release.raise()
        await held.value
        #expect(store.tasks?.map(\.key) == ["WEB-1", "WEB-2"])
        #expect(await world.reads(tasksPath) == 2)
    }

    /// The section is open before the first lists are there, and they lack a channel and a project.
    @Test(arguments: [false, true])
    func theFirstListsTakeWhatTheyLack(late: Bool) async throws {
        let world = WorkWorld()
        let lists = await world.server.hold("\(base)/projects")
        let load = Task { await world.directory.load(workspace: "team") }
        await lists.arrived.untilRaised()
        let store = try #require(world.directory.tasks).myWork
        store.clock = world.clock
        let tasksGate = late ? await world.server.hold(tasksPath) : nil
        let gate = late ? await world.server.hold(mentionsPath) : nil
        let held = store.refresh()
        if let gate, let tasksGate {
            await gate.arrived.untilRaised()
            await tasksGate.arrived.untilRaised()
        } else {
            await held.value
            #expect(store.shownMentions?.count == 1 && store.tasks?.count == 3)
        }
        await world.server.update {
            $0.channels = [other]
            $0.mentions = (503, "{}")
            $0.tasks = (503, "{}")
        }
        await lists.release.raise()
        #expect(await load.value)
        await tasksGate?.release.raise()
        await gate?.release.raise()
        await held.value
        #expect(await until { !store.isReading })
        #expect(store.mentions == [])
        #expect(await world.reads(mentionsPath) == 2)
    }

    /// Made or joined after the lists were asked for: the read that has it is newer than they are.
    @Test func whatOlderListsLackStaysWhenItWasReadLater() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.channels = [other]
            $0.projects = ["WEB"]
        }
        let store = try await world.store()
        await store.refresh().value
        #expect(store.tasks?.count == 3 && store.shownMentions?.count == 1)
        #expect(await world.reads(tasksPath) == 1)
        // The same lists again: they are newer than the rows, which are read again and come back.
        await world.directory.load(workspace: "team")
        #expect(await until { !store.isReading })
        #expect(store.tasks?.count == 3 && store.shownMentions?.count == 1)
        #expect(await world.reads(tasksPath) == 2)
    }

    /// Lists without it, then lists with it, then an answer from before both.
    @Test func anAnswerOlderThanAPassedLossIsAskedAgain() async throws {
        let world = WorkWorld()
        let store = try #require(await { await world.directory.load(workspace: "team"); return world.directory.tasks }()).myWork
        store.clock = world.clock
        let (tasksGate, gate) = (await world.server.hold(tasksPath), await world.server.hold(mentionsPath))
        let held = store.refresh()
        await tasksGate.arrived.untilRaised()
        await gate.arrived.untilRaised()
        await world.server.update {
            $0.tasks = (503, "{}")
            $0.mentions = (503, "{}")
            $0.channels = [other]
            $0.projects = ["WEB"]
        }
        await world.directory.load(workspace: "team")
        await world.server.update {
            $0.channels = [channel, other]
            $0.projects = ["WEB", "API"]
        }
        await world.directory.load(workspace: "team")
        await tasksGate.release.raise()
        await gate.release.raise()
        await held.value
        #expect(store.tasks?.map(\.key) == ["WEB-1", "WEB-2"])
        #expect(store.mentions == [])
    }

    /// A direct message, a group, and a channel that is archived: only the lists say what is lost.
    @Test func listsThatHaveTheChannelsTakeNothing() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([
                mentionJSON(1, channelID: direct, type: "DM"), mentionJSON(2, channelID: group, type: "GROUP"),
                mentionJSON(3, channelID: third), mentionJSON(4, channelID: channel.uppercased()),
            ]))
        }
        let store = try await world.opened()
        for _ in 0..<3 { await world.directory.load(workspace: "team") }
        #expect(!store.isReading)
        #expect(store.tasks?.count == 3 && store.shownMentions?.count == 4)
        #expect(await world.reads(tasksPath) == 1)
        #expect(await world.reads(mentionsPath) == 1)
    }

    @Test(arguments: [403, 404])
    func aRefusalOfTheListsClosesBothHalvesUntilALaterReadSucceeds(status: Int) async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let refused = refusal(status)
        await world.server.update {
            $0.tasks = (503, "{}")
            $0.mentions = (503, "{}")
            $0.listsRefusal = refused
        }
        #expect(await world.directory.load(workspace: "team") == false)
        world.directory.tasks?.connected()
        #expect(await until { !store.isReading })
        #expect(store.isRefused && store.tasks == nil && store.mentions == nil)
        // The lists are let in again: both halves are read by themselves.
        await world.server.update {
            $0.tasks = (200, json(taskJSON("WEB", 1)))
            $0.mentions = (200, pageJSON([mentionJSON(1)]))
            $0.listsRefusal = nil
        }
        #expect(await world.directory.load(workspace: "team"))
        #expect(await until { !store.isReading })
        #expect(!store.isRefused && store.tasks?.count == 1 && store.shownMentions?.count == 1)
    }

    /// Each list tells the refusal for itself, also after a read asked for later was let in.
    @Test func aRefusalOfTheListsOlderThanAnAnswerIsAskedAbout() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let refused = refusal(404)
        await world.server.update { $0.listsRefusal = refused }
        let first = await world.server.hold("\(base)/projects")
        let second = await world.server.hold("\(base)/direct-messages")
        let load = Task { await world.directory.load(workspace: "team") }
        await first.arrived.untilRaised()
        await second.arrived.untilRaised()
        await store.refresh().value
        for gate in [first, second] {
            await gate.release.raise()
            #expect(await until { !store.isReading && !store.isRefused })
        }
        _ = await load.value
        #expect(await until { !store.isReading })
        #expect(!store.isRefused && store.tasks?.count == 3 && store.mentions?.count == 1)
    }

    /// Another list failed, and five seconds later the load has given up.
    @Test func aRefusalOfAListThatNobodyWaitsForStillCounts() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let refused = refusal(404)
        await world.server.update {
            $0.listsRefusal = (503, "{}")
            $0.directRefusal = refused
        }
        let gate = await world.server.hold("\(base)/direct-messages")
        let load = Task { await world.directory.load(workspace: "team") }
        await gate.arrived.untilRaised()
        #expect(await until { world.listClock.waiting == 1 })
        world.listClock.advance(by: RestOfLists.limit)
        #expect(await load.value == false)
        #expect(!store.isRefused)
        await gate.release.raise()
        #expect(await until { store.isRefused })
        #expect(world.directory.tasks?.isRefused == true)
        #expect(store.tasks == nil && store.mentions == nil)
    }

    // MARK: what must end, and what must be true

    /// A read that ran out of time is refused in the end, while a later one is out that lets the reader in.
    @Test(arguments: [tasksPath, mentionsPath])
    func anOldRefusalDuringALaterReadIsAskedAbout(slow: String) async throws {
        let world = WorkWorld()
        let store = try await world.store()
        func read() -> Task<Void, Never> { slow == tasksPath ? store.readTasks() : store.readMentions() }
        let refused = refusal(404)
        await world.server.update { if slow == tasksPath { $0.tasks = refused } else { $0.mentions = refused } }
        let first = await world.server.hold(slow)
        let old = read()
        await first.arrived.untilRaised()
        #expect(await until { world.clock.waiting == 1 })
        world.clock.advance(by: MyWorkStore.limit)
        await old.value
        await world.server.update {
            $0.tasks = (200, json(taskJSON("WEB", 1)))
            $0.mentions = (200, pageJSON([mentionJSON(1)]))
        }
        let second = await world.server.hold(slow)
        let held = read()
        await second.arrived.untilRaised()
        await first.release.raise()
        #expect(await until { store.isRefused })
        await second.release.raise()
        await held.value
        #expect(await until { !store.isReading })
        #expect(!store.isRefused && store.tasks?.count == 1 && store.mentions?.count == 1)
    }

    /// The same with an older page as the later read.
    @Test func anOldRefusalDuringAnOlderPageIsAskedAbout() async throws {
        let world = WorkWorld()
        let refused = refusal(404)
        await world.server.update { $0.mentions = (200, pageJSON([mentionJSON(1)], next: "next")) }
        let store = try await world.store()
        await store.readMentions().value
        await world.server.update { $0.tasks = refused }
        let first = await world.server.hold(tasksPath)
        let old = store.readTasks()
        await first.arrived.untilRaised()
        #expect(await until { world.clock.waiting == 1 })
        world.clock.advance(by: MyWorkStore.limit)
        await old.value
        await world.server.update { $0.tasks = (200, json(taskJSON("WEB", 1))) }
        let second = await world.server.hold(olderPath)
        let held = store.showOlder()
        await second.arrived.untilRaised()
        await first.release.raise()
        #expect(await until { store.isRefused })
        await second.release.raise()
        await held.value
        #expect(await until { !store.isReading })
        #expect(!store.isRefused && !store.loadingMore)
        #expect(store.tasks?.count == 1 && store.mentions?.count == 1)
    }

    /// The lists let the reader in again. That "My work" cannot be read has a reason of its own then.
    @Test func aFailureAfterTheListsAreBackIsNoRefusal() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        let refused = refusal(404)
        await world.server.update { ($0.listsRefusal, $0.tasks, $0.mentions) = (refused, refused, refused) }
        #expect(await world.directory.load(workspace: "team") == false)
        #expect(await until { store.isRefused && !store.isReading })
        await world.server.update { ($0.listsRefusal, $0.tasks, $0.mentions) = (nil, (503, "{}"), (503, "{}")) }
        #expect(await world.directory.load(workspace: "team"))
        #expect(await until { !store.isReading })
        #expect(!store.isRefused && store.tasks == nil && store.mentions == nil)
        #expect(store.tasksFailure != nil && store.mentionsFailure != nil)
    }

    @Test(arguments: [tasksPath, mentionsPath])
    func aHalfThatWasOutDuringTheRefusalIsReadWhenTheOtherIsLetIn(slow: String) async throws {
        let world = WorkWorld()
        let store = try await world.store()
        let gate = await world.server.hold(slow)
        let held = slow == tasksPath ? store.readTasks() : store.readMentions()
        await gate.arrived.untilRaised()
        let refused = refusal(404)
        await world.server.update { if slow == tasksPath { $0.mentions = refused } else { $0.tasks = refused } }
        await (slow == tasksPath ? store.readMentions() : store.readTasks()).value
        #expect(store.isRefused)
        await world.server.update {
            $0.tasks = (200, json(taskJSON("WEB", 1)))
            $0.mentions = (200, pageJSON([mentionJSON(1)]))
        }
        await (slow == tasksPath ? store.readMentions() : store.readTasks()).value
        await gate.release.raise()
        await held.value
        #expect(await until { !store.isReading })
        #expect(!store.isRefused && store.tasks?.count == 1 && store.mentions?.count == 1)
    }

    @Test(arguments: ["message:deleted", "thread:reply:deleted"], [false, true])
    func aDeletedMessageLeavesAndAnOlderAnswerDoesNotBringItBack(event: String, late: Bool) async throws {
        let world = WorkWorld()
        await world.server.update { $0.mentions = (200, pageJSON([mentionJSON(1), mentionJSON(2)])) }
        let store = late ? try await world.store() : try await world.opened()
        let gate = late ? await world.server.hold(mentionsPath) : nil
        let held = late ? store.readMentions() : nil
        await gate?.arrived.untilRaised()
        if event.hasPrefix("message") { await world.messageEvent(event, 1) } else { await world.replyEvent(event, 1) }
        await gate?.release.raise()
        await held?.value
        #expect(store.mentions?.map(\.id) == [uuid(502)])
        #expect(await world.reads(mentionsPath) == 1)
    }

    @Test(arguments: ["message:updated", "thread:reply:updated"], [false, true])
    func anEditedMessageIsReadAgainAndAnotherOneIsNot(event: String, late: Bool) async throws {
        let world = WorkWorld()
        let store = late ? try await world.store() : try await world.opened()
        let gate = late ? await world.server.hold(mentionsPath) : nil
        let held = late ? store.readMentions() : nil
        await gate?.arrived.untilRaised()
        await world.server.update { $0.mentions = (200, pageJSON([mentionJSON(1, excerpt: "new")])) }
        for number in [2, 1] {
            if event.hasPrefix("message") { await world.messageEvent(event, number) } else { await world.replyEvent(event, number) }
            if number == 2, !late { #expect(!store.isReading) }
        }
        await gate?.release.raise()
        await held?.value
        #expect(await until { !store.isReading })
        #expect(store.mentions?.map(\.shownExcerpt) == ["new"])
        #expect(await world.reads(mentionsPath) == 2)
    }

    /// The project was open in "Projects", so each reconnect reads its list and is refused.
    @Test(arguments: [403, 404])
    func aKnownLossOfAProjectTakesNothingMoreOnAReconnect(status: Int) async throws {
        let world = WorkWorld()
        await world.server.update { $0.mentions = (200, pageJSON([mentionJSON(1, channelID: other)])) }
        let store = try await world.opened()
        let tasks = try #require(world.directory.tasks)
        let refused = projectRefusal(status)
        await world.server.update {
            $0.projects = ["API"]
            $0.tasks = (200, json(taskJSON("API", 1)))
            $0.webTasks = refused
            // Of a direct message and of the other project.
            $0.mentions = (200, pageJSON([mentionJSON(3, channelID: direct, type: "DM"), mentionJSON(4, channelID: third)]))
        }
        await tasks.readList("WEB").value
        await world.directory.load(workspace: "team")
        await store.refresh().value
        #expect(await until { !store.isReading && !tasks.isReading })
        #expect(store.mentions?.count == 2)
        let (taskReads, mentionReads) = (await world.reads(tasksPath), await world.reads(mentionsPath))
        for _ in 0..<2 {
            world.directory.tasks?.connected()
            #expect(await until { !store.isReading && !tasks.isReading })
        }
        #expect(await world.reads(tasksPath) == taskReads + 2)
        #expect(await world.reads(mentionsPath) == mentionReads + 2)
        #expect(store.mentions?.count == 2)
    }

    @Test func mentionsOfAnotherProjectStayWhenOneIsLost() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        await world.server.update { $0.mentions = (503, "{}") }
        await world.event("project:removed", #"{"workspaceSlug":"team","projectKey":"API"}"#)
        #expect(await until { !store.isReading })
        #expect(store.mentions?.count == 1)
        #expect(await world.reads(mentionsPath) == 1)
    }

    @Test func theNoteInPlaceOfMentionsTellsTheTruth() async throws {
        let world = WorkWorld()
        let store = try await world.opened()
        #expect(store.mentionsNote == nil)
        world.directory.noteRefused(channel, askedAt: SavedOrder.next())
        #expect(store.mentionsNote == .allHidden)
        await world.server.update { $0.mentions = (200, pageJSON([])) }
        await store.refresh().value
        #expect(store.mentionsNote == .nobody)
        // A loss took the only one: nobody knows yet that none is left.
        await world.server.update { $0.mentions = (200, pageJSON([mentionJSON(2, channelID: other)])) }
        await store.refresh().value
        await world.server.update { $0.mentions = (200, pageJSON([])) }
        let gate = await world.server.hold(mentionsPath)
        world.directory.forget(channels: [other])
        #expect(store.mentions == [] && store.mentionsNote == .reading)
        await gate.release.raise()
        #expect(await until { !store.isReading })
        #expect(store.mentionsNote == .nobody)
    }

    @Test func noTasksIsSaidOnlyWhenTheServerSaidIt() async throws {
        let world = WorkWorld()
        await world.server.update { $0.tasks = (200, json(taskJSON("WEB", 1))) }
        let store = try await world.opened()
        await world.server.update { $0.tasks = (200, "[]") }
        let gate = await world.server.hold(tasksPath)
        await world.event("project:removed", #"{"workspaceSlug":"team","projectKey":"WEB"}"#)
        #expect(store.tasks == [] && store.tasksAreCut)
        await gate.release.raise()
        #expect(await until { !store.isReading })
        #expect(store.tasks == [] && !store.tasksAreCut)
    }
}

/// Holds every answer until the test lets it go. What it says is of the moment it came in, or of the one it leaves.
/// Each row of "My work" carries the number of the request that brought it.
private actor ChaosServer {
    struct Held {
        let path: String
        let visit: Int
        let person: Int
        let isEarly: Bool
        let early: (Int, String)
        let number: Int
        let round: Int
        var end: CheckedContinuation<(Int, String), Never>
    }

    var projects: Set<String> = ["API", "WEB"]
    var channels: Set<String> = [channel, other]
    var deleted: Set<Int> = []
    var version = 1
    var isMember = true
    /// Of the workspace: sees every project, and the tasks and channels of those they are in.
    var isAdmin = false
    /// How many of the next answers of "My work", or of all, fail.
    var failing = 0
    var failsLists = false
    var visit = 0
    /// Whose sign-in it is.
    var person = 0
    /// Grows with each thing the test does. Requests of one round come in any order, whichever was asked first.
    var round = 0
    var isFree = false
    private(set) var asked = 0
    /// The number of the last request of each path.
    private(set) var last: [String: Int] = [:]
    private var held: [Held] = []

    func update(_ change: @Sendable (isolated ChaosServer) -> Void) { change(self) }
    var heldCount: Int { held.count }

    private func says(_ path: String, _ number: Int) -> (Int, String) {
        let isMine = path.contains("/my-")
        if failing > 0, isMine || failsLists {
            failing -= 1
            return (503, "{}")
        }
        if path.hasPrefix("/api/workspaces/other") { return (200, isMine && path.contains("mentions") ? pageJSON([]) : "[]") }
        guard isMember else { return refusal(404) }
        func mention(_ id: Int, _ channelID: String, _ type: String = "PUBLIC") -> [String] {
            deleted.contains(id) ? [] : [mentionJSON(id, channelID: channelID, type: type, excerpt: "\(number)/\(version)")]
        }
        let web = projects.contains("WEB")
        switch path {
        case tasksPath:
            let rows = projects.sorted().map { taskJSON($0, 1, title: "\(number)") }
            return (200, "[\(rows.joined(separator: ","))]")
        case mentionsPath:
            let inWeb = web && channels.contains(channel) ? mention(1, channel) : []
            let inAPI = projects.contains("API") ? mention(3, third) : []
            return (200, pageJSON(inWeb + inAPI + mention(4, direct, "DM"), next: "next"))
        case olderPath: return (200, pageJSON(web && channels.contains(other) ? mention(2, other) : []))
        case "\(base)/projects":
            let rows = (isAdmin ? ["API", "WEB"] : projects.sorted()).map {
                #"{"id":"\#(uuid($0 == "API" ? 800 : 801))","name":"\#($0)","key":"\#($0)","description":"","canCreateChannel":\#(projects.contains($0))}"#
            }
            return (200, "[\(rows.joined(separator: ","))]")
        case "\(base)/projects/API/channels" where projects.contains("API"): return (200, json(channelJSON(third)))
        case "\(base)/projects/WEB/channels" where web:
            return (200, "[\(channels.sorted().map { channelJSON($0) }.joined(separator: ","))]")
        case _ where isAdmin && path.hasPrefix("\(base)/projects/") && path.hasSuffix("/channels"): return (200, "[]")
        case _ where path.hasPrefix("\(base)/projects/") && !path.hasSuffix("/channels"):
            guard projects.contains(path.contains("/projects/WEB/") ? "WEB" : "API") else { return projectRefusal(isAdmin ? 403 : 404) }
            // A new task is refused for its text, which says nothing of the project.
            if path.hasSuffix(" POST") { return (400, #"{"statusCode":400,"code":"task.invalid","message":"No"}"#) }
            return path.hasSuffix("-1") ? (404, #"{"statusCode":404,"code":"task.not_found","message":"No"}"#) : (200, "[]")
        case "\(base)/direct-messages": return (200, directJSON)
        case "\(base)/group-conversations": return (200, groupJSON)
        default: return projectRefusal(404)
        }
    }

    func answer(_ path: String, isWrite: Bool) async -> (Int, String) {
        let path = isWrite ? path + " POST" : path
        asked += 1
        stopAtCap(asked)
        let number = asked
        last[path] = number
        let early = says(path, number)
        if isFree { return early }
        return await withCheckedContinuation {
            held.append(Held(path: path, visit: visit, person: person, isEarly: number % 3 != 0, early: early, number: number, round: round, end: $0))
        }
    }

    struct Gone {
        let path: String
        let answer: (Int, String)
        let visit: Int
        let person: Int
        let number: Int
        let round: Int

        var status: Int { answer.0 }
        /// The project that this answer lets the reader into, by a read of its own.
        var admittedProject: String? {
            guard status == 200, path.contains("/projects/"), !path.hasSuffix("/channels"), !path.hasSuffix(" POST") else { return nil }
            return path.contains("/projects/WEB/") ? "WEB" : "API"
        }
        /// The lists say that the reader is in it.
        func lists(_ project: String) -> Bool {
            status == 200 && path == "\(base)/projects"
                && answer.1.contains(#""key":"\#(project)","description":"","canCreateChannel":true"#)
        }
        var isOfWorkspace: Bool { answer.1.contains("workspace.not_found") }
        /// The project that was refused, by a request of its own.
        var refusedProject: String? {
            guard answer.1.contains("project.not_found") || answer.1.contains("task.read_forbidden") else { return nil }
            return path.contains("/projects/WEB/") ? "WEB" : "API"
        }
    }

    /// The answer that went, and its request.
    func release(_ pick: Int, _ path: String?) -> Gone? {
        guard !held.isEmpty else { return nil }
        let one = held.remove(at: held.firstIndex { $0.path == path } ?? pick % held.count)
        let answer = one.isEarly || one.early.0 == 503 ? one.early : says(one.path, one.number)
        one.end.resume(returning: answer)
        round += 1
        return Gone(path: one.path, answer: answer, visit: one.visit, person: one.person, number: one.number, round: one.round)
    }
}

/// Reads, events, lists, refusals, workspaces and sign-ins in any order. The rule: once something is heard to be lost,
/// nothing of it shows but from a request that went out after that.
@MainActor
private final class WorkChaos {
    private var random: ChaosRandom
    private let seed: UInt64
    private let server = ChaosServer()
    private let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    private let directory: ChannelDirectory
    private let realtime: RealtimeStore
    private let clock = ManualClock()
    private let navigation = AppNavigation()
    private var store: MyWorkStore?
    private var retired: [MyWorkStore] = []
    private var visit = 0
    private var person = 0
    private var log: [String] = []
    /// The number of the last request that went out before the loss was heard: of a project, a channel, a message, or
    /// of all ("").
    private var heard: [String: Int] = [:]
    private var seenLists = 0
    /// The projects that were refused while "My work" had their rows, or was being read, and the number of the last request
    /// before that. With a later answer that lets the reader in the rows are owed: `returned` has the last one before it.
    /// The lists may have let them in before a read of the project did: `relisted` has the last one before those.
    private var refusedRows: [String: Int] = [:]
    private var relisted: [String: Int] = [:]
    private var returned: [String: Int] = [:]
    /// The newest request that was refused the workspace, and the newest one that nobody waits for any more.
    private var refusedNumber = 0
    /// The rounds of them.
    private var refusedRound = -1
    private var givenUpNumber = 0

    init(seed: UInt64) {
        self.seed = seed
        random = ChaosRandom(state: seed)
        let server = server
        let session: SessionClient = client(ScriptedTransport { path, _, body in await server.answer(path, isWrite: !body.isEmpty) }, tokens)
        directory = ChannelDirectory(client: session, clock: ManualClock())
        realtime = RealtimeStore(
            apiBaseURL: configuration.apiBaseURL, directory: directory, currentUserID: { me }, token: { nil },
            refreshToken: {})
    }

    private var text: Comment { "seed \(seed): \(log.joined(separator: ", "))" }
    private func pick(_ count: Int) -> Int { Int.random(in: 0..<count, using: &random) }

    /// Until nothing new is asked for.
    private func quiet() async {
        var (last, same) = (-1, 0)
        for _ in 0..<200 where same < 3 {
            for _ in 0..<8 { await Task.yield() }
            try? await Task.sleep(for: .microseconds(100))
            let now = await server.asked
            (last, same) = (now, now == last ? same + 1 : 0)
        }
    }

    private func load(_ slug: String = "team") {
        Task { await directory.load(workspace: slug) }
    }

    private func adopt() {
        guard let new = directory.tasks?.myWork, new !== store else { return }
        if let store { retired.append(store) }
        store = new
        new.clock = clock
        (heard, refusedRows, relisted, returned) = ([:], [:], [:], [:])
    }

    private func event(_ name: String, _ payload: String) {
        Task { await realtime.handle(SocketEvent(payload: #"["\#(name)",\#(payload)]"#)!) }
    }

    private func note(_ lost: [String], _ number: Int) { for one in lost { heard[one] = number } }

    /// What shows and may not.
    private func forbidden() -> [String] {
        guard let store else { return [] }
        func isOld(_ number: Int, _ keys: String...) -> Bool { (keys + [""]).contains { number <= heard[$0] ?? 0 } }
        var found: [String] = []
        for task in store.tasks ?? [] where isOld(Int(task.title)!, task.projectKey, "tasks of \(task.projectKey)") { found.append("\(task.key) of \(task.title)") }
        for mention in store.shownMentions ?? [] {
            let number = Int(mention.excerpt.prefix { $0 != "/" })!
            let project = mention.channelID == third ? "API" : mention.channelID == direct ? "" : "WEB"
            if isOld(number, mention.channelID, project, mention.messageID) { found.append("\(mention.channelID) of \(number)") }
        }
        // What a loss has cut is asked for after the project's own reads.
        if !store.isReading, !store.isRefused, store.wasOpened, directory.tasks?.isReading != true {
            if store.tasks == nil || store.tasksAreCut, store.tasksFailure == nil { found.append("the tasks hang") }
            if store.mentions == nil || store.mentionsNote == .reading, store.mentionsFailure == nil { found.append("the mentions hang") }
        }
        if retired.contains(where: { $0.tasks != nil || $0.mentions != nil }) { found.append("rows of another visit") }
        return found
    }

    /// A project was let in again after its refusal, and nobody has asked since what "My work" has of it. A failure tells
    /// the reader, who can try again.
    private func forgotten() async -> [String] {
        guard let store, !store.isReading, !store.isRefused, store.wasOpened, directory.tasks?.isReading != true else { return [] }
        var found: [String] = []
        let last = await server.last
        for (key, number) in returned {
            if store.tasksFailure == nil, last[tasksPath] ?? 0 <= number { found.append("the tasks of \(key) are not asked for") }
            if store.mentionsFailure == nil, last[mentionsPath] ?? 0 <= number { found.append("the mentions of \(key) are not asked for") }
        }
        return found
    }

    /// The machine may be slow: only what stays is wrong.
    private func check() async {
        for _ in 0..<40 {
            guard await !(forbidden() + forgotten()).isEmpty else { break }
            try? await Task.sleep(for: .milliseconds(5))
        }
        let found = await forbidden() + forgotten()
        #expect(found.isEmpty, "\(found) \(text)")
    }

    private func release(_ path: String? = nil) async {
        let before = await server.asked
        let isOlderPage = store?.loadingMore == true
        let (isReading, shown) = (store?.isReading == true, Set((store?.tasks ?? []).map(\.projectKey)))
        guard let gone = await server.release(pick(1000), path) else { return }
        log.append("\(gone.path.replacingOccurrences(of: base, with: "")) \(gone.status)")
        await quiet()
        // However old its question is, and whichever visit it is of (UL-1111). Only another person's says nothing.
        guard gone.person == person, let store else { return }
        if gone.isOfWorkspace {
            note([""], before)
            (refusedRows, relisted, returned) = ([:], [:], [:])
            (refusedNumber, refusedRound) = (max(refusedNumber, gone.number), max(refusedRound, gone.round))
        }
        if let project = gone.refusedProject {
            note([project], before)
            (relisted[project], returned[project]) = (nil, nil)
            if isReading || shown.contains(project) { refusedRows[project] = before }
        } else if let project = gone.admittedProject, let refused = refusedRows[project], gone.number > refused {
            (refusedRows[project], returned[project]) = (nil, relisted[project] ?? before)
        }
        for (project, refused) in refusedRows where relisted[project] == nil && gone.number > refused && gone.lists(project) {
            relisted[project] = before
        }
        guard gone.visit == visit else { return }
        // A read of "My work" was let in, and all refusals are of older questions: nobody is left with "not found".
        if gone.status == 200, gone.number > givenUpNumber, gone.round > refusedRound,
            [tasksPath, mentionsPath].contains(gone.path) || gone.path == olderPath && isOlderPage
        {
            #expect(!store.isRefused || store.isReading, text)
        }
        guard directory.listsAnswered(after: seenLists), store === directory.tasks?.myWork else { return }
        while directory.listsAnswered(after: seenLists) { seenLists += 1 }
        // The channels of a project can be not found after the project list has named it.
        let keys = directory.listedProjects.filter { $0.canCreateChannel && $0.channelsAreRead }.map(\.key)
        let ids = directory.listedChannels.values.joined().map(\.id)
        // They say that the reader is out: what was asked before they came lets nobody in again.
        for project in ["API", "WEB"] where !keys.contains(project) && (refusedRows[project] ?? returned[project]) != nil {
            (refusedRows[project], relisted[project], returned[project]) = (before, nil, nil)
        }
        // For a mention its channel counts: the reader can be back in the project by the time its channels are read.
        note(["API", "WEB"].filter { !keys.contains($0) }.map { "tasks of \($0)" } + [channel, other, third].filter { !ids.contains($0) }, before)
    }

    private func step() async {
        let number = await server.asked
        await server.update { $0.round += 1 }
        switch pick(46) {
        case 0:
            let one = [channel, other][pick(2)]
            log.append("- \(one.suffix(2))")
            await server.update { $0.channels.remove(one) }
            if pick(2) == 0 {
                log.append("told")
                note([one], number)
                event("channel:removed", #"{"channelIds":["\#(one)"]}"#)
            }
        case 1:
            let key = ["API", "WEB"][pick(2)]
            log.append("- \(key)")
            await server.update { $0.projects.remove(key) }
            if pick(2) == 0 {
                log.append("told")
                note([key], number)
                event("project:removed", #"{"workspaceSlug":"team","projectKey":"\#(key)"}"#)
            }
        case 2, 3:
            log.append("all back")
            await server.update { ($0.projects, $0.channels) = (["API", "WEB"], [channel, other]) }
            if pick(2) == 0 { event("project:added", #"{"workspaceSlug":"team","projectKey":"WEB"}"#) }
        case 4, 5, 6:
            log.append("lists")
            load()
        case 7, 8, 9:
            log.append("refresh")
            store?.refresh()
        case 10, 21:
            log.append("older")
            store?.showOlder()
        case 22 where store?.hasMore == true:
            // A read that ran out of time is refused in the end, and an older page is asked for before that.
            log.append("out, older, in")
            await server.update { $0.isMember = false }
            store?.readTasks()
            await quiet()
            givenUpNumber = await server.asked
            clock.advance(by: MyWorkStore.limit)
            await server.update { $0.isMember = true }
            await quiet()
            store?.showOlder()
            await quiet()
            if pick(2) == 0 { for path in [tasksPath, olderPath] { await release(path) } }
        case 11:
            log.append("task event")
            event("task:updated", #"{"workspaceSlug":"team","task":{"key":"WEB-1","projectKey":"WEB","title":"t","status":"TODO"},"version":2}"#)
        case 12:
            let isLists = pick(3) == 0
            log.append(isLists ? "one fails" : "one of mine fails")
            await server.update { ($0.failing, $0.failsLists) = (1, isLists) }
        case 13:
            log.append("in or out")
            await server.update { $0.isMember.toggle() }
        case 14:
            log.append("30 s")
            givenUpNumber = number
            clock.advance(by: MyWorkStore.limit)
        case 15:
            log.append("reconnect")
            directory.noteReconnected()
        case 16:
            log.append("reads WEB")
            directory.tasks?.readList("WEB")
        case 17:
            let id = pick(4) + 1
            log.append("deletes \(id)")
            note([uuid(700 + id)], number)
            await server.update { $0.deleted.insert(id) }
            event("message:deleted", message(id))
        case 18:
            log.append("edits")
            await server.update { $0.version += 1 }
            for id in 1...4 { event("message:updated", message(id)) }
        case 19 where pick(3) == 0:
            log.append("another workspace and back")
            visit += 1
            await server.update { $0.visit += 1 }
            load("other")
            await quiet()
            adopt()
            load()
        case 20 where pick(3) == 0:
            log.append("another account")
            (visit, person) = (visit + 1, person + 1)
            await server.update { ($0.visit, $0.person) = ($0.visit + 1, $0.person + 1) }
            tokens.save(SessionTokens(accessToken: "b\(visit)", refreshToken: "s\(visit)"))
            directory.reset()
            load()
        case 22, 23, 24, 25, 26:
            // Nothing of the project is opened by these.
            let key = ["API", "WEB"][pick(2)]
            let act = ["columns", "assignees", "card", "new task"][pick(4)]
            log.append("\(act) of \(key)")
            guard let tasks = directory.tasks else { break }
            switch act {
            case "columns": tasks.readColumns(key)
            case "assignees": tasks.readPeople(key)
            case "card": tasks.readCard(TaskRoute(projectKey: key, taskKey: "\(key)-1"))
            default:
                // Its time does not run out: a request that is given up is taken back, and has no answer.
                let form = NewTask(store: tasks, projectKey: key, clock: ManualClock())
                form.title = "New"
                let navigation = navigation
                Task { await form.submit(opening: navigation) }
            }
        default: return await release()
        }
        await quiet()
        adopt()
    }

    private func message(_ id: Int) -> String {
        #"{"message":{"id":"\#(uuid(700 + id))","channelId":"\#(channel)","seq":"7","authorId":"\#(me)","clientMsgId":"\#(uuid(600))","body":"new","createdAt":"2026-12-10T10:00:00.000Z","editedAt":null,"deletedAt":null,"deletedByModerator":false,"version":2}}"#
    }

    func run() async {
        if pick(2) == 0 {
            log.append("admin")
            await server.update { $0.isAdmin = true }
        }
        navigation.shows(workspace: "team")
        load()
        await quiet()
        adopt()
        store?.refresh()
        await quiet()
        if pick(2) == 0 {
            // The section is there before the lists, and something is lost in between.
            for path in [tasksPath, mentionsPath] { await release(path) }
            log.append("before the lists")
            let (one, key) = ([channel, other][pick(2)], ["", "API"][pick(2)])
            await server.update {
                $0.channels.remove(one)
                $0.projects.remove(key)
            }
        }
        for _ in 0..<50 {
            await step()
            await check()
        }
        // All answers go, and the reader looks once more.
        log.append("the end")
        await server.update { ($0.isMember, $0.failing) = (true, 0) }
        directory.noteReconnected()
        load()
        await quiet()
        while await server.heldCount > 0 {
            await release()
            await check()
        }
        // No refusal from before outlives them.
        let failed = log.drop { $0 != "the end" }.contains { $0.contains("/my-") && $0.hasSuffix("503") }
        if !failed { #expect(await until { store?.isRefused != true }, text) }
        await server.update { $0.isFree = true }
        #expect(await directory.load(workspace: "team"), text)
        guard let store else { return }
        await store.refresh().value
        await quiet()
        #expect(await until { !store.isReading }, text)
        await check()
        let (projects, channels, deleted, version) = await (server.projects, server.channels, server.deleted, server.version)
        #expect(store.tasks.map { Set($0.map(\.projectKey)) } == projects, text)
        var there: Set<Int> = [4]
        if projects.contains("API") { there.insert(3) }
        if projects.contains("WEB"), channels.contains(channel) { there.insert(1) }
        let ids = Set((store.shownMentions ?? []).map(\.id)).subtracting([uuid(502)])
        #expect(ids == Set(there.subtracting(deleted).map { uuid(500 + $0) }), text)
        #expect((store.shownMentions ?? []).allSatisfy { $0.excerpt.hasSuffix("/\(version)") }, text)
        directory.reset()
        #expect(store.tasks == nil && store.mentions == nil, text)
    }
}

private struct ChaosRandom: RandomNumberGenerator {
    var state: UInt64
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}

@MainActor
struct MyWorkOrderTests {
    /// More with `MYWORK_SEEDS=2000 swift test --filter MyWorkOrder`.
    nonisolated static let seeds = ProcessInfo.processInfo.environment["MYWORK_SEEDS"].flatMap(UInt64.init) ?? 40

    @Test(arguments: 0..<8) func noOrderShowsWhatIsKnownToBeLost(part: UInt64) async {
        for seed in stride(from: part, to: Self.seeds, by: 8) { await WorkChaos(seed: seed).run() }
    }
}
