import Foundation
import Testing

@testable import AppCore

private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-00000000000a"
private let linus = "00000000-0000-4000-8000-00000000000b"
private let margaret = "00000000-0000-4000-8000-00000000000c"
private let stranger = "00000000-0000-4000-8000-00000000000d"
private let general = "0190f5c4-0000-7000-8000-0000000000c1"
private let direct = "0190f5c4-0000-7000-8000-0000000000d1"
private let root = "0190f5c4-0000-7000-9000-000000000001"

/// One project with #general, and a direct message with Grace.
private actor Site {
    var isListed = true
    var isArchived = false
    var isReadable = true
    var peerIsActive = true
    var people = [grace: "Grace", linus: "Linus", margaret: "Margaret", ada: "Ada"]
    /// `afterSeq` reads wait for it.
    var gate: Flag?
    private(set) var asked: [String] = []

    func set(listed: Bool? = nil, archived: Bool? = nil, readable: Bool? = nil, peerActive: Bool? = nil) {
        isListed = listed ?? isListed
        isArchived = archived ?? isArchived
        isReadable = readable ?? isReadable
        peerIsActive = peerActive ?? peerIsActive
    }
    func hold(_ gate: Flag?) { self.gate = gate }
    func forgetPeople() { people = [:] }

    func answer(_ path: String, _ body: String) async -> (Int, String) {
        asked.append(path)
        let counts = #""lastReadSeq":"1","unreadCount":0,"mentionCount":0"#
        if path.hasSuffix("/projects") {
            return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
        }
        if path.hasSuffix("/projects/BE/channels") {
            let archivedAt = isArchived ? #""2026-12-20T10:00:00.000Z""# : "null"
            return (200, isListed ? #"[{"id":"\#(general)","name":"general","description":"","type":"PUBLIC","archivedAt":\#(archivedAt),\#(counts)}]"# : "[]")
        }
        if path.hasSuffix("/direct-messages") {
            return (200, #"[{"channelId":"\#(direct)","peer":{"userId":"\#(grace)","name":"Grace","active":\#(peerIsActive)},\#(counts)}]"#)
        }
        if path.hasSuffix("/presence") { return (200, #"{"onlineUserIds":[]}"#) }
        if path.hasSuffix("/members") {
            let members = people.map { #"{"userId":"\#($0.key)","name":"\#($0.value)","role":"MEMBER","canRemove":false}"# }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[\#(members.joined(separator: ","))]}"#)
        }
        if path.contains("/messages") {
            if path.contains("afterSeq"), let gate { await gate.untilRaised() }
            guard isReadable else { return (404, #"{"statusCode":404,"code":"channel.not_found","message":"no"}"#) }
            if path.contains("afterSeq") { return (200, #"{"messages":[],"hasMore":false}"#) }
            return (200, #"{"messages":[\#(message(1, by: grace))],"hasMore":false}"#)
        }
        return (200, "[]")
    }
}

private func message(_ seq: Int, by author: String, in channel: String = general) -> String {
    let id = String(format: "0190f5c4-0000-7000-9000-%012d", seq)
    return #"{"id":"\#(id)","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(author)","clientMsgId":"\#(id)","body":"hi","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
}

/// What the directory hands to the socket. Each packet waits until it is let go, if they are held.
@MainActor
private final class Wire {
    private(set) var written: [String] = []
    private(set) var tries = 0
    var works = true
    var gate: Flag?

    func send(_ channelID: String, _ isWanted: @MainActor () -> Bool) async -> Bool {
        tries += 1
        await gate?.untilRaised()
        guard works, isWanted() else { return false }
        written.append(channelID)
        return true
    }
}

@MainActor
private struct App {
    let site = Site()
    let clock = ManualClock()
    let directory: ChannelDirectory
    let store: RealtimeStore
    let window = UUID()
    let screen: MessageFeed.ReadingScreen

    init(connector: any WebSocketConnector = FakeConnector([]), socketClock: any SocketClock = TestSocketClock.neverSilent) async {
        let site = site
        let transport = ScriptedTransport { path, _, body in await site.answer(path, body) }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        directory = ChannelDirectory(client: client(transport, tokens), clock: clock)
        store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: connector,
            clock: socketClock, currentUserID: { ada }, token: { "a1" }, refreshToken: {})
        screen = .init(window: window)
        await directory.load(workspace: "team")
    }

    /// Connected, with [channel] on the screen and its people known.
    static func open(_ channel: String = general) async -> App {
        let app = await App()
        await app.store.connect()
        await app.show(channel)
        return app
    }

    func show(_ channel: String = general) async {
        let feed = feed(channel)
        await feed.beginVisit(unread: nil, on: screen)
        #expect(await until { !feed.names.isEmpty })
    }

    func feed(_ channel: String = general) -> MessageFeed { directory.feed(for: channel, authorID: ada)! }

    func event(_ name: String, _ argument: String) -> SocketEvent { SocketEvent(payload: #"["\#(name)",\#(argument)]"#)! }

    /// As it comes from the socket: at once, and then in the queue.
    func hear(_ event: SocketEvent) async {
        store.arrived(event)
        await store.handle(event)
    }

    func types(_ userID: String, in channel: String = general) {
        store.arrived(event("typing", #"{"channelId":"\#(channel)","userId":"\#(userID)"}"#))
    }

    func line(_ channel: String = general) -> [String] { feed(channel).typists.map(\.name) }

    func wire() -> Wire {
        let wire = Wire()
        directory.typingSender = { channel in { await wire.send(channel, $0) } }
        return wire
    }

    func thread(in channel: String = general) throws -> ThreadComposer {
        let feed = feed(channel)
        feed.unsent.openComposer(of: root, in: feed)
        return try #require(feed.threadComposers[root])
    }

    /// The person adds a letter in the field.
    func press(_ channel: String = general, thread: ThreadComposer? = nil) {
        let feed = feed(channel)
        directory.take((thread?.draft ?? feed.draft) + "a", in: feed, thread: thread, editing: nil)
    }
}

/// Work that is due on the main actor is through.
@MainActor private func settle() async { for _ in 0..<20 { await Task.yield() } }

// MARK: - what the others do

@MainActor
struct TypingLineTests {
    @Test func theLineShowsWhoTypes() async {
        let app = await App.open()
        #expect(app.line() == [])
        app.types(grace)
        #expect(app.line() == ["Grace"])
        app.types(linus)
        #expect(app.line() == ["Grace", "Linus"])
    }

    @Test func aTypistExpiresAfterFiveSeconds() async {
        let app = await App.open()
        app.types(grace)
        app.clock.advance(by: .seconds(2))
        app.types(linus)
        app.clock.advance(by: .milliseconds(2_999))
        await settle()
        #expect(app.line() == ["Grace", "Linus"])
        app.clock.advance(by: .milliseconds(1))
        #expect(await until { app.line() == ["Linus"] })
        #expect(await until { app.clock.waiting > 0 })
        app.clock.advance(by: .seconds(2))
        #expect(await until { app.line() == [] })
    }

    @Test func aRepeatExtendsAndKeepsThePlace() async {
        let app = await App.open()
        app.types(grace)
        app.types(linus)
        app.clock.advance(by: .seconds(3))
        app.types(grace)
        app.clock.advance(by: .seconds(2))
        #expect(await until { app.line() == ["Grace"] })
        app.types(linus)
        app.types(grace)
        #expect(app.line() == ["Grace", "Linus"])
    }

    @Test func theirMessageRemovesThemAtOnce() async {
        let app = await App.open()
        app.types(grace)
        app.types(linus)
        app.store.arrived(app.event("message:new", #"{"message":\#(message(2, by: grace.uppercased()))}"#))
        #expect(app.line() == ["Linus"])
        app.store.arrived(app.event("message:new", #"{"message":\#(message(2, by: linus, in: direct))}"#))
        #expect(app.line() == ["Linus"])
        // As on the web: what comes after the message counts again.
        app.types(grace)
        #expect(app.line() == ["Linus", "Grace"])
    }

    @Test func theReaderIsNeverShown() async {
        let app = await App.open()
        app.types(ada)
        app.types(ada.uppercased())
        #expect(app.line() == [])
    }

    @Test func idsAreComparedLowercased() async {
        let app = await App.open()
        app.types(grace.uppercased(), in: general.uppercased())
        #expect(app.line() == ["Grace"])
        app.types(grace)
        #expect(app.line() == ["Grace"])
    }

    @Test func anUnknownPersonGetsNoLine() async {
        let app = await App.open()
        let asked = await app.site.asked.count
        app.types(stranger)
        #expect(app.line() == [])
        app.types(grace)
        #expect(app.line() == ["Grace"])
        await quiet(rounds: 10)
        #expect(await app.site.asked.count == asked)
    }

    @Test func aNameThatComesLaterIsShown() async {
        let app = await App()
        await app.store.connect()
        await app.site.forgetPeople()
        let feed = app.feed(direct)
        await feed.beginVisit(unread: nil, on: app.screen)
        app.types(linus, in: direct)
        #expect(app.line(direct) == [])
        feed.updateConversationRoster([], names: [linus: "Linus"])
        #expect(app.line(direct) == ["Linus"])
    }

    @Test func anotherChannelOrWorkspaceIsIgnored() async {
        let app = await App.open()
        app.types(grace, in: direct)
        app.types(grace, in: "0190f5c4-0000-7000-8000-0000000000ff")
        app.store.arrived(app.event("typing", #"{"channelId":"\#(general)"}"#))
        app.store.arrived(app.event("typing", "null"))
        #expect(app.line() == [])
        #expect(app.line(direct) == [])
    }

    @Test func aTypingEventDoesNotWaitBehindACatchUp() async {
        let socket = acceptingSocket()
        let app = await App(connector: FakeConnector([socket]))
        await app.show()
        let gate = Flag()
        await app.site.hold(gate)
        await app.store.start()
        #expect(await until { app.store.state == .syncing })
        await socket.push(#"42["typing",{"channelId":"\#(general)","userId":"\#(grace)"}]"#)
        await socket.push(#"42["typing",{"channelId":"\#(general)","userId":"\#(linus)"}]"#)
        #expect(await until { app.line() == ["Grace", "Linus"] })
        await socket.push(#"42["message:new",{"message":\#(message(2, by: grace))}]"#)
        #expect(await until { app.line() == ["Linus"] })
        #expect(app.store.state == .syncing)
        await gate.raise()
        // The queue comes to the same events later: they bring nobody back.
        #expect(await until { app.feed().messages.last?.seq == 2 })
        #expect(app.line() == ["Linus"])
        await app.store.stop()
    }

    @Test func disconnectClearsTheLine() async {
        let app = await App.open()
        let hooks = app.store.socketHooks()
        app.types(grace)
        #expect(app.line() == ["Grace"])
        await hooks.lost()
        #expect(app.line() == [])
        // Of the old run, still on its way.
        app.types(grace)
        #expect(app.line() == [])
        await app.store.connect()
        #expect(app.line() == [])
        app.types(grace)
        #expect(app.line() == ["Grace"])
        // The network changed.
        await app.store.start()
        app.types(grace)
        await app.store.reconnect()
        #expect(app.line() == [])
        await app.store.stop()
    }

    @Test func backgroundAndSignOutClearTheLine() async {
        let app = await App.open()
        app.types(grace)
        #expect(app.line() == ["Grace"])
        await app.store.stop()
        #expect(app.line() == [])
        await app.store.connect()
        let pauses = app.clock.waiting
        app.types(grace)
        #expect(app.line() == ["Grace"])
        #expect(await until { app.clock.waiting == pauses + 1 })
        let (feed, hooks) = (app.feed(), app.store.socketHooks())
        app.directory.reset()
        #expect(feed.typists == [])
        await app.store.reset()
        await hooks.arrived(app.event("typing", #"{"channelId":"\#(general)","userId":"\#(grace)"}"#))
        #expect(feed.typists == [])
        #expect(await until { app.clock.waiting == 0 })
    }

    /// The hook of a socket from before a sign-out says nothing to the next account, which is connected.
    @Test func anEventOfTheSocketBeforeASignOutIsDropped() async {
        let app = await App.open()
        let hooks = app.store.socketHooks()
        await app.store.reset()
        await app.store.connect()
        await hooks.arrived(app.event("typing", #"{"channelId":"\#(general)","userId":"\#(grace)"}"#))
        #expect(app.line() == [])
    }

    @Test func aClosedChannelShowsNothingAndNoOldLineComesBack() async {
        let app = await App.open()
        let feed = app.feed()
        app.types(grace)
        #expect(app.line() == ["Grace"])
        await app.site.set(readable: false)
        feed.noteRefused()
        #expect(feed.isClosed)
        #expect(app.line() == [])
        app.types(linus)
        await app.site.set(readable: true)
        #expect(await feed.retryOpen())
        #expect(!feed.isClosed)
        #expect(app.line() == [])
        app.types(grace)
        #expect(app.line() == ["Grace"])
    }

    @Test func aRemovedChannelShowsNothing() async {
        let app = await App.open()
        let old = app.feed()
        app.types(grace)
        #expect(app.line() == ["Grace"])
        app.directory.forget(channels: [general])
        #expect(old.typists == [])
        let new = app.feed()
        await new.beginVisit(unread: nil, on: app.screen)
        app.types(grace)
        #expect(new.typists == [])
    }

    @Test func aChannelThatWentFromTheListsComesBackWithoutTheLine() async {
        let app = await App.open()
        app.types(grace)
        #expect(app.line() == ["Grace"])
        await app.site.set(listed: false)
        await app.directory.load(workspace: "team")
        #expect(!app.feed().canSend)
        #expect(app.line() == [])
        app.types(linus)
        await app.site.set(listed: true)
        await app.directory.load(workspace: "team")
        #expect(app.feed().canSend)
        #expect(app.line() == [])
    }

    @Test func nothingInAnArchivedChannel() async {
        let app = await App.open()
        app.types(grace)
        #expect(app.line() == ["Grace"])
        await app.site.set(archived: true)
        await app.directory.load(workspace: "team")
        #expect(app.line() == [])
        app.types(linus)
        await app.site.set(archived: false)
        await app.directory.load(workspace: "team")
        #expect(!app.line().contains("Linus"))
    }

    @Test func leavingClearsTheLine() async {
        let app = await App.open()
        let (feed, other) = (app.feed(), MessageFeed.ReadingScreen(window: UUID()))
        await feed.beginVisit(unread: nil, on: other)
        app.types(grace)
        #expect(app.line() == ["Grace"])
        feed.endVisit(on: other)
        #expect(app.line() == ["Grace"])
        feed.endVisit(on: app.screen)
        #expect(app.line() == [])
    }

    @Test func nothingIsHeardWhileNobodyLooks() async {
        let app = await App.open()
        app.feed().endVisit(on: app.screen)
        app.types(grace)
        await app.show()
        #expect(app.line() == [])
    }

    @Test func aThreadOverTheFeedKeepsTheLine() async {
        let app = await App.open()
        let feed = app.feed()
        app.types(grace)
        feed.endVisit(leaving: false, on: app.screen)
        app.types(linus)
        #expect(await feed.returnToVisit(unread: nil, on: app.screen))
        #expect(app.line() == ["Grace", "Linus"])
        // Another tab, from the thread.
        feed.endVisit(leaving: false, on: app.screen)
        feed.leftUnderThread(in: app.window)
        #expect(app.line() == [])
    }

    // MARK: the words

    @Test func threeTypistsReadAsTwoNamesAndOneOther() {
        #expect(TypingLine([]) == nil)
        #expect(TypingLine(["Ann"]) == .one("Ann"))
        #expect(TypingLine(["Ann", "Bob"]) == .two("Ann", "Bob"))
        #expect(TypingLine(["Ann", "Bob", "Cid"]) == .many("Ann", "Bob", others: 1))
        #expect(TypingLine(["Ann", "Bob", "Cid", "Dan", "Eve"]) == .many("Ann", "Bob", others: 3))
    }

    @Test func aPersonIsSpokenOncePerTenSeconds() async {
        let app = await App.open()
        let feed = app.feed()
        var before = feed.typists
        /// What a window that draws the line says after a change.
        func spoken() -> [String] {
            defer { before = feed.typists }
            return feed.typistsToSpeak(after: before)
        }
        app.types(grace)
        let old = before
        #expect(spoken() == ["Grace"])
        // The other window.
        #expect(feed.typistsToSpeak(after: old) == [])
        app.clock.advance(by: .seconds(4))
        app.types(linus)
        #expect(spoken() == ["Linus"])
        // Gone and back within the ten seconds.
        app.clock.advance(by: .seconds(1))
        #expect(await until { app.line() == ["Linus"] })
        #expect(spoken() == [])
        app.types(grace)
        #expect(spoken() == [])
        app.clock.advance(by: .seconds(5))
        #expect(await until { app.line() == [] })
        #expect(spoken() == [])
        app.types(grace)
        #expect(spoken() == ["Grace"])
        // Ten seconds later, but nobody is new.
        for _ in 0..<4 {
            app.clock.advance(by: .seconds(3))
            app.types(grace)
        }
        #expect(spoken() == [])
        await settle()
    }

    // MARK: random orders

    /// The reference keeps no state: it goes through all that happened.
    private enum Step { case types(String), writes(String), clears }

    private func expected(_ history: [(at: Int, step: Step)], now: Int) -> [String] {
        var since: [(id: String, until: Int)] = []
        for (at, step) in history {
            since.removeAll { $0.until <= at }
            switch step {
            case .types(let id):
                if let index = since.firstIndex(where: { $0.id == id }) { since[index].until = at + 5_000 } else {
                    since.append((id, at + 5_000))
                }
            case .writes(let id): since.removeAll { $0.id == id }
            case .clears: since = []
            }
        }
        return since.filter { $0.until > now }.map(\.id)
    }

    @Test(arguments: UInt64(0)..<40) func randomOrdersOfTheLine(seed: UInt64) async {
        var random = SeededRandom(mixing: seed &+ 986)
        let app = await App.open()
        let feed = app.feed()
        let names = [grace: "Grace", linus: "Linus", margaret: "Margaret"]
        var history: [(at: Int, step: Step)] = []
        var (now, isHeard) = (0, true)
        for step in 0..<60 {
            let id = names.keys.sorted().randomElement(using: &random)!
            switch Int.random(in: 0..<16, using: &random) {
            case 0..<6:
                app.types(id)
                if isHeard { history.append((now, .types(id))) }
            case 6..<8:
                app.store.arrived(app.event("message:new", #"{"message":\#(message(2, by: id))}"#))
                if isHeard { history.append((now, .writes(id))) }
            case 8..<13:
                let pause = [1, 999, 1_000, 2_000, 4_999, 5_000].randomElement(using: &random)!
                now += pause
                app.clock.advance(by: .milliseconds(pause))
            case 13:
                await app.store.socketHooks().lost()
                history.append((now, .clears))
                if Bool.random(using: &random) {
                    app.store.apply(.reconnecting)
                    app.store.apply(.connected)
                    isHeard = true
                } else {
                    isHeard = false
                }
            case 14:
                feed.endVisit(on: app.screen)
                history.append((now, .clears))
                await feed.beginVisit(unread: nil, on: app.screen)
            default:
                if !isHeard { app.store.apply(.connected) }
                isHeard = true
            }
            let line = expected(history, now: now).compactMap { names[$0] }
            guard await until({ app.line() == line }) else {
                Issue.record("seed \(seed), step \(step): \(app.line()), not \(line)")
                return
            }
            // The next pause is of the clock before it is moved on.
            await settle()
            #expect(app.line() == line, "seed \(seed), step \(step), later")
        }
        app.store.apply(.stopped)
    }
}

// MARK: - what the phone tells

@MainActor
struct TypingSenderTests {
    @Test func typingGoesOutAtMostOncePerInterval() async {
        let app = await App.open()
        let wire = app.wire()
        app.press()
        app.press()
        #expect(await until { wire.written == [general] })
        app.clock.advance(by: .milliseconds(2_999))
        app.press()
        await settle()
        #expect(wire.tries == 1)
        app.clock.advance(by: .milliseconds(1))
        // Not by itself: only while the person types.
        await settle()
        #expect(wire.tries == 1)
        app.press()
        #expect(await until { wire.written == [general, general] })
    }

    @Test func aFailedEmitDoesNotStartTheInterval() async {
        let app = await App.open()
        let wire = app.wire()
        wire.works = false
        app.press()
        #expect(await until { wire.tries == 1 })
        await settle()
        wire.works = true
        await settle()
        #expect(wire.tries == 1)
        app.press()
        #expect(await until { wire.written == [general] })
    }

    @Test func aDeletionOrABlankDraftSendsNothing() async {
        let app = await App.open()
        let (wire, feed) = (app.wire(), app.feed())
        feed.draft = "hello"
        for text in ["hell", "jell", "", " ", " \n "] { app.directory.take(text, in: feed, editing: nil) }
        await settle()
        #expect(wire.tries == 0)
        #expect(feed.draft == " \n ")
        app.directory.take(" \n x", in: feed, editing: nil)
        #expect(await until { wire.tries == 1 })
    }

    @Test func aSendResetsTheThrottle() async throws {
        let app = await App.open()
        let wire = app.wire()
        app.press()
        #expect(await until { wire.written.count == 1 })
        guard case .queued = app.directory.sendDraft(of: app.feed()) else { return #expect(Bool(false)) }
        app.press()
        #expect(await until { wire.written.count == 2 })
        let thread = try app.thread()
        app.press(thread: thread)
        await settle()
        #expect(wire.tries == 2)
        guard case .queued = app.directory.sendReply(of: thread, in: app.feed()) else { return #expect(Bool(false)) }
        app.press(thread: thread)
        #expect(await until { wire.written.count == 3 })
    }

    @Test func theThreadFieldSharesTheChannelsThrottle() async throws {
        let app = await App.open()
        let wire = app.wire()
        let thread = try app.thread()
        app.press(thread: thread)
        #expect(await until { wire.written == [general] })
        #expect(thread.draft == "a")
        #expect(app.feed().draft == "")
        app.press()
        await settle()
        #expect(wire.tries == 1)
        // Another channel has its own.
        app.press(direct)
        #expect(await until { wire.written == [general, direct] })
    }

    @Test func anEditDoesNotSendTyping() async throws {
        let app = await App.open()
        let (wire, feed) = (app.wire(), app.feed())
        let own = FeedMessage(
            id: root, clientMsgId: root, seq: 1, authorId: ada, body: "hi", createdAt: .now, version: 2)
        feed.replace(own)
        feed.changes.beginEdit(own.id)
        let token = try #require(feed.changes.edit?.token)
        app.directory.take("hi there", in: feed, editing: token)
        #expect(feed.composerText == "hi there")
        // The field still speaks for the draft, then for the edit that ended.
        app.directory.take("hi there you", in: feed, editing: nil)
        feed.changes.cancelEdit()
        app.directory.take("hi there you all", in: feed, editing: token)
        await settle()
        #expect(wire.tries == 0)
        #expect(feed.draft == "")
    }

    @Test func textSetByTheAppIsNotTyping() async {
        let app = await App.open()
        let (wire, feed) = (app.wire(), app.feed())
        feed.draft = "restored"
        // The field of another window, or this one, reports the text it was given.
        app.directory.take("restored", in: feed, editing: nil)
        feed.setComposerText("restored @Grace ", editing: nil)
        feed.recordMentionPick(label: "Grace", userId: grace)
        _ = feed.format(.bold, selection: nil, editing: nil)
        await settle()
        #expect(wire.tries == 0)
    }

    @Test func nothingInAnArchivedLostOrClosedChannel() async {
        let app = await App.open()
        let (wire, feed) = (app.wire(), app.feed())
        await app.site.set(archived: true)
        await app.directory.load(workspace: "team")
        app.press()
        await settle()
        #expect(wire.tries == 0)
        await app.site.set(listed: false, archived: false)
        await app.directory.load(workspace: "team")
        app.press()
        await settle()
        #expect(wire.tries == 0)
        await app.site.set(listed: true, readable: false)
        await app.directory.load(workspace: "team")
        feed.noteRefused()
        app.press()
        await settle()
        #expect(wire.tries == 0)
        await app.site.set(readable: true)
        #expect(await feed.retryOpen())
        app.press()
        #expect(await until { wire.written == [general] })
        app.directory.forget(channels: [general])
        app.directory.take("more and more text", in: feed, editing: nil)
        app.press()
        await settle()
        #expect(wire.tries == 1)
    }

    @Test func nothingToAPersonWhoLeft() async {
        let app = await App.open(direct)
        let wire = app.wire()
        app.press(direct)
        #expect(await until { wire.written == [direct] })
        await app.site.set(peerActive: false)
        await app.directory.load(workspace: "team")
        app.clock.advance(by: .seconds(3))
        app.press(direct)
        await settle()
        #expect(wire.tries == 1)
    }

    /// Between the key and the packet: it does not go, also if all is well again by then.
    @Test(arguments: ["send", "closed", "reopened", "archived", "removed", "signed out", "newer"])
    func aPacketThatWaitsIsDropped(by change: String) async {
        let app = await App.open()
        let (wire, feed, gate) = (app.wire(), app.feed(), Flag())
        wire.gate = gate
        app.press()
        #expect(await until { wire.tries == 1 })
        switch change {
        case "send": _ = app.directory.sendDraft(of: feed)
        case "closed":
            await app.site.set(readable: false)
            feed.noteRefused()
        case "reopened":
            feed.noteRefused()
            #expect(await feed.retryOpen())
        case "archived":
            await app.site.set(archived: true)
            await app.directory.load(workspace: "team")
        case "removed": app.directory.forget(channels: [general])
        case "signed out": app.directory.reset()
        default:
            app.clock.advance(by: .seconds(3))
            app.press()
            #expect(await until { wire.tries == 2 })
        }
        await gate.raise()
        await quiet(rounds: 10)
        #expect(wire.written == (change == "newer" ? [general] : []))
    }

    /// Cleared, or an edit opened, between the key and the packet; in a thread too.
    @Test(arguments: ["cleared", "blank", "edit", "thread cleared", "thread edit"])
    func aPacketAsksAboutTheFieldItCameFrom(change: String) async throws {
        let app = await App.open()
        let (wire, feed, gate) = (app.wire(), app.feed(), Flag())
        let own = FeedMessage(
            id: root, clientMsgId: root, seq: 1, authorId: ada, body: "hi", createdAt: .now, version: 2)
        feed.replace(own)
        let thread = change.hasPrefix("thread") ? try app.thread() : nil
        wire.gate = gate
        app.press(thread: thread)
        #expect(await until { wire.tries == 1 })
        switch change {
        case "cleared": app.directory.take("", in: feed, editing: nil)
        case "blank": app.directory.take(" ", in: feed, editing: nil)
        case "edit": feed.changes.beginEdit(own.id)
        case "thread cleared": app.directory.take("", in: feed, thread: thread, editing: nil)
        // An edit in the channel is another field's: the reply is still being written.
        default: feed.changes.beginEdit(own.id)
        }
        await gate.raise()
        await quiet(rounds: 10)
        #expect(wire.written == (change == "thread edit" ? [general] : []))
        // It holds nothing back.
        if change == "thread edit" { return }
        feed.changes.cancelEdit()
        app.press()
        #expect(await until { wire.written == [general] })
    }

    /// The packet waited: the interval begins when it was written.
    @Test func theIntervalCountsFromTheWrite() async {
        let app = await App.open()
        let (wire, gate) = (app.wire(), Flag())
        wire.gate = gate
        app.press()
        #expect(await until { wire.tries == 1 })
        app.clock.advance(by: .milliseconds(2_900))
        await gate.raise()
        #expect(await until { wire.written.count == 1 })
        await settle()
        app.clock.advance(by: .milliseconds(100))
        app.press()
        app.clock.advance(by: .milliseconds(2_899))
        app.press()
        await settle()
        #expect(wire.tries == 1)
        app.clock.advance(by: .milliseconds(1))
        app.press()
        #expect(await until { wire.written.count == 2 })
    }

    /// The connection is another one before the packet has even left the key press.
    @Test func thePacketIsForTheConnectionOfTheKeyPress() async {
        let socket = acceptingSocket()
        let app = await App(connector: FakeConnector([socket]))
        await app.show()
        await app.store.start()
        #expect(await until { app.store.state == .connected })
        app.press()
        app.store.apply(.reconnecting)
        app.store.apply(.connected)
        await quiet(rounds: 10)
        #expect(await socket.sent.filter { $0.hasPrefix("42") } == [])
        app.press()
        #expect(await eventually { await socket.sent.filter { $0.hasPrefix("42") }.count == 1 })
        // Without a connection at the key press nothing is tried, nor held back.
        app.clock.advance(by: .seconds(3))
        app.store.apply(.reconnecting)
        app.press()
        app.store.apply(.connected)
        await quiet(rounds: 10)
        #expect(await socket.sent.filter { $0.hasPrefix("42") }.count == 1)
        app.press()
        #expect(await eventually { await socket.sent.filter { $0.hasPrefix("42") }.count == 2 })
        await app.store.stop()
    }

    /// Over the real socket client, up to the frame.
    @Test func thePacketGoesOverTheConnectionOfNow() async {
        let (first, second) = (acceptingSocket(), acceptingSocket())
        let app = await App(connector: FakeConnector([first, second]))
        await app.show()
        app.press()
        await settle()
        await app.store.start()
        #expect(await until { app.store.state == .connected })
        // Typed before the connection: not kept for it.
        #expect(await first.sent.filter { $0.hasPrefix("42") } == [])
        app.press()
        let frame = #"42["typing",{"channelId":"\#(general)"}]"#
        #expect(await eventually { await first.sent.last == frame })
        await app.store.reconnect()
        // The state may still be the first connection's.
        #expect(await eventually { await !second.sent.isEmpty })
        #expect(await until { app.store.state == .connected })
        await quiet(rounds: 10)
        #expect(await second.sent.filter { $0.hasPrefix("42") } == [])
        await app.store.stop()
        app.clock.advance(by: .seconds(3))
        app.press()
        await quiet(rounds: 10)
        #expect(await first.sent.filter { $0 == frame }.count == 1)
        #expect(await second.sent.filter { $0 == frame } == [])
    }

    /// The last question, right before the packet goes: about the draft, and about the connection of the key press.
    @Test func theLastQuestionStopsThePacket() async throws {
        let socket = acceptingSocket()
        let app = await App(connector: FakeConnector([socket]))
        await app.show()
        await app.store.start()
        #expect(await until { app.store.state == .connected })
        let send = try #require(app.directory.typingSender(general))
        #expect(await send { false } == false)
        let isSent = await send {
            // Another connection by the time of the answer.
            app.store.apply(.reconnecting)
            app.store.apply(.connected)
            return true
        }
        #expect(!isSent)
        #expect(await socket.sent.filter { $0.hasPrefix("42") } == [])
        // Made for the connection before.
        #expect(await send { true } == false)
        let next = try #require(app.directory.typingSender(general))
        #expect(await next { true })
        await app.store.stop()
    }

    @Test(arguments: ["background", "sign-out", "network"])
    func aPacketOfAnEndedConnectionIsNotSent(end: String) async {
        let (first, second) = (acceptingSocket(), acceptingSocket())
        let app = await App(connector: FakeConnector([first, second]))
        await app.show()
        await app.store.start()
        #expect(await until { app.store.state == .connected })
        // The key is pressed, and its packet has not left the main actor.
        app.press()
        switch end {
        case "background":
            await app.store.stop()
            await app.store.start()
        case "sign-out":
            await app.store.reset()
            await app.store.start()
        default: await app.store.reconnect()
        }
        // The state may still be the first connection's.
        #expect(await eventually { await !second.sent.isEmpty })
        #expect(await until { app.store.state == .connected })
        await quiet(rounds: 10)
        #expect(await second.sent.filter { $0.hasPrefix("42") } == [])
        await app.store.stop()
    }

    // MARK: random orders

    /// The reference is the list of all that happened since the last sent message. Results come in any order, also of
    /// tries whose place a newer one took.
    @Test(arguments: UInt64(0)..<200) func randomOrdersOfTheThrottle(seed: UInt64) {
        enum Step {
            case typed(Int, at: Int)
            case written(at: Int)
            case failed(Int)
        }
        var random = SeededRandom(mixing: seed &+ 1_986)
        var throttle = TypingThrottle()
        let start = ContinuousClock.now
        var (now, steps, open, made) = (0, [Step](), Set<Int>(), 0)
        /// The try that waits: the last one, unless it failed or a packet was written after it began.
        func waiting() -> (number: Int, at: Int)? {
            var last: (number: Int, at: Int)?
            for step in steps {
                switch step {
                case .typed(let number, let at): last = (number, at)
                case .written: last = nil
                case .failed(let number): if last?.number == number { last = nil }
                }
            }
            return last
        }
        for step in 0..<80 {
            let label: Comment = "seed \(seed), step \(step)"
            switch Int.random(in: 0..<11, using: &random) {
            case 0..<4:
                let isRecent = steps.contains { if case .written(let at) = $0 { now - at < 3_000 } else { false } }
                let isFree = !isRecent && waiting().map { now - $0.at >= 3_000 } ?? true
                let number = throttle.typed(at: start + .milliseconds(now))
                #expect((number != nil) == isFree, label)
                if let number {
                    steps.append(.typed(number, at: now))
                    open.insert(number)
                    made = number
                }
            case 4..<7: now += [0, 1, 1_499, 2_999, 3_000].randomElement(using: &random)!
            case 7..<10:
                guard let number = open.sorted().randomElement(using: &random) else { continue }
                open.remove(number)
                // Of a message that is sent: it says nothing about the next one.
                let isOld = !steps.contains { if case .typed(number, _) = $0 { true } else { false } }
                if Bool.random(using: &random) {
                    throttle.written(number, at: start + .milliseconds(now))
                    if !isOld { steps.append(.written(at: now)) }
                } else {
                    throttle.failed(number)
                    if !isOld { steps.append(.failed(number)) }
                }
            default:
                throttle.reset()
                steps = []
            }
            for number in 0...made { #expect(throttle.isCurrent(number) == (number == waiting()?.number), label) }
        }
    }
}
