import Foundation
import Testing

@testable import AppCore

/// A list that a connect has read again, as its screen sees it.
enum ReconnectList: CaseIterable, Sendable {
    case saved, pins
    /// The chats and the projects, which come in one load.
    case chats
    /// The two halves of "My work".
    case myTasks, mentions
    /// The list of a project.
    case tasks
    /// The found messages, and the people of the author filter.
    case search, authors

    /// Those that a failed read without a connection takes away. What the phone knows of the chats has to do then.
    static let withoutChats = allCases.filter { $0 != .chats }
    /// Those that stay on screen while the reader has them read again.
    static let refreshed = allCases.filter { $0 != .search }

    /// Part of the request line of its own read.
    var request: String {
        switch self {
        case .saved: "/team/saved-messages"
        case .pins: "/channels/\(World.general)/pins"
        case .chats: "/team/direct-messages"
        case .myTasks: "/team/my-tasks"
        case .mentions: "/team/my-mentions"
        case .tasks: "/projects/BE/tasks"
        case .search: "/team/search"
        case .authors: "/team/members"
        }
    }

    /// An answer with one row.
    var answer: String {
        switch self {
        case .saved:
            #"{"items":[{"savedAt":"2026-12-10T10:00:00.000Z","channel":{"id":"\#(World.general)","name":"general","type":"PUBLIC"},"message":\#(OutboxServer.wire(Self.row))}],"nextCursor":null}"#
        case .pins: #"{"pins":[\#(Self.pin)]}"#
        case .chats:
            #"[{"channelId":"\#(World.direct)","peer":{"userId":"\#(World.grace)","name":"Grace","active":true},"lastReadSeq":"0","unreadCount":0,"mentionCount":0}]"#
        case .myTasks: #"[{\#(Self.task),"project":{"key":"BE","name":"Backend"}}]"#
        case .search:
            #"{"items":[{"id":"\#(Self.messageID)","seq":"1","channel":{"id":"\#(World.general)","name":"general","type":"PUBLIC","projectKey":"BE"},"author":{"id":"\#(World.grace)","name":"Grace"},"createdAt":"2026-12-10T10:00:00.000Z","editedAt":null,"text":"secret","fragments":[]}],"nextCursor":null,"approximate":false}"#
        case .authors: #"[{"userId":"\#(World.grace)","name":"Grace","role":"MEMBER"}]"#
        case .tasks:
            #"[{\#(Self.task),"description":"","author":{"id":"\#(World.grace)","name":"Grace"},"assignee":null,"version":1,"createdAt":"2026-12-10T10:00:00.000Z","blockedReason":null}]"#
        case .mentions:
            #"{"items":[{"id":"0190f5c4-0000-7000-a000-000000000002","kind":"USER","createdAt":"2026-12-10T10:00:00.000Z","message":{"id":"\#(Self.messageID)","channelId":"\#(World.general)","seq":"1","threadRootId":null,"excerpt":"secret","author":{"id":"\#(World.grace)","name":"Grace"}},"channel":{"id":"\#(World.general)","name":"general","type":"PUBLIC"}}],"nextCursor":null}"#
        }
    }

    private static let messageID = "0190f5c4-0000-7000-9000-c10000000001"
    private static let task =
        #""id":"0190f5c4-0000-7000-a000-000000000001","key":"BE-1","number":1,"title":"secret","status":"TODO","column":{"id":"0190f5c4-0000-7000-b000-000000000001","name":"To do","category":"TODO"},"priority":"LOW","dueAt":null"#
    private static let taskEvent =
        #"["task:updated",{"workspaceSlug":"team","task":{"key":"BE-1","projectKey":"BE","title":"secret","status":"TODO"},"version":2}]"#

    /// Part of the request line of something else that the connect has read.
    var other: String { self == .chats ? "/channels/\(World.general)/messages" : "/group-conversations" }

    /// Events about what the list shows, and about something new in it.
    var events: [String] {
        let edited = OutboxServer.wire(Self.row).replacingOccurrences(of: #""version":1"#, with: #""version":2"#)
        return switch self {
        case .saved, .mentions, .search, .authors: [#"["message:updated",{"message":\#(edited)}]"#]
        case .myTasks, .tasks: [Self.taskEvent]
        case .pins: [#"["message:updated",{"message":\#(edited)}]"#, #"["pin:added",{"pin":\#(Self.pin)}]"#]
        case .chats: [#"["message:new",{"message":\#(OutboxServer.wire(Self.row))}]"#]
        }
    }

    private static let pin =
        #"{"channelId":"\#(World.general)","messageId":"\#(messageID)","pinnedById":"\#(World.grace)","pinnedAt":"2026-12-10T10:10:00.000Z","message":\#(OutboxServer.wire(row))}"#

    private static let row = OutboxServer.Row(
        seq: 1, channel: World.general, author: World.grace, key: "0190f5c4-0000-7000-8000-00000000f001", body: "secret")
}

/// The app with the real client of the connection, over sockets that accept.
@MainActor
final class ReconnectWorld {
    let device = Device()
    let realtime: RealtimeStore
    private let connector: FakeConnector
    private var connects = 0
    var app: Device.Run { device.app! }
    var server: OutboxServer { device.server }
    var directory: ChannelDirectory { app.directory }

    /// [connects]: how many are accepted; after that there is no network.
    init(connects: Int = 4) {
        connector = FakeConnector((0..<connects).map { _ in acceptingSocket() })
        realtime = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: device.app.directory, connector: connector,
            clock: TestSocketClock.neverSilent, currentUserID: { World.ada }, token: { "a1" }, refreshToken: {})
    }

    /// Signed in and connected, with [list] on screen.
    static func showing(_ list: ReconnectList, connects: Int = 4) async -> ReconnectWorld {
        let world = ReconnectWorld(connects: connects)
        await world.server.stub(list.request, 200, list.answer, always: true)
        await world.device.open()
        #expect(await world.connect())
        #expect(await until { world.realtime.state == .connected })
        await world.open(list)
        #expect(world.shows(list) == true && !world.hasFailed(list))
        return world
    }

    /// The network changed: a new connection, up to the moment the server accepts it.
    @discardableResult func connect() async -> Bool {
        connects += 1
        if connects == 1 { await realtime.start() } else { await realtime.reconnect() }
        return await until { await self.connector.connects >= self.connects && [.syncing, .connected].contains(self.realtime.state) }
    }

    func disconnect() async {
        await realtime.stop()
    }

    func pass(_ time: Duration) async {
        device.clock.advance(by: time)
        await quiet(rounds: 10)
    }

    func open(_ list: ReconnectList) async {
        switch list {
        case .saved: await directory.savedMessages()?.load()
        case .pins:
            await app.feed().beginVisit(unread: nil)
            await app.feed().pins.load()
        case .chats:
            await directory.reload()
            await app.feed().beginVisit(unread: nil)
        case .myTasks, .mentions: await directory.tasks?.myWork.refresh().value
        case .tasks: await directory.tasks?.readList("BE").value
        case .search:
            directory.search?.text = "secret"
            await directory.search?.submit()?.value
        case .authors: await directory.search?.loadMembers()?.value
        }
    }

    /// As the pull or "Try again" does.
    func press(_ list: ReconnectList) async {
        switch list {
        case .saved: await directory.savedMessagesList?.catchUp()
        case .pins: await app.feed().pins.load()
        case .chats: await directory.reload()
        case .myTasks: await directory.tasks?.myWork.readTasks().value
        case .mentions: await directory.tasks?.myWork.readMentions().value
        case .tasks: await directory.tasks?.readList("BE").value
        case .search: await directory.search?.retry()?.value
        case .authors: await directory.search?.loadMembers()?.value
        }
    }

    /// Nil: the screen has no rows, and does not say either that there are none.
    func shows(_ list: ReconnectList) -> Bool? {
        switch list {
        case .saved: directory.savedMessagesList?.items.map { !$0.isEmpty }
        case .pins: app.feed().pins.pins.map { !$0.isEmpty }
        case .chats:
            directory.listsAreHidden ? nil : !directory.shownProjects.isEmpty && !directory.shownConversations.isEmpty
        case .myTasks: directory.tasks?.myWork.groups.map { !$0.isEmpty }
        case .mentions: directory.tasks?.myWork.shownMentions.map { !$0.isEmpty }
        case .tasks: directory.tasks?.rows("BE").map { !$0.isEmpty }
        case .search: directory.search?.hits.map { !$0.isEmpty }
        case .authors: directory.search?.members.isEmpty == false ? true : nil
        }
    }

    func hasFailed(_ list: ReconnectList) -> Bool {
        switch list {
        case .saved: directory.savedMessagesList?.loadFailure != nil
        case .pins: app.feed().pins.loadFailure != nil
        case .chats: directory.loadFailure != nil
        case .myTasks: directory.tasks?.myWork.tasksFailure != nil
        case .mentions: directory.tasks?.myWork.mentionsFailure != nil
        case .tasks: directory.tasks?.lists["BE"]?.failure != nil
        case .search: directory.search?.loadFailure != nil
        case .authors: directory.search?.membersFailed == true
        }
    }

    /// How often its own read was asked for.
    func reads(_ list: ReconnectList) async -> Int { await server.lines.count { $0.contains(list.request) } }

    func answer(_ list: ReconnectList, _ status: Int) async {
        await server.unstub()
        await server.stub(list.request, status, status == 200 ? list.answer : "{}", always: true)
    }
}

/// After a connect a list shows what it read before for two seconds at most (UL-1121).
@MainActor
struct ReconnectListsTests {
    /// Nothing of the rest of the catch-up is waited for, and the list does not say that it is empty.
    @Test(arguments: ReconnectList.allCases) func theOldRowsGoAfterTwoSecondsWhateverElseHangs(list: ReconnectList) async {
        let world = await ReconnectWorld.showing(list)
        let (rest, own) = (await world.server.gate(list.other), await world.server.gate(list.request))
        #expect(await world.connect())
        // It is out beside the rest, which has not been answered.
        #expect(await until { await own.arrived.raised > 0 })
        await world.pass(.milliseconds(1_999))
        #expect(world.shows(list) == true)
        await world.pass(.milliseconds(1))
        #expect(world.shows(list) == nil && !world.hasFailed(list))
        for event in list.events { await world.realtime.handle(SocketEvent(payload: event)!) }
        await quiet(rounds: 10)
        #expect(world.shows(list) == nil)
        await own.release.raise()
        #expect(await until { world.shows(list) == true })
        await rest.release.raise()
    }

    /// The same with its own read answered: nothing changes on screen.
    @Test(arguments: ReconnectList.allCases) func aGoodReadKeepsTheRowsWhateverElseHangs(list: ReconnectList) async {
        let world = await ReconnectWorld.showing(list)
        let rest = await world.server.gate(list.other)
        let reads = await world.reads(list)
        #expect(await world.connect())
        #expect(await until { await world.reads(list) == reads + 1 })
        for _ in 0..<5 {
            await world.pass(.seconds(1))
            #expect(world.shows(list) == true && !world.hasFailed(list))
        }
        await rest.release.raise()
        #expect(await until { world.realtime.state == .connected })
        await quiet(rounds: 10)
        #expect(await world.reads(list) == reads + 1)
    }

    @Test(arguments: ReconnectList.allCases, [500, OutboxServer.offline]) func theRowsGoWithAReadThatFails(
        list: ReconnectList, status: Int
    ) async {
        let world = await ReconnectWorld.showing(list)
        await world.answer(list, status)
        #expect(await world.connect())
        #expect(await until { world.shows(list) == nil && world.hasFailed(list) })
        await world.answer(list, 200)
        await world.press(list)
        #expect(world.shows(list) == true && !world.hasFailed(list))
    }

    /// A read from before the connect is replaced, and its answer brings nothing.
    @Test(arguments: ReconnectList.allCases) func anOlderAnswerConfirmsNothing(list: ReconnectList) async {
        let world = await ReconnectWorld.showing(list)
        let old = await world.server.gate(list.request)
        let pull = Task { await world.press(list) }
        #expect(await until { await old.arrived.raised > 0 })
        let new = await world.server.gate(list.request)
        #expect(await world.connect())
        #expect(await until { await new.arrived.raised > 0 })
        await old.release.raise()
        await world.pass(.seconds(2))
        #expect(world.shows(list) == nil)
        await new.release.raise()
        // Whoever waited for the old one has waited for this. Of the chats, the search and its people nobody waits so.
        await pull.value
        if [.chats, .search, .authors].contains(list) { #expect(await until { world.shows(list) == true }) }
        #expect(world.shows(list) == true)
    }

    @Test(arguments: ReconnectList.allCases) func connectsInARowShareTheTwoSeconds(list: ReconnectList) async {
        let world = await ReconnectWorld.showing(list)
        let first = await world.server.gate(list.request)
        #expect(await world.connect())
        #expect(await until { await first.arrived.raised > 0 })
        await world.pass(.milliseconds(1_500))
        let second = await world.server.gate(list.request)
        #expect(await world.connect())
        #expect(await until { await second.arrived.raised > 0 })
        #expect(world.shows(list) == true)
        await world.pass(.milliseconds(500))
        #expect(world.shows(list) == nil)
        await first.release.raise()
        await second.release.raise()
        #expect(await until { world.shows(list) == true })
    }

    @Test(arguments: ReconnectList.withoutChats) func withoutAConnectionTheRowsStayUntilAReadFails(list: ReconnectList) async {
        let world = await ReconnectWorld.showing(list)
        await world.disconnect()
        await world.pass(.seconds(60))
        #expect(world.shows(list) == true)
        await world.answer(list, OutboxServer.offline)
        await world.press(list)
        #expect(world.shows(list) == nil && world.hasFailed(list))
    }

    /// With a connection that was not lost since, a failed refresh takes nothing.
    @Test(arguments: ReconnectList.refreshed) func aFailedRefreshOfConfirmedRowsKeepsThem(list: ReconnectList) async {
        let world = await ReconnectWorld.showing(list)
        await world.answer(list, 500)
        await world.press(list)
        #expect(world.shows(list) == true && world.hasFailed(list))
    }

    /// A channel that nobody has open: its next visit must not begin with the old pins.
    @Test func thePinsOfAChannelThatNobodySeesGoAtOnce() async {
        let world = await ReconnectWorld.showing(.pins)
        world.app.feed().endVisit()
        let own = await world.server.gate(ReconnectList.pins.request)
        #expect(await world.connect())
        #expect(await until { await own.arrived.raised > 0 })
        #expect(world.shows(.pins) == nil)
        await own.release.raise()
        #expect(await until { world.shows(.pins) == true })
    }

    /// The server wants no reads for a minute: nothing is asked for, and the spinner does not turn for nothing.
    @Test(arguments: [ReconnectList.saved, .pins]) func aPauseOfTheServerIsKept(list: ReconnectList) async {
        let world = await ReconnectWorld.showing(list)
        await world.server.unstub()
        await world.server.stub(
            list.request, 429, #"{"statusCode":429,"message":"Too many","retryAfterMs":60000}"#, always: true)
        await world.press(list)
        #expect(world.shows(list) == true)
        let reads = await world.reads(list)
        #expect(await world.connect())
        await world.pass(.seconds(2))
        #expect(world.shows(list) == nil && world.hasFailed(list))
        await world.answer(list, 200)
        await world.pass(.seconds(50))
        #expect(await world.reads(list) == reads)
        await world.pass(.seconds(10))
        #expect(await until { world.shows(list) == true && !world.hasFailed(list) })
    }

    /// Connected anew, with the chats hidden and their load held.
    private func hiddenChats() async -> (world: ReconnectWorld, own: (arrived: Flag, release: Flag)) {
        let world = await ReconnectWorld.showing(.chats)
        let own = await world.server.gate(ReconnectList.chats.request)
        #expect(await world.connect())
        #expect(await until { await own.arrived.raised > 0 })
        return (world, own)
    }

    /// Hidden is not lost: what is open keeps its name, and nothing is dropped.
    @Test func whileTheChatsAreHiddenWhatIsOpenGoesOn() async {
        let (world, own) = await hiddenChats()
        let directory = world.directory
        let feed = world.app.feed()
        feed.draft = "half a word"
        let (title, unread) = (directory.title(for: World.direct), directory.totalUnreadCount)
        await world.pass(.seconds(2))
        #expect(directory.shownProjects.isEmpty && directory.shownConversations.isEmpty && directory.searchOffer == nil)
        #expect(title == "Grace" && directory.title(for: World.direct) == title)
        #expect(directory.conversation(for: World.direct) != nil && directory.totalUnreadCount == unread)
        #expect(feed.canSend && feed.draft == "half a word" && directory.projectKeys == ["BE"])
        await own.release.raise()
        #expect(await until { directory.searchOffer?.isEmpty == false })
    }

    @Test func forwardOffersNoHiddenTargetAndKeepsTheChoice() async throws {
        let world = await ReconnectWorld.showing(.chats)
        await world.server.post("hello")
        await world.app.feed().catchUp()
        let message = try #require(world.app.feed().messages.first)
        let forward = try #require(
            ForwardMessage(directory: world.directory, feed: world.app.feed(), message: message, clock: world.device.clock))
        forward.pick(World.direct)
        forward.note = "look"
        #expect(forward.canSubmit && !forward.targets.isEmpty)
        await world.answer(.chats, 500)
        #expect(await world.connect())
        #expect(await until { forward.targetsFailure != nil })
        #expect(forward.targets.isEmpty && !forward.canSubmit && forward.loadingTargets && forward.failure == nil)
        await world.answer(.chats, 200)
        await forward.reloadTargets()
        #expect(forward.target?.id == World.direct && forward.note == "look" && forward.canSubmit && !forward.loadingTargets)
    }

    @Test func aTaskFromAMessageKeepsItsProjectAlone() async throws {
        let world = await ReconnectWorld.showing(.chats)
        await world.server.post("hello")
        await world.app.feed().catchUp()
        let message = try #require(world.app.feed().messages.first)
        let task = try #require(NewTask(directory: world.directory, feed: world.app.feed(), message: message))
        #expect(task.projectKey == "BE")
        await world.answer(.chats, 500)
        #expect(await world.connect())
        #expect(await until { world.directory.listsAreHidden })
        #expect(task.projectKey == "BE" && task.offeredProjects.map(\.key) == ["BE"] && !task.isLoadingProjects)
        task.pick(nil)
        #expect(task.offeredProjects.isEmpty && task.isLoadingProjects)
    }

    /// The phone knows its chats without a connection, and a failed load does not take them.
    @Test func withoutAConnectionTheChatsStay() async {
        let world = await ReconnectWorld.showing(.chats)
        await world.disconnect()
        await world.answer(.chats, OutboxServer.offline)
        await world.press(.chats)
        await world.pass(.seconds(60))
        #expect(world.shows(.chats) == true && world.hasFailed(.chats) && world.directory.visibleLoadFailure == nil)
    }

    /// The doubt is of one workspace, and its load does not bring the reader back to it.
    @Test func anotherWorkspaceIsNotHidden() async {
        let (world, own) = await hiddenChats()
        await world.pass(.seconds(2))
        #expect(world.directory.listsAreHidden)
        await world.directory.load(workspace: "side")
        #expect(!world.directory.listsAreHidden && !world.directory.shownProjects.isEmpty)
        await own.release.raise()
        await world.pass(.seconds(5))
        #expect(world.directory.workspaceSlug == "side" && !world.directory.listsAreHidden)
    }

    /// The workspace is changed in the same turn as the connect, before its load has left.
    @Test func aConnectDoesNotLoadAWorkspaceThatWasLeft() async {
        let world = await ReconnectWorld.showing(.chats)
        world.directory.noteConnected()
        world.directory.enter(workspace: "side")
        await quiet(rounds: 30)
        #expect(world.directory.workspaceSlug == "side")
    }

    /// "Show older" was pressed, and its page hangs as the connection comes back.
    @Test func aPressForOlderMentionsGoesOnAfterAConnect() async throws {
        let world = await ReconnectWorld.showing(.mentions)
        let work = try #require(world.directory.tasks?.myWork)
        let more = ReconnectList.mentions.answer.replacingOccurrences(of: #""nextCursor":null"#, with: #""nextCursor":"c1""#)
        await world.server.unstub()
        await world.server.stub("my-mentions?cursor=c1", 200, ReconnectList.mentions.answer, always: true)
        await world.server.stub(ReconnectList.mentions.request, 200, more, always: true)
        await world.press(.mentions)
        #expect(work.hasMore)
        let old = await world.server.gate("my-mentions?cursor=c1")
        let press = work.showOlder()
        #expect(await until { await old.arrived.raised > 0 })
        #expect(await world.connect())
        await press.value
        #expect(!work.hasMore && !work.loadingMore && !work.moreFailed && world.shows(.mentions) == true)
        await old.release.raise()
    }

    /// Older rows are as old as the rest, and go with it.
    @Test(arguments: [ReconnectList.mentions, .saved]) func aFailedOlderPageWithoutAConnectionTakesTheRows(
        list: ReconnectList
    ) async throws {
        let world = await ReconnectWorld.showing(list)
        let more = list.answer.replacingOccurrences(of: #""nextCursor":null"#, with: #""nextCursor":"c1""#)
        await world.server.unstub()
        await world.server.stub("cursor=c1", OutboxServer.offline, "{}", always: true)
        await world.server.stub(list.request, 200, more, always: true)
        await world.press(list)
        await world.disconnect()
        #expect(world.shows(list) == true)
        if list == .saved {
            await world.directory.savedMessagesList?.loadMore()
        } else {
            await world.directory.tasks?.myWork.showOlder().value
        }
        #expect(world.shows(list) == nil && world.hasFailed(list))
    }

    /// The card shows the row as long as its own read has brought nothing. It keeps it when the list goes: the reader may be
    /// writing in it.
    @Test func anOpenTaskStaysWhenItsListGoes() async throws {
        let world = await ReconnectWorld.showing(.tasks)
        let tasks = try #require(world.directory.tasks)
        let route = TaskRoute(projectKey: "BE", taskKey: "BE-1")
        tasks.show(route, in: UUID(), window: UUID())
        #expect(tasks.item(route)?.title == "secret")
        await world.answer(.tasks, 500)
        #expect(await world.connect())
        #expect(await until { world.shows(.tasks) == nil && world.hasFailed(.tasks) })
        #expect(tasks.item(route)?.title == "secret")
    }

    /// As many pages are read again as there were, with one that was on its way. What is typed stays.
    @Test func aConnectReadsTheSamePagesOfASearch() async throws {
        let world = await ReconnectWorld.showing(.search)
        let search = try #require(world.directory.search)
        let second = ReconnectList.search.answer.replacingOccurrences(of: "c10000000001", with: "c10000000002")
        func next(_ answer: String, _ cursor: String) -> String {
            answer.replacingOccurrences(of: #""nextCursor":null"#, with: #""nextCursor":"\#(cursor)""#)
        }
        await world.server.unstub()
        await world.server.stub("cursor=c1", 200, next(second, "c2"), always: true)
        await world.server.stub("/team/search", 200, next(ReconnectList.search.answer, "c1"), always: true)
        await search.retry()?.value
        let held = await world.server.gate("cursor=c1")
        let more = search.loadMore()
        #expect(await until { await held.arrived.raised > 0 })
        search.text = "another"
        #expect(await world.connect())
        #expect(await until { search.hits?.count == 2 && !search.loading })
        #expect(search.nextCursor == "c2" && search.text == "another" && search.query == "secret" && !search.loadingMore)
        await held.release.raise()
        await more?.value
        #expect(search.hits?.count == 2)
    }

    /// Without a connection an older page that fails takes the rest along.
    @Test func aFailedPageOfASearchWithoutAConnectionTakesTheHits() async throws {
        let world = await ReconnectWorld.showing(.search)
        let search = try #require(world.directory.search)
        await world.server.unstub()
        await world.server.stub("cursor=c1", OutboxServer.offline, "{}", always: true)
        await world.server.stub(
            "/team/search", 200,
            ReconnectList.search.answer.replacingOccurrences(of: #""nextCursor":null"#, with: #""nextCursor":"c1""#), always: true)
        await search.retry()?.value
        await search.loadMore()?.value
        #expect(search.hits?.count == 1 && search.moreFailed)
        await world.disconnect()
        await search.loadMore()?.value
        #expect(search.hits == nil && search.loadFailure != nil && !search.moreFailed)
    }

    /// Nothing was searched for, so a connect asks for nothing.
    @Test func aConnectStartsNoSearch() async {
        let world = await ReconnectWorld.showing(.tasks)
        world.directory.search?.text = "half a word"
        #expect(await world.connect())
        #expect(await until { world.realtime.state == .connected })
        #expect(await world.reads(.search) == 0)
        #expect(await world.reads(.authors) == 0)
        #expect(world.directory.search?.text == "half a word")
    }
}
