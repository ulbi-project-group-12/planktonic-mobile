import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let me = "00000000-0000-4000-8000-000000000001"
private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let other = "0190f5c4-0000-7000-8000-0000000000c2"
private let root = "0190f5c4-0000-7000-9000-0000000000f0"
private let base = "/api/workspaces/team"
private let tasksPath = "\(base)/my-tasks"
private let mentionsPath = "\(base)/my-mentions"
private let olderPath = "\(mentionsPath)?cursor=next"

private func uuid(_ number: Int) -> String { "0190f5c4-0000-7000-a000-\(String(format: "%012d", number))" }

private func taskJSON(_ project: String, _ number: Int, status: String = "TODO", due: String = "null") -> String {
    #"{"id":"\#(uuid(number + (project == "API" ? 100 : 0)))","key":"\#(project)-\#(number)","number":\#(number),"title":"Fix it","status":"\#(status)","column":{"id":"\#(uuid(900))","name":"To do","category":"\#(status)"},"priority":"MEDIUM","dueAt":\#(due),"project":{"key":"\#(project)","name":"\#(project) project"}}"#
}

private func mentionJSON(
    _ number: Int, channelID: String = channel, kind: String = "USER", seq: String? = "7", thread: String? = nil,
    excerpt: String = "hi @Ada"
) -> String {
    let seqJSON = seq.map { "\"\($0)\"" } ?? "null"
    let threadJSON = thread.map { "\"\($0)\"" } ?? "null"
    return #"{"id":"\#(uuid(500 + number))","kind":"\#(kind)","createdAt":"2026-12-10T10:00:00.000Z","message":{"id":"\#(uuid(700 + number))","channelId":"\#(channelID)","seq":\#(seqJSON),"threadRootId":\#(threadJSON),"excerpt":"\#(excerpt)","author":{"id":"\#(me)","name":"Grace"}},"channel":{"id":"\#(channelID)","name":"general","type":"PUBLIC"}}"#
}

private func json(_ rows: String...) -> String { "[\(rows.joined(separator: ","))]" }

private func pageJSON(_ rows: [String], next: String? = nil) -> String {
    #"{"items":[\#(rows.joined(separator: ","))],"nextCursor":\#(next.map { "\"\($0)\"" } ?? "null")}"#
}

private func refusal(_ status: Int) -> (Int, String) {
    (status, #"{"statusCode":\#(status),"code":"workspace.not_found","message":"No"}"#)
}

private actor WorkServer {
    var tasks = (200, json(taskJSON("API", 1), taskJSON("WEB", 1), taskJSON("WEB", 2)))
    var mentions = (200, pageJSON([mentionJSON(1)]))
    var older = (200, pageJSON([]))
    var channels = [channel, other]
    var projects = ["WEB", "API"]
    private var held: [String: (arrived: Flag, release: Flag)] = [:]

    func update(_ change: @Sendable (isolated WorkServer) -> Void) { change(self) }

    func hold(_ path: String) -> (arrived: Flag, release: Flag) {
        let gate = (arrived: Flag(), release: Flag())
        held[path] = gate
        return gate
    }

    func answer(_ path: String) async -> (Int, String) {
        let answer: (Int, String)
        switch path {
        case tasksPath: answer = tasks
        case mentionsPath: answer = mentions
        case olderPath: answer = older
        case "\(base)/projects":
            let rows = projects.enumerated().map {
                #"{"id":"\#(uuid(800 + $0.offset))","name":"\#($0.element)","key":"\#($0.element)","description":"","canCreateChannel":false}"#
            }
            answer = (200, "[\(rows.joined(separator: ","))]")
        case "\(base)/projects/API/channels": answer = (200, "[]")
        case "\(base)/projects/WEB/channels":
            let rows = channels.map {
                #"{"id":"\#($0)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"0","unreadCount":0,"mentionCount":0}"#
            }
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

    init() {
        let server = server
        transport = ScriptedTransport { path, _, _ in await server.answer(path) }
        session = client(transport, tokens)
        directory = ChannelDirectory(client: session, clock: ManualClock())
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
        world.directory.noteReconnected()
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
        #expect(!store.isRefused && store.tasks?.count == 1 && store.shownMentions?.count == 1)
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
        #expect(!store.isRefused && store.tasks?.count == 1 && store.shownMentions?.count == 1)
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
        #expect(!store.isRefused && store.tasks?.count == 3 && store.shownMentions?.count == 1)
        #expect(await world.reads(tasksPath) == 2)
        #expect(await world.reads(mentionsPath) == 2)
    }

    @Test func aRemovedChannelTakesItsMentionsAndALaterListDoesNotBringThemBack() async throws {
        let world = WorkWorld()
        await world.server.update {
            $0.mentions = (200, pageJSON([mentionJSON(1), mentionJSON(2, channelID: other)]))
        }
        let store = try await world.opened()
        await world.server.update { $0.channels = [other] }
        await world.event("channel:removed", #"{"channelIds":["\#(channel)"]}"#)
        #expect(store.shownMentions?.map(\.channelID) == [other])
        // Back in the channel: the old rows stay away until the mentions are read.
        await world.server.update { $0.channels = [channel, other] }
        await world.directory.load(workspace: "team")
        #expect(store.shownMentions?.map(\.channelID) == [other])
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
        #expect(store.mentions == nil)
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
        #expect(store.mentions == nil && !store.hasMore && !store.loadingMore)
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
    }
}
