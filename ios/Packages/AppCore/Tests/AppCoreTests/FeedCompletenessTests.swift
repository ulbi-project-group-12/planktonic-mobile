import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"

/// The server's real state of one project channel: the tests compare the feed with this, not with
/// what the client was told.
private actor ChannelServer {
    struct Row: Sendable {
        let seq: Int
        let author: String
        let key: String
        var deleted = false
        var version = 1

        var body: String { deleted ? "" : "v\(version)" }
    }

    private(set) var rows: [Row] = []
    private(set) var pointer = 0
    private(set) var listed = true
    /// What the list adds to the real count.
    private var surplus = 0
    private(set) var asked: [String] = []
    /// Rows left out of every answer, although nobody deleted them.
    private var hidden: Set<Int> = []
    private var failures: [(part: String, left: Int)] = []
    private var holds: [(part: String, reached: Flag, release: Flag, fails: Bool)] = []
    private let limit = 50

    var newest: Int { rows.last?.seq ?? 0 }
    var unread: Int { rows.count { $0.seq > pointer && $0.author != ada } }
    var posts: Int { asked.count { $0.hasPrefix("POST ") && $0.hasSuffix("/messages") } }
    /// Not the question whether the channel is lost (UL-945).
    var pages: Int { asked.count { $0.hasPrefix("GET ") && $0.contains("/messages") && !$0.hasSuffix("?limit=1") } }

    @discardableResult func post(_ count: Int = 1, by author: String = grace) -> Int {
        for _ in 0..<count {
            let seq = newest + 1
            rows.append(Row(seq: seq, author: author, key: "key-\(seq)"))
            ownMoves()
        }
        return newest
    }
    /// An own message is read at once, unless a foreign one before it is still unread (UL-787).
    private func ownMoves() {
        if rows.last?.author == ada, unread == 0 { pointer = newest }
    }
    func delete(_ seq: Int) {
        rows[seq - 1].deleted = true
        rows[seq - 1].version += 1
    }
    func edit(_ seq: Int) {
        if !rows[seq - 1].deleted { rows[seq - 1].version += 1 }
    }
    func hide(_ seq: Int) { hidden.insert(seq) }
    func read(through seq: Int) { pointer = max(pointer, seq) }
    func list(_ listed: Bool) { self.listed = listed }
    /// Marks answer 403.
    private var refusing = false
    func refuseMarks(_ refusing: Bool) { self.refusing = refusing }
    func count(tooHighBy surplus: Int) { self.surplus = surplus }
    /// The next [times] requests whose path contains [part] answer 503.
    func fail(_ part: String, times: Int) { failures.append((part, times)) }
    func heal() { failures = [] }
    /// Takes back the holds nothing asked for.
    func dropHolds() { holds = [] }
    /// The next request whose path contains [part] is answered from the state of now, and the answer
    /// travels until it is released. With [failing] it is a 503.
    func hold(_ part: String, failing: Bool = false) -> (reached: Flag, release: Flag) {
        let flags = (reached: Flag(), release: Flag())
        holds.append((part, flags.reached, flags.release, failing))
        return flags
    }

    func event(_ seq: Int) -> SocketEvent {
        SocketEvent(payload: #"["message:new",{"message":\#(wire(rows[seq - 1]))}]"#)!
    }

    /// The edit or the deletion that row [seq] had last.
    func change(_ seq: Int) -> SocketEvent {
        let row = rows[seq - 1]
        return SocketEvent(
            payload: #"["message:\#(row.deleted ? "deleted" : "updated")",{"message":\#(wire(row))}]"#)!
    }

    private func wire(_ row: Row) -> String {
        #"{"id":"0190f5c4-0000-7000-9000-\#(String(format: "%012d", row.seq))","seq":"\#(row.seq)","channelId":"\#(channel)","authorId":"\#(row.author)","clientMsgId":"\#(row.key)","body":"\#(row.body)","createdAt":"2026-12-10T10:00:00.000Z","version":\#(row.version),"editedAt":null,"deletedAt":\#(row.deleted ? #""2026-12-10T10:05:00.000Z""# : "null"),"deletedByModerator":false}"#
    }

    private func page(_ rows: some Collection<Row>, more: Bool, moreAfter: Bool? = nil) -> String {
        let after = moreAfter.map { #","hasMoreAfter":\#($0)"# } ?? ""
        return #"{"messages":[\#(rows.map(wire).joined(separator: ","))],"hasMore":\#(more)\#(after)}"#
    }

    private func messages(_ path: String) -> String {
        func number(_ name: String) -> Int? {
            path.components(separatedBy: name + "=").dropFirst().first.flatMap { Int($0.prefix { $0.isNumber }) }
        }
        let limit = number("limit") ?? limit
        let rows = rows.filter { !hidden.contains($0.seq) }
        if let after = number("afterSeq") {
            let found = rows.filter { $0.seq > after }
            return page(found.prefix(limit), more: found.count > limit)
        }
        if let around = number("aroundSeq") {
            let (older, newer) = (rows.filter { $0.seq < around }, rows.filter { $0.seq >= around })
            return page(
                older.suffix(limit / 2) + newer.prefix(limit / 2), more: older.count > limit / 2,
                moreAfter: newer.count > limit / 2)
        }
        let found = number("beforeSeq").map { before in rows.filter { $0.seq < before } } ?? rows
        return page(found.suffix(limit), more: found.count > limit)
    }

    private func answer(_ method: String, _ path: String, _ body: String) -> (Int, String) {
        if path.hasSuffix("/projects") {
            return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
        }
        if path.hasSuffix("/projects/BE/channels") {
            guard listed else { return (200, "[]") }
            return (200, #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"\#(pointer)","unreadCount":\#(unread + surplus),"mentionCount":0}]"#)
        }
        if path.hasSuffix("/read") {
            if refusing { return (403, #"{"statusCode":403,"message":"Forbidden"}"#) }
            let seq = body.firstMatch(of: /"seq"\s*:\s*"(\d+)"/).flatMap { Int($0.output.1) } ?? 0
            read(through: min(seq, newest))
            return (200, #"{"channelId":"\#(channel)","lastReadSeq":"\#(pointer)","unreadCount":\#(unread),"mentionCount":0}"#)
        }
        if method == "POST", path.hasSuffix("/messages") {
            guard listed else { return (404, #"{"statusCode":404,"message":"Not found"}"#) }
            let key = body.firstMatch(of: /"clientMsgId"\s*:\s*"([0-9a-f-]+)"/).map { String($0.output.1) } ?? ""
            let row = rows.first { $0.key == key } ?? Row(seq: newest + 1, author: ada, key: key)
            if row.seq > newest {
                rows.append(row)
                ownMoves()
            }
            return (201, wire(row))
        }
        if path.contains("/messages") {
            return listed ? (200, messages(path)) : (404, #"{"statusCode":404,"message":"Not found"}"#)
        }
        if path.hasSuffix("/pins") { return (200, #"{"pins":[]}"#) }
        if path.hasPrefix("/api/workspaces/"), !path.hasSuffix("/members") { return (200, "[]") }
        return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
    }

    func send(_ method: String, _ path: String, _ body: String) async -> (Int, String) {
        asked.append("\(method) \(path)")
        if let index = failures.firstIndex(where: { path.contains($0.part) && $0.left > 0 }) {
            failures[index].left -= 1
            return (503, #"{"statusCode":503,"message":"Unavailable"}"#)
        }
        let answer = answer(method, path, body)
        if let index = holds.firstIndex(where: { path.contains($0.part) }) {
            let hold = holds.remove(at: index)
            await hold.reached.raise()
            // Counted in turns on the main actor, like `quiet()`: a limit in real time ran out before the test's own
            // steps when thousands of orders ran at once. It only keeps a broken test from hanging.
            for _ in 0..<12_000 {
                if await hold.release.raised > 0 { break }
                await quiet(rounds: 1)
            }
            if hold.fails { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
        }
        return answer
    }
}

private struct ServerTransport: ClientTransport {
    let server: ChannelServer

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        var text = ""
        if let body { text = try await String(collecting: body, upTo: 1 << 20) }
        let (status, answer) = await server.send(request.method.rawValue, request.path ?? "", text)
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, answer).utf8)))
    }
}

/// UL-806: a feed keeps what was written, and shows every message the server has.
@MainActor
struct FeedCompletenessTests {
    private let server = ChannelServer()
    private let clock = ManualClock()
    /// The unsent messages of who is signed in.
    private final class SignedIn { var outbox: Outbox? }
    private let signedIn = SignedIn()
    private let api: SessionClient
    private let directory: ChannelDirectory
    private let store: RealtimeStore

    init() {
        let clock = clock
        let signedIn = signedIn
        api = client(
            ServerTransport(server: server),
            InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
        signedIn.outbox = Outbox(client: api.current, accountID: ada, clock: clock)
        directory = ChannelDirectory(client: api, outbox: { signedIn.outbox }, clock: clock)
        store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([]), currentUserID: { ada }, token: { "a1" }, refreshToken: {})
    }

    /// The channel with [count] messages, all read, open on screen.
    private func open(_ count: Int = 3, read: Int? = nil) async -> MessageFeed {
        await server.post(count)
        await server.read(through: read ?? count)
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        await feed.beginVisit(unread: directory.unread(for: channel))
        return feed
    }

    private func seqs(_ feed: MessageFeed) -> [Int] { feed.messages.compactMap(\.seq).map(Int.init) }

    private func arrive(_ seq: Int) async { await store.handle(server.event(seq)) }

    /// Runs the clock on, a second at a time.
    private func pass(seconds: Int) async {
        for _ in 0..<seconds {
            await quiet(rounds: 2)
            clock.advance(by: .seconds(1))
        }
        await quiet(rounds: 4)
    }

    private func pass(upTo seconds: Int, until condition: () async -> Bool) async -> Bool {
        for _ in 0..<seconds {
            if await condition() { return true }
            await pass(seconds: 1)
        }
        return await condition()
    }

    // MARK: 1. the draft and the unsent message

    @Test func aChannelMissingFromOneListKeepsWhatWasWritten() async throws {
        let feed = await open()
        await server.fail("/messages", times: 1)
        let key = try #require(feed.enqueue("not sent"))
        await feed.deliver(key)
        feed.draft = "half a thought"
        feed.recordMentionPick(label: "Grace", userId: grace)

        await server.list(false)
        await directory.load(workspace: "team")
        #expect(directory.openFeed(channel) == nil)
        #expect(directory.feed(for: channel, authorID: ada) === feed)
        #expect(!feed.canSend)
        #expect(feed.send("no way out") == .refused)
        #expect(!feed.prepareRetry(key))
        #expect(await server.posts == 1)
        // Nothing is asked in a channel the server refuses.
        let pages = await server.pages
        await store.connect()
        #expect(store.state == .connected)
        await pass(seconds: 5)
        #expect(await server.pages == pages)

        await server.post()
        await server.list(true)
        await directory.load(workspace: "team")
        #expect(directory.openFeed(channel) === feed)
        #expect(feed.draft == "half a thought")
        #expect(feed.mentionPicks.map(\.userId) == [grace])
        #expect(feed.outbox.map(\.body) == ["not sent"])
        // Posted while the channel was away: no event came here.
        #expect(await eventually { await seqs(feed) == [1, 2, 3, 4] })
        #expect(feed.prepareRetry(key))
        await feed.deliver(key)
        #expect(feed.outbox.isEmpty)
        #expect(await server.rows.last?.key == key)
    }

    /// The first fetch after the return fails, and no count says that the feed is behind.
    @Test func aReturnWhoseFetchFailsIsMadeUpFor() async {
        let feed = await open(3, read: 2)
        await server.list(false)
        await directory.load(workspace: "team")
        await server.post(by: ada)
        await server.list(true)
        await server.fail("afterSeq", times: 2)
        await directory.load(workspace: "team")
        #expect(await pass(upTo: 10) { seqs(feed) == [1, 2, 3, 4] })
    }

    @Test func aMessagePressedJustBeforeTheLossIsNotSent() async throws {
        let feed = await open()
        let key = try #require(feed.enqueue("too late"))
        await server.list(false)
        await directory.load(workspace: "team")
        await feed.deliver(key)
        #expect(feed.outbox.map(\.delivery) == [.failed])
        #expect(await server.posts == 0)
    }

    enum Ending: CaseIterable { case signOut, removed }

    @Test(arguments: Ending.allCases, [false, true])
    func aRealEndDropsWhatWasWritten(ending: Ending, missingFirst: Bool) async throws {
        let feed = await open()
        feed.draft = "secret"
        let key = try #require(feed.enqueue("unsent"))
        if missingFirst {
            await server.list(false)
            await directory.load(workspace: "team")
        }
        switch ending {
        case .signOut:
            signedIn.outbox?.retire()
            signedIn.outbox = nil
            directory.reset()
        case .removed:
            await server.list(false)
            await store.handle(SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(channel)"]}]"#)!)
        }
        #expect(feed.draft.isEmpty)
        #expect(feed.outbox.isEmpty)
        #expect(!feed.canSend)
        await feed.deliver(key)
        #expect(feed.send("again") == .refused)
        #expect(await server.posts == 0)

        if ending == .removed {
            // The screen that is still open asks for a feed again: no way to send there either.
            let next = try #require(directory.feed(for: channel, authorID: ada))
            #expect(next !== feed)
            #expect(!next.canSend)
            #expect(next.draft.isEmpty)
            await server.list(true)
            await directory.load(workspace: "team")
            #expect(next.canSend)
        } else {
            await server.list(true)
            await directory.load(workspace: "team")
            #expect(directory.feed(for: channel, authorID: ada) == nil)
            signedIn.outbox = Outbox(client: api.current, accountID: grace, clock: ManualClock())
            let next = try #require(directory.feed(for: channel, authorID: grace))
            #expect(next !== feed)
            #expect(next.canSend)
            #expect(next.draft.isEmpty && next.outbox.isEmpty)
        }
    }

    private func differs(_ feed: MessageFeed) async -> [Int] {
        let rows = await server.rows
        return feed.messages.compactMap { message in
            guard let seq = message.seq.map(Int.init) else { return nil }
            let row = rows[seq - 1]
            let same = message.version == row.version && message.body == row.body
                && (message.deletedAt != nil) == row.deleted
            return same ? nil : seq
        }
    }

    enum Looking: CaseIterable { case atTheEnd, inAWindow, offScreen }

    /// Edits and deletions made while the channel was away, with no event, also far above the end.
    @Test(arguments: Looking.allCases, [false, true])
    func rowsKeptThroughAnAbsenceAreReadAgain(looking: Looking, fails: Bool) async {
        let feed = await open(200)
        for _ in 0..<2 { await feed.loadOlder() }
        if looking == .inAWindow {
            #expect(await feed.jumpTo(seq: 30))
            await feed.loadOlder()
            #expect(seqs(feed) == Array(1...54))
        }
        if looking == .offScreen { feed.endVisit() }
        let shown = seqs(feed)
        await server.list(false)
        await directory.load(workspace: "team")
        for seq in [shown[0], shown[shown.count / 2], shown[shown.count - 1]] { await server.edit(seq) }
        await server.delete(shown[1])
        await server.list(true)
        if fails { await server.fail("afterSeq", times: 3) }
        await directory.load(workspace: "team")
        if looking == .offScreen {
            await pass(seconds: 5)
            #expect(await differs(feed).count == 4)
            await feed.beginVisit(unread: nil)
        }
        #expect(await pass(upTo: 20) { await differs(feed).isEmpty })
        #expect(seqs(feed) == shown)
        #expect(feed.hasNewer == (looking == .inAWindow))
        // The check of the end may have failed as well and still wait for its turn.
        await pass(seconds: 20)
        let pages = await server.pages
        await pass(seconds: 100)
        #expect(await server.pages == pages)
    }

    /// An older page of a window, read before the absence, arrives after the return, perhaps while the
    /// rows below it are being read again.
    @Test(arguments: [false, true]) func aPageFromBeforeTheAbsenceIsReadAgain(reading: Bool) async {
        let feed = await open(200)
        #expect(await feed.jumpTo(seq: 75))
        #expect(seqs(feed) == Array(50...99))
        let held = await server.hold("beforeSeq")
        let paging = Task { await feed.loadOlder() }
        #expect(await eventually { await held.reached.raised == 1 })
        await server.list(false)
        await directory.load(workspace: "team")
        await server.delete(10)
        await server.list(true)
        let rows = await server.hold("afterSeq=49")
        if !reading { await rows.release.raise() }
        await directory.load(workspace: "team")
        #expect(await eventually { await rows.reached.raised == 1 })
        await held.release.raise()
        await paging.value
        await rows.release.raise()
        #expect(await pass(upTo: 5) { await differs(feed).isEmpty })
        #expect(seqs(feed) == Array(1...99))
        #expect(feed.hasNewer)
    }

    /// The events may go on while the lists miss the channel.
    @Test func anEditAndADeletionReachAFeedThatWaits() async {
        let feed = await open()
        await server.list(false)
        await directory.load(workspace: "team")
        await server.edit(1)
        await server.delete(2)
        for seq in [1, 2] { await store.handle(server.change(seq)) }
        #expect(await differs(feed).isEmpty)
        #expect(!feed.canSend)
    }

    // MARK: 2. a message known from the count alone

    @Test(arguments: [0, 3]) func anUnreadMessageKnownFromTheCountIsFetched(unreadBefore: Int) async {
        let feed = await open(5, read: 5 - unreadBefore)
        await server.post()
        await directory.load(workspace: "team")
        let pages = await server.pages
        #expect(await pass(upTo: 3) { seqs(feed) == Array(1...6) })
        await pass(seconds: 100)
        #expect(await server.pages == pages + 1)
    }

    @Test func theAnswerToAMarkTellsToo() async throws {
        let feed = await open(5, read: 4)
        await server.post()
        try await feed.postReadMark(5)
        #expect(feed.unreadCount == 1)
        #expect(await pass(upTo: 3) { seqs(feed) == Array(1...6) })
    }

    /// The count is known while a window is open or a page is on its way.
    @Test(arguments: [false, true]) func theCheckRunsAfterANavigation(fails: Bool) async {
        let feed = await open(200)
        let held = await server.hold("/messages")
        let returning = Task { await feed.jumpToLatest() }
        #expect(await eventually { await held.reached.raised == 1 })
        // The page was read before 201.
        await server.post()
        await directory.load(workspace: "team")
        await pass(seconds: 5)
        #expect(feed.messages.last?.seq == 200)
        if fails { await server.fail("afterSeq", times: 1) }
        await held.release.raise()
        #expect(await returning.value)
        #expect(await pass(upTo: 6) { feed.messages.last?.seq == 201 })
    }

    @Test func aLiveMessageOnItsWayIsNotFetchedTwice() async {
        let feed = await open()
        let pages = await server.pages
        let seq = await server.post()
        // `mention:new` and the list are ahead of `message:new`.
        directory.applyMention(channelID: channel, seq: Int64(seq))
        await directory.load(workspace: "team")
        await quiet(rounds: 5)
        await arrive(seq)
        #expect(seqs(feed) == [1, 2, 3, 4])
        await pass(seconds: 10)
        #expect(await server.pages == pages)
    }

    enum Fruitless: CaseIterable { case tooHigh, ownNewest, deletedNewest, empty }

    @Test(arguments: Fruitless.allCases) func aCountThatIsTooHighMakesNoLoop(_ kind: Fruitless) async {
        if kind != .empty { await server.post(2) }
        if kind == .ownNewest { await server.post(2, by: ada) }
        if kind == .deletedNewest {
            await server.post()
            await server.delete(3)
        }
        await server.count(tooHighBy: 1)
        let feed = await open(0, read: 2)
        let pages = await server.pages
        await pass(seconds: 300)
        #expect(await server.pages <= pages + 2)
        #expect(!feed.hasNewer)
        // It still hears of the next one that is really missing.
        let missing = await server.post()
        await directory.load(workspace: "team")
        #expect(await pass(upTo: 61) { feed.messages.last?.seq == Int64(missing) })
    }

    @Test func aServerThatFailsIsAskedLessAndLess() async {
        let feed = await open()
        await server.post()
        await directory.load(workspace: "team")
        await server.fail("afterSeq", times: .max)
        let pages = await server.pages
        await pass(seconds: 300)
        let asked = await server.pages - pages
        // After 1, 2, 4, 8, 16, 32 and then every 60 seconds.
        #expect(asked >= 8 && asked <= 11)
        await server.heal()
        #expect(await pass(upTo: 61) { seqs(feed) == [1, 2, 3, 4] })
        let settled = await server.pages
        await pass(seconds: 200)
        #expect(await server.pages == settled)
    }

    /// The same for a catch-up that a failed jump cut off: here the whole catch-up is tried again.
    @Test func aCatchUpThatFailsIsTriedLessAndLess() async {
        let feed = await open(3, read: 2)
        await server.post(by: ada)
        let held = await server.hold("afterSeq")
        let fetching = Task { await feed.catchUp() }
        #expect(await eventually { await held.reached.raised == 1 })
        await server.fail("aroundSeq", times: 1)
        #expect(await feed.jump(to: 2) == .failed)
        await server.fail("afterSeq", times: .max)
        await held.release.raise()
        _ = await fetching.value
        let pages = await server.pages
        await pass(seconds: 400)
        let asked = await server.pages - pages
        #expect(asked >= 10 && asked <= 13)
        await server.heal()
        #expect(await pass(upTo: 61) { seqs(feed) == [1, 2, 3, 4] })
    }

    /// The reader's own 4 leaves the count short of a position past the end; the rows still tell.
    @Test func aCountAboveWhatTheRowsCanHoldIsFetched() async {
        await server.post(3)
        await server.post(by: ada)
        let feed = await open(1, read: 2)
        await server.post()
        await directory.load(workspace: "team")
        #expect(feed.unreadCount == 3)
        #expect(await pass(upTo: 3) { seqs(feed) == Array(1...6) })
    }

    /// Nothing is unread: 4 was read on another device, and its event never came here.
    @Test func aMessageReadElsewhereIsFetched() async {
        let feed = await open()
        await server.read(through: server.post())
        await directory.load(workspace: "team")
        #expect(feed.unreadCount == 0)
        #expect(await pass(upTo: 3) { seqs(feed) == [1, 2, 3, 4] })
    }

    /// The own message is stored past two of the reader's own from another device, and fetching those
    /// fails. No count tells about them.
    @Test func aHoleLeftByASendIsFilled() async throws {
        let feed = await open()
        await server.post(2, by: ada)
        let key = try #require(feed.enqueue("mine"))
        let create = await server.hold("/messages")
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        await server.fail("/messages", times: 1)
        await create.release.raise()
        await sending.value
        #expect(seqs(feed) == [1, 2, 3, 6])
        #expect(await pass(upTo: 3) { seqs(feed) == Array(1...6) })
    }

    /// The feed stays open while the socket drops and comes back; its own catch-up fails.
    @Test func aReconnectWhoseFetchFailsIsMadeUpFor() async {
        let feed = await open()
        await server.post(2)
        await server.fail("afterSeq", times: 2)
        await store.connect()
        #expect(seqs(feed) == [1, 2, 3])
        #expect(await pass(upTo: 10) { seqs(feed) == [1, 2, 3, 4, 5] })
    }

    /// A window that was rotated closes: of its two screens one had gone before. The other window
    /// still watches the end (UL-942).
    @Test func aRotatedWindowThatClosesCountsAsOne() async {
        let feed = await open()
        let window = UUID()
        let (old, new, other) = (
            MessageFeed.ReadingScreen(window: window), MessageFeed.ReadingScreen(window: window),
            MessageFeed.ReadingScreen(window: UUID()))
        for screen in [old, other, new] { await feed.beginVisit(unread: nil, on: screen) }
        feed.endVisit()
        feed.endVisit(leaving: false, on: old)
        feed.windowClosed(window)
        await server.post()
        await directory.load(workspace: "team")
        #expect(await pass(upTo: 5) { seqs(feed) == [1, 2, 3, 4] })
        // Once that one is closed too, nobody does.
        feed.windowClosed(other.window)
        await server.post()
        await directory.load(workspace: "team")
        await pass(seconds: 5)
        #expect(seqs(feed) == [1, 2, 3, 4])
    }

    @Test func aFeedNobodyLooksAtAsksForNothing() async {
        let feed = await open()
        feed.endVisit()
        let pages = await server.pages
        await server.post()
        await directory.load(workspace: "team")
        await pass(seconds: 30)
        #expect(await server.pages == pages)
    }

    /// Filling a hole is a find, although the last message stays the same: the next loss is found soon.
    @Test func aFilledHoleMakesThePauseShortAgain() async throws {
        let feed = await open()
        await server.post(2, by: ada)
        let key = try #require(feed.enqueue("mine"))
        let create = await server.hold("/messages")
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        await server.fail("/messages", times: 5)
        await create.release.raise()
        await sending.value
        #expect(await pass(upTo: 40) { seqs(feed) == Array(1...6) })
        await server.post()
        await directory.load(workspace: "team")
        #expect(await pass(upTo: 3) { seqs(feed) == Array(1...7) })
    }

    /// The unread rows that are not loaded keep a question open; a quiet minute still ends the pause.
    @Test func aQuietMinuteMakesThePauseShortAgain() async {
        let feed = await openBelowUnread(own: 20)
        for _ in 0..<60 {
            await directory.load(workspace: "team")
            await pass(seconds: 2)
        }
        await pass(seconds: 130)
        let newest = await server.post()
        await directory.load(workspace: "team")
        #expect(await pass(upTo: 3) { feed.messages.last?.seq == Int64(newest) })
    }

    enum Beside: CaseIterable { case nothing, tooHigh, pointerMoves, deletion, olderPage }

    /// 101 was never read, so the pointer stays at 100 while the reader writes. Those rows are not
    /// loaded at the end, and a count alone cannot tell them from a lost message.
    private func openBelowUnread(own: Int) async -> MessageFeed {
        await server.post(101)
        await server.read(through: 100)
        await server.post(own, by: ada)
        let feed = await open(100, read: 100)
        #expect(await feed.jumpToLatest())
        #expect(feed.messages.first?.seq == Int64(152 + own))
        return feed
    }

    @Test(arguments: [0, 20], Beside.allCases)
    func aLostMessageIsFoundBelowUnreadOnesNotLoaded(own: Int, beside: Beside) async {
        if beside == .tooHigh { await server.count(tooHighBy: 2) }
        let feed = await openBelowUnread(own: own)
        await pass(seconds: 10)
        let before = await server.pages
        let newest = await server.post()
        switch beside {
        case .nothing, .tooHigh, .olderPage: break
        case .pointerMoves: await server.read(through: newest - 5)
        case .deletion: await server.delete(newest - 3)
        }
        await directory.load(workspace: "team")
        // Older rows explain a part of the count, not the lost message.
        if beside == .olderPage { await feed.loadOlder() }
        #expect(await pass(upTo: 61) { feed.messages.last?.seq == Int64(newest) })
        #expect(await feed.unreadCount == server.unread + (beside == .tooHigh ? 2 : 0))
        // Finding it settles the rest of the count too.
        if beside == .nothing { #expect(await server.pages == before + 1) }
        let pages = await server.pages
        await pass(seconds: 70)
        #expect(await server.pages <= pages + (beside == .nothing ? 0 : 1))
    }

    @Test func olderPagesAskNothingAboutTheEnd() async throws {
        let feed = await openBelowUnread(own: 20)
        await pass(seconds: 10)
        let pages = await server.pages
        await feed.loadOlder()
        // The same counts again, as after a mark: the feed looks at them once more.
        feed.updateReadState(try #require(feed.unreadState))
        await pass(seconds: 100)
        #expect(feed.messages.first?.seq == 122)
        #expect(await server.pages == pages + 1)
    }

    /// Four minutes of live messages, below unread ones and with a count that is too high.
    @Test(arguments: [false, true]) func aBusyChannelIsNotAskedAllTheTime(gap: Bool) async {
        let feed = gap ? await openBelowUnread(own: 20) : await open(60)
        await server.count(tooHighBy: 1)
        let pages = await server.pages
        for message in 0..<48 {
            await arrive(server.post())
            // The list says one too many; without the gap, the next marks put it right again.
            if message.isMultiple(of: 3) { await directory.load(workspace: "team") }
            await pass(seconds: 2)
            if let row = feed.messages.last { feed.noteRow(row, shown: true) }
            await pass(seconds: 3)
        }
        #expect(await feed.messages.last?.seq == Int64(server.newest))
        // At most three a minute; a pause that starts over each time would make it eight.
        #expect(await server.pages - pages <= 12)
    }

    /// Nothing is lost: the pages bring messages whose events are still on their way.
    @Test func newMessagesInAPageDoNotShortenThePause() async {
        let feed = await openBelowUnread(own: 20)
        let pages = await server.pages
        for _ in 0..<30 {
            await directory.load(workspace: "team")
            let seq = await server.post()
            await pass(seconds: 2)
            await arrive(seq)
        }
        #expect(await feed.messages.last?.seq == Int64(server.newest))
        // After 1, 2, 4, 8, 16 and 32 seconds.
        #expect(await server.pages - pages <= 8)
    }

    /// The same, with an older page that lands between the check and the next look: its rows lower what
    /// is unexplained, and the lost message must not pass for explained with them.
    @Test(arguments: [false, true]) func anOlderPageDoesNotHideALossDuringTheCheck(olderFirst: Bool) async {
        let feed = await openBelowUnread(own: 20)
        let check = await server.hold("afterSeq")
        let older = await server.hold("beforeSeq")
        let paging = Task { await feed.loadOlder() }
        #expect(await pass(upTo: 5) { await check.reached.raised == 1 })
        #expect(await eventually { await older.reached.raised == 1 })
        let newest = await server.post()
        await directory.load(workspace: "team")
        if olderFirst {
            await older.release.raise()
            await paging.value
            await check.release.raise()
        } else {
            await check.release.raise()
            await quiet()
            await older.release.raise()
            await paging.value
        }
        #expect(await pass(upTo: 10) { feed.messages.last?.seq == Int64(newest) })
        #expect(feed.messages.first?.seq == 122)
    }

    enum Doubt: CaseIterable { case pointer, position, hole, failedJump, countElsewhere }

    /// The unread rows that are not loaded are settled. Whatever else says that a message is missing
    /// is asked about, although no more is unexplained than before.
    @Test(arguments: Doubt.allCases) func anotherDoubtIsAskedAbout(_ doubt: Doubt) async throws {
        let feed = await openBelowUnread(own: 20)
        await pass(seconds: 10)
        switch doubt {
        case .pointer:
            await server.post()
            await server.read(through: 150)
            feed.updateReadState(ChannelUnread(lastReadSeq: 150, unreadCount: await server.unread, mentionCount: 0))
        case .position:
            feed.noteProvenEnd(Int64(await server.post(by: ada)))
            feed.updateReadState(try #require(feed.unreadState))
        case .hole:
            await server.post(2, by: ada)
            let key = try #require(feed.enqueue("mine"))
            let create = await server.hold("/messages")
            let sending = Task { await feed.deliver(key) }
            #expect(await eventually { await create.reached.raised == 1 })
            await server.fail("/messages", times: 1)
            await create.release.raise()
            await sending.value
        case .failedJump:
            await server.post(by: ada)
            let held = await server.hold("afterSeq")
            let fetching = Task { await feed.catchUp() }
            #expect(await eventually { await held.reached.raised == 1 })
            await server.fail("aroundSeq", times: 1)
            #expect(await feed.jump(to: 2) == .failed)
            await held.release.raise()
            _ = await fetching.value
        case .countElsewhere:
            await feed.loadOlder()
            await server.post()
            await directory.applyRead(channelID: channel, lastReadSeq: 100, unreadCount: server.unread, mentionCount: 0)
        }
        let newest = await server.newest
        #expect(await pass(upTo: 10) { seqs(feed) == Array((seqs(feed).first ?? 0)...newest) })
    }

    /// One lost message is found while the lists count another one, lost after the page was read.
    @Test func aLossDuringTheCheckIsFoundToo() async {
        let feed = await openBelowUnread(own: 20)
        await pass(seconds: 10)
        await server.post()
        await directory.load(workspace: "team")
        let held = await server.hold("afterSeq")
        #expect(await pass(upTo: 20) { await held.reached.raised == 1 })
        let newest = await server.post()
        await directory.load(workspace: "team")
        await held.release.raise()
        #expect(await pass(upTo: 61) { feed.messages.last?.seq == Int64(newest) })
    }

    /// The reader taps a pin while the check or a reconnect is fetching, and the jump fails: the old
    /// rows stay, and the late answer was dropped.
    @Test(arguments: [false, true]) func aFailedJumpDoesNotHideALostMessage(reconnect: Bool) async {
        let feed = await open(5, read: 4)
        // The reader's own, from another device: no count tells.
        await server.post(by: reconnect ? ada : grace)
        let held = await server.hold("afterSeq")
        let fetching = Task {
            if reconnect { await store.connect() } else { await directory.load(workspace: "team") }
        }
        #expect(await pass(upTo: 3) { await held.reached.raised == 1 })
        await server.fail("aroundSeq", times: 1)
        #expect(await feed.jump(to: 2) == .failed)
        await held.release.raise()
        await fetching.value
        #expect(await pass(upTo: 10) { seqs(feed) == Array(1...6) })
    }

    /// SwiftUI cancels the task of a screen that is gone, and may still start it.
    @Test func aVisitCancelledBeforeItStartsDoesNotCount() async {
        let feed = await open()
        feed.endVisit()
        feed.endVisit()
        let late = Task { await feed.beginVisit(unread: nil) }
        late.cancel()
        await late.value
        let pages = await server.pages
        await server.post()
        await directory.load(workspace: "team")
        await pass(seconds: 30)
        #expect(await server.pages == pages)
    }

    // MARK: 3. a drop in the middle of a navigation

    enum Navigation: CaseIterable { case window, forwardPage, latest }

    /// The page was read before the drop, 101 was posted during it, and the answer comes after the
    /// reconnect. No count tells: 101 is the reader's own, from another device.
    @Test(arguments: Navigation.allCases) func aPageFromBeforeTheDropIsNotTheLiveEnd(_ kind: Navigation) async {
        let feed = await open(100, read: 99)
        #expect(await feed.jumpTo(seq: kind == .forwardPage ? 60 : 30))
        #expect(feed.hasNewer)
        let held = await server.hold("/messages")
        let navigating = Task {
            switch kind {
            case .window: await feed.jumpTo(seq: 95)
            case .forwardPage: await feed.loadNewer()
            case .latest: await feed.jumpToLatest()
            }
        }
        #expect(await eventually { await held.reached.raised == 1 })
        await server.post(by: ada)
        await store.connect()
        await held.release.raise()
        _ = await navigating.value
        #expect(feed.hasNewer || feed.messages.last?.seq == 101)
        #expect(await eventually { await MainActor.run { feed.messages.last?.seq == 101 && !feed.hasNewer } })
    }

    /// A page of the old window is still on its way when the next window opens.
    @Test func aPageOfTheOldWindowDoesNotEndTheNewOne() async {
        let feed = await open(200)
        #expect(await feed.jumpTo(seq: 160))
        let window = await server.hold("aroundSeq=40")
        let jumping = Task { await feed.jumpTo(seq: 40) }
        #expect(await eventually { await window.reached.raised == 1 })
        let page = await server.hold("afterSeq")
        let paging = Task { await feed.loadNewer() }
        #expect(await eventually { await page.reached.raised == 1 })
        await window.release.raise()
        #expect(await jumping.value)
        await page.release.raise()
        await paging.value
        #expect(seqs(feed) == Array(15...64))
        #expect(feed.hasNewer)
    }

    /// More than a page was posted while the newest one was on its way.
    @Test(arguments: [120, 260]) func backToTheEndGoesOnPastOnePage(posted: Int) async {
        let feed = await open(200)
        #expect(await feed.jumpTo(seq: 30))
        let held = await server.hold("/messages")
        let returning = Task { await feed.jumpToLatest() }
        #expect(await eventually { await held.reached.raised == 1 })
        await arrive(server.post(posted))
        await held.release.raise()
        #expect(await returning.value)
        if posted > 250 {
            // Five pages at a time; the reader is offered the rest.
            #expect(feed.messages.last?.seq == 450)
            #expect(feed.hasNewer && feed.newerFailed && !feed.loadingNewer)
            await feed.loadNewer()
        }
        #expect(feed.messages.last?.seq == Int64(200 + posted))
        #expect(!feed.hasNewer && !feed.newerFailed)
    }

    // MARK: 4. following at the end

    /// Row reports and the jump come in either order, depending on when SwiftUI lays the rows out.
    @Test(arguments: [false, true]) func afterAJumpToTheEndTheFeedFollows(lastRowKept: Bool) async throws {
        let feed = await open(100)
        var arrivals = FeedArrivals()
        func changed() -> Bool {
            arrivals.newestChanged(
                to: feed.messages.last?.seq, baseline: feed.arrivalBaseline, follows: feed.followsEnd)
        }
        #expect(!changed())
        if lastRowKept {
            feed.noteRow(try #require(feed.messages.last), shown: true)
        } else {
            #expect(await feed.jumpTo(seq: 30))
            #expect(!changed())
            #expect(!feed.followsEnd)
        }
        #expect(await feed.jumpTo(seq: 90))
        #expect(!feed.hasNewer)
        let last = try #require(feed.messages.last)
        if !lastRowKept {
            feed.noteRow(last, shown: false)
            #expect(!feed.followsEnd)
            feed.noteRow(last, shown: true)
        }
        #expect(!changed())
        for _ in 0..<2 {
            await arrive(server.post())
            #expect(changed())
            // A new row reports "not shown" first, before the scroll brings it in.
            feed.noteRow(try #require(feed.messages.last), shown: false)
        }
        #expect(arrivals.unseen == 0)

        // The reader goes up: the next one is counted.
        let newest = try #require(feed.messages.last)
        feed.noteRow(newest, shown: true)
        feed.noteRow(newest, shown: false)
        await arrive(server.post())
        #expect(!changed())
        #expect(arrivals.unseen == 1)
    }

    @Test func aForwardPageIsNotFollowed() async throws {
        let feed = await open(200)
        #expect(await feed.jumpTo(seq: 100))
        var arrivals = FeedArrivals()
        _ = arrivals.newestChanged(to: feed.messages.last?.seq, baseline: feed.arrivalBaseline, follows: feed.followsEnd)
        feed.noteRow(try #require(feed.messages.last), shown: true)
        #expect(feed.followsEnd)
        await feed.loadNewer()
        #expect(feed.messages.last?.seq == 174)
        let scrolls = arrivals.newestChanged(
            to: feed.messages.last?.seq, baseline: feed.arrivalBaseline, follows: feed.followsEnd)
        #expect(!scrolls)
        #expect(arrivals.unseen == 0)
        #expect(!feed.followsEnd)
    }

    @Test func anArrivalDrawnTogetherWithAJumpIsCounted() {
        var arrivals = FeedArrivals()
        func changed(_ seq: Int64, _ baseline: FeedArrivals.Baseline) -> Bool {
            arrivals.newestChanged(to: seq, baseline: baseline, follows: true)
        }
        #expect(!changed(100, .init(token: 0, seq: nil)))
        #expect(!changed(61, .init(token: 1, seq: 60)))
        #expect(arrivals.unseen == 1)
        #expect(changed(62, .init(token: 1, seq: 60)))
        #expect(arrivals.unseen == 0)
    }

    // MARK: 5. sending from a history window

    /// A forward page of the window may be on its way at that moment.
    @Test(arguments: [false, true]) func sendingFromAWindowReachesTheEnd(paging: Bool) async throws {
        let feed = await open(200)
        #expect(await feed.jumpTo(seq: 30))
        let forward = await server.hold("afterSeq=")
        let page = Task { if paging { await feed.loadNewer() } }
        if paging { #expect(await eventually { await forward.reached.raised == 1 }) } else { await forward.release.raise() }

        let key = try #require(feed.enqueue("mine"))
        let create = await server.hold("/messages")
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        // The newest page is read with the own message, and the foreign one is posted just after.
        let latest = await server.hold("/messages")
        await create.release.raise()
        #expect(await eventually { await latest.reached.raised == 1 })
        await arrive(server.post())
        await latest.release.raise()
        await sending.value
        #expect(feed.messages.last?.seq == 202)
        #expect(!feed.hasNewer)
        #expect(feed.newBelowCount == 0)
        #expect(feed.followsEnd)
        await forward.release.raise()
        await page.value
        #expect(seqs(feed) == Array(152...202))
    }

    /// The foreign message cannot be fetched: the feed must not claim to be at the end.
    @Test func sendingFromAWindowSaysWhenTheEndWasNotReached() async throws {
        let feed = await open(200)
        #expect(await feed.jumpTo(seq: 30))
        let key = try #require(feed.enqueue("mine"))
        let create = await server.hold("/messages")
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        let latest = await server.hold("/messages")
        await create.release.raise()
        #expect(await eventually { await latest.reached.raised == 1 })
        await arrive(server.post())
        await server.fail("afterSeq", times: 1)
        await latest.release.raise()
        await sending.value
        #expect(feed.messages.last?.seq == 201)
        #expect(feed.hasNewer)
        #expect(feed.newerFailed)
        await feed.loadNewer()
        #expect(feed.messages.last?.seq == 202)
        #expect(!feed.hasNewer)
    }

    // MARK: 4. an open place in the history after a reconnect (UL-831)

    /// The channel with 200 messages, open at 50...99.
    private func openWindow() async -> MessageFeed {
        let feed = await open(200)
        #expect(await feed.jumpTo(seq: 75))
        #expect(seqs(feed) == Array(50...99) && feed.hasNewer)
        return feed
    }

    /// How often the rows of that window were asked for again.
    private func rereads() async -> Int { await server.asked.count { $0.contains("afterSeq=49") } }

    @Test func aWindowIsReadAgainAfterAReconnect() async {
        let feed = await openWindow()
        for row in feed.messages[10...14] { feed.noteRow(row, shown: true) }
        await pass(seconds: 3)
        let (jumps, baseline, visible) = (feed.jumpToken, feed.arrivalBaseline, feed.visibleSeqs)
        let (read, divider, pointer) = (feed.lastReadSeq, feed.firstUnreadSeq, await server.pointer)
        store.apply(.reconnecting)
        await server.edit(60)
        await server.delete(70)
        await server.hide(80)
        let pages = await server.pages

        await store.connect()

        #expect(await eventually { await differs(feed).isEmpty })
        #expect(feed.messages.first { $0.seq == 60 }?.body == "v2")
        #expect(feed.messages.first { $0.seq == 70 }?.deletedAt != nil)
        // Missing from the answer is not deleted.
        #expect(seqs(feed) == Array(50...99))
        #expect(feed.messages.first { $0.seq == 80 }?.deletedAt == nil)
        // Nothing moves the reader, and nothing is read for them.
        #expect(feed.jumpToken == jumps && feed.arrivalBaseline == baseline && feed.visibleSeqs == visible)
        #expect(!feed.followsEnd && feed.hasNewer && feed.newBelowCount == 0)
        await pass(seconds: 100)
        #expect(await server.pages == pages + 1)
        #expect(feed.lastReadSeq == read && feed.firstUnreadSeq == divider)
        #expect(await server.pointer == pointer)

        await feed.loadOlder()
        await feed.loadNewer()
        #expect(seqs(feed) == Array(1...149))
        #expect(await feed.jumpToLatest())
        #expect(feed.messages.last?.seq == 200 && !feed.hasNewer)
    }

    /// The reader paged down to the live end and went back up: the catch-up reads the newest page only.
    @Test func olderRowsAboveTheLiveEndAreReadAgainToo() async {
        let feed = await open(120)
        await feed.loadOlder()
        #expect(seqs(feed) == Array(21...120) && !feed.hasNewer)
        store.apply(.reconnecting)
        await server.edit(30)
        await server.delete(40)
        let pages = await server.pages
        await store.connect()
        #expect(await eventually { await differs(feed).isEmpty })
        #expect(seqs(feed) == Array(21...120))
        await pass(seconds: 100)
        // What follows the last row, the newest page, and the rows above it.
        #expect(await server.pages == pages + 3)
    }

    @Test func aWindowPageFromBeforeTheReconnectIsReadAgain() async {
        let feed = await open(200)
        #expect(await feed.jumpTo(seq: 150))
        store.apply(.reconnecting)
        let held = await server.hold("aroundSeq=75")
        let jumping = Task { await feed.jumpTo(seq: 75) }
        #expect(await eventually { await held.reached.raised == 1 })
        await server.edit(60)
        await server.delete(70)
        await store.connect()
        await held.release.raise()
        #expect(await jumping.value)
        #expect(await eventually { await differs(feed).isEmpty })
        #expect(seqs(feed) == Array(50...99) && feed.hasNewer)
    }

    @Test func aFailedRereadIsTriedLessAndLess() async {
        let feed = await openWindow()
        store.apply(.reconnecting)
        await server.delete(70)
        await server.fail("afterSeq=49", times: 4)
        await store.connect()
        var asked: [Int] = []
        for second in 0..<20 {
            await quiet(rounds: 6)
            while await rereads() > asked.count { asked.append(second) }
            clock.advance(by: .seconds(1))
        }
        #expect(asked == [0, 1, 3, 7, 15])
        #expect(await differs(feed).isEmpty)
    }

    /// Another try of the same connection's catch-up does not ask for the window once more.
    @Test func aRepeatedCatchUpReadsTheWindowOnce() async {
        let feed = await openWindow()
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([acceptingSocket()]),
            clock: TestSocketClock(
                wait: { _ in try await Task.sleep(for: .milliseconds(1)) },
                silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0.5 }),
            currentUserID: { ada }, token: { "a1" }, refreshToken: {})
        await server.delete(70)
        await server.fail("/projects", times: 3)
        await store.start()
        #expect(await eventually { await store.state == .connected })
        #expect(await eventually { await differs(feed).isEmpty })
        await quiet()
        #expect(await rereads() == 1)
        await store.stop()
    }

    enum RereadEnd: CaseIterable { case drop, background, leave, otherWindow, removed, signOut }

    private func end(_ kind: RereadEnd, _ feed: MessageFeed) async {
        switch kind {
        case .drop: store.apply(.reconnecting)
        case .background: await store.stop()
        case .leave: feed.endVisit()
        case .otherWindow: #expect(await feed.jumpTo(seq: 150))
        case .removed: directory.forget(channels: [channel])
        case .signOut:
            await store.reset()
            directory.reset()
        }
    }

    @Test(arguments: RereadEnd.allCases) func aRereadThatWaitsEnds(with kind: RereadEnd) async {
        let feed = await openWindow()
        await server.delete(70)
        await server.fail("afterSeq=49", times: 100)
        await store.connect()
        #expect(await eventually { clock.waiting == 1 })
        await end(kind, feed)
        #expect(await eventually { clock.waiting == 0 })
        // A page that comes in without the socket does not start it again.
        if kind == .drop { await feed.loadOlder() }
        await pass(seconds: 70)
        #expect(await rereads() == 1)
    }

    /// The answer was given before the end, and comes after it.
    @Test(arguments: [RereadEnd.drop, .background, .leave, .removed, .signOut])
    func anAnswerAfterTheEndIsDropped(kind: RereadEnd) async {
        let feed = await openWindow()
        await server.delete(70)
        let held = await server.hold("afterSeq=49")
        await store.connect()
        #expect(await eventually { await held.reached.raised == 1 })
        await end(kind, feed)
        await held.release.raise()
        await quiet()
        #expect(await differs(feed) == [70])
        #expect(await rereads() == 1)
        guard kind == .drop else { return }
        // The next connection asks anew.
        await store.connect()
        #expect(await eventually { await differs(feed).isEmpty })
        #expect(await rereads() == 2)
    }

    /// The lists miss the channel while its rows are read again, and name it before the socket is back.
    @Test func aFeedThatIsNotListedLearnsOfTheDropToo() async {
        let feed = await openWindow()
        await server.delete(70)
        let held = await server.hold("afterSeq=49")
        await store.connect()
        #expect(await eventually { await held.reached.raised == 1 })
        await server.list(false)
        await directory.load(workspace: "team")
        #expect(!feed.canSend)

        store.apply(.reconnecting)
        await held.release.raise()
        await quiet()
        #expect(await differs(feed) == [70])

        await server.list(true)
        await directory.load(workspace: "team")
        #expect(feed.canSend)
        await pass(seconds: 70)
        #expect(await rereads() == 1)
        await store.connect()
        #expect(await eventually { await differs(feed).isEmpty })
        #expect(await rereads() == 2)
    }

    @Test func aFeedThatIsNotListedLearnsOfTheConnectionToo() async {
        let feed = await openWindow()
        store.apply(.reconnecting)
        await server.delete(70)
        await server.list(false)
        await store.connect()
        #expect(!feed.canSend)
        #expect(await rereads() == 0)

        await server.list(true)
        await directory.load(workspace: "team")
        #expect(await eventually { await differs(feed).isEmpty })
        #expect(await rereads() == 1)
    }

    @Test func aFeedOpenedWithoutTheSocketWaitsForItToo() async {
        store.apply(.reconnecting)
        let feed = await open(120)
        await feed.loadOlder()
        #expect(seqs(feed) == Array(21...120))
        await server.list(false)
        await directory.load(workspace: "team")
        await server.list(true)
        await directory.load(workspace: "team")
        #expect(feed.canSend)
        await pass(seconds: 70)
        #expect(await server.asked.count { $0.contains("afterSeq=20") } == 0)
        await store.connect()
        #expect(await eventually { await server.asked.count { $0.contains("afterSeq=20") } == 1 })
    }

    private func rightReads() async -> Int { await server.asked.count { $0.hasSuffix("/team/channels/\(channel)") } }

    /// Its turn came behind slow events, when that socket was gone already.
    @Test(arguments: [RereadEnd.drop, .background]) func aLateConnectWithoutItsSocketAsksNothing(kind: RereadEnd) async {
        let feed = await openWindow()
        await server.delete(70)
        let before = await rightReads()
        store.apply(.connected)
        await end(kind, feed)
        // The lists were asked for with the connect itself (UL-1121), and after them the right to moderate, the last of
        // it. The rest waits for its turn.
        #expect(await eventually { await rightReads() == before + 1 })
        let (asked, state) = (await server.asked.count, store.state)
        await store.connected()
        await pass(seconds: 3)
        #expect(await server.asked.count == asked)
        #expect(store.state == state)
        await store.connect()
        #expect(await eventually { await differs(feed).isEmpty })
    }

    /// The re-read holds up neither the connection nor its events, and does not undo them.
    @Test func liveEventsGoBesideAReread() async {
        let feed = await openWindow()
        await server.edit(60)
        let held = await server.hold("afterSeq=49")
        await store.connect()
        #expect(await eventually { await held.reached.raised == 1 })
        await server.edit(60)
        await server.delete(61)
        for seq in [60, 61] { await store.handle(server.change(seq)) }
        #expect(await differs(feed).isEmpty)
        await held.release.raise()
        await quiet()
        #expect(await differs(feed).isEmpty)
        #expect(await rereads() == 1)
    }

    // MARK: 6. what comes while a jump is on its way (UL-891)

    /// Starts a jump whose answer is read now and stays on its way until it is released.
    private func startJump(
        _ feed: MessageFeed, to seq: Int64, failing: Bool = false
    ) async -> (outcome: Task<MessageFeed.JumpOutcome, Never>, release: Flag) {
        let held = await server.hold("aroundSeq=\(seq)&", failing: failing)
        let jumping = Task { await feed.jump(to: seq) }
        #expect(await eventually { await held.reached.raised == 1 })
        return (jumping, held.release)
    }

    /// The page of the jump was read before the edit of 80 and the deletion of 81, both shown here.
    @Test func aChangeOfAShownRowSurvivesAJump() async {
        let feed = await openWindow()
        let jump = await startJump(feed, to: 90)
        await server.edit(80)
        await server.delete(81)
        for seq in [80, 81] { await store.handle(server.change(seq)) }
        await jump.release.raise()
        #expect(await jump.outcome.value == .opened)
        #expect(seqs(feed) == Array(65...114))
        #expect(feed.messages.first { $0.seq == 80 }?.body == "v2")
        #expect(feed.messages.first { $0.seq == 81 }?.deletedAt != nil)
        #expect(await differs(feed).isEmpty)
    }

    /// The same when the newest page takes the place of rows it does not join.
    @Test(arguments: [false, true]) func aChangeOfAShownRowSurvivesTheNewestPage(deleted: Bool) async throws {
        let feed = await open()
        await server.post(60, by: ada)
        let key = try #require(feed.enqueue("mine"))
        let create = await server.hold("/messages")
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        await server.fail("/messages", times: 1)
        await create.release.raise()
        await sending.value
        #expect(seqs(feed) == [1, 2, 3, 64])
        let held = await server.hold("/messages")
        let returning = Task { await feed.jumpToLatest() }
        #expect(await eventually { await held.reached.raised == 1 })
        if deleted { await server.delete(64) } else { await server.edit(64) }
        await store.handle(server.change(64))
        await held.release.raise()
        #expect(await returning.value)
        #expect(seqs(feed) == Array(15...64))
        #expect(await differs(feed).isEmpty)
    }

    /// The count was one too high, and is right by the time the answer comes: the same number now
    /// stands for a message lost after the page was read.
    @Test func anAnswerDoesNotSettleWhatTheListsSaidLater() async {
        let feed = await open()
        await server.count(tooHighBy: 1)
        await directory.load(workspace: "team")
        let held = await server.hold("afterSeq")
        #expect(await pass(upTo: 3) { await held.reached.raised == 1 })
        await server.post()
        await server.count(tooHighBy: 0)
        await directory.load(workspace: "team")
        await held.release.raise()
        #expect(await pass(upTo: 10) { seqs(feed) == [1, 2, 3, 4] })
        let pages = await server.pages
        await pass(seconds: 130)
        #expect(await server.pages == pages)
    }

    /// Lists that load again during every check do not make it ask without a pause.
    @Test func listsLoadedDuringEveryCheckMakeNoLoop() async {
        let feed = await open()
        await server.count(tooHighBy: 1)
        await directory.load(workspace: "team")
        let pages = await server.pages
        for _ in 0..<8 {
            let held = await server.hold("afterSeq")
            #expect(await pass(upTo: 61) { await held.reached.raised == 1 })
            await directory.load(workspace: "team")
            await held.release.raise()
            await quiet(rounds: 6)
        }
        // 1, 2, 4, 8, 16, 32, 60 and 60 seconds: the next one is a minute away.
        #expect(await server.pages == pages + 8)
        await pass(seconds: 50)
        #expect(await server.pages == pages + 8)
        #expect(seqs(feed) == [1, 2, 3])
    }

    enum Interruption: CaseIterable { case reconnect, gap, ownMessage, returnToTheLists }

    /// None of these is the reader's own newer navigation. What each of them brings is in the feed
    /// once the reader is back at the end.
    @Test(arguments: Interruption.allCases, [false, true])
    func aJumpIsNotCancelledByTheFeedsOwnLoads(_ kind: Interruption, fails: Bool) async throws {
        // 200 stays unread, so the reader's own two from another device do not move the pointer: no
        // count tells about them.
        let feed = await open(200, read: 199)
        await server.post(2, by: ada)
        let key = kind == .ownMessage ? try #require(feed.enqueue("mine")) : nil
        let create = await server.hold("/messages")
        let sending = Task { if let key { await feed.deliver(key) } }
        if key != nil { #expect(await eventually { await create.reached.raised == 1 }) } else { await drop(create) }
        let jump = await startJump(feed, to: 75, failing: fails)
        await server.edit(60)
        switch kind {
        case .reconnect:
            store.apply(.reconnecting)
            await store.connect()
        case .gap:
            await store.handle(server.change(60))
            await arrive(server.post())
        case .ownMessage:
            await store.handle(server.change(60))
            await create.release.raise()
            await sending.value
        case .returnToTheLists:
            await server.list(false)
            await directory.load(workspace: "team")
            await server.list(true)
            await directory.load(workspace: "team")
        }
        await quiet()
        let pages = await server.pages
        await jump.release.raise()
        #expect(await jump.outcome.value == (fails ? .failed : .opened))
        if fails {
            // The old rows stay, and what the jump put off is made up for.
            let newest = await server.newest
            #expect(await pass(upTo: 5) { feed.messages.last?.seq == Int64(newest) && !feed.hasNewer })
        } else {
            #expect(feed.jumpSeq == 75)
            await pass(seconds: 5)
            #expect(seqs(feed) == Array(50...99) && feed.hasNewer)
        }
        #expect(await differs(feed).isEmpty)
        #expect(await server.pages <= pages + 3)
        #expect(await feed.jumpToLatest())
        #expect(await seqs(feed).suffix(50) == Array((server.newest - 49)...server.newest))
        await pass(seconds: 5)
        let settled = await server.pages
        await pass(seconds: 130)
        #expect(await server.pages == settled)
    }

    /// Nothing asked for this answer: takes the hold back.
    private func drop(_ held: (reached: Flag, release: Flag)) async {
        await held.release.raise()
        _ = await server.send("GET", "/messages", "")
    }

    /// The first page of the visit is a window: a saved message or a notification opened the channel.
    @Test(arguments: [false, true]) func aReconnectDoesNotCancelTheOpeningJump(fails: Bool) async {
        await server.post(200)
        await server.read(through: 200)
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        let held = await server.hold("aroundSeq=75", failing: fails)
        let opening = Task { await feed.beginVisit(unread: directory.unread(for: channel), target: 75) }
        #expect(await eventually { await held.reached.raised == 1 })
        await store.connect()
        await held.release.raise()
        await opening.value
        if fails {
            // The screen says so and offers the same target again.
            #expect(feed.loadFailure != nil && !feed.loadedOnce)
            #expect(await feed.retryOpen())
        }
        #expect(feed.loadFailure == nil)
        #expect(feed.jumpSeq == 75)
        #expect(seqs(feed) == Array(50...99))
    }

    /// Sent from a window and stored only after the reader set out for another one.
    @Test func aMessageSentBeforeAJumpDoesNotCancelIt() async throws {
        let feed = await openWindow()
        let key = try #require(feed.enqueue("mine"))
        let create = await server.hold("/messages")
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        let jump = await startJump(feed, to: 30)
        await create.release.raise()
        await sending.value
        await jump.release.raise()
        #expect(await jump.outcome.value == .opened)
        #expect(feed.jumpSeq == 30 && seqs(feed) == Array(5...54))
        #expect(feed.hasNewer && feed.outbox.isEmpty)
        #expect(await feed.jumpToLatest())
        #expect(feed.messages.last?.clientMsgId == key)
    }

    /// The window ends at the live end: going on from there is the whole catch-up.
    @Test func aJumpThroughAReconnectAsksOnlyForWhatItMisses() async {
        let feed = await open(200)
        let jump = await startJump(feed, to: 190)
        await server.post(by: ada)
        store.apply(.reconnecting)
        await store.connect()
        let pages = await server.pages
        await jump.release.raise()
        #expect(await jump.outcome.value == .opened)
        #expect(await pass(upTo: 5) { feed.messages.last?.seq == 201 && !feed.hasNewer })
        await pass(seconds: 130)
        // What follows the window, and its rows once more.
        #expect(await server.pages == pages + 2)
    }

    enum Origin: CaseIterable { case window, liveEnd, notOpenYet }

    /// Writing after the tap is the newer action: the reader is at the end, with the message.
    @Test(arguments: Origin.allCases) func aMessageWrittenDuringAJumpWinsOverIt(origin: Origin) async throws {
        let feed: MessageFeed
        switch origin {
        case .window: feed = await openWindow()
        case .liveEnd: feed = await open(200)
        case .notOpenYet:
            await server.post(200)
            await server.read(through: 200)
            await directory.load(workspace: "team")
            feed = try #require(directory.feed(for: channel, authorID: ada))
        }
        let jump = await startJump(feed, to: 30)
        let key = try #require(feed.enqueue("mine"))
        await feed.deliver(key)
        await jump.release.raise()
        #expect(await jump.outcome.value == .superseded)
        #expect(feed.messages.last?.clientMsgId == key && !feed.hasNewer && feed.followsEnd)
        #expect(feed.loadedOnce && feed.hasOlder)
        #expect(seqs(feed).suffix(50) == Array(152...201))
    }

    /// The first message was on its way before the jump. Only the second was written after it, and
    /// it is not stored.
    @Test func anEarlierMessageDoesNotActForALaterOne() async throws {
        let feed = await open(200)
        let first = try #require(feed.enqueue("first"))
        let create = await server.hold("/messages")
        let sending = Task { await feed.deliver(first) }
        #expect(await eventually { await create.reached.raised == 1 })
        let jump = await startJump(feed, to: 75)
        _ = try #require(feed.enqueue("second"))
        await server.fail("/messages", times: 1)
        await create.release.raise()
        await sending.value
        #expect(feed.outbox.map(\.body) == ["second"])
        await jump.release.raise()
        #expect(await jump.outcome.value == .opened)
        #expect(feed.jumpSeq == 75 && seqs(feed) == Array(50...99))
    }

    /// The socket comes back during the opening jump, and that jump fails: the channel does not stay
    /// empty, and the target is not lost.
    @Test(arguments: [false, true]) func aFailedOpeningJumpIsRepeatedAfterAReconnect(during: Bool) async {
        await server.post(200)
        await server.read(through: 200)
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([acceptingSocket()]),
            clock: TestSocketClock(
                wait: { _ in try await Task.sleep(for: .milliseconds(20)) },
                silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0.5 }),
            currentUserID: { ada }, token: { "a1" }, refreshToken: {})
        let held = await server.hold("aroundSeq=75", failing: true)
        let opening = Task { await feed.beginVisit(unread: directory.unread(for: channel), target: 75) }
        #expect(await eventually { await held.reached.raised == 1 })
        if during {
            await store.start()
            #expect(await eventually { await store.state == .syncing })
            await quiet()
            #expect(store.state == .syncing && !feed.loadedOnce)
        }
        await held.release.raise()
        await opening.value
        if !during { await store.start() }
        #expect(await eventually { await store.state == .connected })
        #expect(feed.loadedOnce && feed.loadFailure == nil)
        #expect(feed.jumpSeq == 75 && seqs(feed) == Array(50...99))
        await store.stop()
    }

    /// The message took over the opening jump, and the newest page fails: the reconnect opens the end
    /// with the message, not the place the reader has given up.
    @Test func aReconnectDoesNotGoBackToAPlaceGivenUp() async throws {
        await server.post(200)
        await server.read(through: 200)
        await directory.load(workspace: "team")
        let feed = try #require(directory.feed(for: channel, authorID: ada))
        let held = await server.hold("aroundSeq=75")
        let opening = Task { await feed.beginVisit(unread: directory.unread(for: channel), target: 75) }
        #expect(await eventually { await held.reached.raised == 1 })
        let key = try #require(feed.enqueue("mine"))
        let create = await server.hold("/messages")
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        await server.fail("/messages", times: 1)
        await create.release.raise()
        await sending.value
        await held.release.raise()
        await opening.value
        #expect(!feed.loadedOnce && feed.loadFailure != nil)
        await store.connect()
        #expect(feed.loadedOnce && feed.jumpSeq == nil && !feed.hasNewer)
        #expect(feed.messages.last?.clientMsgId == key)
    }

    /// A socket whose catch-up is tried again after 20 ms.
    private func quickStore() -> RealtimeStore {
        RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([acceptingSocket()]),
            clock: TestSocketClock(
                wait: { _ in try await Task.sleep(for: .milliseconds(20)) },
                silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0.5 }),
            currentUserID: { ada }, token: { "a1" }, refreshToken: {})
    }

    /// Opens the channel at 201, posted just after its page was read; the request for it fails once
    /// it is released.
    private func openAtAMissingTarget() async throws -> (feed: MessageFeed, opening: Task<Void, Never>, release: Flag) {
        await server.post(200)
        await server.read(through: 200)
        await directory.load(workspace: "team")
        let feed = try #require(directory.feed(for: channel, authorID: ada))
        let window = await server.hold("aroundSeq=201")
        let opening = Task { await feed.beginVisit(unread: directory.unread(for: channel), target: 201) }
        #expect(await eventually { await window.reached.raised == 1 })
        await arrive(server.post())
        let look = await server.hold("afterSeq=200", failing: true)
        await window.release.raise()
        #expect(await eventually { await look.reached.raised == 1 })
        #expect(feed.loadedOnce && feed.hasNewer)
        return (feed, opening, look.release)
    }

    /// The opening jump has a page but not its target yet: the connection is not complete before
    /// that, and a failure is made up for.
    @Test(arguments: [false, true]) func anOpeningWithoutItsTargetIsRepeated(during: Bool) async throws {
        let (feed, opening, release) = try await openAtAMissingTarget()
        let store = quickStore()
        if during {
            await store.start()
            #expect(await eventually { await store.state == .syncing })
            await quiet()
            #expect(store.state == .syncing)
        }
        await release.raise()
        await opening.value
        if !during {
            #expect(feed.loadFailure == .unavailable)
            await store.start()
        }
        #expect(await eventually { await store.state == .connected })
        #expect(feed.jumpSeq == 201 && feed.loadFailure == nil)
        #expect(feed.messages.last?.seq == 201 && !feed.hasNewer)
        await store.stop()
    }

    /// The repeats fail as well, one of them perhaps by the reader's own "Try again" while the socket
    /// comes back: it goes on until the target is there.
    @Test(arguments: [false, true]) func anOpeningIsRepeatedUntilItSucceeds(retrying: Bool) async throws {
        let (feed, opening, release) = try await openAtAMissingTarget()
        await release.raise()
        await opening.value
        // The reader has seen the newest row there is, and stays at it.
        feed.noteRow(try #require(feed.messages.last), shown: true)
        let store = quickStore()
        let held = await server.hold("aroundSeq=201", failing: true)
        let retry = Task { if retrying { _ = await feed.retryOpen() } }
        if retrying { #expect(await eventually { await held.reached.raised == 1 }) }
        await store.start()
        #expect(await eventually { await held.reached.raised == 1 })
        await quiet()
        #expect(store.state == .syncing)
        await server.fail("aroundSeq=201", times: 2)
        await held.release.raise()
        await retry.value
        #expect(await eventually { await store.state == .connected })
        #expect(feed.jumpSeq == 201 && feed.loadFailure == nil)
        #expect(feed.messages.last?.seq == 201 && !feed.hasNewer)
        await store.stop()
    }

    enum MovedOn: CaseIterable { case failedPin, paged, left, leftDuringARetry, scrolledUp, readOlder }

    /// The reader is somewhere else by then, or gone: a reconnect does not take them back.
    @Test(arguments: MovedOn.allCases) func aReconnectLeavesAReaderWhoMovedOn(_ kind: MovedOn) async throws {
        let (feed, opening, release) = try await openAtAMissingTarget()
        await release.raise()
        await opening.value
        switch kind {
        case .failedPin:
            #expect(await feed.retryOpen())
            #expect(await feed.jump(to: 75) == .opened)
            await server.fail("aroundSeq", times: 1)
            #expect(await feed.jump(to: 120) == .failed)
        case .paged:
            await server.post(100)
            await feed.loadNewer()
            #expect(feed.hasNewer)
        case .left: feed.endVisit()
        case .leftDuringARetry:
            let held = await server.hold("aroundSeq=201", failing: true)
            let retry = Task { await feed.retryOpen() }
            #expect(await eventually { await held.reached.raised == 1 })
            feed.endVisit()
            await held.release.raise()
            #expect(await !retry.value)
        case .scrolledUp, .readOlder:
            let newest = try #require(feed.messages.last)
            feed.noteRow(newest, shown: true)
            feed.noteRow(newest, shown: false)
            if kind == .readOlder { await feed.loadOlder() }
        }
        let (token, rows) = (feed.jumpToken, seqs(feed))
        await store.connect()
        #expect(store.state == .connected)
        #expect(feed.jumpToken == token && seqs(feed) == rows)
    }

    /// The message is stored and its event comes, but the answer to the send is lost.
    @Test func aMessageConfirmedByItsEventWinsOverAJumpToo() async throws {
        let feed = await open(200)
        let jump = await startJump(feed, to: 75)
        let key = try #require(feed.enqueue("mine"))
        let create = await server.hold("/messages", failing: true)
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        await arrive(201)
        #expect(feed.outbox.isEmpty)
        await create.release.raise()
        await sending.value
        await jump.release.raise()
        #expect(await jump.outcome.value == .superseded)
        #expect(feed.messages.last?.clientMsgId == key && !feed.hasNewer && feed.followsEnd)
    }

    /// The jump's request hangs through a reconnect. What came meanwhile waits for it, but not long.
    @Test func aJumpThatHangsFailsAtItsDeadline() async {
        // 200 stays unread, so no count tells about the reader's own 201.
        let feed = await open(200, read: 199)
        let jump = await startJump(feed, to: 75)
        await server.post(by: ada)
        store.apply(.reconnecting)
        await store.connect()
        #expect(store.state == .connected)
        await pass(seconds: 14)
        #expect(feed.messages.last?.seq == 200 && feed.loadFailure == nil)
        await pass(seconds: 1)
        #expect(await eventually { await feed.loadFailure == .offline })
        #expect(await pass(upTo: 3) { feed.messages.last?.seq == 201 })
        // The late answer changes nothing.
        await jump.release.raise()
        #expect(await jump.outcome.value == .failed)
        await quiet()
        #expect(seqs(feed) == Array(151...201) && !feed.hasNewer)
        #expect(await feed.jump(to: 75) == .opened)
    }

    /// Whatever the answer is, it says nothing to a reader who signed out or lost the channel.
    @Test(arguments: Ending.allCases, [false, true])
    func aJumpAnsweredAfterTheEndIsDropped(ending: Ending, fails: Bool) async {
        let feed = await openWindow()
        let jump = await startJump(feed, to: 150, failing: fails)
        switch ending {
        case .signOut: directory.reset()
        case .removed: directory.forget(channels: [channel])
        }
        let asked = await server.asked.count
        await jump.release.raise()
        #expect(await jump.outcome.value == .superseded)
        #expect(seqs(feed) == Array(50...99))
        #expect(feed.loadFailure == nil)
        await pass(seconds: 5)
        #expect(await server.asked.count == asked)
    }

    // MARK: 7. a jump past the end (UL-891)

    @Test(arguments: [false, true]) func aJumpPastTheEndOpensTheEnd(fromAWindow: Bool) async {
        let feed = await open(200, read: 190)
        if fromAWindow { #expect(await feed.jumpTo(seq: 30)) }
        let (token, pointer) = (feed.jumpToken, feed.lastReadSeq)
        #expect(await feed.jump(to: 999) == .opened)
        // No row to go to: the screen scrolls to the newest one, an unsent message included.
        #expect(feed.jumpSeq == nil && feed.jumpToken == token + 1)
        #expect(feed.messages.last?.seq == 200 && !feed.hasNewer)
        #expect(feed.followsEnd)
        await pass(seconds: 5)
        #expect(feed.lastReadSeq == pointer && feed.unreadCount == 10)
        await arrive(server.post())
        #expect(feed.messages.last?.seq == 201)
    }

    /// The target was posted after the page was read.
    @Test func aJumpToAMessagePostedMeanwhileReachesIt() async {
        let feed = await open(200)
        let jump = await startJump(feed, to: 201)
        await arrive(server.post())
        await jump.release.raise()
        #expect(await jump.outcome.value == .opened)
        #expect(feed.jumpSeq == 201)
        #expect(feed.messages.last?.seq == 201 && !feed.hasNewer)
    }

    /// Another jump, or the end of the feed, while it looks for that target.
    @Test(arguments: [false, true]) func aJumpPastTheEndGivesWayWhileItLooks(signOut: Bool) async {
        let feed = await open(200)
        let jump = await startJump(feed, to: 201)
        await arrive(server.post())
        await server.edit(201)
        if signOut { await server.edit(200) }
        let forward = await server.hold("afterSeq=200")
        await jump.release.raise()
        #expect(await eventually { await forward.reached.raised == 1 })
        if signOut { directory.reset() } else { #expect(await feed.jump(to: 30) == .opened) }
        await forward.release.raise()
        #expect(await jump.outcome.value == .superseded)
        #expect(feed.jumpSeq == (signOut ? nil : 30))
        // The late answer adds nothing to a feed that has ended.
        #expect(seqs(feed) == (signOut ? Array(176...200) : Array(5...54)))
        #expect(!feed.newerFailed)
    }

    /// The sign-out comes after the window and before the look for what follows it.
    @Test(arguments: [false, true]) func aFeedThatEndedAsksForNothingFurther(fails: Bool) async {
        let feed = await openWindow()
        let held = await server.hold("afterSeq=99", failing: fails)
        let paging = Task { await feed.loadNewer() }
        #expect(await eventually { await held.reached.raised == 1 })
        directory.reset()
        await held.release.raise()
        await paging.value
        #expect(seqs(feed) == Array(50...99) && !feed.newerFailed)
        let asked = await server.asked.count
        await feed.loadNewer()
        #expect(await server.asked.count == asked)
    }

    /// 201 is known to exist, and the request for it gets no answer or a refusal: the end is not
    /// reached, and the reader is offered the same target again.
    @Test(arguments: [false, true]) func aTargetThatCouldNotBeFetchedIsAFailure(hangs: Bool) async {
        let feed = await open(200)
        let jump = await startJump(feed, to: 201)
        await arrive(server.post())
        let forward = await server.hold("afterSeq=200", failing: !hangs)
        await pass(seconds: 5)
        await jump.release.raise()
        #expect(await eventually { await forward.reached.raised == 1 })
        if hangs {
            // One deadline for the whole jump.
            await pass(seconds: 9)
            #expect(feed.loadFailure == nil)
            await pass(seconds: 1)
            #expect(await eventually { await feed.loadFailure == .offline })
        }
        await forward.release.raise()
        #expect(await jump.outcome.value == .failed)
        #expect(feed.loadFailure == (hangs ? .offline : .unavailable))
        #expect(feed.hasNewer && feed.messages.last?.seq == 200)
        #expect(await feed.jump(to: 201) == .opened)
        #expect(feed.jumpSeq == 201 && feed.loadFailure == nil)
    }

    /// What came during the look is in the feed: a later window does not count it as new.
    @Test func anArrivalDuringTheLookIsNotCountedInTheNextWindow() async {
        let feed = await open(200)
        let jump = await startJump(feed, to: 201)
        await arrive(server.post())
        let forward = await server.hold("afterSeq=200")
        await jump.release.raise()
        #expect(await eventually { await forward.reached.raised == 1 })
        await arrive(server.post())
        await forward.release.raise()
        #expect(await jump.outcome.value == .opened)
        #expect(feed.messages.last?.seq == 202 && !feed.hasNewer)
        #expect(await feed.jump(to: 30) == .opened)
        #expect(feed.newBelowCount == 0)
    }

    /// More than the target was posted: the reader is brought to it and stays there.
    @Test func aTargetFoundAboveTheEndIsNotFollowedPast() async {
        let feed = await open(200)
        let jump = await startJump(feed, to: 201)
        await arrive(server.post(30))
        await jump.release.raise()
        #expect(await jump.outcome.value == .opened)
        #expect(feed.jumpSeq == 201 && feed.messages.last?.seq == 230)
        #expect(!feed.followsEnd)
    }

    /// Sent before the jump, stored while it looks past the first page.
    @Test func aMessageSentBeforeAJumpDoesNotCancelItsLook() async throws {
        let feed = await open(200)
        // The second one waits for the first, so it reaches the server only during the look.
        let key = try #require(feed.enqueue("first"))
        _ = try #require(feed.enqueue("second"))
        let create = await server.hold("/messages")
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        let jump = await startJump(feed, to: 203)
        await arrive(server.post())
        let forward = await server.hold("afterSeq=201")
        await jump.release.raise()
        #expect(await eventually { await forward.reached.raised == 1 })
        await create.release.raise()
        await sending.value
        await forward.release.raise()
        #expect(await jump.outcome.value == .opened)
        #expect(feed.jumpSeq == 203)
        #expect(seqs(feed) == Array(177...203) && !feed.hasNewer)
    }

    @Test func aJumpInAnEmptyChannelStaysAtItsEnd() async {
        let feed = await open(0)
        #expect(await feed.jump(to: 5) == .opened)
        #expect(feed.jumpSeq == nil && feed.followsEnd && !feed.hasNewer)
        await arrive(server.post())
        #expect(seqs(feed) == [1])
    }

    // MARK: 8. conditions of UL-806 that had no test (UL-891)

    /// The pause between two tries grows to a minute and no further.
    @Test func thePauseOfARereadGrowsToAMinute() async {
        let feed = await openWindow()
        await server.delete(70)
        await server.fail("afterSeq=49", times: .max)
        await store.connect()
        await pass(seconds: 250)
        // After 0, 1, 3, 7, 15, 31, 63 seconds and then every 60.
        #expect(await rereads() == 10)
        await server.heal()
        #expect(await pass(upTo: 61) { await differs(feed).isEmpty })
    }

    /// The channel leaves the lists and comes back once more while its rows are read again: that
    /// answer is from before the second return.
    @Test func aRereadFromBeforeANewerReturnVerifiesNothing() async {
        let feed = await openWindow()
        await server.list(false)
        await directory.load(workspace: "team")
        await server.list(true)
        let held = await server.hold("afterSeq=49")
        await directory.load(workspace: "team")
        #expect(await eventually { await held.reached.raised == 1 })
        await server.list(false)
        await directory.load(workspace: "team")
        await server.delete(70)
        await server.list(true)
        await directory.load(workspace: "team")
        await held.release.raise()
        #expect(await eventually { await differs(feed).isEmpty })
        #expect(await rereads() == 2)
    }

    /// An older page explains a part of the settled count. What is unread beyond the rest is a new
    /// question, although it is far below the number that was settled.
    @Test func anOlderPageLowersTheSettledCount() async throws {
        let feed = await openBelowUnread(own: 20)
        await pass(seconds: 10)
        await feed.loadOlder()
        let pages = await server.pages
        await pass(seconds: 5)
        #expect(await server.pages == pages)
        let newest = await server.post()
        let state = try #require(feed.unreadState)
        feed.updateReadState(
            ChannelUnread(lastReadSeq: state.lastReadSeq, unreadCount: state.unreadCount + 1, mentionCount: 0))
        #expect(await pass(upTo: 10) { feed.messages.last?.seq == Int64(newest) })
    }

    @Test(arguments: Ending.allCases) func aLookPastTheEndThatWaitsEndsWithTheFeed(ending: Ending) async {
        let feed = await open()
        await server.post()
        await directory.load(workspace: "team")
        #expect(await eventually { clock.waiting == 1 })
        switch ending {
        case .signOut: directory.reset()
        case .removed: directory.forget(channels: [channel])
        }
        #expect(await eventually { clock.waiting == 0 })
        let pages = await server.pages
        await pass(seconds: 5)
        #expect(await server.pages == pages)
        #expect(seqs(feed) == [1, 2, 3])
    }

    /// Reaching the position that was missing is a find, after however many failures.
    @Test func aFoundPositionMakesThePauseShortAgain() async {
        let feed = await open()
        await server.fail("afterSeq", times: 4)
        await server.post()
        await directory.load(workspace: "team")
        #expect(await pass(upTo: 40) { seqs(feed) == Array(1...4) })
        await server.post()
        await directory.load(workspace: "team")
        #expect(await pass(upTo: 3) { seqs(feed) == Array(1...5) })
    }

    // MARK: "Mark all read" (UL-927)

    private var marks: Int { get async { await server.asked.count { $0.hasSuffix("/read") } } }

    /// 4 and [last] are from somebody else, the reader's own ones between them came from another device
    /// without their events. The count of 2 alone proves 5.
    private func openWithLostOwnMessages(_ own: Int = 4) async -> (feed: MessageFeed, last: Int) {
        let feed = await open()
        await server.post()
        await server.post(own, by: ada)
        let last = await server.post()
        await directory.load(workspace: "team")
        #expect(feed.unreadCount == 2)
        return (feed, last)
    }

    @Test(arguments: [4, 130]) func onePressClearsTheCountInAtMostTwoRequests(own: Int) async {
        let (feed, last) = await openWithLostOwnMessages(own)
        #expect(await feed.markAllRead().value == .all)
        #expect(await marks == 2)
        #expect(await server.pointer == last)
        #expect(directory.totalUnreadCount == 0)
        #expect(feed.unreadBar == nil)
    }

    /// Posted while the first mark or the look for the end is on its way.
    @Test(arguments: ["/read", "afterSeq"]) func theSecondMarkNeverPassesThePress(during part: String) async {
        let (feed, last) = await openWithLostOwnMessages()
        let held = await server.hold(part)
        let marking = feed.markAllRead()
        #expect(await eventually { await held.reached.raised == 1 })
        await server.post(2, by: ada)
        await server.post()
        await held.release.raise()
        #expect(await marking.value == .partly)
        #expect(await marks == 2)
        #expect(await server.pointer == last)
        #expect(feed.unreadBar == .left(1))
        // The next press covers it.
        #expect(await feed.markAllRead().value == .all)
        #expect(await server.unread == 0)
    }

    enum PressEnd: CaseIterable { case signOut, removed, notListed }

    @Test(arguments: PressEnd.allCases, ["/read", "afterSeq"])
    func aPressEndsWithItsChannel(end: PressEnd, during part: String) async {
        let (feed, _) = await openWithLostOwnMessages()
        let held = await server.hold(part)
        let marking = feed.markAllRead()
        #expect(await eventually { await held.reached.raised == 1 })
        switch end {
        case .signOut: directory.reset()
        case .removed: directory.forget(channels: [channel])
        case .notListed:
            await server.list(false)
            await directory.load(workspace: "team")
        }
        let pages = await server.pages
        await held.release.raise()
        _ = await marking.value
        await quiet(rounds: 10)
        #expect(await marks == 1)
        #expect(await server.pages == pages)
        #expect(await server.pointer == 5)
        #expect(feed.unreadBar == nil)
    }

    /// Two windows: the second press goes on alone.
    @Test func aNewerPressTakesOver() async {
        let (feed, last) = await openWithLostOwnMessages()
        let first = await server.hold("/read")
        let older = feed.markAllRead()
        #expect(await eventually { await first.reached.raised == 1 })
        let second = await server.hold("/read")
        let newer = feed.markAllRead()
        #expect(await eventually { await second.reached.raised == 1 })
        let pages = await server.pages
        await first.release.raise()
        #expect(await older.value == .partly)
        #expect(await marks == 2)
        #expect(await server.pages == pages)
        #expect(await server.pointer == 5)
        await second.release.raise()
        #expect(await newer.value == .all)
        #expect(await marks == 3)
        #expect(await server.pointer == last)
    }

    /// The same while the older press looks for its end.
    @Test func aNewerPressTakesOverDuringTheLook() async {
        let (feed, last) = await openWithLostOwnMessages()
        let look = await server.hold("afterSeq")
        let older = feed.markAllRead()
        #expect(await eventually { await look.reached.raised == 1 })
        let next = await server.hold("afterSeq")
        let newer = feed.markAllRead()
        #expect(await eventually { await next.reached.raised == 1 })
        await look.release.raise()
        #expect(await older.value == .partly)
        // The first mark of each.
        #expect(await marks == 2)
        await next.release.raise()
        #expect(await newer.value == .all)
        #expect(await server.pointer == last)
    }

    /// The older press asks for no further page, and a request of its that fails is no failure: the
    /// newer one goes on.
    @Test(arguments: [false, true]) func anOlderPressStopsItsLook(fails: Bool) async {
        let (feed, last) = await openWithLostOwnMessages(250)
        let look = await server.hold("afterSeq", failing: fails)
        let older = feed.markAllRead()
        #expect(await eventually { await look.reached.raised == 1 })
        let mark = await server.hold("/read")
        let newer = feed.markAllRead()
        #expect(await eventually { await mark.reached.raised == 1 })
        let pages = await server.pages
        await look.release.raise()
        #expect(await older.value == .partly)
        #expect(await server.pages == pages)
        await mark.release.raise()
        #expect(await newer.value == .all)
        #expect(await server.pointer == last)
    }

    /// The press's mark went through, but another one is refused before its answer comes. Once the
    /// server lets the reader in again, nothing of that press is shown.
    @Test func aRefusalEndsThePress() async {
        let feed = await open(3, read: 1)
        let held = await server.hold("/read")
        let marking = feed.markAllRead()
        #expect(await eventually { await held.reached.raised == 1 })
        await server.post()
        await arrive(4)
        await server.refuseMarks(true)
        try? await feed.postReadMark(3)
        await held.release.raise()
        _ = await marking.value
        #expect(feed.unreadCount == 1)
        #expect(await feed.loadLatest())
        #expect(feed.unreadBar == nil)
    }

    /// And while it looks for the newest message from a window.
    @Test func aNewerPressTakesOverDuringTheLookup() async {
        let feed = await open(200, read: 100)
        #expect(await feed.jumpTo(seq: 75))
        let look = await server.hold("limit=1")
        let older = feed.markAllRead()
        #expect(await eventually { await look.reached.raised == 1 })
        let next = await server.hold("limit=1")
        let newer = feed.markAllRead()
        #expect(await eventually { await next.reached.raised == 1 })
        await look.release.raise()
        #expect(await older.value == .partly)
        #expect(await marks == 0)
        await next.release.raise()
        #expect(await newer.value == .all)
        #expect(await marks == 1)
    }

    /// The older press's mark is answered after the newer one found 201, which no count has.
    @Test func anOlderPressDoesNotReplaceWhatANewerOneLeft() async {
        let feed = await open(200, read: 199)
        #expect(await feed.jumpTo(seq: 75))
        let mark = await server.hold("/read")
        let older = feed.markAllRead()
        #expect(await eventually { await mark.reached.raised == 1 })
        // The mark's own `read:updated` comes first, then 201 without its event.
        directory.applyRead(channelID: channel, lastReadSeq: 200, unreadCount: 0, mentionCount: 0)
        await server.post()
        #expect(await feed.markAllRead().value == .partly)
        #expect(feed.unreadBar == .uncounted)
        await mark.release.raise()
        _ = await older.value
        #expect(feed.unreadBar == .uncounted)
    }

    /// The lists drop the channel during the press: that is no failure to show when it is back.
    @Test func aPressInAChannelThatIsNotListedIsRefused() async {
        let feed = await open(3, read: 1)
        await server.list(false)
        await directory.load(workspace: "team")
        #expect(await feed.markAllRead().value == .refused)
    }

    /// The first mark is in and the look for the rest fails: the bar stays, and the next press goes on.
    @Test func aPressWhoseLookFailsCanBeRepeated() async {
        let (feed, last) = await openWithLostOwnMessages()
        await server.fail("afterSeq", times: 1)
        #expect(await feed.markAllRead().value == .failed)
        #expect(feed.unreadBar == .left(1))
        #expect(await feed.markAllRead().value == .all)
        #expect(await server.pointer == last)
        #expect(feed.unreadBar == nil)
    }

    /// The list has seen 201 and counts nothing: there is no number to wait for.
    @Test func aListThatCountsNothingEndsTheBar() async {
        let feed = await open(200)
        #expect(await feed.jumpTo(seq: 75))
        await server.post()
        await server.count(tooHighBy: -1)
        #expect(await feed.markAllRead().value == .partly)
        #expect(feed.unreadBar == .uncounted)
        #expect(await pass(upTo: 10) { feed.unreadBar == nil })
        #expect(await server.pointer == 200)
    }

    /// The reader leaves before or after the answer: the next visit starts without the bar of that press.
    @Test(arguments: [false, true]) func whatAPressLeftBelongsToItsVisit(answered: Bool) async {
        let feed = await open(3, read: 2)
        let held = await server.hold("/read")
        let marking = feed.markAllRead()
        #expect(await eventually { await held.reached.raised == 1 })
        if !answered { feed.endVisit() }
        await server.post()
        await arrive(4)
        await held.release.raise()
        #expect(await marking.value == .partly)
        if answered {
            #expect(feed.unreadBar == .left(1))
            feed.endVisit()
        }
        #expect(feed.unreadCount == 1)
        #expect(feed.unreadBar == nil)
    }

    /// In a window with nothing unread, the lookup of the press finds 201: no event and no count told
    /// of it. The bar says so without a number, and the next list settles it.
    @Test(arguments: [false, true]) func theBarStaysWithoutANumberAfterAPartialMark(own: Bool) async {
        let feed = await open(200)
        #expect(await feed.jumpTo(seq: 75))
        await server.post(1, by: own ? ada : grace)
        #expect(await feed.markAllRead().value == .partly)
        #expect(await marks == 0)
        #expect(feed.unreadCount == 0)
        #expect(feed.unreadBar == .uncounted)
        // The lists fail once: still nothing says more.
        await server.fail("/projects", times: 1)
        await pass(seconds: 2)
        #expect(feed.unreadBar == .uncounted)
        #expect(await pass(upTo: 10) { feed.unreadBar != .uncounted })
        #expect(feed.unreadBar == (own ? nil : .left(1)))
        #expect(directory.totalUnreadCount == (own ? 0 : 1))
        // Later messages are no part of what was left.
        if !own { #expect(await feed.markAllRead().value == .all) }
        #expect(feed.unreadBar == nil)
        let next = await server.post()
        await arrive(next)
        #expect(feed.unreadCount == 1)
        #expect(feed.unreadBar == nil)
    }

    /// The server refuses the channel: no bar until it lets the reader in again, whatever a page asked
    /// for before the refusal says.
    @Test func aRefusedPressLeavesNoBar() async {
        let feed = await open(3, read: 1)
        await server.post()
        let loads = await server.asked.count { $0.hasSuffix("/projects/BE/channels") }
        feed.noteVisible(seq: 3)
        #expect(feed.unreadBar == .above(1))
        let late = await server.hold("/messages")
        let page = Task { await feed.loadLatest() }
        #expect(await eventually { await late.reached.raised == 1 })
        await server.refuseMarks(true)
        #expect(await feed.markAllRead().value == .refused)
        #expect(feed.unreadBar == nil)
        await late.release.raise()
        _ = await page.value
        #expect(feed.unreadBar == nil)
        // The lists are asked what became of it.
        #expect(await pass(upTo: 5) { await server.asked.count { $0.hasSuffix("/projects/BE/channels") } > loads })
        await server.refuseMarks(false)
        #expect(await feed.loadLatest())
        #expect(feed.unreadBar == .above(1))
    }

    // MARK: 9. a jump is not lost silently (UL-892)

    /// The view of a layout goes and another one comes for the same channel: in either order, and the
    /// first one's task is cancelled with it.
    enum Turn: CaseIterable { case newFirst, oldFirst }

    /// Starts the visit of the new view and ends the one of the old view.
    private func turn(
        _ order: Turn, _ feed: MessageFeed, cancelling task: Task<Void, Never>? = nil
    ) async -> Task<Void, Never> {
        let unread = directory.unread(for: channel)
        if order == .oldFirst {
            task?.cancel()
            feed.endVisit(leaving: false)
            await quiet()
        }
        let visit = Task { await feed.beginVisit(unread: unread) }
        await quiet()
        if order == .newFirst {
            task?.cancel()
            feed.endVisit(leaving: false)
        }
        return visit
    }

    /// The channel with 200 read messages, opened at 75 by a notification; the answer waits.
    private func openAtATarget(
        cached: Bool, failing: Bool = false
    ) async throws -> (feed: MessageFeed, opening: Task<Void, Never>, release: Flag) {
        await server.post(200)
        await server.read(through: 200)
        await directory.load(workspace: "team")
        let feed = try #require(directory.feed(for: channel, authorID: ada))
        if cached {
            await feed.beginVisit(unread: directory.unread(for: channel))
            feed.endVisit()
        }
        let held = await server.hold("aroundSeq=75", failing: failing)
        let opening = Task { await feed.beginVisit(unread: directory.unread(for: channel), target: 75) }
        #expect(await eventually { await held.reached.raised == 1 })
        return (feed, opening, held.release)
    }

    @Test(arguments: Turn.allCases, [false, true])
    func aRotationKeepsTheOpeningJump(order: Turn, cached: Bool) async throws {
        let (feed, opening, release) = try await openAtATarget(cached: cached)
        let visit = await turn(order, feed, cancelling: opening)
        await release.raise()
        await opening.value
        await visit.value
        #expect(feed.jumpSeq == 75 && seqs(feed) == Array(50...99))
        #expect(feed.loadFailure == nil)
        // It is reached: the next layout has nothing to repeat.
        await turn(order, feed).value
        #expect(feed.jumpSeq == nil && feed.messages.last?.seq == 200)
    }

    /// The jump belongs to a screen that is gone when its answer comes: the new one tells of a failure.
    @Test(arguments: Turn.allCases, [false, true])
    func aRotationKeepsAJumpToAPin(order: Turn, fails: Bool) async {
        let feed = await open(200)
        let jump = await startJump(feed, to: 75)
        if fails { await server.fail("aroundSeq=75", times: 1) }
        let visit = await turn(order, feed)
        await jump.release.raise()
        #expect(await jump.outcome.value == .superseded)
        await visit.value
        if fails {
            #expect(feed.loadFailure == .unavailable && feed.messages.last?.seq == 200)
            #expect(await feed.retryOpen())
        }
        #expect(feed.jumpSeq == 75 && seqs(feed) == Array(50...99))
        #expect(feed.loadFailure == nil)
    }

    /// The jump had failed before the rotation. The new screen offers it again and does not go there
    /// by itself: the reader may be reading.
    @Test(arguments: Turn.allCases, [false, true])
    func aRotationKeepsAFailedJump(order: Turn, refused: Bool) async {
        // Something is unread far above: that must not take the place of the target either.
        let feed = await open(200, read: 100)
        #expect(await feed.jumpToLatest())
        await server.fail("aroundSeq=75", times: 1)
        #expect(await feed.jump(to: 75) == .failed)
        #expect(feed.failedTarget == 75)
        if refused { feed.giveUpJump(to: 75) }
        await turn(order, feed).value
        if refused {
            #expect(feed.loadFailure == nil && feed.jumpSeq == 101)
            return
        }
        #expect(feed.loadFailure == .unavailable)
        #expect(feed.messages.last?.seq == 200 && !feed.hasNewer)
        #expect(await feed.retryOpen())
        #expect(feed.jumpSeq == 75 && feed.loadFailure == nil)
    }

    /// Nothing is on screen yet, so the new visit tries by itself.
    @Test func aRotationRepeatsAnOpeningThatFailed() async throws {
        let (feed, opening, release) = try await openAtATarget(cached: false, failing: true)
        await release.raise()
        await opening.value
        #expect(feed.loadFailure != nil && !feed.loadedOnce)
        await turn(.newFirst, feed).value
        #expect(feed.jumpSeq == 75 && feed.loadFailure == nil)
    }

    /// The rows of an earlier visit are caught up; the target is still offered.
    @Test func aReconnectKeepsAFailedOpeningOverKeptRows() async throws {
        let (feed, opening, release) = try await openAtATarget(cached: true, failing: true)
        await release.raise()
        await opening.value
        await server.post()
        await store.connect()
        #expect(store.state == .connected && feed.messages.last?.seq == 201)
        #expect(feed.loadFailure == .unavailable)
        #expect(await feed.retryOpen())
        #expect(feed.jumpSeq == 75 && feed.loadFailure == nil)
    }

    /// To leave the channel is an action of the reader: they come back to the newest message.
    @Test(arguments: [false, true]) func aReaderWhoLeavesGivesTheJumpUp(fails: Bool) async {
        let feed = await open(200)
        let jump = await startJump(feed, to: 75, failing: fails)
        feed.endVisit()
        await jump.release.raise()
        #expect(await jump.outcome.value == .superseded)
        #expect(feed.messages.last?.seq == 200 && feed.loadFailure == nil)
        await feed.beginVisit(unread: directory.unread(for: channel))
        #expect(feed.jumpSeq == nil && feed.messages.last?.seq == 200)
    }

    /// "Back to latest" is one too, even when it fails.
    @Test func aReaderWhoGoesBackToTheEndGivesTheJumpUp() async {
        let feed = await openWindow()
        await server.fail("aroundSeq", times: 1)
        #expect(await feed.jump(to: 30) == .failed)
        await server.fail("/messages", times: 1)
        #expect(await !feed.jumpToLatest())
        #expect(await feed.retryOpen())
        #expect(feed.messages.last?.seq == 200 && !feed.hasNewer)
    }

    /// Between the two views nobody has the channel open: a reconnect goes nowhere by itself.
    @Test func nothingIsRepeatedWhileNoVisitIsOpen() async throws {
        let (feed, opening, release) = try await openAtAMissingTarget()
        await release.raise()
        await opening.value
        #expect(feed.followsEnd)
        feed.endVisit(leaving: false)
        let token = feed.jumpToken
        await store.connect()
        #expect(store.state == .connected && feed.jumpToken == token)
    }

    /// The channel is not even loaded then: the reconnect fills it, and the target stays for the next
    /// screen.
    @Test func aReconnectBetweenTwoScreensLeavesTheTarget() async throws {
        let (feed, opening, release) = try await openAtATarget(cached: false)
        opening.cancel()
        feed.endVisit(leaving: false)
        await release.raise()
        await opening.value
        await store.connect()
        #expect(store.state == .connected && feed.jumpSeq == nil)
        await feed.beginVisit(unread: directory.unread(for: channel))
        #expect(feed.jumpSeq == 75 && seqs(feed) == Array(50...99))
    }

    /// The new screen shows the newest page, which is not complete either. A reconnect does not take
    /// the reader from there to the target that failed before.
    @Test func aReconnectAfterARotationStaysAtTheNewestPage() async throws {
        let (feed, opening, release) = try await openAtAMissingTarget()
        await release.raise()
        await opening.value
        let held = await server.hold("/messages")
        let visit = await turn(.newFirst, feed)
        #expect(await eventually { await held.reached.raised == 1 })
        await arrive(server.post())
        await server.fail("afterSeq", times: 1)
        await held.release.raise()
        await visit.value
        #expect(feed.hasNewer && feed.followsEnd && feed.failedTarget == 201)
        let token = feed.jumpToken
        await store.connect()
        #expect(store.state == .connected)
        #expect(feed.jumpToken == token && feed.failedTarget == 201)
    }

    /// The message was written after the tap and is stored only after the rotation.
    @Test(arguments: Turn.allCases) func aMessageWrittenBeforeARotationWinsOverTheJump(order: Turn) async throws {
        let feed = await open(200)
        let jump = await startJump(feed, to: 75)
        let key = try #require(feed.enqueue("mine"))
        let again = await server.hold("aroundSeq=75")
        let visit = await turn(order, feed)
        await jump.release.raise()
        #expect(await eventually { await again.reached.raised == 1 })
        await feed.deliver(key)
        await again.release.raise()
        await visit.value
        #expect(await jump.outcome.value == .superseded)
        #expect(feed.messages.last?.clientMsgId == key && !feed.hasNewer && feed.jumpSeq == nil)
        await turn(order, feed).value
        #expect(feed.messages.last?.clientMsgId == key && feed.jumpSeq == nil)
    }

    enum Behind: CaseIterable { case gap, window, notOpenYet }

    /// Only the event tells that the message is stored, and it does not join the rows.
    @Test(arguments: Behind.allCases) func anEventOfAMessageWrittenDuringAJumpTakesItOver(_ kind: Behind) async throws {
        let (feed, jump) = try await jumpFrom(kind)
        let key = try #require(feed.enqueue("mine"))
        let create = await server.hold("/messages", failing: true)
        await server.post()
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        await arrive(server.newest)
        #expect(feed.outbox.isEmpty)
        await jump.release.raise()
        #expect(await jump.outcome.value == .superseded)
        await feed.followUp?.value
        await create.release.raise()
        await sending.value
        #expect(feed.messages.last?.clientMsgId == key && !feed.hasNewer && feed.followsEnd)
        #expect(feed.loadedOnce && feed.jumpSeq == nil)
        #expect(seqs(feed).suffix(50) == Array(153...202))
    }

    private func jumpFrom(
        _ kind: Behind
    ) async throws -> (feed: MessageFeed, jump: (outcome: Task<MessageFeed.JumpOutcome, Never>, release: Flag)) {
        let feed: MessageFeed
        switch kind {
        case .gap: feed = await open(200)
        case .window: feed = await openWindow()
        case .notOpenYet:
            await server.post(200)
            await server.read(through: 200)
            await directory.load(workspace: "team")
            feed = try #require(directory.feed(for: channel, authorID: ada))
        }
        return (feed, await startJump(feed, to: 30))
    }

    /// Somebody else's message, one from another device, and one written before the jump leave it alone.
    @Test(arguments: Behind.allCases, [0, 1, 2])
    func otherEventsDuringAJumpLeaveItAlone(_ kind: Behind, whose: Int) async throws {
        let feed: MessageFeed
        switch kind {
        case .gap: feed = await open(200)
        case .window: feed = await openWindow()
        case .notOpenYet:
            await server.post(200)
            await server.read(through: 200)
            await directory.load(workspace: "team")
            feed = try #require(directory.feed(for: channel, authorID: ada))
        }
        let key = whose == 2 ? feed.enqueue("mine") : nil
        let jump = await startJump(feed, to: 30)
        await server.post()
        if let key {
            let create = await server.hold("/messages")
            let sending = Task { await feed.deliver(key) }
            #expect(await eventually { await create.reached.raised == 1 })
            await arrive(server.newest)
            await create.release.raise()
            await sending.value
        } else {
            await arrive(server.post(by: whose == 0 ? grace : ada))
        }
        await jump.release.raise()
        #expect(await jump.outcome.value == .opened)
        #expect(feed.jumpSeq == 30 && seqs(feed) == Array(5...54))
        #expect(await feed.jumpToLatest())
        #expect(feed.messages.last?.seq == 202)
    }

    /// The opening has a page and still looks for its target when the message is stored, and the
    /// newest page cannot be fetched: "Try again" leads to the message.
    @Test func aSendTakesTheRetryOfTheOpeningToo() async throws {
        let (feed, opening, release) = try await openAtAMissingTarget()
        let key = try #require(feed.enqueue("mine"))
        let create = await server.hold("/messages")
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await create.reached.raised == 1 })
        await server.fail("/messages", times: 1)
        await create.release.raise()
        await sending.value
        await feed.followUp?.value
        await release.raise()
        await opening.value
        #expect(feed.loadFailure == .unavailable)
        #expect(await feed.retryOpen())
        #expect(feed.jumpSeq == nil && feed.messages.last?.clientMsgId == key && !feed.hasNewer)
    }

    /// The opening failed over kept rows. A message written after that, during another jump or not,
    /// takes the banner and its target away.
    @Test(arguments: [false, true]) func aSendClearsAnOpeningThatFailed(jumping: Bool) async throws {
        let (feed, opening, release) = try await openAtATarget(cached: true, failing: true)
        await release.raise()
        await opening.value
        #expect(feed.loadFailure == .unavailable)
        let jump = jumping ? await startJump(feed, to: 30) : nil
        let key = try #require(feed.enqueue("mine"))
        await feed.deliver(key)
        await jump?.release.raise()
        if let jump { #expect(await jump.outcome.value == .superseded) }
        #expect(feed.loadFailure == nil && feed.failedTarget == nil)
        #expect(feed.messages.last?.clientMsgId == key)
        #expect(await feed.retryOpen())
        #expect(feed.jumpSeq == nil && feed.messages.last?.clientMsgId == key)
    }

    /// "Try again" comes after the message: that is the newer wish.
    @Test func aRetryIsNewerThanAMessageWrittenBeforeIt() async throws {
        let (feed, opening, release) = try await openAtATarget(cached: true, failing: true)
        await release.raise()
        await opening.value
        let key = try #require(feed.enqueue("mine"))
        let held = await server.hold("aroundSeq=75")
        let retry = Task { await feed.retryOpen() }
        #expect(await eventually { await held.reached.raised == 1 })
        await feed.deliver(key)
        await held.release.raise()
        #expect(await retry.value)
        #expect(feed.jumpSeq == 75)
    }

    enum Loading: CaseIterable { case jump, older, newest }

    /// More changes of rows not shown came during a load than are kept: its page is read again.
    @Test(arguments: Loading.allCases) func changesThatDoNotFitAreReadAgain(_ kind: Loading) async throws {
        await server.post(700)
        await server.read(through: 700)
        await directory.load(workspace: "team")
        let feed = try #require(directory.feed(for: channel, authorID: ada))
        if kind != .newest { await feed.beginVisit(unread: directory.unread(for: channel)) }
        let held = await server.hold(
            kind == .jump ? "aroundSeq=620" : kind == .older ? "beforeSeq=651" : "/messages")
        let loading = Task {
            switch kind {
            case .jump: _ = await feed.jump(to: 620)
            case .older: await feed.loadOlder()
            case .newest: await feed.beginVisit(unread: directory.unread(for: channel))
            }
        }
        #expect(await eventually { await held.reached.raised == 1 })
        let seq = kind == .newest ? 690 : 620
        await server.edit(seq)
        await server.delete(seq + 1)
        for changed in [seq, seq + 1] { feed.replace(try await feedMessage(changed)) }
        for changed in 1...500 {
            await server.edit(changed)
            feed.replace(try await feedMessage(changed))
        }
        await held.release.raise()
        await loading.value
        #expect(seqs(feed).contains(seq))
        #expect(await eventually { await differs(feed).isEmpty })
        await pass(seconds: 5)
        let asked = await server.asked.count
        await pass(seconds: 130)
        #expect(await server.asked.count == asked)
    }

    /// Row [seq] as its last event brings it.
    private func feedMessage(_ seq: Int) async throws -> FeedMessage {
        let row = await server.rows[seq - 1]
        return FeedMessage(
            id: "0190f5c4-0000-7000-9000-" + String(format: "%012d", seq), clientMsgId: row.key, seq: Int64(seq),
            authorId: row.author, body: row.body, createdAt: Date(timeIntervalSince1970: 0),
            deletedAt: row.deleted ? Date(timeIntervalSince1970: 1) : nil, version: row.version)
    }

    /// Written before a jump that failed, stored after: the reader stays, and the pill counts it.
    @Test func gateOlderMessageAfterAFailedJump() async throws {
        let feed = await openWindow()
        let key = try #require(feed.enqueue("before"))
        await server.fail("aroundSeq", times: 1)
        #expect(await feed.jump(to: 30) == .failed)
        await feed.deliver(key)
        await feed.followUp?.value
        #expect(seqs(feed) == Array(50...99) && feed.outbox.isEmpty && feed.newBelowCount > 0 && feed.hasNewer)
        #expect(await server.rows.count { $0.key == key } == 1)
        #expect(await feed.jumpToLatest())
        #expect(feed.messages.last?.clientMsgId == key)
    }

    /// The reader pages to the message whose jump failed: there is nothing left to offer.
    @Test(arguments: [false, true]) func pagingToTheTargetEndsTheFailedJump(older: Bool) async {
        let feed = await openWindow()
        let target = older ? 30 : 120
        await server.fail("aroundSeq", times: 1)
        #expect(await feed.jump(to: Int64(target)) == .failed)
        // The page on the other side does not bring it.
        if older { await feed.loadNewer() } else { await feed.loadOlder() }
        #expect(feed.failedTarget == Int64(target) && feed.loadFailure != nil)
        if older { await feed.loadOlder() } else { await feed.loadNewer() }
        #expect(seqs(feed).contains(target))
        #expect(feed.failedTarget == nil && feed.loadFailure == nil)
    }

    /// The feed's own load brings the row: it is still offered until the reader sees it.
    @Test(arguments: [false, true]) func aTargetTheFeedLoadsIsReachedOnScreen(live: Bool) async throws {
        let feed = await open(200)
        await server.fail("aroundSeq", times: 1)
        #expect(await feed.jump(to: 201) == .failed)
        await server.post()
        if live { await arrive(201) } else { await store.connect() }
        let row = try #require(feed.messages.last)
        #expect(row.seq == 201 && feed.failedTarget == 201 && feed.loadFailure != nil)
        feed.noteRow(feed.messages[0], shown: true)
        #expect(feed.failedTarget == 201)
        feed.noteRow(row, shown: true)
        #expect(feed.failedTarget == nil && feed.loadFailure == nil)
    }

    /// The same when it comes with what follows the newest page after a rotation.
    @Test func aTargetBehindTheNewestPageIsStillOffered() async throws {
        let feed = await openWindow()
        await server.fail("aroundSeq", times: 1)
        #expect(await feed.jump(to: 201) == .failed)
        let held = await server.hold("/messages")
        let visit = await turn(.newFirst, feed)
        #expect(await eventually { await held.reached.raised == 1 })
        await arrive(server.post())
        await held.release.raise()
        await visit.value
        #expect(feed.messages.last?.seq == 201 && !feed.hasNewer)
        #expect(feed.failedTarget == 201 && feed.loadFailure != nil)
    }

    /// The feed loaded the message at the end, unseen, and the reader pages the other way.
    @Test func pagingAwayFromATargetTheFeedLoadedKeepsIt() async {
        let feed = await open(200)
        await server.fail("aroundSeq", times: 1)
        #expect(await feed.jump(to: 201) == .failed)
        await arrive(server.post())
        #expect(feed.messages.last?.seq == 201)
        await feed.loadOlder()
        #expect(seqs(feed) == Array(101...201))
        #expect(feed.failedTarget == 201 && feed.loadFailure != nil)
    }

    /// "OK" on a feed without a page: the failure stays, or the screen would wait for ever.
    @Test func givingUpWithoutAPageKeepsTheFailure() async throws {
        let (feed, opening, release) = try await openAtATarget(cached: false, failing: true)
        await release.raise()
        await opening.value
        feed.giveUpJump(to: 75)
        #expect(feed.failedTarget == nil && !feed.loadedOnce && feed.loadFailure != nil)
        #expect(await feed.retryOpen())
        #expect(feed.jumpSeq == nil && feed.messages.last?.seq == 200 && feed.loadFailure == nil)
    }

    enum Followed: CaseIterable { case window, notOpenYet, event }

    /// The jump starts between the stored message and the load it asked for.
    @Test(arguments: Followed.allCases) func aLoadThatWaitsLeavesANewerJumpAlone(_ kind: Followed) async throws {
        let feed: MessageFeed
        if kind == .notOpenYet {
            await server.post(200)
            await server.read(through: 200)
            await directory.load(workspace: "team")
            feed = try #require(directory.feed(for: channel, authorID: ada))
        } else {
            feed = await openWindow()
        }
        if kind != .window {
            await server.fail("aroundSeq", times: 1)
            #expect(await feed.jump(to: 150) == .failed)
        }
        let key = try #require(feed.enqueue("mine"))
        // Stored, and its answer is lost.
        _ = await server.send("POST", "/api/channels/\(channel)/messages", #"{"clientMsgId":"\#(key)"}"#)
        let mine = try await feedMessage(201)
        let jump: Task<MessageFeed.JumpOutcome, Never>
        if kind == .event {
            jump = Task { await feed.jump(to: 30) }
            _ = await feed.receive(mine)
        } else {
            jump = Task { await feed.jump(to: 30) }
            feed.showStored(mine, restored: false)
        }
        #expect(await jump.value == .opened)
        await feed.followUp?.value
        #expect(feed.jumpSeq == 30 && seqs(feed) == Array(5...54))
        #expect(await feed.jumpToLatest())
        #expect(feed.messages.last?.clientMsgId == key)
    }

    /// The message ends a failed jump by its event, past a gap or in a feed without a page, and the
    /// newest page cannot be fetched: the connection asks again.
    @Test(arguments: [false, true]) func aLoadThatFailsAfterATakeoverIsReported(opened: Bool) async throws {
        let feed: MessageFeed
        if opened {
            feed = await open(200)
        } else {
            await server.post(200)
            await server.read(through: 200)
            await directory.load(workspace: "team")
            feed = try #require(directory.feed(for: channel, authorID: ada))
        }
        await server.fail("aroundSeq", times: 1)
        #expect(await feed.jump(to: 75) == .failed)
        let key = try #require(feed.enqueue("mine"))
        await server.post()
        _ = await server.send("POST", "/api/channels/\(channel)/messages", #"{"clientMsgId":"\#(key)"}"#)
        let mine = try await feedMessage(202)
        await server.fail("/messages", times: 1)
        #expect(await !feed.receive(mine))
        #expect(feed.messages.last?.clientMsgId == key && feed.outbox.isEmpty)
        #expect(await feed.catchUp())
        #expect(seqs(feed).suffix(50) == Array(153...202) && !feed.hasNewer && feed.loadFailure == nil)
    }

    /// The first unread row is loaded, so the feed only scrolls: still the newer wish. The same goes
    /// for the way back to the newest row.
    @Test(arguments: [false, true], [false, true])
    func aScrollChosenLaterEndsTheJump(toTheEnd: Bool, underWay: Bool) async {
        let feed = await open(200, read: 180)
        let jump = await startJump(feed, to: 75, failing: !underWay)
        if !underWay {
            await jump.release.raise()
            #expect(await jump.outcome.value == .failed)
        }
        if toTheEnd {
            feed.returnToEnd()
        } else {
            guard case .shown(let landing) = await feed.goToFirstUnread() else {
                Issue.record("not shown")
                return
            }
            #expect(landing.seq == 181 && feed.isCurrent(landing))
        }
        #expect(feed.failedTarget == nil && feed.loadFailure == nil)
        if underWay {
            await jump.release.raise()
            #expect(await jump.outcome.value == .superseded)
        }
        await turn(.newFirst, feed).value
        #expect(feed.failedTarget == nil && feed.jumpSeq != 75 && feed.messages.last?.seq == 200)
    }

    /// UL-1119: more than a page of events was lost, and only a list or a later message tells. Somebody up in the
    /// rows keeps them; the button down counts what follows, live messages too. Somebody at the end is taken there.
    @Test(arguments: [false, true], [false, true]) func moreThanAPageMissedAtTheEnd(isUp: Bool, live: Bool) async {
        let feed = await open(60)
        for row in feed.messages.suffix(5) { feed.noteRow(row, shown: true) }
        if isUp { feed.noteRow(feed.messages.last!, shown: false) }
        await server.post(60)
        if live { await arrive(server.post()) } else { await directory.load(workspace: "team") }
        let newest = await server.newest
        await pass(seconds: 10)
        guard isUp else {
            #expect(seqs(feed) == Array((newest - 49)...newest) && !feed.hasNewer)
            return
        }
        #expect(seqs(feed) == Array(11...60) && feed.hasNewer && feed.newBelowCount == newest - 60)
        await arrive(server.post())
        #expect(seqs(feed) == Array(11...60) && feed.newBelowCount == newest - 59)
        let pages = await server.pages
        await pass(seconds: 200)
        #expect(await server.pages == pages)
        feed.noteRow(feed.messages.last!, shown: true)
        #expect(await pass(upTo: 10) { seqs(feed).last == newest + 1 && !feed.hasNewer })
    }

    // MARK: everything together

    /// A notification opens the channel and the layout turns while its jump is on the way; changes
    /// come, and maybe the reader writes. The target is reached or still offered, unless the message
    /// took its place.
    private func turnDuringAJump(_ feed: MessageFeed, using random: inout SeededRandom) async {
        let target = await Int.random(in: 1...server.newest, using: &random)
        feed.endVisit()
        let held = await server.hold("aroundSeq=\(target)&", failing: Int.random(in: 0..<4, using: &random) == 0)
        let unread = directory.unread(for: channel)
        let opening = Task { await feed.beginVisit(unread: unread, target: Int64(target)) }
        await quiet()
        let key = Int.random(in: 0..<4, using: &random) == 0 ? feed.enqueue("mine") : nil
        let writtenFirst = Bool.random(using: &random)
        if let key, writtenFirst { await feed.deliver(key) }
        let visit = await turn(Bool.random(using: &random) ? .newFirst : .oldFirst, feed, cancelling: opening)
        for _ in 0..<Int.random(in: 0...5, using: &random) {
            let seq = await Int.random(in: 1...server.newest, using: &random)
            await server.edit(seq)
            await store.handle(server.change(seq))
        }
        if let key, !writtenFirst { await feed.deliver(key) }
        await held.release.raise()
        await opening.value
        await visit.value
        await feed.followUp?.value
        await server.dropHolds()
        let stored = await server.rows.contains { $0.key == key }
        #expect(feed.jumpSeq == Int64(target) || feed.failedTarget == Int64(target) || stored)
    }

    /// Where the person is, as the screen has it: by what they did and the rows they saw, never by what the feed
    /// thinks of it.
    @MainActor
    private struct Person {
        /// Above the newest row: a jump or a page led there, or they scrolled up.
        private(set) var isUp = false
        /// The channel closed while the page below was on its way. Open again, the feed has a button there, and it is
        /// theirs to press: they never came to the end.
        private(set) var facesButton = false
        private var arrivals = FeedArrivals()

        /// The rows may have changed: the screen follows for somebody at the end, and for an own message.
        mutating func draw(_ feed: MessageFeed) {
            let own = feed.messages.last?.authorId == ada
            guard arrivals.newestChanged(
                to: feed.messages.last?.seq, baseline: feed.arrivalBaseline, follows: !isUp || own)
            else { return }
            goDown(feed)
        }

        mutating func goDown(_ feed: MessageFeed) {
            (isUp, facesButton) = (false, false)
            feed.followEnd()
        }

        /// The screen scrolls to the row of a jump, which can be the newest one.
        mutating func land(_ feed: MessageFeed) {
            draw(feed)
            facesButton = false
            isUp = feed.jumpSeq.map { $0 < feed.messages.last?.seq ?? 0 } ?? false
            if !isUp { feed.followEnd() }
        }

        /// A page came below the row they were at.
        mutating func paged() { (isUp, facesButton) = (true, false) }

        /// They scroll up as soon as they see the last row.
        mutating func scrollUp(_ feed: MessageFeed) {
            guard feed.outbox.isEmpty, !feed.isClosed, let last = feed.messages.last else { return }
            feed.noteRow(last, shown: true)
            feed.noteRow(last, shown: false)
            isUp = true
        }

        /// They came down to the last row, and the one below it appears: it brings a page, or nothing follows. They are
        /// not left to wait there for the newest messages, which would skip what is between (UL-1119).
        private mutating func readOn(_ feed: MessageFeed) async {
            // After a failure a button stands there, and a page under way is that page.
            guard feed.hasNewer, !feed.newerFailed, !feed.loadingNewer else { return }
            let last = feed.messages.last?.seq
            await feed.newerRowAppeared()
            let goesOn = feed.messages.last?.seq != last
            #expect(goesOn || !feed.hasNewer || feed.newerFailed || feed.isClosed, "no page below \(last ?? 0)")
            if goesOn { paged() }
            facesButton = feed.isClosed && feed.newerFailed
        }

        /// The last rows are on screen for some time, then the person scrolls up from them.
        mutating func look(_ feed: MessageFeed, during time: () async -> Void) async -> Set<Int> {
            // A closed channel shows no rows.
            let rows = feed.isClosed ? [] : feed.messages.suffix(5)
            // An unsent message stands below them.
            let seesEnd = feed.outbox.isEmpty && !rows.isEmpty
            let comesDown = seesEnd && isUp
            if seesEnd { isUp = false }
            for row in rows { feed.noteRow(row, shown: true) }
            if comesDown { await readOn(feed) }
            await time()
            draw(feed)
            // When the channel closes meanwhile, the rows go by themselves.
            if seesEnd, !feed.isClosed, let last = feed.messages.last, rows.contains(where: { $0.seq == last.seq }) { isUp = true }
            for row in feed.messages { feed.noteRow(row, shown: false) }
            return Set(rows.compactMap(\.seq).map(Int.init))
        }
    }

    /// The orders of the normal run. `FEED_SEEDS=10000`, with `FEED_FROM=2000` or without, runs that many others.
    nonisolated private static let orders: [UInt64] = {
        func number(_ name: String) -> UInt64? { ProcessInfo.processInfo.environment[name].flatMap(UInt64.init) }
        let from = number("FEED_FROM") ?? 0
        if let count = number("FEED_SEEDS") { return Array(from..<from + count) }
        // UL-1119: in the first four a person who is up misses more than a page at the end, in the next one a
        // notification fails to open over the place of an earlier visit, in the last two they scroll up there and come down.
        return Array(0..<15) + [95, 132] + [83, 142, 268, 293, 1899, 24, 145]
    }()

    /// Random work with lost events, failing requests, drops and absences. Whatever happened, one
    /// more list answer and some time bring the feed and the count to the server's real state, and
    /// no mark ever covers a foreign message that was never shown. Somebody at the end gets there without
    /// doing anything. Somebody up in the rows keeps them when more than a page was missed: the button down
    /// counts what follows, nothing is asked meanwhile, and the feed goes on once they are at the last row.
    @Test(arguments: orders) func anyOrderEndsAtTheServersState(seed: UInt64) async {
        var random = SeededRandom(mixing: seed)
        // Apart, so that the steps of an order stay what they were.
        var extra = SeededRandom(mixing: seed &+ 1 << 40)
        let feed = await open(60, read: 55)
        feed.pendingChangesLimit = 2
        var shown: Set<Int> = []
        var person = Person()
        person.draw(feed)
        for _ in 0..<40 {
            switch Int.random(in: 0..<23, using: &random) {
            case 0, 1, 2: await arrive(server.post())
            case 3: await server.post(Int.random(in: 1...3, using: &random))
            case 4: await server.post(by: ada)
            case 14: await server.post(Int.random(in: 1...30, using: &random), by: ada)
            case 15: await server.post(Int.random(in: 40...70, using: &random))
            case 16: await feed.loadOlder()
            case 17, 18, 19:
                let seq = await Int.random(in: 1...server.newest, using: &random)
                if Bool.random(using: &random) { await server.edit(seq) } else { await server.delete(seq) }
                // While the lists miss the channel, its events may stop.
                if await server.listed || Bool.random(using: &random) { await store.handle(server.change(seq)) }
            case 20, 21:
                // Neither the message for the first screen nor the newest page for the second: an old window stays.
                if Int.random(in: 0..<3, using: &extra) == 0 { await server.fail("/messages", times: 2) }
                await turnDuringAJump(feed, using: &random)
                person = Person()
                person.land(feed)
                // At the last row the one below it is on screen as well.
                if !person.isUp, feed.hasNewer, !feed.isClosed {
                    let last = feed.messages.last?.seq
                    await feed.newerRowAppeared()
                    if feed.messages.last?.seq != last { person.paged() }
                    if !person.isUp, feed.hasNewer, Bool.random(using: &extra) { person.scrollUp(feed) }
                }
            case 5: await directory.load(workspace: "team")
            case 6: await store.connect()
            case 7:
                if await feed.jumpTo(seq: Int64.random(in: 1...Int64(server.newest), using: &random)) { person.land(feed) }
            case 8: if await feed.jumpToLatest() { person.goDown(feed) }
            case 9:
                let last = feed.messages.last?.seq
                await feed.loadNewer()
                if feed.messages.last?.seq != last { person.paged() }
            case 10: await server.fail("/messages", times: 1)
            case 11:
                if let key = feed.enqueue("mine") {
                    // Under a window it stands apart from the end until it is stored: they are still in the history.
                    if !feed.hasNewer { person.goDown(feed) }
                    await feed.deliver(key)
                }
            case 12:
                await server.list(Bool.random(using: &random))
                await directory.load(workspace: "team")
            default:
                shown.formUnion(await person.look(feed) { await pass(seconds: 2) })
            }
            person.draw(feed)
            if Bool.random(using: &random) { await pass(seconds: 1) }
            person.draw(feed)
            let (pointer, rows) = (await server.pointer, await server.rows)
            #expect(rows.allSatisfy { $0.seq <= 55 || $0.seq > pointer || $0.author == ada || shown.contains($0.seq) })
        }
        await server.heal()
        await server.list(true)
        // The outbox may still have a message to send again; it must not come after `newest`.
        #expect(await pass(upTo: 1300) { signedIn.outbox?.busyChannels.isEmpty ?? true })
        await server.post()
        await directory.load(workspace: "team")
        person.draw(feed)
        // Somebody at the end presses nothing.
        if feed.hasNewer, person.isUp || person.facesButton && feed.newerFailed, await feed.jumpToLatest() { person.goDown(feed) }
        let newest = await server.newest
        // A live message past a hole is no part of them: it goes, and comes back with what is between.
        let rows = unbroken(feed)
        let isThere = await pass(upTo: 130) { feed.messages.last?.seq == Int64(newest) && !feed.hasNewer }
        if person.isUp {
            #expect(Set(rows).isSubset(of: seqs(feed)), "the rows of somebody up in them stay")
            if !isThere { await goOnFromTheRowsThatStayed(feed, rows, newest: newest, person: &person) }
        }
        #expect(
            feed.messages.last?.seq == Int64(newest) && !feed.hasNewer,
            "\(seqs(feed).last ?? 0) of \(newest), up: \(person.isUp)")
        let loaded = seqs(feed)
        #expect(loaded == Array((loaded.first ?? 0)...newest))
        #expect(await pass(upTo: 130) { await feed.unreadCount == server.unread })
        #expect(await pass(upTo: 130) { await differs(feed).isEmpty })
        // And then it is quiet, after the last mark and the last look at the end.
        await pass(seconds: 130)
        let asked = await server.asked.count
        await pass(seconds: 130)
        #expect(await server.asked.count == asked)
    }

    /// The rows up to the first hole.
    private func unbroken(_ feed: MessageFeed) -> [Int] {
        let rows = seqs(feed)
        return rows.enumerated().prefix { $0.element == rows[0] + $0.offset }.map(\.element)
    }

    /// The feed stays short of its end for a [person] up in its [rows]. They see all of that, and go down.
    private func goOnFromTheRowsThatStayed(
        _ feed: MessageFeed, _ rows: [Int], newest: Int, person: inout Person
    ) async {
        #expect(seqs(feed) == rows)
        #expect(newest - (rows.last ?? 0) > 50, "a page would have joined them")
        #expect(feed.hasNewer && feed.newBelowCount == newest - (rows.last ?? 0))
        let asked = await server.asked.count
        await pass(seconds: 200)
        #expect(await server.asked.count == asked)
        #expect(seqs(feed) == rows)
        person.goDown(feed)
        _ = await pass(upTo: 130) { feed.messages.last?.seq == Int64(newest) && !feed.hasNewer }
    }
}

struct SeededRandom: RandomNumberGenerator {
    private var state: UInt64

    /// The state goes on by a constant, so near seeds are mixed first: otherwise they would give one
    /// sequence, shifted.
    init(mixing seed: UInt64) {
        state = seed &* 0xD134_2543_DE82_EF95
        state = next() ^ (next() << 1)
    }

    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}
