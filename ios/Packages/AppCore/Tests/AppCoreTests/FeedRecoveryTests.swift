import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"

private func messageID(_ seq: Int) -> String { "0190f5c4-0000-7000-9000-\(String(format: "%012d", seq))" }

/// What a request can meet instead of its answer.
private struct Fault: Equatable, Sendable {
    var status: Int
    var code = "server.internal"
    var retryAfter: Int?

    static let offline = Fault(status: 0)
    static let unavailable = Fault(status: 503)
    static let limited = Fault(status: 429, code: "request.rate_limited", retryAfter: 40)
    static let forbidden = Fault(status: 403, code: "channel.forbidden")
    static let missing = Fault(status: 404, code: "channel.not_found")
}

/// One channel as the server has it, a project channel or a direct message.
private actor Server: ClientTransport {
    struct Row: Sendable {
        let seq: Int
        let author: String
        let key: String
        var version = 1
    }

    private(set) var rows: [Row] = []
    private(set) var pointer = 0
    private(set) var asked: [String] = []
    /// Requests without an answer yet.
    private(set) var out = 0
    /// The reader may read the channel; the lists name it.
    private var readable = true
    private var listed = true
    private let direct: Bool
    private var faults: [(part: String, left: Int, fault: Fault)] = []
    private var holds: [(part: String, reached: Flag, release: Flag)] = []
    private var travelling: [Flag] = []

    init(direct: Bool) { self.direct = direct }

    var newest: Int { rows.last?.seq ?? 0 }
    var unread: Int { rows.count { $0.seq > pointer && $0.author != ada } }
    /// Pages of the feed; not the question whether the channel is lost (UL-945).
    var pages: Int { asked.count { Self.isPage($0) } }
    private static func isPage(_ line: String) -> Bool {
        line.hasPrefix("GET ") && line.contains("/messages") && !line.contains("/replies") && !line.hasSuffix("?limit=1")
    }
    /// What the reader was told about the access, in the order of the answers. [number]: of the request. [asked]: how many
    /// had come by then.
    private(set) var told: [(number: Int, isLetIn: Bool, asked: Int)] = []
    /// The last refusal is newer than all that was let in: only what is asked for after it is heard opens the channel.
    func isRefused(since count: Int) -> Bool {
        guard let last = told.dropFirst(count).last(where: { !$0.isLetIn }) else { return false }
        return !told.contains { $0.isLetIn && $0.number > last.asked }
    }
    /// The lists that named the channel, by the number of the request.
    private(set) var named: [Int] = []

    @discardableResult func post(_ count: Int = 1, by author: String = grace) -> Int {
        for _ in 0..<count { rows.append(Row(seq: newest + 1, author: author, key: "key-\(newest + 1)")) }
        return newest
    }
    func edit(_ seq: Int) { rows[seq - 1].version += 1 }
    /// Replies to the first message, by version.
    private var replies: [Int] = []
    func reply(_ count: Int) { replies += Array(repeating: 1, count: count) }
    func editReply(_ seq: Int) { replies[seq - 1] += 1 }
    private func replyWire(_ seq: Int) -> String {
        let id = String(format: "0190f5c4-0000-7000-b000-%012d", seq)
        return #"{"id":"\#(id)","parentId":"\#(messageID(1))","threadSeq":\#(seq),"channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"\#(id)","body":"r\#(replies[seq - 1])","createdAt":"2026-12-10T10:00:00.000Z","version":\#(replies[seq - 1]),"editedAt":null,"deletedAt":null,"deletedByModerator":false,"tasks":[]}"#
    }
    /// The reader has saved the second message.
    private var saves = false
    private var hasMoreSaved = false
    private var savedPageIsEmpty = false
    func save(more: Bool, empty: Bool = false) { (saves, hasMoreSaved, savedPageIsEmpty) = (true, more, empty) }
    /// It has an image that the server has not looked at yet.
    func setPending(_ seq: Int) { pending = seq }
    private var pending: Int?
    func read(through seq: Int) { pointer = max(pointer, seq) }
    func set(readable: Bool, listed: Bool? = nil) {
        self.readable = readable
        self.listed = listed ?? self.listed
    }
    /// The next [times] requests whose path contains [part], or ends with it before a "$", meet [fault].
    func fail(_ part: String, _ fault: Fault, times: Int = .max) { faults.append((part, times, fault)) }
    /// [part]: its fault stays, and no request gets in between.
    func heal(except part: String? = nil) { faults.removeAll { $0.part != part } }
    /// Lets every answer go.
    func release() async {
        for one in holds.map(\.release) + travelling { await one.raise() }
        (holds, travelling) = ([], [])
    }
    /// The next request whose path contains [part] is answered from the state of now, and the answer
    /// travels until it is released.
    /// [part] as in `fail`.
    /// [evenCancelled]: the answer was there before its request was cancelled.
    func hold(_ part: String, evenCancelled: Bool = false) -> (reached: Flag, release: Flag) {
        let flags = (reached: Flag(), release: Flag())
        if evenCancelled { firm.append(flags.release) }
        holds.append((part, flags.reached, flags.release))
        return flags
    }

    private var firm: [Flag] = []

    func event(_ seq: Int) -> SocketEvent {
        SocketEvent(payload: #"["message:new",{"message":\#(wire(rows[seq - 1]))}]"#)!
    }
    func change(_ seq: Int) -> SocketEvent {
        SocketEvent(payload: #"["message:updated",{"message":\#(wire(rows[seq - 1]))}]"#)!
    }

    private func wire(_ row: Row, page: Bool = false) -> String {
        // The first message has a reaction, a task and a thread.
        let extras = page && row.seq == 1
            ? #","reactions":[{"emoji":"👍","count":1,"mine":false}],"tasks":[{"key":"BE-1","projectKey":"BE","title":"Fix it","status":"TODO"}]"#
            : page && row.seq == pending
                ? #","attachments":[{"fileId":"0190f5c4-0000-7000-a000-000000000001","name":"a.png","mime":"image/png","size":5,"status":"PENDING","width":null,"height":null}]"#
                : ""
        return #"{"id":"\#(messageID(row.seq))","seq":"\#(row.seq)","channelId":"\#(channel)","authorId":"\#(row.author)","clientMsgId":"\#(row.key)","body":"v\#(row.version)","createdAt":"2026-12-10T10:00:00.000Z","version":\#(row.version),"editedAt":null,"deletedAt":null,"deletedByModerator":false\#(extras)}"#
    }

    private func page(_ rows: some Collection<Row>, more: Bool, moreAfter: Bool? = nil) -> String {
        let after = moreAfter.map { #","hasMoreAfter":\#($0)"# } ?? ""
        return #"{"messages":[\#(rows.map { wire($0, page: true) }.joined(separator: ","))],"hasMore":\#(more)\#(after)}"#
    }

    private func messages(_ path: String) -> String {
        func number(_ name: String) -> Int? {
            path.components(separatedBy: name + "=").dropFirst().first.flatMap { Int($0.prefix { $0.isNumber }) }
        }
        let limit = number("limit") ?? 50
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
        let counts = #""lastReadSeq":"\#(pointer)","unreadCount":\#(unread),"mentionCount":0"#
        if path.hasSuffix("/projects") {
            return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
        }
        if path.hasSuffix("/projects/BE/channels") {
            guard listed, !direct else { return (200, "[]") }
            return (200, #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,\#(counts)}]"#)
        }
        if path.hasSuffix("/direct-messages") {
            guard listed, direct else { return (200, "[]") }
            return (200, #"[{"channelId":"\#(channel)","peer":{"userId":"\#(grace)","name":"Grace","active":true},\#(counts)}]"#)
        }
        if path.hasSuffix("/presence") { return (200, #"{"onlineUserIds":["\#(grace)"]}"#) }
        if path.contains("/saved-messages"), path.hasPrefix("/api/workspaces/"), saves {
            let item = #"{"savedAt":"2026-12-10T10:10:00.000Z","channel":{"id":"\#(channel)","type":"PUBLIC","name":"general","projectKey":"BE"},"message":\#(wire(rows[1]))}"#
            return (200, #"{"items":[\#(savedPageIsEmpty ? "" : item)],"nextCursor":\#(hasMoreSaved ? #""next""# : "null")}"#)
        }
        if path.hasPrefix("/api/workspaces/"), !path.contains(channel) { return (200, "[]") }
        guard readable else { return (404, #"{"statusCode":404,"code":"channel.not_found","message":"no"}"#) }
        if method == "GET", path.hasSuffix("/team/channels/\(channel)") {
            return (200, #"{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"canManageChannel":true}"#)
        }
        if path.hasSuffix("/members") {
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[{"userId":"\#(grace)","name":"Grace","role":"MEMBER","canRemove":false},{"userId":"\#(ada)","name":"Ada","role":"MEMBER","canRemove":false}]}"#)
        }
        if path.hasSuffix("/read") {
            let seq = body.firstMatch(of: /"seq"\s*:\s*"(\d+)"/).flatMap { Int($0.output.1) } ?? 0
            read(through: min(seq, newest))
            return (200, #"{"channelId":"\#(channel)","lastReadSeq":"\#(pointer)","unreadCount":\#(unread),"mentionCount":0}"#)
        }
        if path.hasSuffix("/saved-messages") {
            return (200, #"{"messageIds":[\#(saves ? "\"\(messageID(2))\"" : "")]}"#)
        }
        if path.hasSuffix("/saved") { return (204, "") }
        if path.contains("/replies") {
            func number(_ name: String) -> Int? {
                path.components(separatedBy: name + "=").dropFirst().first.flatMap { Int($0.prefix { $0.isNumber }) }
            }
            let (after, limit) = (number("afterThreadSeq") ?? 0, number("limit") ?? 50)
            let through = min(replies.count, after + limit)
            let page = after < through ? (after + 1...through).map(replyWire) : []
            return (200, #"{"root":\#(wire(rows[0])),"replies":[\#(page.joined(separator: ","))],"hasMore":\#(through < replies.count)}"#)
        }
        if path.hasSuffix("/pins") { return (200, #"{"pins":[]}"#) }
        if method == "POST", path.hasSuffix("/messages") {
            let key = body.firstMatch(of: /"clientMsgId"\s*:\s*"([0-9a-f-]+)"/).map { String($0.output.1) } ?? ""
            if !rows.contains(where: { $0.key == key }) { rows.append(Row(seq: newest + 1, author: ada, key: key)) }
            return (201, wire(rows.first { $0.key == key }!))
        }
        if path.contains("/messages") { return (200, messages(path)) }
        return (200, "[]")
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        var text = ""
        if let body { text = try await String(collecting: body, upTo: 1 << 20) }
        let (method, path) = (request.method.rawValue, request.path ?? "")
        asked.append("\(method) \(path)")
        out += 1
        defer { out -= 1 }
        let number = asked.count
        stopAtCap(number)
        var (status, answer) = (0, "")
        var headers: [HTTPField.Name: String] = [:]
        let index = faults.firstIndex {
            let line = "\(method) \(path)"
            return $0.left > 0 && ($0.part.hasSuffix("$") ? line.hasSuffix($0.part.dropLast()) : line.contains($0.part))
        }
        // What is refused is not done either; the answer of another failure is only lost.
        if index.map({ !(400..<500).contains(faults[$0].fault.status) }) ?? true { (status, answer) = self.answer(method, path, text) }
        if let index {
            faults[index].left -= 1
            let fault = faults[index].fault
            (status, answer) = (fault.status, #"{"statusCode":\#(fault.status),"code":"\#(fault.code)","message":"no"}"#)
            headers[.retryAfter] = fault.retryAfter.map(String.init)
        }
        if let index = holds.firstIndex(where: { $0.part.hasSuffix("$") ? path.hasSuffix($0.part.dropLast()) : path.contains($0.part) }) {
            let hold = holds.remove(at: index)
            travelling.append(hold.release)
            await hold.reached.raise()
            if firm.contains(where: { $0 === hold.release }) {
                await Task { await hold.release.untilRaised() }.value
            } else {
                await hold.release.untilRaised()
            }
        }
        if path.contains(channel) {
            if status == 200, path.contains("/messages") || path.hasSuffix("/read"), !path.contains("/replies") {
                told.append((number, true, asked.count))
            }
            // The question whether the channel is lost can be refused without the feed hearing of it.
            if [403, 404].contains(status), answer.contains(#""channel."#), !path.hasSuffix("/messages?limit=1") { told.append((number, false, asked.count)) }
        }
        if status == 200, answer.contains(channel), path.hasSuffix(direct ? "/direct-messages" : "/channels") { named.append(number) }
        if status == 0 { throw URLError(.notConnectedToInternet) }
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        for (name, value) in headers { response.headerFields[name] = value }
        return (response, HTTPBody(Data(asOfApi(status, answer).utf8)))
    }
}

@MainActor
private final class RecoveryWorld {
    let server: Server
    let clock = ManualClock()
    let screen = MessageFeed.ReadingScreen(window: UUID())
    let outbox: Outbox
    let directory: ChannelDirectory
    let store: RealtimeStore
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))

    init(_ count: Int = 3, direct: Bool = false) async {
        server = Server(direct: direct)
        let api: SessionClient = client(server, tokens)
        let outbox = Outbox(client: api.current, accountID: ada, clock: clock)
        self.outbox = outbox
        directory = ChannelDirectory(
            client: api, outbox: { outbox },
            // Its own folder: other tests empty the usual one.
            uploads: UploadSupport(root: FileManager.default.temporaryDirectory.appending(path: "closed-\(UUID().uuidString)")),
            clock: clock)
        store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([]), currentUserID: { ada }, token: { "a1" }, refreshToken: {})
        await server.post(count)
        await server.read(through: count)
        await directory.load(workspace: "team")
    }

    var feed: MessageFeed { directory.feed(for: channel, authorID: ada)! }

    /// The channel open on screen, with its newest row in view.
    @discardableResult func open(on screen: MessageFeed.ReadingScreen? = nil) async -> MessageFeed {
        let screen = screen ?? self.screen
        let feed = feed
        feed.setReadingActive(true, on: screen)
        await feed.beginVisit(unread: directory.unread(for: channel), on: screen)
        if let last = feed.messages.last?.seq { feed.noteVisible(seq: last, on: screen) }
        return feed
    }

    func seqs() -> [Int] { feed.timeline.compactMap(\.seq).map(Int.init) }

    /// All that the reader can see of the channel.
    var shown: [String] {
        inside + [directory.title(for: channel)].compactMap { $0 }
            + (directory.isPeerOnline(in: channel) ? ["online"] : [])
    }

    /// Without what a list brings back before the feed: the name and the dot.
    var inside: [String] {
        let feed = feed
        let rows = feed.timeline
        var all = rows.map { "\($0.seq ?? 0) \($0.body)" }
        all += rows.flatMap { feed.reactions(of: $0).map(\.emoji) + feed.tasks(of: $0).map(\.title) }
        all += feed.names.values.sorted() + feed.mentionCandidates.map(\.name)
        for thread in feed.threads.values where thread.root != nil { all.append("thread") }
        if feed.unreadBar != nil { all.append("bar") }
        return all
    }

    func arrive(_ seq: Int) async { await store.handle(server.event(seq)) }

    func removed() async {
        await store.handle(SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(channel)"]}]"#)!)
    }

    /// Runs the clock on, a second at a time.
    func pass(seconds: Int, step: Int = 1) async {
        for _ in 0..<(seconds / step) {
            await quiet(rounds: 2)
            clock.advance(by: .seconds(step))
        }
        await quiet(rounds: 4)
    }

    func pass(upTo seconds: Int, until condition: () async -> Bool) async -> Bool {
        for _ in 0..<seconds {
            if await condition() { return true }
            await pass(seconds: 1)
        }
        return await condition()
    }

    /// The steps of UL-1052: the newest page is on its way, a reconnect cannot read what came meanwhile,
    /// the page comes, and the read of what follows it meets [fault] as well.
    func getStuck(_ fault: Fault) async {
        let feed = feed
        let page = await server.hold("/messages")
        let loading = Task { await feed.loadLatest() }
        #expect(await eventually { await page.reached.raised == 1 })
        await server.post()
        await server.fail("afterSeq", fault, times: 2)
        await store.connect()
        await page.release.raise()
        _ = await loading.value
        #expect(feed.hasNewer && feed.newerFailed)
    }
}

@MainActor
struct FeedRecoveryTests {
    // MARK: UL-1052

    /// The read of what followed the newest page failed: the reader at the end gets the next messages
    /// all the same.
    @Test(arguments: [Fault.unavailable, .offline, .limited, .forbidden])
    fileprivate func aFailedReadForwardIsMadeUpFor(fault: Fault) async {
        let world = await RecoveryWorld()
        await world.open()
        await world.getStuck(fault)
        await world.arrive(world.server.post())
        #expect(await world.pass(upTo: 60) { world.seqs() == [1, 2, 3, 4, 5] })
        #expect(!world.feed.hasNewer && !world.feed.newerFailed)
        await world.arrive(world.server.post())
        #expect(await world.pass(upTo: 5) { world.seqs().last == 6 })
    }

    /// The same by a reconnect.
    @Test(arguments: [Fault.unavailable, .offline])
    fileprivate func aReconnectMakesUpForAFailedReadForward(fault: Fault) async {
        let world = await RecoveryWorld()
        await world.open()
        await world.getStuck(fault)
        await world.store.connect()
        #expect(world.store.state == .connected)
        #expect(world.seqs() == [1, 2, 3, 4])
    }

    /// Every further failure makes the pause longer, up to a minute.
    @Test(arguments: [Fault.unavailable, .offline, .missing])
    fileprivate func aServerThatGoesOnFailingIsNotFlooded(fault: Fault) async {
        let world = await RecoveryWorld()
        await world.open()
        await world.getStuck(fault)
        await world.server.fail("/messages", fault)
        // The socket's own repeats would come on top of the feed's.
        #expect(await !world.feed.catchUp())
        let pages = await world.server.pages
        await world.pass(seconds: 600)
        // The socket's repeats hear that the feed is not there yet, and ask nothing.
        let now = await world.server.pages
        #expect(await !world.feed.catchUp())
        #expect(await world.server.pages == now)
        // Two questions, the rows from before the reconnect and what follows them.
        let asked = await world.server.pages - pages
        #expect(asked <= 32)
        await world.server.heal()
        #expect(await world.pass(upTo: 130) { world.seqs() == [1, 2, 3, 4] })
        #expect(!world.feed.hasNewer)
    }

    /// The read of the kept rows makes way for another load, and does not begin with short pauses again.
    @Test func aLoadInBetweenDoesNotShortenThePause() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.getStuck(.unavailable)
        await world.server.fail("/messages", .unavailable)
        // Again, now that no read of the rows can succeed in between.
        world.store.apply(.reconnecting)
        await world.store.connect()
        await world.pass(seconds: 200)
        func rowReads() async -> Int { await world.server.asked.count { $0.hasSuffix("afterSeq=0") } }
        // Right after a read of the rows, so that none is due while the page sets out.
        let earlier = await rowReads()
        #expect(await world.pass(upTo: 70) { await rowReads() > earlier })
        await world.pass(seconds: 3)
        let page = await world.server.hold("/messages")
        let loading = Task { await feed.loadLatest() }
        #expect(await eventually { await page.reached.raised == 1 })
        let before = await rowReads()
        await world.pass(seconds: 70)
        #expect(await rowReads() == before)
        await page.release.raise()
        _ = await loading.value
        await world.pass(seconds: 50)
        #expect(await rowReads() == before + 1)
        // A new connection asks at once, and then with short pauses.
        world.store.apply(.reconnecting)
        await world.store.connect()
        let connected = await rowReads()
        await world.pass(seconds: 8)
        #expect(await rowReads() >= connected + 3)
    }

    /// An answer ends the long pauses: one to the read of the rows, or another load that has them all.
    @Test(arguments: [true, false])
    func anAnswerMakesThePauseShortAgain(byRows: Bool) async {
        let world = await RecoveryWorld(byRows ? 70 : 3)
        let feed = await world.open()
        await feed.loadOlder()
        func reads() async -> Int { await world.server.asked.count { $0.contains("afterSeq=") } }
        world.store.apply(.reconnecting)
        await world.store.connect()
        #expect(await world.pass(upTo: 5) { await reads() > 0 })
        await world.pass(seconds: 5)
        world.store.apply(.reconnecting)
        await world.server.fail("/messages", .unavailable)
        await world.store.connect()
        await world.pass(seconds: 100)
        await world.server.heal()
        if byRows {
            // The first page of the rows comes, the second does not.
            let page = await world.server.hold("afterSeq=0")
            #expect(await world.pass(upTo: 61) { await page.reached.raised == 1 })
            await world.server.fail("/messages", .unavailable)
            await page.release.raise()
        } else {
            await feed.loadLatest()
            await world.pass(seconds: 61)
            await world.server.fail("/messages", .unavailable)
            feed.noteRefused()
        }
        let before = await reads()
        await world.pass(seconds: 9)
        #expect(await reads() >= before + 4)
    }

    /// The rows kept through a reconnect are read again no sooner than that either.
    @Test func theRowsWaitForTheServersTimeToo() async {
        let world = await RecoveryWorld(70)
        let feed = await world.open()
        await feed.loadOlder()
        await world.server.fail("afterSeq=0", .limited, times: 1)
        func asked() async -> Int { await world.server.asked.count { $0.hasSuffix("afterSeq=0") } }
        await world.store.connect()
        #expect(await world.pass(upTo: 5) { await asked() == 1 })
        await world.pass(seconds: 30)
        #expect(await asked() == 1)
        #expect(await world.pass(upTo: 15) { await asked() == 2 })
    }

    /// Another request met the limit while the feed waited for its own pause. A press goes out all the same.
    @Test(arguments: [true, false]) func aLaterLimitHoldsWhatWaitsAlready(byEnd: Bool) async {
        let world = await RecoveryWorld(byEnd ? 3 : 70)
        let feed = await world.open()
        if byEnd { await world.getStuck(.unavailable) } else {
            await feed.loadOlder()
            await world.server.fail("afterSeq=0", .unavailable, times: 2)
            await world.store.connect()
            #expect(await world.pass(upTo: 5) { await world.server.asked.contains { $0.hasSuffix("afterSeq=0") } })
        }
        await world.server.fail("/messages$", .limited, times: 1)
        await feed.loadLatest()
        await world.server.heal()
        let pages = await world.server.pages
        await world.pass(seconds: 38)
        #expect(await world.server.pages == pages)
        await feed.loadNewer()
        if byEnd { #expect(await world.server.pages == pages + 1) }
        #expect(await world.pass(upTo: 5) { await world.server.pages > pages })
    }

    /// The socket's repeats wait for the server's time too, also for a feed that is at its end or has no page yet.
    @Test(arguments: ["at the end", "never read", "not at its place"]) func theRepeatsOfAConnectWaitForTheServer(feedIs: String) async {
        let world = await RecoveryWorld(100)
        let limit = Fault(status: 429, code: "request.rate_limited", retryAfter: 3600)
        if feedIs == "never read" { await world.server.fail("/messages", limit, times: 1) }
        let feed = world.feed
        if feedIs == "not at its place" {
            // Opened at a message that was posted right after the page around it was read, and what follows that
            // page meets the limit.
            let window = await world.server.hold("aroundSeq")
            let visit = Task { await feed.beginVisit(unread: nil, target: 101, on: world.screen) }
            #expect(await until { await window.reached.raised == 1 })
            await world.server.post()
            await world.store.handle(await world.server.event(101))
            await world.server.fail("afterSeq", limit, times: 1)
            await window.release.raise()
            await visit.value
            #expect(feed.hasNewer && feed.failedTarget == 101)
        } else {
            await world.open()
        }
        if feedIs == "at the end" {
            await world.server.post()
            await world.server.fail("/messages", limit, times: 1)
            await world.store.connect()
        }
        let pages = await world.server.pages
        for _ in 0..<5 {
            #expect(await !feed.catchUp())
            await world.pass(seconds: 600, step: 60)
        }
        #expect(await world.server.pages == pages)
        // A press goes out all the same.
        await feed.loadOlder()
        await world.pass(seconds: 600, step: 60)
        #expect(await feed.catchUp())
        #expect(await world.pass(upTo: 5) { world.seqs().last == (feedIs == "never read" ? 100 : 101) })
    }

    /// The look for the image that a message waits for is the feed's own request as well.
    @Test func thePicturesWaitForTheServersTimeToo() async {
        let world = await RecoveryWorld()
        await world.server.setPending(2)
        await world.open()
        await world.server.fail("aroundSeq", .limited, times: 1)
        func reads() async -> Int { await world.server.asked.count { $0.contains("aroundSeq") } }
        #expect(await world.pass(upTo: 5) { await reads() == 1 })
        await world.pass(seconds: 38)
        #expect(await reads() == 1)
        #expect(await world.pass(upTo: 5) { await reads() == 2 })
    }

    /// A page that the reader asked for is on its way: the feed's own step waits for it.
    @Test func theFeedDoesNotReplaceAPageUnderWay() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.getStuck(.unavailable)
        let page = await world.server.hold("afterSeq=3")
        let loading = Task { await feed.loadNewer() }
        #expect(await eventually { await page.reached.raised == 1 })
        let latest = await world.server.asked.count { $0.hasSuffix("/messages") }
        await world.pass(seconds: 10)
        #expect(await !feed.catchUp())
        #expect(await world.server.asked.count { $0.hasSuffix("/messages") } == latest)
        await page.release.raise()
        await loading.value
        #expect(await world.pass(upTo: 10) { world.seqs() == [1, 2, 3, 4] && !feed.hasNewer })
    }

    /// The store is not told that all is here while the feed is short of its end; it says so once it is.
    @Test func aFeedShortOfItsEndIsNotComplete() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.getStuck(.unavailable)
        await world.server.fail("/messages", .unavailable)
        world.store.apply(.reconnecting)
        await world.store.connect()
        #expect(world.store.state != .connected)
        await world.server.heal()
        #expect(await world.pass(upTo: 130) { !feed.hasNewer })
        #expect(await feed.catchUp())
    }

    /// Another load took the place of the reconnect's page, and the way to the end failed after it.
    @Test func aReplacedCatchUpDoesNotSayThatAllIsHere() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.post()
        let page = await world.server.hold("afterSeq")
        let catchUp = Task { await feed.catchUp() }
        #expect(await until { await page.reached.raised == 1 })
        await world.getStuck(.unavailable)
        await page.release.raise()
        #expect(await !catchUp.value)
        // A place in the history that the reader went to keeps nobody waiting.
        #expect(await world.pass(upTo: 5) { !feed.hasNewer })
        await world.server.post(150)
        let second = await world.server.hold("afterSeq")
        let other = Task { await feed.catchUp() }
        #expect(await until { await second.reached.raised == 1 })
        #expect(await feed.jumpTo(seq: 60))
        await second.release.raise()
        #expect(await other.value && feed.hasNewer)
    }

    /// The rows are asked about only after the server's time, also when the question comes up during it.
    @Test func aQuestionThatComesUpDuringThePauseWaits() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 5)
        await world.server.fail("/messages$", .limited, times: 1)
        await feed.loadLatest()
        let pages = await world.server.pages
        // Pins refused to the account make the feed read its rows again.
        feed.rereadAccess()
        await world.pass(seconds: 38)
        #expect(await world.server.pages == pages)
        #expect(await world.pass(upTo: 5) { await world.server.pages > pages })
    }

    /// Nonsense from the server does not stop the feed for ever.
    @Test func theServersTimeIsADayAtMost() async {
        let world = await RecoveryWorld()
        await world.open()
        await world.getStuck(Fault(status: 429, code: "request.rate_limited", retryAfter: 1_000_000_000))
        await world.pass(seconds: 86_000, step: 1000)
        #expect(world.feed.hasNewer)
        await world.pass(seconds: 1000, step: 500)
        #expect(await world.pass(upTo: 5) { world.seqs() == [1, 2, 3, 4] })
    }

    /// The server's own time counts, also against a reconnect.
    @Test func nothingIsAskedBeforeTheServersTime() async {
        let world = await RecoveryWorld()
        await world.open()
        await world.getStuck(.limited)
        let pages = await world.server.pages
        await world.pass(seconds: 20)
        await world.feed.catchUp()
        await world.pass(seconds: 18)
        #expect(await world.server.pages == pages)
        // The reader's own press goes out.
        await world.server.fail("afterSeq", .unavailable, times: 1)
        await world.feed.loadNewer()
        #expect(await world.server.pages == pages + 1)
        #expect(await world.pass(upTo: 5) { world.seqs() == [1, 2, 3, 4] })
    }

    /// A reader up in the history is left there, and the feed goes on once they are back at the end.
    @Test func aReaderUpInTheHistoryIsNotMoved() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        feed.noteVisible(seq: 1, on: world.screen)
        feed.noteHidden(seq: 3, on: world.screen)
        await world.getStuck(.unavailable)
        await world.pass(seconds: 5)
        let pages = await world.server.pages
        await world.arrive(world.server.post())
        await feed.catchUp()
        await world.pass(seconds: 100)
        #expect(await world.server.pages == pages)
        #expect(world.seqs() == [1, 2, 3] && feed.hasNewer && feed.newBelowCount > 0)
        #expect(!feed.followsEnd(on: world.screen))
        feed.noteVisible(seq: 3, on: world.screen)
        #expect(await world.pass(upTo: 5) { world.seqs() == [1, 2, 3, 4, 5] })
    }

    /// `hasNewer` is on purpose there.
    @Test func aPlaceInTheHistoryStays() async {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        #expect(await feed.jumpTo(seq: 75))
        // The last row of the window is on screen, and the page after it fails.
        feed.noteVisible(seq: 99, on: world.screen)
        await world.server.fail("afterSeq", .unavailable, times: 1)
        await feed.loadNewer()
        #expect(feed.newerFailed)
        let pages = await world.server.pages
        await feed.catchUp()
        await world.pass(seconds: 100)
        #expect(await world.server.pages == pages)
        #expect(world.seqs() == Array(50...99) && feed.hasNewer)
        // The reader goes on by themself, a page at a time.
        await feed.loadNewer()
        #expect(world.seqs().last == 149 && feed.hasNewer)
        await feed.catchUp()
        #expect(world.seqs().last == 149)
    }

    /// Stuck, the reader pages on: with more behind that page they are in the history.
    @Test func aPageTheReaderAskedForMakesItAPlaceInTheHistory() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.getStuck(.unavailable)
        await world.server.post(120)
        await feed.loadNewer()
        #expect(world.seqs().last == 53 && feed.hasNewer)
        feed.noteVisible(seq: 53, on: world.screen)
        await feed.catchUp()
        await world.pass(seconds: 10)
        #expect(world.seqs().last == 53 && feed.hasNewer)
    }

    @Test func aFeedFarBehindGoesToTheNewestPage() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.getStuck(.unavailable)
        await world.server.post(500)
        #expect(await world.pass(upTo: 5) { world.seqs().last == 504 && !feed.hasNewer })
        #expect(world.seqs() == Array(455...504))
    }

    /// Written in a window: the way back to the end fails, and only the own row is there.
    @Test func anOwnMessageWhoseEndDidNotComeLeadsThere() async throws {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        #expect(await feed.jumpTo(seq: 75))
        await world.server.post()
        let post = await world.server.hold("/messages")
        let key = try #require(feed.enqueue("mine"))
        let sending = Task { await feed.deliver(key) }
        #expect(await eventually { await post.reached.raised == 1 })
        await world.server.fail("/messages", .unavailable, times: 1)
        await post.release.raise()
        await sending.value
        #expect(await world.pass(upTo: 10) { !feed.hasNewer && world.seqs().last == 202 })
        await world.arrive(world.server.post())
        #expect(world.seqs().last == 203)
    }

    /// The last visit left a window of the history, and the newest page of this one did not come.
    @Test(arguments: [false, true]) func aVisitThatBeganWithAFailureGetsToTheEnd(reconnects: Bool) async {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        #expect(await feed.jumpTo(seq: 75))
        feed.readingEnded(on: world.screen)
        feed.endVisit(on: world.screen)
        await world.server.fail("/messages", .unavailable, times: 1)
        await world.open()
        #expect(feed.loadFailure != nil && feed.hasNewer && world.seqs() == Array(50...99))
        await feed.newerRowAppeared(on: world.screen)
        if reconnects { await feed.catchUp() }
        #expect(await world.pass(upTo: reconnects ? 0 : 5) { world.seqs().last == 200 && !feed.hasNewer })
        #expect(feed.loadFailure == nil)
    }

    /// The last visit left a window of the history, and this one was for a message that cannot be fetched: nobody
    /// chose to be in that window, so the feed gets to the end (UL-1119). The message is still offered.
    @Test(arguments: [false, true]) func aVisitThatCannotReachItsMessageGetsToTheEnd(reconnects: Bool) async {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        #expect(await feed.jumpTo(seq: 75))
        feed.readingEnded(on: world.screen)
        feed.endVisit(on: world.screen)
        await world.server.fail("aroundSeq", .unavailable, times: 1)
        await feed.beginVisit(unread: nil, target: 20, on: world.screen)
        #expect(feed.failedTarget == 20 && feed.hasNewer && world.seqs() == Array(50...99))
        // The screen would scroll to where the last visit had jumped, and the feed take the reader for one at the end.
        #expect(feed.jumpSeq == nil && feed.followsEnd(on: world.screen))
        // The row at the bottom is on screen at once. Its page would leave them in the history, with 51 still to come.
        await feed.newerRowAppeared(on: world.screen)
        if reconnects { await feed.catchUp() }
        #expect(await world.pass(upTo: reconnects ? 0 : 5) { world.seqs().last == 200 && !feed.hasNewer })
        #expect(feed.failedTarget == 20 && feed.loadFailure != nil)
        #expect(await feed.retryOpen())
        #expect(feed.jumpSeq == 20 && world.seqs().contains(20))
    }

    /// Scrolled up in that window, they read there: it stays, as any place they chose.
    @Test func aReaderUpInTheWindowOfAnEarlierVisitIsLeftThere() async {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        #expect(await feed.jumpTo(seq: 75))
        feed.readingEnded(on: world.screen)
        feed.endVisit(on: world.screen)
        await world.server.fail("aroundSeq", .unavailable, times: 1)
        await feed.beginVisit(unread: nil, target: 20, on: world.screen)
        feed.noteVisible(seq: 99, on: world.screen)
        feed.noteHidden(seq: 99, on: world.screen)
        let pages = await world.server.pages
        await feed.catchUp()
        await world.pass(seconds: 100)
        #expect(await world.server.pages == pages)
        #expect(world.seqs() == Array(50...99) && feed.hasNewer)
        // Nor is the page below kept from them.
        await feed.newerRowAppeared(on: world.screen)
        #expect(world.seqs() == Array(50...149) && feed.hasNewer)
    }

    /// The channel with [count] messages, opened in the window 50 to 99 that the last visit left: for a message that
    /// cannot be fetched, or for the newest page, which did not come.
    private func openInAnOldWindow(_ count: Int, forMessage: Bool) async -> RecoveryWorld {
        let world = await RecoveryWorld(count)
        let feed = await world.open()
        #expect(await feed.jumpTo(seq: 75))
        feed.readingEnded(on: world.screen)
        feed.endVisit(on: world.screen)
        await world.server.fail("/messages", .unavailable, times: 1)
        feed.setReadingActive(true, on: world.screen)
        await feed.beginVisit(unread: nil, target: forMessage ? 20 : nil, on: world.screen)
        #expect(feed.hasNewer && world.seqs() == Array(50...99))
        return world
    }

    /// They scroll up in that window, read, and come down. The last row counts as shown before the one below it
    /// appears. The next page comes, and nothing is skipped.
    @Test(arguments: [120, 500], [false, true])
    func aReaderWhoComesDownInAnOldWindowReadsOn(count: Int, forMessage: Bool) async {
        let world = await openInAnOldWindow(count, forMessage: forMessage)
        let feed = world.feed
        feed.noteVisible(seq: 99, on: world.screen)
        await feed.newerRowAppeared(on: world.screen)
        for seq in Int64(60)...70 { feed.noteVisible(seq: seq, on: world.screen) }
        feed.noteHidden(seq: 99, on: world.screen)
        await world.pass(seconds: 20)
        feed.noteVisible(seq: 99, on: world.screen)
        for seq in Int64(60)...70 { feed.noteHidden(seq: seq, on: world.screen) }
        await feed.newerRowAppeared(on: world.screen)
        await world.pass(seconds: 60)
        #expect(world.seqs() == Array(50...min(count, 149)) && feed.hasNewer == (count > 149))
    }

    /// The same with another window at the last row all the time: [first], the reader was up before its visit began,
    /// else they scrolled up after it. [rowFirst]: their last row counts before the one below it appears.
    @Test(arguments: [false, true], [false, true])
    func aReaderBesideAnotherWindowReadsOn(first: Bool, rowFirst: Bool) async {
        let world = await RecoveryWorld(500)
        let feed = await world.open()
        #expect(await feed.jumpTo(seq: 75))
        let other = MessageFeed.ReadingScreen(window: UUID())
        feed.noteHidden(seq: 500, on: world.screen)
        if first { for seq in Int64(60)...70 { feed.noteVisible(seq: seq, on: world.screen) } }
        await world.server.fail("/messages", .unavailable, times: 1)
        await feed.beginVisit(unread: nil, target: 20, on: other)
        feed.noteVisible(seq: 99, on: other)
        #expect(feed.failedTarget == 20 && feed.followsEnd(on: other))
        if !first {
            feed.noteVisible(seq: 99, on: world.screen)
            feed.noteVisible(seq: 60, on: world.screen)
            feed.noteHidden(seq: 99, on: world.screen)
        }
        #expect(!feed.followsEnd(on: world.screen))
        if rowFirst { feed.noteVisible(seq: 99, on: world.screen) }
        await feed.newerRowAppeared(on: world.screen)
        await world.pass(seconds: 60)
        #expect(world.seqs() == Array(50...149) && feed.hasNewer)
    }

    /// A thread over the feed takes the rows away, and nobody scrolled: back from it they still get to the end.
    /// [rowsFirst]: the rows go before the screen.
    @Test(arguments: [false, true]) func aThreadOverAnOldWindowDoesNotKeepTheFeedThere(rowsFirst: Bool) async {
        let world = await openInAnOldWindow(500, forMessage: false)
        let feed = world.feed
        feed.noteVisible(seq: 99, on: world.screen)
        feed.setReadingActive(false, on: world.screen)
        if rowsFirst { feed.noteHidden(seq: 99, on: world.screen) }
        feed.readingEnded(on: world.screen)
        feed.endVisit(leaving: false, on: world.screen)
        await world.pass(seconds: 5)
        #expect(await feed.returnToVisit(unread: nil, on: world.screen))
        feed.setReadingActive(true, on: world.screen)
        feed.noteVisible(seq: 99, on: world.screen)
        await feed.newerRowAppeared(on: world.screen)
        #expect(await world.pass(upTo: 30) { world.seqs() == Array(451...500) && !feed.hasNewer })
    }

    /// In such a visit they went on by a page, or jumped close to the end. These rows are their choice: the row below
    /// brings its page, also where the feed is on its way to the end.
    @Test func aJumpInAnOldWindowIsTheReadersPlace() async {
        let world = await openInAnOldWindow(200, forMessage: false)
        let feed = world.feed
        let window = await world.server.hold("aroundSeq")
        let jump = Task { await feed.jumpTo(seq: 190) }
        #expect(await eventually { await window.reached.raised == 1 })
        await world.arrive(world.server.post())
        await world.server.post(400)
        await world.server.fail("afterSeq", .unavailable, times: 1)
        await window.release.raise()
        #expect(await jump.value)
        #expect(await eventually { await feed.newerFailed })
        feed.noteVisible(seq: 200, on: world.screen)
        await feed.newerRowAppeared(on: world.screen)
        await world.pass(seconds: 60)
        #expect(world.seqs() == Array(165...250) && feed.hasNewer)
    }

    /// Another window is up in the rows that this visit could not leave: they keep them, and the feed goes on page by
    /// page.
    @Test func aVisitThatCannotReachItsMessageTakesNoRowsFromAnotherWindow() async {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        #expect(await feed.jumpTo(seq: 75))
        for seq in Int64(70)...80 { feed.noteVisible(seq: seq, on: world.screen) }
        let other = MessageFeed.ReadingScreen(window: UUID())
        await world.server.fail("aroundSeq", .unavailable, times: 1)
        await feed.beginVisit(unread: nil, target: 20, on: other)
        #expect(feed.failedTarget == 20)
        #expect(await world.pass(upTo: 20) { world.seqs() == Array(50...200) && !feed.hasNewer })
        #expect(!feed.followsEnd(on: world.screen))
    }

    /// The jump that failed is still offered; the reader is at the end all the same.
    @Test func aFailedJumpDoesNotKeepTheFeedFromItsEnd() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.fail("aroundSeq", .unavailable, times: 1)
        #expect(await !feed.jumpTo(seq: 1))
        await world.getStuck(.unavailable)
        await world.server.heal()
        let newest = await world.server.newest
        #expect(await world.pass(upTo: 5) { world.seqs().last == newest && !feed.hasNewer })
        #expect(feed.failedTarget == 1)
    }

    /// The reader has asked for another place: the way to the end does not take that over.
    @Test func aJumpUnderWayGoesFirst() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.getStuck(.unavailable)
        await world.server.post(500)
        let window = await world.server.hold("aroundSeq")
        let jump = Task { await feed.jumpTo(seq: 100) }
        #expect(await eventually { await window.reached.raised == 1 })
        await world.pass(seconds: 5)
        await feed.catchUp()
        await window.release.raise()
        #expect(await jump.value)
        await world.pass(seconds: 5)
        #expect(feed.jumpSeq == 100 && world.seqs() == Array(75...124))
    }

    /// A window at the end of the channel is no place in the history.
    @Test func aWindowAtTheEndGetsWhatFollowsIt() async {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        let window = await world.server.hold("aroundSeq")
        let jump = Task { await feed.jumpTo(seq: 190) }
        #expect(await eventually { await window.reached.raised == 1 })
        await world.arrive(world.server.post())
        await world.server.fail("afterSeq", .unavailable, times: 1)
        await window.release.raise()
        #expect(await jump.value)
        #expect(await eventually { await feed.newerFailed })
        #expect(world.seqs().last == 200)
        // The reader scrolls down.
        feed.noteVisible(seq: 200, on: world.screen)
        #expect(await world.pass(upTo: 5) { world.seqs().last == 201 && !feed.hasNewer })
    }

    @Test func nobodyAsksForAChannelThatWasLeft() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.getStuck(.unavailable)
        feed.readingEnded(on: world.screen)
        feed.endVisit(on: world.screen)
        await quiet()
        let pages = await world.server.pages
        await world.pass(seconds: 100)
        #expect(await world.server.pages == pages)
        await world.open()
        #expect(world.seqs() == [1, 2, 3, 4] && !feed.hasNewer)
    }

    // MARK: UL-1053

    /// The rows, who wrote them and where: all of it goes with the first refusal.
    @Test(arguments: [Fault.forbidden, .missing], [false, true])
    fileprivate func aRefusedChannelShowsNothing(fault: Fault, direct: Bool) async {
        let world = await RecoveryWorld(direct: direct)
        let feed = await world.open()
        #expect(world.directory.title(for: channel) == (direct ? "Grace" : "general"))
        #expect(await eventually { await feed.names[grace] == "Grace" })
        await world.server.fail("/channels/\(channel)", fault)
        await feed.loadLatest()
        #expect(feed.timeline.isEmpty)
        #expect(feed.names.isEmpty)
        #expect(feed.mentionCandidates.isEmpty)
        #expect(world.directory.title(for: channel) == nil)
    }

    /// Everything goes at once, and comes back with the first read that succeeds: also what the reader
    /// wrote, which no refusal deletes.
    @Test(arguments: [false, true]) func aRefusalHidesEverythingAndDeletesNothing(direct: Bool) async throws {
        let world = await RecoveryWorld(direct: direct)
        await world.store.connect()
        let feed = await world.open()
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        #expect(await eventually { let named = await !feed.names.isEmpty
            return await feed.threads[messageID(1)]?.root != nil && named
        })
        #expect(await eventually { await world.directory.isPeerOnline(in: channel) == direct })
        await world.server.fail("/messages", .unavailable, times: 1)
        let key = try #require(feed.enqueue("not sent"))
        await feed.deliver(key)
        feed.draft = "half a thought"
        let before = world.shown
        #expect(before.contains("Fix it") && before.contains("👍") && before.contains("thread"))
        #expect(before.contains("0 not sent"))

        await world.server.set(readable: false)
        // The lists that would give the name back do not come yet.
        await world.server.fail(direct ? "/direct-messages" : "/BE/channels", .unavailable)
        await feed.loadLatest()
        #expect(world.shown == [])
        #expect(world.directory.composerBlock(for: feed) == .unavailable)
        #expect(world.directory.sendDraft(of: feed) == .refused)
        // What still comes is not shown either.
        await world.arrive(world.server.post())
        await world.server.edit(2)
        await world.store.handle(world.server.change(2))
        #expect(world.shown == [])
        await world.pass(seconds: 30)
        #expect(world.shown == [])
        #expect(feed.outbox.map(\.body) == ["not sent"])
        #expect(feed.draft == "half a thought")

        await world.server.heal()
        await world.server.set(readable: true)
        // No event told of this one.
        await world.server.post()
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        #expect(await world.pass(upTo: 5) { world.seqs().starts(with: [1, 2, 3, 4, 5]) })
        #expect(feed.timeline.first { $0.seq == 2 }?.body == "v2")
        // Still waiting, or sent by itself now that it can be.
        #expect(feed.timeline.contains { $0.clientMsgId == key })
        #expect(feed.draft == "half a thought")
        #expect(await eventually { await feed.threads[messageID(1)]?.root != nil })
        #expect(Set(before).subtracting(world.shown).subtracting(["0 not sent"]) == ["2 v1"])
        #expect(world.directory.composerBlock(for: feed) == nil)
    }

    /// None of these says that the channel is lost.
    @Test(arguments: [
        Fault.unavailable, .offline, .limited, Fault(status: 408), Fault(status: 404, code: "message.not_found"),
        Fault(status: 403, code: "message.edit_forbidden"), Fault(status: 403, code: "auth.email_not_verified"),
        Fault(status: 403, code: "impersonation.read_only"),
    ])
    fileprivate func anotherFailureHidesNothing(fault: Fault) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        #expect(await eventually { await !feed.names.isEmpty })
        let before = world.shown
        await world.server.fail("/channels/\(channel)", fault)
        await feed.loadLatest()
        await feed.catchUp()
        _ = await feed.markAllRead().value
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        await world.pass(seconds: 5)
        #expect(!feed.isClosed)
        #expect(world.shown == before)
        #expect(world.directory.composerBlock(for: feed) == nil)
    }

    /// A server that refuses one read beside the feed for good, while the pages succeed. Each refusal closes the channel
    /// for a moment, and with the tries of that read it ends, until a visit.
    @Test(arguments: [Fault.forbidden, .missing], ["/pins", "/members", "/saved-messages", "/channels/\(channel)$"])
    fileprivate func aPartRefusedForGoodIsNoFlickerWithoutEnd(fault: Fault, part: String) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 5)
        await world.server.fail(part, fault)
        for _ in 0..<2 {
            let closings = feed.closings
            feed.endVisit(on: world.screen)
            await world.open()
            // The clock stands while an answer is on its way.
            func pass(_ seconds: Int) async {
                for _ in 0..<seconds {
                    await world.pass(seconds: 1)
                    #expect(await until { await world.server.out == 0 })
                }
            }
            await pass(200)
            // The names are known from the first visit.
            let most = part == "/members" ? 0 : 4
            #expect((min(most, 1)...most).contains(feed.closings - closings))
            #expect(!feed.isClosed && world.seqs() == [1, 2, 3])
            let (count, ended) = (await world.server.asked.count, feed.closings)
            await pass(300)
            #expect(await world.server.asked.count == count && feed.closings == ended)
        }
    }

    /// The read mark and a thread tell of the channel as well as a page does.
    @Test(arguments: ["mark", "thread"]) func anotherReadOfTheChannelTells(which: String) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.set(readable: false)
        if which == "mark" {
            await world.arrive(world.server.post())
            _ = await feed.markAllRead().value
        } else {
            world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        }
        #expect(await eventually { await feed.isClosed })
        #expect(world.shown == [])
    }

    /// One refused read that the next one disproves: the next one goes out at once.
    @Test func aPassingRefusalIsOverAfterOneRequest() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.fail("/messages", .missing, times: 1)
        await feed.loadLatest()
        #expect(await eventually { await world.seqs() == [1, 2, 3] })
        #expect(!feed.isClosed)
    }

    /// A page that is out when the channel is refused again does not shorten the pause before the next check.
    @Test func aRefusalWhileARowIsCheckedKeepsThePause() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await feed.pins.idle()
        feed.noteRefused(askedAt: SavedOrder.next(), of: .page)
        #expect(await until { !feed.isClosed })
        await quiet()
        let page = await world.server.hold("/messages?afterSeq")
        feed.rereadAccess()
        #expect(await until { await page.reached.raised == 1 })
        feed.noteRefused(askedAt: SavedOrder.next(), of: .page)
        let count = await world.server.asked.count { $0.contains("/messages?afterSeq") }
        await page.release.raise()
        await quiet()
        #expect(feed.isClosed)
        #expect(await world.server.asked.count { $0.contains("/messages?afterSeq") } == count)
        #expect(await world.pass(upTo: 3) { !feed.isClosed })
    }

    /// A thread that is refused while the pages are let in closes the channel for a read at a time, and ends with its
    /// tries. The reader opens it again.
    @Test func aThreadRefusedForGoodDoesNotKeepTheChannelClosed() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.fail("/replies", .missing)
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        // The clock stands while an answer is on its way: one that takes a minute begins the pauses anew.
        func pass(_ seconds: Int) async {
            for _ in 0..<seconds {
                await world.pass(seconds: 1)
                #expect(await until { await world.server.out == 0 })
            }
        }
        await pass(10)
        #expect(feed.closings == 3 && !feed.isClosed && feed.threads[messageID(1)]?.failure == .notAvailable)
        let asked = await world.server.asked.count
        await pass(300)
        #expect(await world.server.asked.count == asked)
        await world.server.heal()
        feed.threads[messageID(1)]?.reload()
        #expect(await world.pass(upTo: 5) { feed.threads[messageID(1)]?.root != nil && !feed.isClosed })
    }

    /// UL-1076: asked for later, but answered earlier. The access can have been lost in between, so everything goes, and the
    /// next read tells.
    @Test func aRefusalOlderThanAReadHidesUntilTheNextRead() async {
        let world = await RecoveryWorld(60)
        let feed = await world.open()
        await world.server.fail("beforeSeq", .missing, times: 1)
        let old = await world.server.hold("beforeSeq")
        let older = Task { await feed.loadOlder() }
        #expect(await eventually { await old.reached.raised == 1 })
        await feed.loadLatest()
        let check = await world.server.hold("/messages?")
        await old.release.raise()
        await older.value
        #expect(feed.isClosed && world.shown == [])
        await check.release.raise()
        #expect(await eventually { await !feed.isClosed })
        #expect(world.seqs().count == 50)
    }

    /// The same for the read mark.
    @Test func aMarkRefusedLateHidesUntilTheNextRead() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        feed.draft = "typed"
        let pages = await world.server.pages
        await world.arrive(world.server.post())
        await world.server.fail("/read", .missing, times: 1)
        let old = await world.server.hold("/read")
        let mark = Task { await feed.markAllRead().value }
        #expect(await eventually { await old.reached.raised == 1 })
        await feed.loadLatest()
        let check = await world.server.hold("/messages?")
        await old.release.raise()
        _ = await mark.value
        #expect(feed.isClosed && world.shown == [])
        await check.release.raise()
        #expect(await eventually { await !feed.isClosed })
        #expect(world.seqs() == [1, 2, 3, 4] && feed.draft == "typed")
        await world.pass(seconds: 30)
        // The one asked for by hand, the check, and what was missed meanwhile.
        #expect(await world.server.pages <= pages + 5)
    }

    /// An old refusal is not dropped: the next read tells.
    @Test func anOldRefusalIsAskedAbout() async {
        let world = await RecoveryWorld(60)
        let feed = await world.open()
        await world.server.fail("beforeSeq", .missing, times: 1)
        let old = await world.server.hold("beforeSeq")
        let older = Task { await feed.loadOlder() }
        #expect(await eventually { await old.reached.raised == 1 })
        await feed.loadLatest()
        await world.server.set(readable: false)
        await old.release.raise()
        await older.value
        #expect(await world.pass(upTo: 5) { feed.isClosed })
    }

    /// What the reader posted elsewhere meanwhile is found, although no event and no count told of it.
    @Test func whatWasPostedMeanwhileIsFound() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.set(readable: false)
        await feed.loadLatest()
        await world.server.post(by: ada)
        await world.server.set(readable: true)
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        #expect(await world.pass(upTo: 5) { world.seqs() == [1, 2, 3, 4] })
    }

    /// The refusal comes when the reader has left: the next visit does not begin with the rows.
    @Test func aRefusalAfterTheReaderLeftCounts() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.set(readable: false)
        let check = await world.server.hold("afterSeq=0")
        feed.rereadAllTasks()
        #expect(await eventually { await check.reached.raised == 1 })
        feed.readingEnded(on: world.screen)
        feed.endVisit(on: world.screen)
        await check.release.raise()
        #expect(await eventually { await feed.isClosed })
        #expect(world.shown == [])
    }

    /// The other way round: a page asked for before the refused one says nothing against it.
    @Test func aReadOlderThanARefusalDoesNotDisproveIt() async {
        let world = await RecoveryWorld(60)
        let feed = await world.open()
        let page = await world.server.hold("beforeSeq")
        let older = Task { await feed.loadOlder() }
        #expect(await eventually { await page.reached.raised == 1 })
        await world.server.set(readable: false)
        let refusal = await world.server.hold("/messages")
        let newest = Task { await feed.loadLatest() }
        #expect(await eventually { await refusal.reached.raised == 1 })
        await page.release.raise()
        await older.value
        #expect(!feed.isClosed)
        await refusal.release.raise()
        _ = await newest.value
        #expect(feed.isClosed && world.shown == [])
    }

    /// Nor does a page that comes after the refusal but was asked for before it.
    @Test func aLatePageOpensNothing() async {
        let world = await RecoveryWorld(60)
        let feed = await world.open()
        let page = await world.server.hold("beforeSeq")
        let older = Task { await feed.loadOlder() }
        #expect(await eventually { await page.reached.raised == 1 })
        await world.server.set(readable: false)
        await feed.loadLatest()
        await page.release.raise()
        await older.value
        #expect(feed.isClosed && world.shown == [])
    }

    /// The reader's place is as it was, and nothing is read meanwhile.
    @Test func thePlaceIsKeptOnEveryScreen() async {
        let world = await RecoveryWorld(10)
        let second = MessageFeed.ReadingScreen(window: UUID())
        let feed = await world.open()
        await world.open(on: second)
        for seq in 4...6 { feed.noteVisible(seq: Int64(seq), on: second) }
        feed.noteHidden(seq: 10, on: second)
        #expect(feed.followsEnd(on: world.screen) && !feed.followsEnd(on: second))
        await world.server.set(readable: false)
        await feed.loadLatest()
        // The rows are gone from both.
        feed.noteHidden(seq: 10, on: world.screen)
        #expect(feed.followsEnd(on: world.screen))
        for seq in [4, 5, 6, 10] { feed.noteHidden(seq: Int64(seq), on: second) }
        await world.server.set(readable: true)
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        // The list comes up at its end on both.
        feed.noteVisible(seq: 10, on: world.screen)
        feed.noteVisible(seq: 10, on: second)
        #expect(feed.followsEnd(on: world.screen) && !feed.followsEnd(on: second))
        #expect(feed.takeHeldPlace(on: world.screen) == nil)
        #expect(feed.takeHeldPlace(on: second) == 4)
        #expect(feed.takeHeldPlace(on: second) == nil)
        feed.noteHidden(seq: 10, on: second)
        #expect(feed.followsEnd(on: world.screen) && !feed.followsEnd(on: second))
    }

    /// The same with an unsent message at the end.
    @Test func thePlaceIsKeptBesideAnUnsentMessage() async throws {
        let world = await RecoveryWorld(10)
        let second = MessageFeed.ReadingScreen(window: UUID())
        let feed = await world.open()
        await world.open(on: second)
        // Refused, so it waits for the reader.
        await world.server.fail("POST ", Fault(status: 403, code: "message.send_forbidden"))
        let key = try #require(feed.enqueue("not sent"))
        await feed.deliver(key)
        let unsent = try #require(feed.outbox.last)
        feed.noteRow(unsent, shown: true, on: world.screen)
        feed.noteRow(unsent, shown: true, on: second)
        for seq in 4...6 { feed.noteVisible(seq: Int64(seq), on: second) }
        feed.noteRow(unsent, shown: false, on: second)
        #expect(feed.followsEnd(on: world.screen) && !feed.followsEnd(on: second))
        await world.server.fail("/channels/\(channel)", .missing)
        await feed.loadLatest()
        #expect(feed.isClosed)
        for seq in [4, 5, 6, 10] { feed.noteHidden(seq: Int64(seq), on: second) }
        feed.noteRow(unsent, shown: false, on: world.screen)
        #expect(feed.followsEnd(on: world.screen))
        #expect(feed.takeHeldPlace(on: second) == nil)
        await world.server.heal()
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        #expect(feed.outbox.last?.id == unsent.id)
        // The list comes up at its end on both.
        feed.noteRow(unsent, shown: true, on: world.screen)
        feed.noteRow(unsent, shown: true, on: second)
        #expect(feed.followsEnd(on: world.screen) && !feed.followsEnd(on: second))
        #expect(feed.takeHeldPlace(on: second) == 4)
    }

    /// A thread opened from elsewhere in a closed channel says so and asks nothing.
    @Test func aThreadOfAClosedChannelIsNotLoaded() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.set(readable: false)
        await feed.loadLatest()
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        #expect(feed.threads[messageID(1)]?.failure == .notAvailable)
        await quiet()
        feed.threads[messageID(1)]?.noteMissedEvents()
        await quiet()
        #expect(await !world.server.asked.contains { $0.contains("/replies") })
    }

    /// A thread that was on its way: when it comes after the refusal it is not shown. Its own refusal closes the channel,
    /// also after a later read, until the next one.
    @Test(arguments: [false, true]) func aLateThreadIsNotShown(refused: Bool) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        if refused { await world.server.fail("/replies", .missing, times: 1) }
        let answer = await world.server.hold("/replies")
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        #expect(await eventually { await answer.reached.raised == 1 })
        if !refused { await world.server.set(readable: false) }
        await feed.loadLatest()
        #expect(feed.isClosed == !refused)
        let check = await world.server.hold("/messages?")
        await answer.release.raise()
        if refused { #expect(await eventually { await feed.isClosed }) } else { await quiet() }
        #expect(feed.isClosed && world.shown == [])
        guard refused else { return }
        await check.release.raise()
        // The thread is still the one the reader has open.
        #expect(await world.pass(upTo: 5) { !feed.isClosed && feed.threads[messageID(1)]?.root != nil })
    }

    /// A row that was on screen when the channel closed is not read, however late SwiftUI takes it away.
    @Test func nothingIsReadInAClosedChannel() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.arrive(world.server.post())
        feed.noteVisible(seq: 4, on: world.screen)
        await world.server.set(readable: false)
        await feed.loadLatest()
        await world.pass(seconds: 5)
        #expect(await !world.server.asked.contains { $0.hasSuffix("/read") })
        await world.server.set(readable: true)
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        #expect(await world.pass(upTo: 5) { await world.server.pointer == 4 })
    }

    /// Nothing is loaded that could be read again.
    @Test func anEmptyChannelOpensAgain() async {
        let world = await RecoveryWorld(0)
        let feed = await world.open()
        await world.server.set(readable: false)
        await feed.loadLatest()
        #expect(feed.isClosed && world.directory.title(for: channel) == nil)
        await world.pass(seconds: 20)
        #expect(feed.isClosed)
        await world.server.set(readable: true)
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        #expect(world.directory.title(for: channel) == "general")
    }

    /// Opened while it is closed: "Try again" opens it, with its names.
    @Test func aChannelOpenedWhileClosedOpensByTryAgain() async {
        let world = await RecoveryWorld()
        await world.server.set(readable: false)
        let feed = await world.open()
        #expect(feed.isClosed && world.shown == [])
        await world.server.set(readable: true)
        _ = await feed.retryOpen()
        // A refusal from before that press can still come: then one more read follows.
        #expect(await until { !feed.isClosed && world.seqs() == [1, 2, 3] })
        // It can bring the names with the check at the end of the feed, a second later.
        #expect(await world.pass(upTo: 5) { feed.names[grace] == "Grace" })
    }

    /// Its first page was refused, and another request finds it open: the page is asked for again.
    @Test func aChannelOpenedByAnotherRequestLoadsItsFirstPage() async throws {
        let world = await RecoveryWorld()
        await world.server.fail("/messages$", .missing, times: 1)
        let feed = await world.open()
        #expect(feed.isClosed && !feed.loadedOnce)
        try await feed.postReadMark(3)
        #expect(await until { !feed.isClosed && world.seqs() == [1, 2, 3] && feed.loadFailure == nil })
    }

    /// The first page comes after one more old refusal: it is asked for again by itself.
    @Test func aChannelOpenedWhileClosedComesBackAfterALateRefusal() async {
        let world = await RecoveryWorld()
        await world.server.set(readable: false)
        let old = SavedOrder.next()
        let feed = await world.open()
        #expect(feed.isClosed && !feed.loadedOnce)
        await quiet()
        await world.server.set(readable: true)
        let page = await world.server.hold("/messages")
        await world.directory.load(workspace: "team")
        #expect(await until { await page.reached.raised == 1 })
        feed.noteRefused(askedAt: old)
        await page.release.raise()
        #expect(await until { !feed.isClosed && world.seqs() == [1, 2, 3] })
    }

    /// An iPhone's thread covers the feed: nobody but the thread waits for the channel then.
    @Test func aThreadOverTheFeedComesBack() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        #expect(await eventually { await feed.threads[messageID(1)]?.root != nil })
        feed.readingEnded(on: world.screen)
        feed.endVisit(leaving: false, on: world.screen)
        await world.server.set(readable: false)
        await feed.loadLatest()
        #expect(feed.threads[messageID(1)]?.root == nil)
        #expect(feed.threads[messageID(1)]?.failure == .notAvailable)
        await world.server.set(readable: true)
        #expect(await world.pass(upTo: 61) { feed.threads[messageID(1)]?.root != nil })
    }

    /// The lists missed the channel for a moment. The next one brings its name, and only a read the feed.
    @Test func aListAloneDoesNotOpenARefusedChannel() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.set(readable: false, listed: false)
        // The question whether it is lost gets no answer.
        await world.server.fail("?limit=1", .unavailable)
        await feed.loadLatest()
        await world.directory.load(workspace: "team")
        #expect(world.shown == [])
        await world.server.set(readable: false, listed: true)
        await world.directory.load(workspace: "team")
        #expect(feed.isClosed && world.inside == [])
        await world.pass(seconds: 5)
        #expect(feed.isClosed && world.inside == [])
        await world.server.set(readable: true)
        #expect(await world.pass(upTo: 61) { world.seqs() == [1, 2, 3] })
    }

    /// The removal ends what was written, and the feed made after it is closed until a list names the channel.
    @Test(arguments: [false, true]) func aRemovalClosesAndDeletes(direct: Bool) async {
        let world = await RecoveryWorld(direct: direct)
        let old = await world.open()
        old.draft = "secret"
        await world.server.set(readable: false, listed: false)
        await world.removed()
        #expect(old.isClosed && old.timeline.isEmpty && old.names.isEmpty && old.draft.isEmpty)
        let feed = await world.open()
        #expect(feed !== old && feed.isClosed && world.shown == [])
        #expect(world.directory.composerBlock(for: feed) == .unavailable)
        await world.server.set(readable: true, listed: true)
        await world.directory.load(workspace: "team")
        #expect(await world.pass(upTo: 5) { world.seqs() == [1, 2, 3] && !feed.isClosed })
        #expect(feed.draft.isEmpty)
        #expect(world.directory.title(for: channel) == (direct ? "Grace" : "general"))
    }

    /// A direct message has no name either, though the last list still has it.
    @Test func aRemovedConversationShowsNothing() async {
        let world = await RecoveryWorld(direct: true)
        await world.open()
        await world.server.set(readable: false)
        // The lists that would say so do not come.
        await world.server.fail("/direct-messages", .unavailable)
        await world.removed()
        #expect(world.feed.timeline.isEmpty)
        #expect(world.feed.names.isEmpty)
        #expect(world.directory.title(for: channel) == nil)
    }

    // MARK: any order

    /// Access lost and given back with and without its events, failures, held answers, reconnects, the
    /// reader going about, in any order. After every step nothing of a refused channel shows; at the end
    /// the feed has all that the server has, by itself, and is quiet.
    @Test(arguments: 0..<100) func anyOrderShowsOnlyWhatMayBeSeen(seed: Int) async {
        var random = SeededRandom(mixing: UInt64(seed))
        let world = await RecoveryWorld(70, direct: seed % 3 == 0)
        await world.store.connect()
        var feed = await world.open()
        feed.draft = "draft"
        let first = feed
        let second = MessageFeed.ReadingScreen(window: UUID())
        var (tasks, steps): ([Task<Void, Never>], [Int]) = ([], [])
        /// What was told before the feed on screen was made.
        var before = 0
        var (inWindow, here) = (false, true)
        var openUntil = 0
        // What the reader opens over the rows, and what of it a refusal has ended.
        var (sheets, ended): ([ChannelBound<Int>], [ChannelBound<Int>]) = ([], [])
        for _ in 0..<40 {
            let step = Int.random(in: 0..<22, using: &random)
            steps.append(step)
            let faults: [Fault] = [.unavailable, .offline, .limited, .missing, .forbidden]
            switch step {
            case 0, 1:
                // It may wait for an answer that is held.
                let seq = await world.server.post()
                tasks.append(Task { await world.arrive(seq) })
            case 2: await world.server.post(Int.random(in: 1...3, using: &random))
            case 3:
                let seq = await Int.random(in: 1...world.server.newest, using: &random)
                await world.server.edit(seq)
                let change = await world.server.change(seq)
                if Bool.random(using: &random) { tasks.append(Task { await world.store.handle(change) }) }
            case 4, 5: await world.server.set(readable: false)
            case 6, 7: await world.server.set(readable: true, listed: true)
            case 8:
                await world.server.set(readable: false, listed: false)
                if Bool.random(using: &random) { await world.removed() } else { await world.directory.load(workspace: "team") }
            case 9: await world.directory.load(workspace: "team")
            case 10, 11:
                let part = ["/messages", "afterSeq", "/read", "/replies"].randomElement(using: &random)!
                await world.server.fail(part, faults.randomElement(using: &random)!, times: Int.random(in: 1...3, using: &random))
            case 12:
                _ = await world.server.hold(["/messages", "afterSeq", "beforeSeq"].randomElement(using: &random)!)
            case 13: await world.server.release()
            case 14:
                world.store.apply(.reconnecting)
                world.directory.noteDisconnected()
                tasks.append(Task { [store = world.store] in await store.connect() })
            case 15: tasks.append(Task { [feed] in _ = await feed.loadLatest() })
            case 16: tasks.append(Task { [feed] in await feed.loadOlder() })
            case 17:
                inWindow = true
                tasks.append(Task { [feed] in _ = await feed.jumpTo(seq: 20) })
            case 18:
                // Up in the history, or back at the end.
                if let last = feed.messages.last?.seq, here {
                    if Bool.random(using: &random) {
                        feed.noteHidden(seq: last, on: world.screen)
                    } else {
                        feed.noteVisible(seq: last, on: world.screen)
                    }
                }
            case 19: tasks.append(Task { [feed] in _ = await feed.markAllRead().value })
            case 20:
                if Bool.random(using: &random) {
                    world.directory.showThread(
                        ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
                } else {
                    feed.setReadingActive(true, on: second)
                    tasks.append(Task { [feed] in await feed.beginVisit(unread: nil, on: second) })
                }
            default:
                if here {
                    feed.readingEnded(on: world.screen)
                    feed.endVisit(on: world.screen)
                } else {
                    inWindow = false
                    tasks.append(Task { await world.open() })
                }
                here.toggle()
            }
            await world.pass(seconds: Int.random(in: 0...3, using: &random))
            // The screen that is still open asks for a feed again.
            if world.feed !== feed {
                feed = world.feed
                (inWindow, here) = (false, true)
                before = await world.server.told.count
                tasks.append(Task { await world.open() })
                await quiet(rounds: 4)
            }
            let (open, since) = (feed, before)
            let isHeard = await eventually {
                if await open.isClosed { return true }
                return await !world.server.isRefused(since: since)
            }
            #expect(isHeard, "seed \(seed): \(steps)")
            let sheet = ChannelBound(step, over: feed)
            #expect((sheet == nil) == feed.isClosed && world.directory.isClosed(channel) == feed.isClosed)
            if let sheet {
                sheets.append(sheet)
                openUntil = await world.server.asked.count
            } else {
                #expect(world.inside == [], "seed \(seed): \(steps)")
                // The name comes back only with a list asked for since the channel was last seen open.
                if world.directory.hidesName(channel) {
                    #expect(world.shown == [], "seed \(seed): \(steps)")
                } else {
                    #expect(await world.server.named.contains { $0 > openUntil }, "seed \(seed): \(steps)")
                }
                (sheets, ended) = ([], ended + sheets)
            }
            #expect(ended.allSatisfy { $0.shown == nil }, "seed \(seed): \(steps)")
        }
        await world.server.heal()
        await world.server.release()
        await world.server.set(readable: true, listed: true)
        await world.directory.load(workspace: "team")
        for task in tasks { await task.value }
        // The channel was found lost after the last step: the screen asks for its new feed.
        if world.feed !== feed { (feed, inWindow, here) = (world.feed, false, false) }
        if !here { await world.open() }
        // A channel that was never read here waits for the reader.
        if !feed.loadedOnce { _ = await feed.retryOpen() }
        #expect(await world.pass(upTo: 200) { !feed.isClosed }, "seed \(seed): \(steps)")
        if inWindow || feed.jumpSeq != nil {
            _ = await feed.jumpToLatest()
        } else if let last = feed.messages.last?.seq {
            // The reader comes back to the end; nobody presses anything.
            feed.noteVisible(seq: last, on: world.screen)
        }
        let newest = await world.server.newest
        #expect(await world.pass(upTo: 200) { world.seqs().last == newest && !feed.hasNewer }, "seed \(seed): \(steps)")
        // Only a reconnect tells of an edit whose event was lost.
        await world.store.connect()
        let versions = await world.server.rows.map(\.version)
        #expect(
            await world.pass(upTo: 200) {
                feed.messages.allSatisfy { row in row.body == "v\(versions[Int(row.seq ?? 1) - 1])" }
            }, "seed \(seed): \(steps)")
        #expect(world.directory.title(for: channel) != nil)
        // Only a removal, or the server's word that the channel is lost, ends the draft.
        #expect(feed.draft == (feed === first ? "draft" : ""), "seed \(seed): \(steps)")
        await world.pass(seconds: 130, step: 10)
        let asked = await world.server.asked.count
        await world.pass(seconds: 130, step: 10)
        #expect(await world.server.asked.count == asked, "seed \(seed): \(steps)")
    }
}

/// What stands over the feed, or beside it, when the channel is refused (UL-1053).
@MainActor
struct ClosedChannelScreensTests {
    /// Closes the open channel by a read that the server refuses.
    private func close(_ world: RecoveryWorld) async {
        await world.server.set(readable: false)
        await world.feed.loadLatest()
        #expect(world.feed.isClosed)
    }

    private func open(_ world: RecoveryWorld) async {
        await world.server.heal()
        await world.server.set(readable: true)
        #expect(await world.pass(upTo: 61) { !world.feed.isClosed })
    }

    // MARK: sheets, questions, files

    @Test func aRefusalEndsWhatStandsOverTheRows() async throws {
        let world = await RecoveryWorld()
        let feed = await world.open()
        let file = try #require(ChannelBound("report.pdf", over: feed))
        #expect(file.shown == "report.pdf")
        await close(world)
        #expect(file.shown == nil)
        // A download that ends now.
        #expect(ChannelBound("late.pdf", over: feed) == nil)
        await open(world)
        // It does not open again by itself.
        #expect(file.shown == nil)
        #expect(ChannelBound("again.pdf", over: feed)?.shown == "again.pdf")
    }

    @Test func aRemovalAndAnotherWorkspaceEndItToo() async throws {
        let world = await RecoveryWorld()
        let feed = await world.open()
        let file = try #require(ChannelBound("report.pdf", over: feed))
        await world.removed()
        #expect(file.shown == nil && ChannelBound("late.pdf", over: feed) == nil)
        // The list has it again: the new feed is another one.
        await world.directory.load(workspace: "team")
        #expect(!world.directory.isClosed(channel) && world.feed !== feed)
        #expect(file.shown == nil && ChannelBound("late.pdf", over: feed) == nil)
        let sheet = try #require(ChannelBound(1, over: world.feed))
        await world.directory.load(workspace: "other")
        #expect(sheet.shown == nil)
    }

    /// Also when the feed's view, under a thread, does not tell the store.
    @Test func theViewerGoesWithTheChannel() async throws {
        let world = await RecoveryWorld()
        let feed = await world.open()
        let store = AttachmentStore(
            client: client(world.server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            accountID: ada, cacheRoot: FileManager.default.temporaryDirectory.appending(path: UUID().uuidString))
        let image = FeedAttachment(fileId: "one", name: "a.png", mime: "image/png", size: 5, status: .ready)
        let message = FeedMessage(
            id: messageID(2), clientMsgId: "key-2", seq: 2, authorId: grace, body: "", createdAt: .now,
            attachments: [image])
        store.openImage(image, of: message, in: feed)
        let shown = try #require(store.viewer(in: channel))
        #expect(shown.images == [image] && shown.initialFileID == "one" && shown.messageID == messageID(2))
        await close(world)
        #expect(store.viewer(in: channel) == nil)
        await open(world)
        #expect(store.viewer(in: channel) == nil)
        // The feed's view, once it hears: the image is not kept in memory for it.
        store.closeViewer(in: channel)
        #expect(store.viewer == nil)
        await close(world)
        store.openImage(image, of: message, in: feed)
        #expect(store.viewer == nil)
        await open(world)
        store.openImage(image, of: message, in: feed)
        #expect(store.viewer(in: channel) != nil)
        await close(world)
        store.closeViewerUnlessVisible(in: channel, messages: [], canSend: false)
        #expect(store.viewer == nil)
    }

    // MARK: "About channel", the rows of the lists

    /// Its members are read by themselves, so only the feed says that they may not be shown.
    @Test func theAboutScreenOfAChannelNamesNobody() async throws {
        let world = await RecoveryWorld()
        await world.open()
        let about = try #require(
            ChannelAbout(directory: world.directory, channelID: channel, site: URL(string: "http://localhost")!))
        await about.load()
        #expect(about.members?.count == 2 && !about.isUnavailable)
        await close(world)
        #expect(about.isUnavailable && !about.isRefused)
        // "Try again".
        await about.retry()
        #expect(about.isUnavailable)
        await world.server.set(readable: true)
        await about.retry()
        #expect(!about.isUnavailable && !world.feed.isClosed && about.members?.count == 2)
        // Its own read closes the feed too.
        await world.server.fail("/messages", .unavailable)
        await world.server.fail("/members", .missing, times: 1)
        await about.load()
        #expect(about.isUnavailable && world.feed.isClosed)
        await world.server.heal()
        #expect(await world.pass(upTo: 61) { !world.feed.isClosed })
        await about.load()
        #expect(!about.isUnavailable)
    }

    /// A list drew its rows before the channel had a feed. It has to hear of the refusal too.
    @Test func aRowDrawnBeforeTheFeedHearsOfTheRefusal() async {
        let world = await RecoveryWorld()
        let changed = Flag()
        withObservationTracking {
            #expect(!world.directory.isClosed(channel.uppercased()))
        } onChange: {
            Task { await changed.raise() }
        }
        await world.open()
        await world.server.fail("/BE/channels", .unavailable)
        let question = await world.server.hold("/messages?afterSeq=", evenCancelled: true)
        await close(world)
        #expect(await eventually { await changed.raised == 1 })
        #expect(world.directory.isClosed(channel.uppercased()) && world.directory.hidesName(channel.uppercased()))
        // The closed feed has asked once more. That is refused too: heard in the other workspace, it counts.
        #expect(await until { await question.reached.raised == 1 })
        await world.directory.load(workspace: "other")
        #expect(!world.directory.isClosed(channel))
        await question.release.raise()
        #expect(await until { world.directory.isClosed(channel) })
        await world.server.heal()
        await world.server.set(readable: true)
        await world.directory.load(workspace: "team")
        #expect(!world.directory.isClosed(channel) && !world.directory.hidesName(channel))
    }

    /// A read of the feed before a workspace switch answers after it. Its refusal counts, its success does not.
    @Test func anOldFeedOpensNothing() async {
        let world = await RecoveryWorld()
        let old = await world.open()
        await close(world)
        await world.directory.load(workspace: "other")
        await world.directory.load(workspace: "team")
        #expect(world.feed !== old)
        #expect(!world.directory.isClosed(channel))
        old.noteRefused()
        old.noteGranted(askedAt: .max)
        #expect(world.directory.isClosed(channel) && world.feed.isClosed)
    }

    // MARK: files picked meanwhile

    /// The camera and the pickers stay open over a refusal that passes, so a file can come in the middle.
    @Test func aFilePickedWhileClosedIsUploadedAfterwards() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await close(world)
        #expect(feed.uploads.attach([.bytes("photo.txt")]))
        #expect(await until { feed.uploads.items.first?.state.failure?.reason == .forbidden })
        @Sendable func asked() async -> Int { await world.server.asked.count { $0.contains("/upload-url") } }
        #expect(await asked() == 1)
        await open(world)
        #expect(await until { await asked() == 2 })
        #expect(feed.uploads.items.map(\.name) == ["photo.txt"])
        // One that failed for another reason waits for the reader, as always.
        #expect(await until { feed.uploads.items.first?.state.failure?.reason == .failed })
        await close(world)
        await open(world)
        await quiet()
        #expect(await asked() == 2)
    }

    // MARK: the reader's place

    /// Closed, open and closed again before the screen went back to its place.
    @Test func thePlaceSurvivesASecondRefusal() async {
        let world = await RecoveryWorld(30)
        let feed = await world.open()
        for seq in 10...15 { feed.noteVisible(seq: Int64(seq), on: world.screen) }
        feed.noteHidden(seq: 30, on: world.screen)
        await close(world)
        for seq in 10...15 { feed.noteHidden(seq: Int64(seq), on: world.screen) }
        await open(world)
        await close(world)
        #expect(feed.takeHeldPlace(on: world.screen) == nil)
        await open(world)
        #expect(feed.takeHeldPlace(on: world.screen) == 10)
    }

    /// iPhone: the thread takes the rows off the screen, then the channel is refused for a while.
    @Test(arguments: [false, true], [false, true]) func thePlaceUnderAThreadIsKept(atEnd: Bool, rowsGoFirst: Bool) async {
        let world = await RecoveryWorld(30)
        let feed = await world.open()
        let rows = atEnd ? 25...30 : 10...15
        for seq in rows { feed.noteVisible(seq: Int64(seq), on: world.screen) }
        if !atEnd { feed.noteHidden(seq: 30, on: world.screen) }
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        #expect(await eventually { await feed.threads[messageID(1)]?.root != nil })
        feed.setReadingActive(false, on: world.screen)
        if rowsGoFirst { for seq in rows { feed.noteHidden(seq: Int64(seq), on: world.screen) } }
        feed.readingEnded(on: world.screen)
        feed.endVisit(leaving: false, on: world.screen)
        await close(world)
        await open(world)
        // The feed's view hears of it under the thread, and cannot go anywhere yet.
        #expect(feed.takeHeldPlace(on: world.screen) == nil)
        await close(world)
        feed.setReadingActive(true, on: world.screen)
        #expect(await feed.returnToVisit(unread: nil, on: world.screen))
        // Back while it is closed: still nowhere to go.
        #expect(feed.takeHeldPlace(on: world.screen) == nil)
        await open(world)
        // The list comes up at its end.
        feed.noteVisible(seq: 30, on: world.screen)
        #expect(!feed.followsEnd(on: world.screen))
        #expect(feed.takeHeldPlace(on: world.screen) == (atEnd ? 30 : 10))
        #expect(feed.followsEnd(on: world.screen) == atEnd)
    }

    /// A sheet was open earlier: what counts is where the reader is when the channel closes.
    @Test func anOlderPlaceDoesNotCount() async {
        let world = await RecoveryWorld(30)
        let feed = await world.open()
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        func go(to rows: ClosedRange<Int>, from old: ClosedRange<Int>) {
            for seq in rows { feed.noteVisible(seq: Int64(seq), on: world.screen) }
            for seq in old where !rows.contains(seq) { feed.noteHidden(seq: Int64(seq), on: world.screen) }
        }
        go(to: 5...10, from: 30...30)
        feed.setReadingActive(false, on: world.screen)
        feed.setReadingActive(true, on: world.screen)
        go(to: 25...30, from: 5...10)
        await close(world)
        await open(world)
        #expect(feed.takeHeldPlace(on: world.screen) == nil && feed.followsEnd(on: world.screen))
        go(to: 15...20, from: 25...30)
        await close(world)
        // The screen goes while the channel is closed, and only then is it closed again.
        feed.readingEnded(on: world.screen)
        feed.endVisit(leaving: false, on: world.screen)
        await open(world)
        await close(world)
        #expect(await feed.returnToVisit(unread: nil, on: world.screen))
        await open(world)
        #expect(feed.takeHeldPlace(on: world.screen) == 15)
    }

    /// The channel was left, or a jump leads elsewhere: the old place is nobody's.
    @Test(arguments: ["left", "left under the thread", "jump"]) func anotherVisitHasNoOldPlace(how: String) async {
        let world = await RecoveryWorld(100)
        let feed = await world.open()
        for seq in 60...65 { feed.noteVisible(seq: Int64(seq), on: world.screen) }
        feed.noteHidden(seq: 100, on: world.screen)
        feed.setReadingActive(false, on: world.screen)
        await close(world)
        feed.readingEnded(on: world.screen)
        feed.endVisit(leaving: how == "left", on: world.screen)
        if how == "left under the thread" { feed.leftUnderThread(in: world.screen.window) }
        if how == "jump" { #expect(await feed.jump(to: 20) == .failed) }
        await world.server.set(readable: true)
        feed.setReadingActive(true, on: world.screen)
        #expect(await !feed.returnToVisit(unread: nil, on: world.screen))
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        #expect(feed.takeHeldPlace(on: world.screen) == nil)
    }

    /// Closed and open again before the view took its rows away: nobody goes back to that place.
    @Test func aPlaceThatWasNeverLeftIsNotHeld() async {
        let world = await RecoveryWorld(30)
        let feed = await world.open()
        go(world, to: 10...15, from: 30...30)
        feed.noteRefused()
        feed.noteGranted(askedAt: SavedOrder.next())
        go(world, to: 25...30, from: 10...15)
        #expect(feed.followsEnd(on: world.screen))
        await close(world)
        await open(world)
        #expect(feed.takeHeldPlace(on: world.screen) == nil && feed.followsEnd(on: world.screen))
    }

    /// "Try again" of the closed screen: the rows and the place in them stay.
    @Test func tryingAgainKeepsThePlace() async {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        #expect(await feed.jumpTo(seq: 75))
        go(world, to: 70...75, from: 200...200)
        let (rows, jumps) = (world.seqs(), feed.jumpToken)
        await close(world)
        for seq in 70...75 { feed.noteHidden(seq: Int64(seq), on: world.screen) }
        await world.directory.retryClosed(feed)
        #expect(feed.isClosed)
        await world.server.set(readable: true)
        await world.directory.retryClosed(feed)
        #expect(!feed.isClosed && world.seqs() == rows && feed.jumpToken == jumps)
        #expect(feed.takeHeldPlace(on: world.screen) == 70 && !feed.followsEnd(on: world.screen))
    }

    /// The iPad's columns fold while the channel is closed, and another screen of the window shows it.
    @Test(arguments: [false, true]) func thePlaceMovesToTheScreenThatReplacesIt(newFirst: Bool) async {
        let world = await RecoveryWorld(100)
        let feed = await world.open()
        go(world, to: 60...65, from: 100...100)
        await close(world)
        for seq in 60...65 { feed.noteHidden(seq: Int64(seq), on: world.screen) }
        let new = MessageFeed.ReadingScreen(window: world.screen.window)
        func leave() {
            feed.readingEnded(on: world.screen)
            feed.endVisit(leaving: false, on: world.screen)
        }
        if !newFirst { leave() }
        feed.setReadingActive(true, on: new)
        await feed.beginVisit(unread: nil, on: new)
        if newFirst { leave() }
        // Another window has a place of its own.
        let other = MessageFeed.ReadingScreen(window: UUID())
        feed.setReadingActive(true, on: other)
        await feed.beginVisit(unread: nil, on: other)
        await open(world)
        #expect(feed.takeHeldPlace(on: other) == nil)
        #expect(feed.takeHeldPlace(on: world.screen) == nil)
        #expect(feed.takeHeldPlace(on: new) == 60 && !feed.followsEnd(on: new))
    }

    /// The channel is open again before the new screen comes, with more unread than a page: the reader is not
    /// taken to the first of them.
    @Test func theScreenThatReplacesItIsNoNewVisit() async {
        let world = await RecoveryWorld(100)
        let feed = await world.open()
        go(world, to: 60...65, from: 100...100)
        await close(world)
        for seq in 60...65 { feed.noteHidden(seq: Int64(seq), on: world.screen) }
        await world.server.post(100)
        await world.server.set(readable: true)
        let new = MessageFeed.ReadingScreen(window: world.screen.window)
        feed.setReadingActive(true, on: new)
        await feed.beginVisit(unread: ChannelUnread(lastReadSeq: 100, unreadCount: 100, mentionCount: 0), on: new)
        // A refusal of the pins can still come after that read went out: then one more follows at once.
        #expect(await eventually { await !feed.isClosed })
        #expect(feed.jumpSeq == nil && world.seqs().contains(60))
        #expect(feed.takeHeldPlace(on: new) == 60)
    }

    /// The reader does not wait for the next check, which can be a minute away.
    @Test func tryAgainAsksOnceMoreAfterALateRefusal() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await feed.pins.idle()
        let old = SavedOrder.next()
        await close(world)
        await world.server.set(readable: true)
        // Every refusal within a minute makes the next check wait.
        await open(world)
        await close(world)
        await quiet()
        await world.server.set(readable: true)
        #expect(feed.isClosed)
        let read = await world.server.hold("&limit=1")
        let pressed = Task { await feed.retryOpen() }
        #expect(await until { await read.reached.raised == 1 })
        feed.noteRefused(askedAt: old)
        await read.release.raise()
        #expect(await pressed.value && !feed.isClosed)
    }

    /// The new screen is to open at a message, or a jump is not over yet: that place counts.
    @Test(arguments: [true, false]) func aPlaceTheReaderChoseReplacesTheOldOne(byLink: Bool) async {
        let world = await RecoveryWorld(100)
        let feed = await world.open()
        go(world, to: 60...65, from: 100...100)
        await close(world)
        if !byLink { #expect(await feed.jump(to: 20) == .failed) }
        await world.server.set(readable: true)
        let new = MessageFeed.ReadingScreen(window: world.screen.window)
        feed.setReadingActive(true, on: new)
        await feed.beginVisit(unread: nil, target: byLink ? 20 : nil, on: new)
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        #expect(feed.takeHeldPlace(on: new) == nil)
        if byLink { #expect(feed.jumpSeq == 20) }
    }

    /// The link's place could not be opened: it is still offered, and nothing takes the reader back to the old one.
    @Test func aLinkThatFailedReplacesTheOldPlaceToo() async {
        let world = await RecoveryWorld(100)
        let feed = await world.open()
        go(world, to: 60...65, from: 100...100)
        await close(world)
        let new = MessageFeed.ReadingScreen(window: world.screen.window)
        feed.setReadingActive(true, on: new)
        await feed.beginVisit(unread: nil, target: 20, on: new)
        await open(world)
        #expect(feed.failedTarget == 20 && feed.takeHeldPlace(on: new) == nil)
    }

    /// The channel was left while it was closed, and opened again.
    @Test func aNewScreenAfterALeaveHasNoOldPlace() async {
        let world = await RecoveryWorld(100)
        let feed = await world.open()
        go(world, to: 60...65, from: 100...100)
        await close(world)
        leave(world)
        let new = MessageFeed.ReadingScreen(window: world.screen.window)
        feed.setReadingActive(true, on: new)
        await feed.beginVisit(unread: nil, on: new)
        await open(world)
        #expect(feed.takeHeldPlace(on: new) == nil && feed.followsEnd(on: new))
    }

    private func go(_ world: RecoveryWorld, to rows: ClosedRange<Int>, from old: ClosedRange<Int>) {
        for seq in rows { world.feed.noteVisible(seq: Int64(seq), on: world.screen) }
        for seq in old where !rows.contains(seq) { world.feed.noteHidden(seq: Int64(seq), on: world.screen) }
    }

    // MARK: what brings each thing back

    private func leave(_ world: RecoveryWorld) {
        world.feed.readingEnded(on: world.screen)
        world.feed.endVisit(on: world.screen)
    }

    /// The reader is elsewhere, and nothing of theirs reads the channel any more: a list asked for since names it.
    @Test(arguments: [false, true]) func aListGivesTheNameBack(direct: Bool) async {
        let world = await RecoveryWorld(direct: direct)
        let feed = await world.open()
        let lists = direct ? "/direct-messages" : "/BE/channels"
        await world.server.fail(lists, .offline)
        await close(world)
        leave(world)
        await world.pass(seconds: 60)
        // Offline it stays as it is.
        await world.directory.load(workspace: "team")
        #expect(world.directory.hidesName(channel) && world.shown == [] && !world.directory.reaches(channel))
        #expect(world.directory.searchableChannels.values.joined().isEmpty)
        await world.server.heal()
        let answer = await world.server.hold("&limit=1")
        await world.directory.load(workspace: "team")
        #expect(await until { await answer.reached.raised == 1 })
        #expect(feed.isClosed && world.inside == [])
        #expect(!world.directory.hidesName(channel) && world.directory.reaches(channel))
        #expect(world.directory.title(for: channel) == (direct ? "Grace" : "general"))
        #expect(world.directory.searchableChannels.values.joined().count == (direct ? 0 : 1))
        // The server still refuses the feed, which was asked after the list.
        await answer.release.raise()
        #expect(await until { world.directory.hidesName(channel) })
        #expect(feed.isClosed && world.shown == [])
        // Let in again: the feed's own read, off the screen.
        await world.server.set(readable: true)
        await world.directory.load(workspace: "team")
        #expect(await until { !feed.isClosed })
        #expect(world.feed === feed && feed.loadedOnce)
    }

    /// One question for a list, however often lists and feed disagree, and none before the server's time.
    @Test func listsAndARefusedFeedThatDisagreeAreNoLoop() async {
        let world = await RecoveryWorld()
        await world.open()
        await close(world)
        leave(world)
        await world.pass(seconds: 120)
        func reads() async -> Int { await world.server.asked.count { $0.hasSuffix("&limit=1") } }
        let (before, all) = (await reads(), await world.server.asked.count)
        for _ in 0..<5 {
            await world.directory.load(workspace: "team")
            await world.pass(seconds: 60)
            #expect(world.feed.isClosed && world.directory.hidesName(channel))
        }
        #expect(await reads() == before + 5)
        // Four lists or so and one page each time.
        #expect(await world.server.asked.count - all <= 5 * 8)
        await world.server.fail("/messages", .limited)
        for _ in 0..<5 { await world.directory.load(workspace: "team"); await quiet() }
        #expect(await reads() == before + 6)
    }

    /// On screen the feed asks by itself. Off screen a second list does not ask beside the first.
    @Test func aListAddsNoSecondQuestion() async {
        let world = await RecoveryWorld()
        await world.open()
        await close(world)
        func reads() async -> Int { await world.server.asked.count { $0.hasSuffix("&limit=1") } }
        await world.directory.load(workspace: "team")
        await quiet()
        #expect(await reads() == 0)
        leave(world)
        await world.pass(seconds: 120)
        let before = await reads()
        let read = await world.server.hold("&limit=1")
        await world.directory.load(workspace: "team")
        #expect(await until { await read.reached.raised == 1 })
        await world.directory.load(workspace: "team")
        await quiet()
        #expect(await reads() == before + 1)
        await read.release.raise()
    }

    /// Refused to another screen, and never opened: the question does not load its page.
    @Test func aFeedNobodyOpenedIsOnlyAskedAbout() async {
        let world = await RecoveryWorld()
        let feed = world.feed
        await world.server.set(readable: false)
        feed.noteRefused()
        await world.directory.load(workspace: "team")
        #expect(await until { await world.server.asked.contains { $0.hasSuffix("&limit=1") } })
        await world.server.set(readable: true)
        await world.directory.load(workspace: "team")
        #expect(await until { !feed.isClosed })
        let asked = await world.server.asked.filter { $0.contains("/messages") }
        #expect(asked.allSatisfy { $0.hasSuffix("&limit=1") } && !feed.loadedOnce)
    }

    /// Asked for before the refusal it says nothing of it.
    @Test func aListOfBeforeTheRefusalGivesNothingBack() async {
        let world = await RecoveryWorld()
        await world.open()
        let list = await world.server.hold("/BE/channels")
        let loading = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await list.reached.raised == 1 })
        await world.server.fail("/BE/channels", .unavailable)
        await close(world)
        await list.release.raise()
        await loading.value
        #expect(world.directory.hidesName(channel) && world.shown == [])
    }

    /// Two windows: the one that stays asks by itself.
    @Test func theOtherWindowBringsTheFeedBack() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        let second = MessageFeed.ReadingScreen(window: UUID())
        await world.open(on: second)
        await close(world)
        leave(world)
        await open(world)
        #expect(!feed.isClosed && !world.directory.hidesName(channel))
    }

    /// The channel closed before its first page came, and the reader waits in front of it.
    @Test func aFeedThatWasNeverReadIsReadOnceAListNamesIt() async {
        let world = await RecoveryWorld()
        await world.server.set(readable: false)
        let feed = await world.open()
        #expect(feed.isClosed && !feed.loadedOnce)
        await world.pass(seconds: 60)
        await world.server.set(readable: true)
        await world.directory.load(workspace: "team")
        #expect(await until { world.seqs() == [1, 2, 3] })
    }

    /// The draft of the search filters lets go of it too.
    @Test func theSearchDraftLosesAChannelWhoseNameIsHidden() async throws {
        let world = await RecoveryWorld()
        await world.open()
        let project = try #require(world.directory.projects.first)
        var draft = SearchFilters(projectID: project.id, channelID: channel)
        draft.keep(within: world.directory.searchableChannels)
        #expect(draft.channelID == channel)
        await world.server.fail("/BE/channels", .unavailable)
        await close(world)
        draft.keep(within: world.directory.searchableChannels)
        #expect(draft.channelID == nil && draft.projectID == project.id)
    }

    // MARK: answers out of order

    /// Refused again while it was closed: what was asked for between the two refusals does not open it.
    @Test(arguments: ["page", "count"]) func aReadBetweenTwoRefusalsOpensNothing(read: String) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await close(world)
        leave(world)
        await world.pass(seconds: 120)
        await world.server.set(readable: true)
        let old = await world.server.hold("/messages")
        let loading = Task {
            if read == "page" { _ = await feed.loadLatest() } else { _ = await feed.retryOpen() }
        }
        #expect(await eventually { await old.reached.raised == 1 })
        await world.server.set(readable: false)
        await feed.retryOpen()
        #expect(feed.isClosed)
        await old.release.raise()
        await loading.value
        #expect(feed.isClosed)
        await world.server.set(readable: true)
        #expect(await feed.retryOpen())
        #expect(!feed.isClosed)
    }

    /// The answer of a check that a reconnect ended does not lengthen the pause of the next one.
    @Test func aCheckThatWasEndedHasNoSay() async {
        let world = await RecoveryWorld(70)
        let feed = await world.open()
        await feed.loadOlder()
        await world.server.fail("afterSeq=0", .unavailable)
        func reads() async -> Int { await world.server.asked.count { $0.hasSuffix("afterSeq=0") } }
        let old = await world.server.hold("afterSeq=0")
        world.store.apply(.reconnecting)
        await world.store.connect()
        #expect(await world.pass(upTo: 5) { await old.reached.raised == 1 })
        // Only one thing ends the old check, or its answer could come between two.
        let new = await world.server.hold("afterSeq=0")
        await world.store.connect()
        #expect(await world.pass(upTo: 5) { await new.reached.raised == 1 })
        await old.release.raise()
        // Nothing shows that the feed has the old answer, so it gets real time for it.
        try? await Task.sleep(for: .milliseconds(300))
        let before = await reads()
        await new.release.raise()
        await quiet()
        // One second, then two.
        await world.pass(seconds: 1)
        #expect(await reads() == before + 1)
        await world.pass(seconds: 2)
        #expect(await reads() == before + 2)
    }

    /// The thread asked first and was refused, the page was asked for later and was let in, but comes after the refusal: the
    /// server may have answered it before the access was lost.
    @Test func aPageAskedForBeforeTheRefusalCameOpensNothing() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.set(readable: false)
        let thread = await world.server.hold("/replies")
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        #expect(await until { await thread.reached.raised == 1 })
        await world.server.set(readable: true)
        let page = await world.server.hold("/messages")
        let loading = Task { await feed.loadLatest() }
        #expect(await eventually { await page.reached.raised == 1 })
        // The question that the refusal starts gets no answer meanwhile.
        let check = await world.server.hold("/messages?")
        await thread.release.raise()
        #expect(await eventually { await feed.isClosed })
        await page.release.raise()
        _ = await loading.value
        #expect(feed.isClosed && world.shown == [])
        await check.release.raise()
        #expect(await world.pass(upTo: 5) { !feed.isClosed && world.seqs() == [1, 2, 3] })
    }

    /// A press on the pins that is refused keeps a closed channel closed: a page asked for before it is the older news.
    @Test func aPageAskedBeforeTheRefusedPinsOpensNothing() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await close(world)
        // The feed's own checks tell nothing.
        await world.server.fail("/messages?", .unavailable)
        await world.server.set(readable: true)
        await quiet()
        let page = await world.server.hold("/messages")
        let loading = Task { await feed.loadLatest() }
        #expect(await until { await page.reached.raised == 1 })
        await world.server.set(readable: false)
        await feed.pins.pin(messageID: messageID(1), in: world.screen.window)
        await page.release.raise()
        _ = await loading.value
        #expect(feed.isClosed)
        await world.server.heal()
        await world.server.set(readable: true)
        await feed.loadLatest()
        #expect(!feed.isClosed)
    }

    // MARK: the reader up in the history, and the return

    /// Rows 101 to 200 with row 120 on top.
    private func up(_ world: RecoveryWorld, on screen: MessageFeed.ReadingScreen? = nil) async -> MessageFeed {
        let feed = await world.open(on: screen)
        if feed.messages.count < 100 { await feed.loadOlder() }
        #expect(world.seqs() == Array(101...200))
        for seq in Int64(120)...130 { feed.noteVisible(seq: seq, on: screen ?? world.screen) }
        feed.noteHidden(seq: 200, on: screen ?? world.screen)
        return feed
    }

    /// SwiftUI takes the rows away.
    private func rowsGo(_ feed: MessageFeed, from screen: MessageFeed.ReadingScreen) {
        for seq in Int64(101)...200 { feed.noteHidden(seq: seq, on: screen) }
    }

    /// However much was posted meanwhile, their rows stay, and they go on from there.
    @Test(arguments: [3, 500], ["refusal", "refusal under a thread", "reconnect", "reconnect under a thread"])
    func aReaderInTheHistoryKeepsTheirRows(posted: Int, after: String) async {
        let world = await RecoveryWorld(200)
        let feed = await up(world)
        let isCovered = after.hasSuffix("under a thread")
        if isCovered {
            world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
            feed.setReadingActive(false, on: world.screen)
            feed.readingEnded(on: world.screen)
            feed.endVisit(leaving: false, on: world.screen)
        }
        if after.hasPrefix("reconnect") {
            await world.server.post(posted)
            await world.store.connect()
        } else {
            await close(world)
            rowsGo(feed, from: world.screen)
            await world.server.post(posted)
            await open(world)
        }
        await world.pass(seconds: 20)
        if isCovered { #expect(await feed.returnToVisit(unread: nil, on: world.screen)) }
        await world.pass(seconds: 20)
        #expect(world.seqs() == Array(101...(posted == 3 ? 203 : 200)))
        #expect(feed.loadFailure == nil && !feed.newerFailed && !feed.names.isEmpty)
        #expect(feed.hasNewer == (posted == 500) && feed.newBelowCount == (posted == 500 ? 500 : 0))
        #expect(!feed.followsEnd(on: world.screen))
        #expect(await feed.catchUp())
        if after.hasPrefix("refusal") {
            #expect(feed.takeHeldPlace(on: world.screen) == 120)
            feed.noteVisible(seq: 120, on: world.screen)
        }
        // Nobody asks on and on for a reader who stays there.
        let pages = await world.server.pages
        await world.pass(seconds: 200, step: 5)
        #expect(await world.server.pages == pages)
        // At their last row they are at the end, and the feed follows.
        feed.noteVisible(seq: Int64(world.seqs().last!), on: world.screen)
        feed.noteHidden(seq: 120, on: world.screen)
        #expect(await world.pass(upTo: 10) { world.seqs().last == 200 + posted && !feed.hasNewer })
    }

    /// Somebody who was up in the rows while more than a page was missed, and comes down to the last one: the row
    /// below it brings the next page, so nothing is skipped.
    /// [beganShort]: the visit had begun in an old window, and came to the end since.
    @Test(arguments: [false, true]) func theRowBelowBringsAPageToAReaderWhoComesDown(beganShort: Bool) async {
        let world = await RecoveryWorld(200)
        if beganShort {
            let feed = await world.open()
            #expect(await feed.jumpTo(seq: 75))
            feed.readingEnded(on: world.screen)
            feed.endVisit(on: world.screen)
            await world.server.fail("/messages", .unavailable, times: 1)
            await world.open()
            #expect(feed.hasNewer)
            #expect(await world.pass(upTo: 5) { world.seqs() == Array(151...200) && !feed.hasNewer })
            feed.readingEnded(on: world.screen)
        }
        let feed = beganShort ? world.feed : await up(world)
        if beganShort {
            await feed.loadOlder()
            for seq in Int64(120)...130 { feed.noteVisible(seq: seq, on: world.screen) }
            feed.noteVisible(seq: 200, on: world.screen)
            feed.noteHidden(seq: 200, on: world.screen)
        }
        await world.server.post(500)
        await world.store.connect()
        #expect(feed.hasNewer && world.seqs() == Array(101...200))
        feed.noteVisible(seq: 200, on: world.screen)
        await feed.newerRowAppeared(on: world.screen)
        await world.pass(seconds: 20)
        #expect(world.seqs() == Array(101...250) && feed.hasNewer)
    }

    @Test(arguments: [false, true]) func aReaderAtTheEndIsBroughtToTheNewestPage(underAThread: Bool) async {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        if underAThread {
            feed.setReadingActive(false, on: world.screen)
            feed.readingEnded(on: world.screen)
            feed.endVisit(leaving: false, on: world.screen)
            feed.noteHidden(seq: 200, on: world.screen)
        }
        await close(world)
        feed.noteHidden(seq: 200, on: world.screen)
        await world.server.post(500)
        if underAThread { #expect(await feed.returnToVisit(unread: nil, on: world.screen)) }
        await open(world)
        #expect(await world.pass(upTo: 10) { world.seqs() == Array(651...700) && !feed.hasNewer })
        _ = feed.takeHeldPlace(on: world.screen)
        feed.noteVisible(seq: 700, on: world.screen)
        #expect(feed.followsEnd(on: world.screen))
    }

    /// One window at the end, one up: the rows go on to the end, and none is taken from the other window.
    @Test(arguments: [false, true]) func twoWindowsWithOneInTheHistory(refused: Bool) async {
        let world = await RecoveryWorld(200)
        let other = MessageFeed.ReadingScreen(window: UUID())
        let feed = await up(world)
        await feed.beginVisit(unread: nil, on: other)
        feed.noteVisible(seq: 200, on: other)
        #expect(feed.followsEnd(on: other) && !feed.followsEnd(on: world.screen))
        if refused {
            await close(world)
            for screen in [world.screen, other] { rowsGo(feed, from: screen) }
        }
        await world.server.post(500)
        let newest = await world.server.asked.count { $0.hasSuffix("/messages") }
        if refused { await open(world) } else { await world.store.connect() }
        var stayed = true
        let arrived = await world.pass(upTo: 130) {
            stayed = stayed && world.seqs().contains(120)
            return world.seqs() == Array(101...700) && !feed.hasNewer
        }
        #expect(arrived && stayed)
        // The newest page is of no use on the way, which takes more than one round.
        if !refused { #expect(await world.server.asked.count { $0.hasSuffix("/messages") } == newest + 1) }
        #expect(!feed.followsEnd(on: world.screen))
        if refused { #expect(feed.takeHeldPlace(on: world.screen) == 120) }
    }

    /// Another page meets the limit while the feed goes on page by page: its next page waits, the reader's does not.
    @Test(arguments: [false, true]) func theWayToTheEndWaitsForTheServersTime(pressed: Bool) async {
        let world = await RecoveryWorld(200)
        let other = MessageFeed.ReadingScreen(window: UUID())
        let feed = await up(world)
        await feed.beginVisit(unread: nil, on: other)
        feed.noteVisible(seq: 200, on: other)
        await world.server.post(500)
        #expect(await !feed.catchUp())
        let forward = await world.server.hold("afterSeq=200")
        #expect(await world.pass(upTo: 5) { await forward.reached.raised == 1 })
        await world.server.fail("beforeSeq", .limited, times: 1)
        await feed.loadOlder()
        #expect(feed.olderFailed)
        let pages = await world.server.pages
        await forward.release.raise()
        await quiet()
        #expect(await world.server.pages == pages)
        #expect(world.seqs() == Array(101...250) && feed.hasNewer)
        if pressed {
            await feed.loadNewer()
            #expect(await world.server.pages == pages + 1)
            return
        }
        await world.pass(seconds: 38)
        #expect(await world.server.pages == pages)
        #expect(await world.pass(upTo: 100) { world.seqs() == Array(101...700) && !feed.hasNewer })
    }

    /// Nor is the message asked for that came beside the newest page, when its own read met the limit.
    @Test func whatFollowsTheNewestPageWaitsForTheServersTime() async {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        await world.server.post(500)
        let forward = await world.server.hold("/messages")
        let loading = Task { _ = await feed.catchUp() }
        #expect(await until { await forward.reached.raised == 1 })
        let newest = await world.server.hold("/messages")
        await forward.release.raise()
        #expect(await until { await newest.reached.raised == 1 })
        await world.server.fail("afterSeq", .limited, times: 1)
        await world.arrive(world.server.post())
        let pages = await world.server.pages
        await newest.release.raise()
        await loading.value
        await quiet()
        #expect(await world.server.pages == pages && feed.hasNewer)
        #expect(await world.pass(upTo: 60) { world.seqs().last == 701 && !feed.hasNewer })
    }

    /// The same when a live message tells of the gap: it waits below and joins no rows past the hole.
    @Test(arguments: [30, 60, 186], [false, true]) func aLiveMessageAfterAGap(missed: Int, reconnectFailed: Bool) async {
        let world = await RecoveryWorld(200)
        let other = MessageFeed.ReadingScreen(window: UUID())
        let feed = await up(world)
        await feed.beginVisit(unread: nil, on: other)
        feed.noteVisible(seq: 200, on: other)
        await world.server.post(missed)
        if reconnectFailed {
            await world.server.fail("afterSeq", .unavailable, times: 1)
            #expect(await !feed.catchUp())
        }
        let seq = await world.server.post()
        await world.arrive(seq)
        if missed > 50 { #expect(feed.newBelowCount == missed + 1) }
        var (stayed, last) = (true, 200)
        let arrived = await world.pass(upTo: 60) {
            // The other window follows the last row.
            if let now = world.seqs().last, now != last {
                feed.noteVisible(seq: Int64(now), on: other)
                feed.noteHidden(seq: Int64(last), on: other)
                last = now
            }
            stayed = stayed && world.seqs() == Array(101...last)
            return last == seq && !feed.hasNewer
        }
        #expect(arrived && stayed && !feed.followsEnd(on: world.screen))
    }

    /// A jump opened a window meanwhile, and the catch-up failed.
    @Test func aLiveMessageAfterAGapWaitsBelowAWindowToo() async {
        let world = await RecoveryWorld(200)
        let feed = await up(world)
        await world.server.post(100)
        let seq = await world.server.post()
        await world.server.fail("afterSeq", .unavailable, times: 1)
        let forward = await world.server.hold("afterSeq")
        let arriving = Task { await world.arrive(seq) }
        #expect(await until { await forward.reached.raised == 1 })
        #expect(await feed.jump(to: 20) == .opened)
        let rows = world.seqs()
        await forward.release.raise()
        await arriving.value
        #expect(world.seqs() == rows && feed.hasNewer && feed.newBelowCount == seq - rows.last!)
    }

    /// Live rows past the hole are fetched on the way to the end, unless the reader is among them.
    @Test func aRowPastTheHoleComesBackInItsPlace() async {
        let world = await RecoveryWorld(200)
        let feed = await up(world)
        await world.server.post(300)
        await world.server.fail("afterSeq", .unavailable, times: 1)
        await world.arrive(500)
        #expect(world.seqs() == Array(101...200) + [500])
        #expect(await world.pass(upTo: 10) { world.seqs() == Array(101...200) && feed.hasNewer })
        #expect(feed.newBelowCount == 300)
        #expect(await feed.jumpToLatest())
        #expect(world.seqs() == Array(451...500))
    }

    /// The same for one that comes while the newest page is on its way.
    @Test func aMessageBesideTheNewestPageStartsNothing() async {
        let world = await RecoveryWorld(200)
        let feed = await up(world)
        await world.server.post(500)
        let forward = await world.server.hold("/messages")
        let catchUp = Task { await feed.catchUp() }
        #expect(await until { await forward.reached.raised == 1 })
        let newest = await world.server.hold("/messages")
        await forward.release.raise()
        #expect(await until { await newest.reached.raised == 1 })
        let seq = await world.server.post()
        let live = Task { await world.arrive(seq) }
        await world.pass(seconds: 1)
        await newest.release.raise()
        _ = await catchUp.value
        await live.value
        await world.pass(seconds: 10)
        #expect(world.seqs() == Array(101...200) && feed.hasNewer && feed.newBelowCount == 501)
    }

    /// The same for another reconnect.
    @Test func aReconnectBesideTheNewestPageStartsNothing() async {
        let world = await RecoveryWorld(200)
        let feed = await up(world)
        await world.server.post(500)
        let forward = await world.server.hold("/messages")
        let first = Task { await feed.catchUp() }
        #expect(await until { await forward.reached.raised == 1 })
        let newest = await world.server.hold("/messages")
        await forward.release.raise()
        #expect(await until { await newest.reached.raised == 1 })
        let again = await world.server.hold("/messages")
        let second = Task { await feed.catchUp() }
        #expect(await until { await again.reached.raised == 1 })
        await newest.release.raise()
        _ = await first.value
        #expect(world.seqs() == Array(101...200) && feed.hasNewer)
        await again.release.raise()
        _ = await second.value
        await world.pass(seconds: 10)
        #expect(world.seqs() == Array(101...200) && feed.hasNewer && feed.newBelowCount == 500)
    }

    /// Rows 101 to 200 and, live past a hole, 500 to 509.
    private func upWithAHole(_ world: RecoveryWorld) async -> MessageFeed {
        let feed = await up(world)
        await world.server.post(299)
        await world.server.fail("afterSeq", .unavailable)
        for _ in 0..<10 { await world.arrive(world.server.post()) }
        #expect(world.seqs() == Array(101...200) + Array(500...509))
        for seq in Int64(120)...130 { feed.noteHidden(seq: seq, on: world.screen) }
        return feed
    }

    /// The same under a thread, or in a closed channel, with another window up in the first rows. The one in sight
    /// keeps its row. When none is, the last rows stay.
    @Test(arguments: ["covered", "closed", "covered, then closed", "covered, the other at the end", "covered below", "covered at the end", "covered at the end, both closed", "returned"]) func aCoveredReaderPastTheHole(state: String) async {
        let world = await RecoveryWorld(200)
        let feed = await upWithAHole(world)
        let other = MessageFeed.ReadingScreen(window: UUID())
        await world.server.heal()
        await world.server.fail("/messages", .unavailable)
        await feed.beginVisit(unread: nil, on: other)
        feed.noteVisible(seq: 150, on: other)
        feed.noteVisible(seq: 509, on: other)
        feed.noteHidden(seq: 509, on: other)
        #expect(!feed.followsEnd(on: other))
        let row: Int64 = switch state {
        case "covered below": 120
        case "covered at the end", "covered at the end, both closed": 509
        default: 505
        }
        feed.noteVisible(seq: row, on: world.screen)
        if state == "closed" {
            await world.server.heal()
            await close(world)
            for seq in [Int64(150), 505] { for screen in [world.screen, other] { feed.noteHidden(seq: seq, on: screen) } }
            await open(world)
        } else {
            feed.setReadingActive(false, on: world.screen)
            feed.readingEnded(on: world.screen)
            feed.endVisit(leaving: false, on: world.screen)
            feed.noteHidden(seq: row, on: world.screen)
            if state == "returned" {
                // Back in sight, they went up to the first rows.
                #expect(await feed.returnToVisit(unread: nil, on: world.screen))
                feed.noteVisible(seq: 120, on: world.screen)
                // Alone now: their old place is nobody's.
                feed.noteHidden(seq: 150, on: other)
                feed.readingEnded(on: other)
                feed.endVisit(on: other)
            }
            await world.server.heal()
            if state == "covered, then closed" || state == "covered at the end, both closed" {
                await close(world)
                feed.noteHidden(seq: 150, on: other)
                await open(world)
            }
            if state == "covered, the other at the end" {
                feed.followEnd(on: other)
                feed.noteHidden(seq: 150, on: other)
            }
        }
        if !["covered, then closed", "closed", "covered, the other at the end"].contains(state) {
            #expect(await world.pass(upTo: 70) { world.seqs() == Array(101...200) && feed.hasNewer })
        } else {
            #expect(await world.pass(upTo: 70) { world.seqs() == Array(460...509) && !feed.hasNewer })
        }
    }

    /// Refused once more while the check of the rows is out: what is left to ask is only the newest page.
    @Test func aCheckWithoutARowToAskForMovesNobody() async {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        for seq in Int64(160)...170 { feed.noteVisible(seq: seq, on: world.screen) }
        feed.noteHidden(seq: 200, on: world.screen)
        let check = await world.server.hold("afterSeq")
        feed.noteRefused()
        for seq in Int64(151)...200 { feed.noteHidden(seq: seq, on: world.screen) }
        await world.server.post(500)
        #expect(await until { await check.reached.raised == 1 })
        feed.noteRefused(askedAt: SavedOrder.next())
        await check.release.raise()
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        await world.pass(seconds: 20)
        #expect(world.seqs() == Array(151...200) && feed.hasNewer)
        #expect(feed.takeHeldPlace(on: world.screen) == 160)
    }

    /// A second window opens the channel, and its first page does not come. The rows of the first one are a window
    /// of the history, and stay for its reader.
    @Test func aVisitThatBeganWithAFailureTakesNoRowsFromAnotherWindow() async {
        let world = await RecoveryWorld(300)
        let feed = await world.open()
        #expect(await feed.jump(to: 60) == .opened)
        feed.noteVisible(seq: 60, on: world.screen)
        let rows = world.seqs()
        let other = MessageFeed.ReadingScreen(window: UUID())
        await world.server.fail("/messages", .unavailable, times: 1)
        await feed.beginVisit(unread: nil, on: other)
        #expect(feed.loadFailure != nil && world.seqs() == rows)
        var stayed = true
        let arrived = await world.pass(upTo: 130) {
            stayed = stayed && world.seqs().contains(60)
            return world.seqs().last == 300 && !feed.hasNewer
        }
        #expect(arrived && stayed)
    }

    /// A visit without a screen of its own has a reader as well.
    @Test func aVisitWithoutAScreenKeepsItsRows() async {
        let world = await RecoveryWorld(200)
        let feed = world.feed
        await feed.beginVisit(unread: nil)
        await feed.loadOlder()
        feed.noteVisible(seq: 200, on: world.screen)
        feed.noteVisible(seq: 120, on: world.screen)
        feed.noteHidden(seq: 200, on: world.screen)
        await world.server.post(500)
        await world.store.connect()
        #expect(world.seqs() == Array(101...200) && feed.hasNewer)
    }

    /// What the page past the rows told: the count goes on from there, and "mark all read" reaches it.
    @Test func theEndIsKnownThoughItsRowsAreNot() async {
        let world = await RecoveryWorld(200)
        let feed = await up(world)
        await world.server.post(500, by: ada)
        await world.store.connect()
        #expect(world.seqs() == Array(101...200) && feed.newBelowCount == 500)
        _ = await feed.markAllRead().value
        #expect(await world.server.pointer == 700)
        await world.arrive(world.server.post())
        #expect(feed.newBelowCount == 501)
    }

    /// They read among the live rows past the hole: those are not cut off under them.
    @Test func aReaderPastTheHoleKeepsTheirRow() async {
        let world = await RecoveryWorld(200)
        let feed = await upWithAHole(world)
        feed.noteVisible(seq: 505, on: world.screen)
        await world.server.heal()
        #expect(await world.pass(upTo: 70) { world.seqs() == Array(460...509) && !feed.hasNewer })
    }

    /// Events were lost while a jump was under way that then failed. The rows stay, and once the reader is at their
    /// end one way to the live end makes up for all of it.
    @Test func whatAFailedJumpMissedIsMadeUpForOnce() async {
        let world = await RecoveryWorld(200)
        let feed = await up(world)
        await world.server.fail("aroundSeq", .unavailable, times: 1)
        let around = await world.server.hold("aroundSeq")
        let jump = Task { await feed.jump(to: 20) }
        #expect(await until { await around.reached.raised == 1 })
        await world.server.post(500)
        await world.store.connect()
        await around.release.raise()
        #expect(await jump.value == .failed)
        #expect(await world.pass(upTo: 70) { feed.hasNewer })
        #expect(world.seqs() == Array(101...200))
        feed.noteVisible(seq: 200, on: world.screen)
        #expect(await world.pass(upTo: 130) { world.seqs().last == 700 && !feed.hasNewer })
        let pages = await world.server.pages
        await world.pass(seconds: 70)
        #expect(await world.server.pages == pages)
    }

    /// The page that leaves the rows short was let in all the same.
    @Test func thePageThatBringsNoRowCountsAsLetIn() async {
        let world = await RecoveryWorld(200)
        let feed = await up(world)
        await world.server.post(500)
        let forward = await world.server.hold("afterSeq")
        let catchUp = Task { await feed.catchUp() }
        #expect(await until { await forward.reached.raised == 1 })
        let between = SavedOrder.next()
        await forward.release.raise()
        _ = await catchUp.value
        #expect(world.seqs() == Array(101...200) && feed.hasNewer)
        #expect(feed.grantedAt > between)
    }

    /// The alert of a jump belongs to the opening it was made in; the place it was for is still wanted.
    @Test func aJumpThatWasOutWhenTheChannelClosed() async throws {
        let world = await RecoveryWorld(200)
        let feed = await world.open()
        let alert = try #require(ChannelBound(20, over: feed))
        let around = await world.server.hold("aroundSeq")
        let jump = Task { await feed.jump(to: 20) }
        #expect(await until { await around.reached.raised == 1 })
        await world.server.fail("aroundSeq", .unavailable, times: 1)
        await around.release.raise()
        await world.server.set(readable: false)
        feed.noteRefused()
        _ = await jump.value
        #expect(feed.isClosed && alert.shown == nil)
        await open(world)
        #expect(alert.shown == nil && alert.with(20) == nil)
    }

    /// The jump gets there while the channel is closed: that is the reader's place then, not the one before it.
    @Test(arguments: [false, true]) func aJumpThatGetsThereInAClosedChannel(pastTheEnd: Bool) async {
        let world = await RecoveryWorld(200)
        let feed = await up(world)
        let around = await world.server.hold("aroundSeq")
        let jump = Task { await feed.jump(to: pastTheEnd ? 300 : 20) }
        #expect(await until { await around.reached.raised == 1 })
        await world.server.set(readable: false)
        feed.noteRefused()
        rowsGo(feed, from: world.screen)
        await around.release.raise()
        #expect(await jump.value == .opened)
        #expect(feed.isClosed && world.shown == [])
        await open(world)
        #expect(feed.takeHeldPlace(on: world.screen) == nil)
        #expect(feed.jumpSeq == (pastTheEnd ? nil : 20) && feed.followsEnd(on: world.screen) == pastTheEnd)
        await world.pass(seconds: 60)
        #expect(world.seqs().contains(pastTheEnd ? 200 : 20))
    }

    /// Refusals, returns, failures, reconnects and new messages in any order: the rows of a reader who is up stay,
    /// and so does their place.
    @Test(arguments: 0..<100) func anyOrderLeavesTheReaderInTheHistory(seed: Int) async {
        var random = SeededRandom(mixing: UInt64(seed) &+ 7_000)
        let world = await RecoveryWorld(200)
        await world.store.connect()
        let feed = await up(world)
        let other = MessageFeed.ReadingScreen(window: UUID())
        if seed % 3 == 0 {
            await feed.beginVisit(unread: nil, on: other)
            feed.noteVisible(seq: 200, on: other)
        }
        var (tasks, steps, onScreen): ([Task<Void, Never>], [Int], Bool) = ([], [], true)
        /// What the screen does when the channel closes and opens.
        func draw() {
            if feed.isClosed, onScreen {
                rowsGo(feed, from: world.screen)
                onScreen = false
            } else if !feed.isClosed, !onScreen {
                let place = feed.takeHeldPlace(on: world.screen)
                #expect(place == 120, "seed \(seed): \(steps)")
                for seq in Int64(120)...130 { feed.noteVisible(seq: seq, on: world.screen) }
                onScreen = true
            }
        }
        for _ in 0..<30 {
            let step = Int.random(in: 0..<13, using: &random)
            steps.append(step)
            switch step {
            case 0: await world.server.post(Int.random(in: 1...120, using: &random))
            case 1, 2:
                let seq = await world.server.post()
                tasks.append(Task { await world.arrive(seq) })
            case 3, 4: await world.server.set(readable: false)
            case 5, 6: await world.server.set(readable: true)
            case 7: await world.directory.load(workspace: "team")
            case 8:
                let faults: [Fault] = [.unavailable, .offline, .limited, .missing, .forbidden]
                await world.server.fail(
                    ["/messages", "afterSeq"].randomElement(using: &random)!, faults.randomElement(using: &random)!,
                    times: Int.random(in: 1...3, using: &random))
            case 9: _ = await world.server.hold(["/messages", "afterSeq"].randomElement(using: &random)!)
            case 10: await world.server.release()
            case 11:
                world.store.apply(.reconnecting)
                world.directory.noteDisconnected()
                tasks.append(Task { [store = world.store] in await store.connect() })
            default: tasks.append(Task { [feed] in await feed.catchUp() })
            }
            await world.pass(seconds: Int.random(in: 0...5, using: &random))
            #expect(feed.isClosed == (world.inside == []), "seed \(seed): \(steps)")
            draw()
            #expect(feed.messages.contains { $0.seq == 120 }, "seed \(seed): \(steps)")
            #expect(!feed.followsEnd(on: world.screen), "seed \(seed): \(steps)")
        }
        await world.server.heal()
        await world.server.release()
        await world.server.set(readable: true)
        for task in tasks { await task.value }
        #expect(await world.pass(upTo: 200) { !feed.isClosed }, "seed \(seed): \(steps)")
        draw()
        #expect(feed.messages.contains { $0.seq == 120 }, "seed \(seed): \(steps)")
        // Only this tells of messages whose events were lost.
        await world.store.connect()
        await world.pass(seconds: 5)
        #expect(feed.messages.contains { $0.seq == 120 }, "seed \(seed): \(steps)")
        // Back at the last row, wherever that is.
        let newest = await world.server.newest
        #expect(
            await world.pass(upTo: 600) {
                if let last = feed.messages.last?.seq { feed.noteVisible(seq: last, on: world.screen) }
                return world.seqs().last == newest && !feed.hasNewer
            }, "\(feed.hasNewer) \(feed.messages.last?.seq ?? 0) of \(newest), failed \(feed.newerFailed), \(feed.newBelowCount) seed \(seed): \(steps)")
    }

    /// The row a press led to is not announced over the closed screen.
    @Test func aLandingIsNoNewsInAClosedChannel() async throws {
        let world = await RecoveryWorld(5)
        let feed = await world.open()
        feed.updateReadState(ChannelUnread(lastReadSeq: 5, unreadCount: 0, mentionCount: 0))
        await world.arrive(world.server.post())
        guard case .shown(let landing) = await feed.goToFirstUnread() else {
            Issue.record("not shown")
            return
        }
        #expect(feed.isCurrent(landing))
        await world.server.set(readable: false)
        feed.noteRefused()
        #expect(!feed.isCurrent(landing))
    }

    // MARK: the replies of a thread

    private func thread(_ world: RecoveryWorld) async -> ThreadStore {
        await world.server.reply(170)
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        let thread = world.feed.threads[messageID(1)]!
        for count in [50, 100, 150] {
            if count > 50 { thread.loadMore() }
            #expect(await until { thread.replies.count == count })
        }
        return thread
    }

    /// What was loaded is read again: nothing of before the refusal shows, however far the reader had paged.
    @Test func theRepliesAreReadAgainAfterTheReturn() async {
        let world = await RecoveryWorld()
        await world.open()
        let thread = await thread(world)
        await close(world)
        await world.server.editReply(120)
        #expect(thread.root == nil && thread.replies.isEmpty && !thread.hasMore)
        await open(world)
        #expect(await until { thread.root != nil })
        await world.pass(seconds: 5)
        #expect(thread.replies.count == 50 && thread.hasMore)
        for count in [100, 150] {
            thread.loadMore()
            #expect(await until { thread.replies.count == count })
        }
        #expect(thread.replies[119].message.body == "r2")
    }

    /// The thread's own message was gone already when the channel closes: that is news all the same, once.
    @Test func aClosedChannelIsNewsInALostThreadToo() async {
        let world = await RecoveryWorld()
        await world.open()
        await world.server.fail("/replies", Fault(status: 404, code: "message.not_found"), times: 1)
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        let thread = world.feed.threads[messageID(1)]!
        #expect(await until { thread.failure == .notAvailable })
        #expect(thread.notice == .notAvailable)
        await close(world)
        #expect(thread.failure == .notAvailable && thread.notice == .channelClosed)
        await world.feed.loadLatest()
        #expect(thread.notice == .channelClosed)
        let answer = await world.server.hold("/replies")
        await open(world)
        #expect(thread.notice == nil)
        await world.server.fail("/replies", .unavailable)
        await answer.release.raise()
        #expect(await until { thread.root != nil })
        #expect(thread.notice == nil)
    }

    // MARK: lists against later refusals

    /// Only a list asked for after the refusal was heard names the channel, and one is asked for.
    @Test(arguments: ["before", "after", "older"]) func aListAskedForAfterTheRefusedRequest(answered: String) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        let list = answered == "before" ? nil : await world.server.hold("/BE/channels")
        var loading: Task<Bool, Never>?
        if answered == "older" {
            loading = Task { await world.directory.load(workspace: "team") }
            #expect(await until { await list!.reached.raised == 1 })
        }
        await world.server.set(readable: false)
        let page = await world.server.hold("/messages")
        let refused = Task { await feed.loadLatest() }
        #expect(await until { await page.reached.raised == 1 })
        if answered == "after" {
            loading = Task { await world.directory.load(workspace: "team") }
            #expect(await until { await list!.reached.raised == 1 })
        }
        if answered == "before" { await world.directory.load(workspace: "team") }
        // What the feed and its pins ask then would be a further refusal: it does not come through.
        await world.server.fail("/messages?", .unavailable)
        for part in ["/pins", "/saved-messages", "/channels/\(channel)$"] { await world.server.fail(part, .unavailable) }
        await page.release.raise()
        _ = await refused.value
        await list?.release.raise()
        _ = await loading?.value
        #expect(feed.isClosed && world.inside == [])
        #expect(world.directory.hidesName(channel))
        #expect(await world.pass(upTo: 5) { !world.directory.hidesName(channel) })
        #expect(feed.isClosed && world.inside == [])
    }

    /// Loaded entries are gone, but older ones or a retry are still offered: not "nothing saved".
    @Test func anEmptySavedPageIsNotAllThereIs() async throws {
        for (more, note) in [(true, nil), (false, ChannelDirectory.SavedNote.nothingSaved)] {
            let world = await RecoveryWorld()
            await world.server.save(more: more, empty: true)
            let list = try #require(world.directory.savedMessages())
            await list.load()
            #expect(world.directory.shown(list) == [] && world.directory.savedNote(list) == note)
            await world.server.fail("/saved-messages", .unavailable)
            await list.load()
            #expect(list.loadFailure != nil && world.directory.savedNote(list) == nil)
        }
    }

    /// Only a list asked for after the newest refusal was heard shows the name. When a list that was asked for after the
    /// refused request had shown it, one more is asked for.
    @Test func aLaterRefusalTakesTheNameAwayAgain() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.fail("/messages?", .unavailable)
        await close(world)
        let old = SavedOrder.next()
        await world.directory.load(workspace: "team")
        #expect(!world.directory.hidesName(channel) && feed.isClosed)
        // Asked before the list.
        feed.noteRefused(askedAt: old)
        #expect(world.directory.hidesName(channel) && world.shown == [])
        #expect(await world.pass(upTo: 10) { !world.directory.hidesName(channel) })
        let list = await world.server.hold("/BE/channels")
        let loading = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await list.reached.raised == 1 })
        feed.noteRefused(askedAt: SavedOrder.next())
        #expect(world.directory.hidesName(channel) && world.shown == [])
        // Neither does a list from before it give it back.
        await list.release.raise()
        _ = await loading.value
        #expect(world.directory.hidesName(channel))
        await world.directory.load(workspace: "team")
        #expect(!world.directory.hidesName(channel))
    }

    /// A mark, a page and a thread, asked for in this order. The mark closes the channel, and the thread is gone from
    /// the screen by the time it is refused too: its refusal still counts, and the page from before it opens nothing.
    /// The same for a reaction, the pins and the stored copy of a message.
    @Test(arguments: ["thread", "closed thread", "reaction", "pins", "press", "copy"]) func aRefusalOfWhatHasGoneStillCounts(what: String) async throws {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await feed.pins.idle()
        let part = switch what {
        case "thread", "closed thread": "/replies"
        case "reaction": "/reactions"
        case "pins": "/pins"
        case "press": "/pin"
        default: "/messages?afterSeq=2&limit=1"
        }
        // The first refusal, a page let in, the later refusal.
        let first = SavedOrder.next()
        await world.server.set(readable: false)
        let late = await world.server.hold(part)
        switch what {
        case "thread", "closed thread": world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        case "reaction": feed.reactions.toggle("👍", on: messageID(1))
        case "pins": feed.pins.refetch()
        case "press": Task { await feed.pins.pin(messageID: messageID(1), in: world.screen.window) }
        default: Task { _ = try? await feed.storedCopy(id: messageID(3), seq: 3) }
        }
        #expect(await until { await late.reached.raised == 1 })
        if what == "press" {
            // A newer list has told the pins enough.
            await world.server.set(readable: true)
            feed.pins.refetch()
            await feed.pins.idle()
        }
        // What the feed asks for then gets no answer.
        await world.server.fail("/messages?", .unavailable)
        await world.server.fail("/pins", .unavailable)
        feed.noteRefused(askedAt: first)
        // The check of its own has failed by then.
        await quiet()
        await world.server.set(readable: true)
        let page = await world.server.hold("/messages")
        let loading = Task { await feed.loadLatest() }
        #expect(await until { await page.reached.raised == 1 })
        await world.directory.load(workspace: "team")
        #expect(!world.directory.hidesName(channel))
        // Closing it cancels its request, so the answer can come from here on.
        if what == "closed thread" {
            world.directory.showThread(nil, in: world.screen.window)
            #expect(feed.threads.isEmpty)
        }
        await late.release.raise()
        await quiet()
        #expect(world.directory.hidesName(channel))
        await page.release.raise()
        _ = await loading.value
        #expect(feed.isClosed && world.shown == [])
        await open(world)
    }

    /// "Not found" about the message alone is no news of the channel: the page opens it.
    @Test(arguments: ["thread", "reaction", "copy"]) func aMissingMessageThatHasGoneClosesNothing(what: String) async throws {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await feed.pins.idle()
        let part = ["thread": "/replies", "reaction": "/reactions"][what] ?? "/messages?afterSeq=2&limit=1"
        await world.server.fail(part, Fault(status: 404, code: "message.not_found"), times: 1)
        let late = await world.server.hold(part)
        switch what {
        case "thread": world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        case "reaction": feed.reactions.toggle("👍", on: messageID(1))
        default: Task { _ = try? await feed.storedCopy(id: messageID(3), seq: 3) }
        }
        #expect(await until { await late.reached.raised == 1 })
        await world.server.fail("/messages?", .unavailable)
        await world.server.fail("/pins", .unavailable)
        feed.noteRefused()
        let page = await world.server.hold("/messages")
        let loading = Task { await feed.loadLatest() }
        #expect(await until { await page.reached.raised == 1 })
        await late.release.raise()
        await quiet()
        await page.release.raise()
        _ = await loading.value
        #expect(!feed.isClosed)
    }

    /// A refusal of the account, to a press on the pins: the page from before it opens the channel all the same.
    @Test func aPressRefusedToTheAccountKeepsNothingClosed() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await feed.pins.idle()
        await world.server.fail("/pin", Fault(status: 403, code: "auth.email_not_verified"), times: 1)
        let late = await world.server.hold("/pin")
        let press = Task { await feed.pins.pin(messageID: messageID(1), in: world.screen.window) }
        #expect(await until { await late.reached.raised == 1 })
        await world.server.fail("/messages?", .unavailable)
        await world.server.fail("/pins", .unavailable)
        feed.noteRefused()
        // The check of its own has failed by then.
        await quiet()
        let page = await world.server.hold("/messages")
        let loading = Task { await feed.loadLatest() }
        #expect(await until { await page.reached.raised == 1 })
        await feed.pins.idle()
        let lists = await world.server.asked.count { $0.hasSuffix("/pins") }
        await late.release.raise()
        await press.value
        #expect(feed.pins.takeNotices(in: world.screen.window).count == 1)
        #expect(await world.server.asked.count { $0.hasSuffix("/pins") } == lists)
        #expect(feed.isClosed)
        await page.release.raise()
        _ = await loading.value
        #expect(!feed.isClosed)
        #expect(await until { await world.server.asked.count { $0.hasSuffix("/pins") } == lists + 1 })
    }

    /// The copy of one message is a read of the channel too: it opens a closed one.
    @Test(arguments: [false, true]) func aStoredCopyLetsTheReaderIn(closed: Bool) async throws {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.set(readable: false)
        let page = await world.server.hold("/messages")
        let loading = Task { await feed.loadLatest() }
        #expect(await until { await page.reached.raised == 1 })
        await world.server.set(readable: true)
        // The feed's own check gets no answer.
        await world.server.fail("/messages?afterSeq=0", .unavailable)
        if closed { feed.noteRefused(askedAt: SavedOrder.next()) }
        #expect(feed.isClosed == closed)
        #expect(try await feed.storedCopy(id: messageID(3), seq: 3)?.seq == 3)
        #expect(!feed.isClosed)
        await page.release.raise()
        _ = await loading.value
        // The refusal of before is heard now, so only the next read opens it.
        #expect(feed.isClosed)
        _ = try await feed.storedCopy(id: messageID(3), seq: 3)
        #expect(!feed.isClosed && world.seqs() == [1, 2, 3])
    }

    /// Also when a page asked for after it was let in, and until the next one.
    @Test func anOlderRefusalOfAThreadThatHasGoneClosesTheChannel() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.set(readable: false)
        let late = await world.server.hold("/replies")
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
        #expect(await until { await late.reached.raised == 1 })
        await close(world)
        await open(world)
        let check = await world.server.hold("/messages?")
        await late.release.raise()
        #expect(await eventually { await feed.isClosed })
        await check.release.raise()
        #expect(await world.pass(upTo: 5) { !feed.isClosed && world.seqs() == [1, 2, 3] })
    }

    /// So does one of a press on the pins, also from before a reconnect. An open channel closes with it.
    @Test func aRefusalOfThePinsKeepsAClosedChannelClosed() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.fail("/messages?", .unavailable)
        await world.server.fail("/pins", .unavailable)
        await close(world)
        await world.server.heal()
        await world.server.set(readable: true)
        await world.server.fail("/messages?", .unavailable)
        let late = await world.server.hold("/pins/")
        await world.server.fail("/pins/", .missing, times: 1)
        let press = Task { await feed.pins.pin(messageID: messageID(1), in: world.screen.window) }
        #expect(await until { await late.reached.raised == 1 })
        let page = SavedOrder.next()
        feed.noteReconnected()
        await late.release.raise()
        await press.value
        feed.noteGranted(askedAt: page)
        #expect(feed.isClosed)
        feed.noteGranted(askedAt: SavedOrder.next())
        #expect(!feed.isClosed)
        await world.server.fail("/pins", .missing, times: 1)
        feed.pins.refetch()
        await feed.pins.idle()
        #expect(feed.isClosed && world.directory.hidesName(channel))
    }

    /// The channels of a project are asked for after the projects: a refusal from between the two is older news.
    @Test func aListAskedForLateInTheLoadNamesTheChannel() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.fail("/messages?", .unavailable)
        await world.server.fail("/pins", .unavailable)
        let projects = await world.server.hold("/projects")
        let loading = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await projects.reached.raised == 1 })
        feed.noteRefused(askedAt: SavedOrder.next())
        #expect(world.directory.hidesName(channel))
        await projects.release.raise()
        _ = await loading.value
        #expect(!world.directory.hidesName(channel) && feed.isClosed)
    }

    /// Neither a page nor a list from before the refusal was heard takes it back, whatever the order of asking.
    @Test func nothingFromBeforeARefusalWasHeardTakesItBack() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.server.fail("/messages?", .unavailable)
        await world.server.fail("/pins", .unavailable)
        let (first, page, late) = (SavedOrder.next(), SavedOrder.next(), SavedOrder.next())
        await world.directory.load(workspace: "team")
        feed.noteRefused(askedAt: first)
        #expect(world.directory.hidesName(channel) && feed.isClosed)
        feed.noteGranted(askedAt: page)
        #expect(feed.isClosed && world.directory.hidesName(channel))
        feed.noteGranted(askedAt: SavedOrder.next())
        #expect(!feed.isClosed && !world.directory.hidesName(channel))
        feed.noteRefused(askedAt: late)
        #expect(feed.isClosed && world.directory.hidesName(channel))
    }

    /// Off screen nothing reads by itself. A list leads to a read, which is answered before the access was lost and
    /// lands after one more refusal. So does the read after it, and a third one follows. A pause of the server is waited for, not skipped.
    @Test(arguments: [false, true], [false, true])
    func anIdleChannelComesBackAfterALateRefusal(limited: Bool, olderThanTheList: Bool) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await feed.pins.idle()
        leave(world)
        let old = SavedOrder.next()
        if limited {
            await world.server.fail("/messages", .limited, times: 1)
            _ = await feed.loadLatest()
        }
        feed.noteRefused()
        #expect(feed.isClosed && world.shown == [])
        let read = await world.server.hold("/messages?")
        await world.directory.load(workspace: "team")
        if limited {
            await world.pass(seconds: 30)
            #expect(await read.reached.raised == 0)
            await world.pass(seconds: 15)
        }
        #expect(await until { await read.reached.raised == 1 })
        let second = await world.server.hold("/messages?")
        feed.noteRefused(askedAt: olderThanTheList ? old : SavedOrder.next())
        await read.release.raise()
        #expect(await until { await second.reached.raised == 1 })
        feed.noteRefused(askedAt: olderThanTheList ? old : SavedOrder.next())
        await second.release.raise()
        #expect(await world.pass(upTo: 90) { !feed.isClosed && !world.directory.hidesName(channel) })
    }

    /// One window at the end, one up: the reconnect keeps the rows, so the feed is not at its end yet.
    @Test func aCatchUpThatKeepsTheRowsIsNotThereYet() async {
        let world = await RecoveryWorld(200)
        let other = MessageFeed.ReadingScreen(window: UUID())
        let feed = await up(world)
        await feed.beginVisit(unread: nil, on: other)
        feed.noteVisible(seq: 200, on: other)
        #expect(await feed.catchUp())
        await world.server.post(500)
        #expect(await !feed.catchUp())
        #expect(world.seqs() == Array(101...200) && feed.hasNewer)
        #expect(await world.pass(upTo: 130) { !feed.hasNewer })
        #expect(await feed.catchUp())
    }

    /// "Saved" says so when all it has is in hidden channels, and goes on offering what is older.
    @Test(arguments: [false, true]) func savedMessagesOfAHiddenChannel(more: Bool) async throws {
        let world = await RecoveryWorld()
        await world.server.save(more: more)
        let list = try #require(world.directory.savedMessages())
        #expect(world.directory.shown(list) == nil && world.directory.savedNote(list) == nil)
        await list.load()
        await world.open()
        #expect(world.directory.shown(list)?.count == 1 && world.directory.savedNote(list) == nil)
        await world.server.fail("/BE/channels", .unavailable)
        await close(world)
        #expect(world.directory.shown(list) == [] && world.directory.savedNote(list) == .allHidden)
        #expect(list.hasMore == more)
        // The next look at the feed would be refused again, after the list.
        await world.server.heal()
        await world.server.set(readable: true)
        await world.directory.load(workspace: "team")
        #expect(world.directory.shown(list)?.count == 1 && world.directory.savedNote(list) == nil)
    }

    /// A refusal of any request of the feed hides the marks, and its return reads them again. A removal takes them away.
    @Test func theSavedMarksFollowTheChannel() async throws {
        let world = await RecoveryWorld()
        await world.server.save(more: false)
        let saved = await world.open().saved
        try await savedEventually { saved.isSaved(messageID(2)) }
        let list = try #require(world.directory.savedMessages())
        await list.load()
        // The list, asked for since, has the row again; its channel is still closed.
        let page = await world.server.hold("/api/workspaces/team/saved-messages")
        await close(world)
        #expect(saved.mark(of: messageID(2)) == nil && list.items == [] && world.directory.savedNote(list) == .allHidden)
        try await savedEventually { await page.reached.raised == 1 }
        await page.release.raise()
        try await savedEventually { list.items?.count == 1 && list.refused.isEmpty }
        #expect(saved.mark(of: messageID(3)) == nil)
        await open(world)
        try await savedEventually { saved.isSaved(messageID(2)) }

        await world.server.set(readable: false, listed: false)
        await world.removed()
        #expect(saved.mark(of: messageID(2)) == nil && list.items == [])
    }

    /// The marks alone are refused: the channel closes until the feed's own read.
    @Test func aRefusalOfTheSavedMarksClosesUntilTheNextPage() async throws {
        let world = await RecoveryWorld()
        await world.server.save(more: false)
        let feed = await world.open()
        try await savedEventually { feed.saved.isSaved(messageID(2)) }
        let closings = feed.closings
        await world.server.fail("\(channel)/saved-messages", .missing, times: 1)
        feed.saved.refetch()
        try await savedEventually { feed.closings == closings + 1 }
        try await savedEventually { feed.saved.isSaved(messageID(2)) }
        #expect(!feed.isClosed)
    }

    /// A request of the feed is refused after a later page was let in. The rows and the marks go until the next page.
    @Test func aLateRefusalOfTheFeedIsCheckedByTheMarks() async throws {
        let world = await RecoveryWorld()
        await world.server.save(more: false)
        let feed = await world.open()
        try await savedEventually { feed.saved.isSaved(messageID(2)) }
        let old = SavedOrder.next()
        await feed.loadLatest()
        feed.noteRefused(askedAt: old)
        #expect(feed.saved.mark(of: messageID(2)) == nil && feed.isClosed)
        try await savedEventually { feed.saved.isSaved(messageID(2)) && !feed.isClosed }
    }

    /// The first "Saved" list lacks a message that the feed marks: the marks are read again.
    @Test func theFirstSavedListChecksTheMarksOfTheFeed() async throws {
        let world = await RecoveryWorld()
        await world.server.save(more: false, empty: true)
        let feed = await world.open()
        try await savedEventually { feed.saved.isSaved(messageID(2)) }
        func asked() async -> Int { await world.server.asked.count { $0.hasSuffix("\(channel)/saved-messages") } }
        let before = await asked()
        await world.directory.savedMessages()?.load()
        try await savedEventually { await asked() == before + 1 }
    }

    /// A save is answered after ids that were asked for later and lack it. The reader has left by then: the ids are read
    /// all the same, or the mark would stay unknown.
    @Test func aDoubtfulPressIsLookedUpOffScreenToo() async throws {
        let world = await RecoveryWorld()
        await world.server.save(more: false)
        let feed = await world.open()
        try await savedEventually { feed.saved.isSaved(messageID(2)) }
        let answer = await world.server.hold("\(messageID(3))/saved")
        let press = Task { try await feed.saved.setSaved(true, messageID: messageID(3)) }
        try await savedEventually { await answer.reached.raised == 1 }
        await feed.saved.load()
        feed.endVisit(leaving: true, on: world.screen)
        await answer.release.raise()
        try await press.value
        #expect(feed.saved.mark(of: messageID(3)) == false)
    }

    /// Off screen the marks are not read again before the feed is back, and a pause of the server is for all of one
    /// sign-in: the marks and the list.
    @Test func savedMarksWaitForTheScreenAndForTheServer() async throws {
        let world = await RecoveryWorld()
        await world.server.save(more: false)
        let feed = await world.open()
        let list = try #require(world.directory.savedMessages())
        await list.load()
        try await savedEventually { feed.saved.isSaved(messageID(2)) }
        func asked() async -> Int { await world.server.asked.count { $0.hasSuffix("\(channel)/saved-messages") } }
        func lists() async -> Int { await world.server.asked.count { $0.contains("team/saved-messages") } }
        feed.endVisit(leaving: false, on: world.screen)
        var before = await asked()
        try await feed.saved.setSaved(true, messageID: messageID(3))
        await quiet(rounds: 4)
        #expect(await asked() == before)
        // An answer that is lost off screen is asked for all the same.
        await world.server.fail("/saved$", .unavailable, times: 1)
        try? await feed.saved.setSaved(true, messageID: messageID(3))
        #expect(await asked() == before + 1)
        try await feed.saved.setSaved(true, messageID: messageID(3))
        #expect(await feed.returnToVisit(unread: nil, on: world.screen))
        try await savedEventually { await asked() == before + 2 }

        await quiet(rounds: 4)
        await world.server.fail("\(channel)/saved-messages", .limited, times: 1)
        feed.saved.refetch()
        try await savedEventually { feed.saved.loadFailure != nil }
        before = await lists()
        list.refetch()
        await quiet(rounds: 4)
        #expect(await lists() == before)
        // The pause goes with the sign-in.
        world.directory.reset()
        await world.directory.load(workspace: "team")
        await world.open()
        try await savedEventually { world.feed.saved.isSaved(messageID(2)) }
    }

    /// "Try again" after a removal: only the lists know that the reader is in again.
    @Test func tryingAgainReadsTheListsFirst() async {
        let world = await RecoveryWorld()
        await world.open()
        await world.server.set(readable: false, listed: false)
        await world.removed()
        let feed = await world.open()
        #expect(feed.isClosed && world.directory.hidesName(channel))
        await world.server.set(readable: true, listed: true)
        await world.directory.retryClosed(feed)
        #expect(!world.directory.hidesName(channel))
        #expect(await world.pass(upTo: 5) { !world.feed.isClosed })
    }

    // MARK: downloads and uploads

    /// A download belongs to the opening that began it, also when the channel is open again by its end.
    @Test func aFileOfAnEarlierOpeningIsNotShown() async throws {
        let world = await RecoveryWorld()
        let feed = await world.open()
        let opening = try #require(ChannelBound("report", over: feed))
        #expect(opening.with(1)?.shown == 1)
        await close(world)
        #expect(opening.with(1) == nil)
        await open(world)
        #expect(opening.with(1) == nil && opening.shown == nil)
    }

    /// Asked for while the channel was closed, refused after it came back: another try, until they are used up. Another
    /// failure waits for the reader, as always.
    @Test(arguments: [Fault.missing, .unavailable])
    fileprivate func anUploadRefusedAfterTheReturnGetsAnotherTry(fault: Fault) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await close(world)
        await world.server.fail("/upload-url", fault)
        let asking = await world.server.hold("/upload-url")
        #expect(feed.uploads.attach([.bytes("photo.txt")]))
        #expect(await until { await asking.reached.raised == 1 })
        await open(world)
        @Sendable func asked() async -> Int { await world.server.asked.count { $0.contains("/upload-url") } }
        #expect(await asked() == 1)
        // `open` has healed it.
        await world.server.fail("/upload-url", fault)
        await asking.release.raise()
        #expect(await until { feed.uploads.items.first?.state.failure?.reason == (fault == .missing ? .forbidden : .failed) })
        await quiet()
        #expect(await asked() == (fault == .missing ? 3 : 1))
    }
}

/// Everything that asks the server about one channel (UL-1076). A refusal of the channel counts the same, whoever asked.
private enum Asker: String, CaseIterable, Sendable {
    case page, mark, pins, pin, marks, save, members, right, edit, deletion, reaction, thread, reply, replyEdit, send, upload
    case about, original, viewer

    /// What only its request has.
    var part: String {
        switch self {
        case .page, .send: "/channels/\(channel)/messages$"
        case .mark: "/read$"
        case .pins: "/pins$"
        case .pin: "/pins/"
        case .marks: "/channels/\(channel)/saved-messages$"
        case .save: "/saved$"
        case .members, .about: "/channels/\(channel)/members$"
        case .right: "/team/channels/\(channel)$"
        case .edit, .deletion: "/messages/\(messageID(1))$"
        case .reaction: "/reactions/"
        case .thread, .reply: "/replies"
        case .replyEdit: "/replies/\(messageID(9))$"
        case .upload: "/upload-url$"
        case .original: "aroundMessageId"
        case .viewer: "aroundSeq"
        }
    }

    /// Its request goes with the first page.
    var asksAtOpening: Bool { self == .members }

    @MainActor func ask(_ world: RecoveryWorld, _ feed: MessageFeed) {
        let (screen, directory) = (world.screen, world.directory)
        switch self {
        case .page: Task { await feed.loadLatest() }
        case .mark: Task { try? await feed.postReadMark(3) }
        case .pins: feed.pins.refetch()
        case .pin: Task { await feed.pins.pin(messageID: messageID(1), in: screen.window) }
        case .marks: feed.saved.refetch()
        case .save: Task { try? await feed.saved.setSaved(true, messageID: messageID(3)) }
        case .members: break
        case .right: feed.changes.refreshModeration()
        case .edit: Task { _ = try? await feed.update(messageID(1), body: "new", version: 1) }
        case .deletion: Task { _ = try? await feed.delete(messageID(1)) }
        case .reaction: feed.reactions.toggle("🎉", on: messageID(1))
        case .thread: directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: screen.window)
        case .reply, .replyEdit:
            guard let composer = feed.threadComposers[messageID(1)] else {
                Issue.record("no thread")
                return
            }
            if self == .replyEdit {
                Task { _ = try? await composer.update(messageID(9), body: "new", version: 1) }
            } else {
                composer.draft = "a reply"
                _ = composer.send()
            }
        case .send: _ = feed.send("hello")
        case .upload: feed.uploads.attach([.bytes("a.txt")])
        case .about:
            let about = ChannelAbout(directory: directory, channelID: channel, site: URL(string: "http://localhost")!)
            Task { await about?.load() }
        case .original:
            let original = ForwardedOriginal(messageID: messageID(2), channelID: channel, body: "", createdAt: .now)
            Task { await directory.openOriginal(original, navigation: AppNavigation()) }
        case .viewer:
            let store = AttachmentStore(
                client: client(world.server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
                accountID: ada, cacheRoot: FileManager.default.temporaryDirectory.appending(path: UUID().uuidString))
            let image = FeedAttachment(fileId: "one", name: "a.png", mime: "image/png", size: 5, status: .ready)
            let message = FeedMessage(
                id: messageID(2), clientMsgId: "key-2", seq: 2, authorId: grace, body: "", createdAt: .now,
                attachments: [image])
            store.openImage(image, of: message, in: feed)
            Task { await store.checkViewer { directory.noteRefused($0, askedAt: $1) } }
        }
    }
}

@MainActor
struct RefusedAskerTests {
    /// A channel on screen with one request on its way, which is refused.
    private func ask(_ asker: Asker, _ world: RecoveryWorld) async -> Flag {
        func arm() async -> (reached: Flag, release: Flag) {
            await world.server.fail(asker.part, .missing, times: 1)
            return await world.server.hold(asker.part, evenCancelled: true)
        }
        var held = asker.asksAtOpening ? await arm() : nil
        let feed = world.feed
        // The opening waits for the names too.
        if asker.asksAtOpening { Task { await world.open() } } else { await world.open() }
        await world.pass(seconds: 3)
        if [.reply, .replyEdit].contains(asker) {
            world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: world.screen.window)
            await world.pass(seconds: 3)
        }
        if held == nil { held = await arm() }
        asker.ask(world, feed)
        #expect(await until { await held!.reached.raised == 1 })
        return held!.release
    }

    /// The channel closes at once and stays closed for as long as its own page does not come.
    @Test(arguments: Asker.allCases, [Fault.unavailable, .offline, .limited])
    fileprivate func theChannelClosesWhoeverAsked(asker: Asker, fault: Fault) async {
        let world = await RecoveryWorld()
        let release = await ask(asker, world)
        let feed = world.feed
        feed.draft = "typed"
        #expect(!feed.isClosed && feed.pins.pins != nil)
        for part in ["/messages", "/BE/channels", "/saved-messages"] { await world.server.fail(part, fault) }
        await release.raise()
        #expect(await until { feed.isClosed })
        #expect(world.shown == [] && feed.pins.pins == nil && feed.saved.mark(of: messageID(2)) == nil)
        for _ in 0..<45 {
            await world.pass(seconds: 1)
            #expect(feed.isClosed && world.inside == [])
        }
        await world.server.heal()
        #expect(await world.pass(upTo: 130) { !feed.isClosed && feed.pins.pins != nil && feed.saved.mark(of: messageID(2)) != nil })
        #expect(feed.draft == "typed" && world.directory.title(for: channel) != nil)
    }

    /// Off screen too. A list that names it leads to one read.
    @Test(arguments: [Asker.pins, .pin, .marks, .save, .right, .send])
    fileprivate func anIdleChannelClosesAndComesBack(asker: Asker) async {
        let world = await RecoveryWorld()
        let release = await ask(asker, world)
        let feed = world.feed
        feed.readingEnded(on: world.screen)
        feed.endVisit(on: world.screen)
        let page = await world.server.hold("/messages")
        await release.raise()
        #expect(await until { feed.isClosed })
        #expect(world.inside == [])
        await page.release.raise()
        #expect(await world.pass(upTo: 130) { !feed.isClosed && !world.directory.hidesName(channel) })
    }

    /// The reader was removed and is back: another feed, which the old one tells although nobody holds that any more.
    @Test(arguments: Asker.allCases)
    fileprivate func aLateRefusalClosesTheNextFeed(asker: Asker) async {
        let world = await RecoveryWorld()
        let release = await ask(asker, world)
        // Not by its address, which the next one may get.
        let isOld = { [weak old = world.feed] in $0 === old }
        await world.removed()
        await world.directory.load(workspace: "team")
        let feed = await world.open()
        #expect(!isOld(feed))
        await world.pass(seconds: 3)
        #expect(!feed.isClosed && feed.closings == 0)
        await world.server.fail("/messages", .unavailable)
        await release.raise()
        #expect(await until { feed.isClosed })
        #expect(world.inside == [])
        await world.server.heal()
        #expect(await world.pass(upTo: 130) { !feed.isClosed })
    }

    /// The same after another workspace, whose return makes new stores of the saved marks too.
    @Test(arguments: [Asker.page, .pins, .marks, .save, .thread, .upload, .right, .reaction])
    fileprivate func aRefusalOfAWorkspaceThatWasLeftCounts(asker: Asker) async {
        let world = await RecoveryWorld()
        let release = await ask(asker, world)
        await world.directory.load(workspace: "other")
        await world.directory.load(workspace: "team")
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail("/messages", .unavailable)
        await release.raise()
        #expect(await until { feed.isClosed })
    }

    /// Nobody holds the old feed any more when the answer comes, not even the request itself.
    @Test(arguments: [Asker.upload, .thread]) fileprivate func aRefusalAfterItsFeedWasReleasedCounts(asker: Asker) async {
        let world = await RecoveryWorld()
        let release = await ask(asker, world)
        weak var old: MessageFeed?
        old = world.feed
        await world.directory.load(workspace: "other")
        // The thread's request keeps its feed until the answer, the upload has a way of its own.
        if asker == .upload { #expect(await until { old == nil }) } else { await quiet() }
        await world.directory.load(workspace: "team")
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail("/messages", .unavailable)
        #expect(feed.closings == 0 && old !== feed)
        await release.raise()
        #expect(await until { feed.isClosed })
        #expect(await until { old == nil })
    }

    /// A feed that ends sends the read mark it still owes.
    @Test func theLastReadMarkClosesTheNextFeed() async {
        let world = await RecoveryWorld()
        let old = await world.open()
        await world.pass(seconds: 3)
        await world.server.post()
        await world.arrive(4)
        old.noteVisible(seq: 4, on: world.screen)
        await world.server.fail("/read$", .unavailable, times: 1)
        let asked = await world.server.asked.count { $0.hasSuffix("/read") }
        #expect(await world.pass(upTo: 10) { await world.server.asked.count { $0.hasSuffix("/read") } > asked })
        await world.server.fail("/read$", .missing, times: 1)
        let mark = await world.server.hold("/read$")
        await world.directory.load(workspace: "other")
        #expect(await until { await mark.reached.raised == 1 })
        await world.directory.load(workspace: "team")
        let feed = await world.open()
        await world.pass(seconds: 3)
        #expect(feed !== old && !feed.isClosed)
        await world.server.fail("/messages", .unavailable)
        await mark.release.raise()
        #expect(await until { feed.isClosed })
    }

    @Test func aRefusalOfAnEarlierSignInCountsForNothing() async {
        let world = await RecoveryWorld()
        let old = await world.open()
        world.tokens.save(SessionTokens(accessToken: "a2", refreshToken: "r2"))
        world.directory.reset()
        await world.directory.load(workspace: "team")
        let feed = await world.open()
        #expect(feed !== old)
        old.noteRefused()
        #expect(!feed.isClosed && !world.directory.isClosed(channel))
    }

    /// The channel was removed, and no feed has it yet: the saved marks are kept by themselves.
    @Test func withoutAFeedTheMarksHearIt() async throws {
        let world = await RecoveryWorld()
        await world.server.save(more: false)
        let old = await world.open()
        #expect(await until { old.saved.isSaved(messageID(2)) })
        await world.removed()
        await world.directory.load(workspace: "team")
        old.saved.refetch()
        #expect(await until { old.saved.isSaved(messageID(2)) })
        await world.server.fail("/saved-messages", .unavailable)
        old.noteRefused()
        #expect(old.saved.mark(of: messageID(2)) == nil)
    }

    /// The limit of the tries is for asking: a refusal after it closes the channel like the first one.
    @Test(arguments: [Asker.pins, .pin, .marks, .save]) fileprivate func aRefusalAfterTheTriesClosesToo(asker: Asker) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        for part in ["/pins$", "/\(channel)/saved-messages$"] { await world.server.fail(part, .missing) }
        feed.refetchLists()
        for _ in 0..<200 {
            await world.pass(seconds: 1)
            #expect(await until { await world.server.out == 0 })
        }
        #expect(!feed.isClosed && feed.pins.pins == nil)
        await world.server.fail("/messages", .unavailable)
        await world.server.fail(asker.part, .missing)
        // An event is the news that asks for the pins again, and the reader asks for the marks.
        if asker == .pins {
            feed.pins.applyPinRemoved(messageID: messageID(1))
        } else if asker == .marks {
            Task { await feed.saved.load() }
        } else {
            asker.ask(world, feed)
        }
        #expect(await until { feed.isClosed })
    }

    /// The right to one action, a file and an account say nothing of the channel.
    @Test(arguments: [
        (Asker.upload, Fault(status: 403, code: "file.upload_forbidden")), (.edit, Fault(status: 403, code: "message.edit_forbidden")),
        (.deletion, Fault(status: 404, code: "message.not_found")), (.pin, Fault(status: 403, code: "pin.forbidden")),
        (.send, Fault(status: 403, code: "message.send_forbidden")), (.pins, Fault(status: 403, code: "auth.email_unverified")),
        (.marks, Fault(status: 403, code: "impersonation.read_only")), (.members, Fault(status: 403, code: "platform.two_factor_required")),
        (.right, Fault(status: 403, code: "platform.two_factor_required")), (.save, Fault(status: 404, code: "message.not_found"))
    ]) fileprivate func otherRefusalsCloseNothing(asker: Asker, fault: Fault) async {
        let world = await RecoveryWorld()
        if asker == .members { await world.server.fail(asker.part, fault) }
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(asker.part, fault)
        asker.ask(world, feed)
        await world.pass(seconds: 10)
        #expect(feed.closings == 0 && !feed.isClosed && world.seqs() == [1, 2, 3])
    }

    /// The names are never let in, while the pages are: three closings, then the channel stays open until a visit.
    @Test func namesRefusedForGoodAreNoFlicker() async {
        let world = await RecoveryWorld()
        await world.server.fail(Asker.members.part, .missing)
        let feed = world.feed
        for visit in 1...2 {
            await world.open()
            for _ in 0..<200 {
                await world.pass(seconds: 1)
                #expect(await until { await world.server.out == 0 })
            }
            #expect(feed.closings == 3 * visit && !feed.isClosed)
            feed.endVisit(on: world.screen)
        }
        #expect(feed.names[grace] == nil)
        await world.server.heal()
        await world.open()
        #expect(await until { feed.names[grace] != nil })
    }

    /// Runs on, and counts the seconds in which the channel is closed. [pagesComeIn]: the read that opens it needs no more
    /// time of the clock, unless it waits for a pause. No request being out does not tell that it is over: it may be
    /// about to leave, or its answer still on the way to the feed. So a second counts if the channel does not open while
    /// the clock stands.
    private func closedSeconds(_ world: RecoveryWorld, of seconds: Int, pagesComeIn: Bool = false) async -> Int {
        var closed = 0
        for _ in 0..<seconds {
            await world.pass(seconds: 1)
            #expect(await until { await world.server.out == 0 })
            if pagesComeIn, await until({ !world.feed.isClosed }) { continue }
            if world.feed.isClosed { closed += 1 }
        }
        return closed
    }

    /// A connection that drops again and again, with one part refused for good while the pages are let in. A connect is no
    /// reason to ask for a part that was given up.
    @Test(arguments: [Asker.pins, .marks, .members, .right, .thread, .upload], [5, 20, 60])
    fileprivate func aPartRefusedForGoodDoesNotCloseTheChannelWithEachConnect(asker: Asker, every: Int) async {
        let world = await RecoveryWorld()
        if asker == .members { await world.server.fail(asker.part, .missing) }
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(asker.part, .missing)
        asker.ask(world, feed)
        var closed = 0
        for _ in 0..<(600 / every) {
            world.store.apply(.reconnecting)
            world.directory.noteDisconnected()
            let connect = Task { await world.store.connect() }
            closed += await closedSeconds(world, of: every, pagesComeIn: true)
            await connect.value
        }
        #expect(closed <= 3 && feed.closings == 3, "closed \(closed) s, \(feed.closings) times")
        #expect(await closedSeconds(world, of: 130, pagesComeIn: true) == 0)
        #expect(world.seqs() == [1, 2, 3])
        // The page alone still tells that the access is lost, and later that it is back.
        await world.server.set(readable: false)
        await world.store.connect()
        #expect(feed.isClosed)
        await world.server.heal()
        await world.server.set(readable: true)
        #expect(await world.pass(upTo: 130) { !feed.isClosed })
        // That was a real loss, so the part is asked for again.
        #expect(await world.pass(upTo: 10) { await isBack(asker, world) })
    }

    private func isBack(_ asker: Asker, _ world: RecoveryWorld) async -> Bool {
        let feed = world.feed
        return switch asker {
        case .pins: feed.pins.pins != nil
        case .marks: feed.saved.mark(of: messageID(2)) != nil
        case .members: feed.names[grace] != nil
        case .thread: feed.threads[messageID(1)]?.root != nil
        case .upload: feed.uploads.items.first?.state.failure?.reason != .forbidden
        default: await world.server.asked.last { $0.hasSuffix("/team/channels/\(channel)") } != nil
        }
    }

    /// Another feed cannot be read, so the catch-up of one connection is tried again and again.
    @Test(arguments: [Asker.pins, .marks, .members, .right, .thread])
    fileprivate func theRepeatsOfACatchUpGiveNoNewTries(asker: Asker) async {
        let world = await RecoveryWorld()
        if asker == .members { await world.server.fail(asker.part, .missing) }
        let feed = await world.open()
        await world.server.fail(asker.part, .missing)
        asker.ask(world, feed)
        _ = await closedSeconds(world, of: 10)
        #expect(feed.closings == 3 && !feed.isClosed)
        await world.server.fail("/messages?afterSeq", .unavailable)
        await world.store.connect()
        for _ in 0..<5 {
            #expect(await closedSeconds(world, of: 30) == 0)
            await world.store.connect()
        }
        #expect(feed.closings == 3)
    }

    fileprivate enum Reason: CaseIterable, Sendable { case visit, membership, tryAgain, connect, resume }

    /// What gives new tries to a part that was given up, and what does not.
    @Test(arguments: [Asker.pins, .marks, .members, .thread, .upload], Reason.allCases)
    fileprivate func aPartThatWasGivenUpIsAskedForAgain(asker: Asker, reason: Reason) async {
        let world = await RecoveryWorld()
        if asker == .members { await world.server.fail(asker.part, .missing) }
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(asker.part, .missing)
        asker.ask(world, feed)
        _ = await closedSeconds(world, of: 20)
        #expect(!feed.isClosed && feed.closings == 3)
        #expect(await !isBack(asker, world))
        await world.server.heal()
        func asked() async -> Int { await world.server.asked.count { $0.hasSuffix(asker.part.dropLast()) || $0.contains(asker.part) } }
        let count = await asked()
        switch reason {
        case .visit:
            feed.endVisit(on: world.screen)
            await world.open()
        case .membership:
            await world.store.handle(
                SocketEvent(payload: #"["channel:changed",{"workspaceSlug":"team","channelId":"\#(channel)"}]"#)!)
        case .tryAgain: await feed.retryOpen()
        case .connect: await world.store.connect()
        case .resume: feed.resume()
        }
        _ = await closedSeconds(world, of: 10)
        if reason == .connect || reason == .resume {
            #expect(await asked() == count)
        } else {
            #expect(await isBack(asker, world))
        }
        #expect(feed.closings == 3 && !feed.isClosed)
    }

    /// The reader opens the panel. A refusal that passes is made up for, as after a visit.
    @Test(arguments: [Asker.pins, .marks, .thread]) fileprivate func theReadersOwnWishGivesNewTries(asker: Asker) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(asker.part, .missing)
        asker.ask(world, feed)
        _ = await closedSeconds(world, of: 10)
        #expect(await !isBack(asker, world))
        await world.server.heal()
        await world.server.fail(asker.part, .missing, times: 1)
        switch asker {
        case .pins: await feed.pins.load()
        case .marks: await feed.saved.load()
        default: feed.threads[messageID(1)]?.reload()
        }
        #expect(await world.pass(upTo: 10) { await isBack(asker, world) })
        #expect(feed.closings == 4 && !feed.isClosed)
    }

    /// "Try again" on the closed screen reads the lists first, and the channel can be open again before they come.
    @Test func tryAgainGivesNewTriesAlsoWhenTheChannelOpensFirst() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(Asker.pins.part, .missing)
        feed.pins.refetch()
        _ = await closedSeconds(world, of: 10)
        await world.server.heal()
        #expect(!feed.isClosed && feed.pins.pins == nil)
        await world.server.fail("/messages", .unavailable, times: 1)
        feed.noteRefused()
        let lists = await world.server.hold("/BE/channels")
        let retry = Task { await world.directory.retryClosed(feed) }
        #expect(await until { await lists.reached.raised == 1 })
        #expect(await world.pass(upTo: 10) { !feed.isClosed })
        await lists.release.raise()
        await retry.value
        #expect(await world.pass(upTo: 10) { feed.pins.pins != nil })
    }

    /// The button of a thread that was given up: there once nothing asks by itself, and gone while a read is out, in a
    /// closed channel and for a message that has gone.
    @Test func aThreadThatWasGivenUpOffersAnotherTry() async throws {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(Asker.thread.part, .missing)
        Asker.thread.ask(world, feed)
        let thread = try #require(feed.threads[messageID(1)])
        #expect(!thread.gaveUp)
        _ = await closedSeconds(world, of: 10)
        #expect(thread.gaveUp && !feed.isClosed)
        await world.server.fail("/messages", .unavailable)
        feed.noteRefused()
        #expect(feed.isClosed)
        await world.server.heal()
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        #expect(thread.gaveUp)

        await world.server.fail(Asker.thread.part, Fault(status: 404, code: "message.not_found"))
        let asked = await world.server.asked.count { $0.contains("/replies") }
        let read = await world.server.hold("/replies")
        thread.reload()
        #expect(!thread.gaveUp && thread.loading)
        #expect(await until { await read.reached.raised == 1 })
        #expect(await world.server.asked.count { $0.contains("/replies") } == asked + 1)
        await read.release.raise()
        #expect(await until { thread.failure == .notAvailable })
        #expect(!thread.gaveUp && !feed.isClosed)
        await world.server.heal()
        thread.reload()
        #expect(await until { thread.root != nil })
    }

    /// An event about a thread that was given up asks for it again.
    @Test func aReplyAsksForAThreadThatWasGivenUp() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(Asker.thread.part, .missing)
        Asker.thread.ask(world, feed)
        _ = await closedSeconds(world, of: 10)
        await world.server.heal()
        let thread = feed.threads[messageID(1)]
        #expect(thread?.root == nil)
        thread?.receive(
            ThreadReply(threadSeq: 1, message: FeedMessage(
                id: messageID(9), clientMsgId: "key-9", seq: nil, authorId: grace, body: "re", createdAt: .now)),
            summary: nil)
        #expect(await until { thread?.root != nil })
    }

    private func change(_ thread: ThreadStore?, isNew: Bool) {
        let reply = ThreadReply(threadSeq: 1, message: FeedMessage(
            id: messageID(9), clientMsgId: "key-9", seq: nil, authorId: grace, body: "re", createdAt: .now))
        if isNew { thread?.receive(reply, summary: nil) } else { thread?.apply(changed: reply) }
    }

    /// Also an edit or a deletion of a reply. Each event is worth one try, or a busy thread would close the channel on and on.
    @Test(arguments: [true, false], [true, false])
    func anEventGivesAThreadOneMoreTry(isNew: Bool, closed: Bool) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(Asker.thread.part, .missing)
        Asker.thread.ask(world, feed)
        _ = await closedSeconds(world, of: 10)
        let thread = feed.threads[messageID(1)]
        for count in 1...3 {
            // Refused with something else meanwhile, the thread is asked for once the channel is let in.
            if closed { feed.noteRefused() }
            change(thread, isNew: isNew)
            _ = await closedSeconds(world, of: 10)
            #expect(feed.closings == 3 + count * (closed ? 2 : 1) && !feed.isClosed)
            #expect(thread?.gaveUp == true)
        }
        await world.server.heal()
        change(thread, isNew: isNew)
        #expect(await until { thread?.root != nil })
    }

    /// The event comes after the thread's last refusal and before the page that lets the channel in: its try is not used up
    /// by that refusal.
    @Test(arguments: [true, false]) func anEventBeforeTheReturnGivesItsTryToo(isNew: Bool) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(Asker.thread.part, .missing)
        var read = await world.server.hold(Asker.thread.part)
        Asker.thread.ask(world, feed)
        for count in 1...3 {
            #expect(await until { await read.reached.raised == 1 })
            let release = read.release
            if count < 3 { read = await world.server.hold(Asker.thread.part) } else { await world.server.fail("/messages", .unavailable) }
            await release.raise()
        }
        #expect(await until { feed.isClosed })
        change(feed.threads[messageID(1)], isNew: isNew)
        await world.server.heal()
        #expect(await world.pass(upTo: 61) { !feed.isClosed && feed.threads[messageID(1)]?.root != nil })
    }

    /// A read that was waited for as the tries ran out does not go out later, whatever comes.
    @Test(arguments: [Asker.pins, .marks, .right, .thread], [false, true])
    fileprivate func aReadWaitedForEndsWithTheTries(asker: Asker, connects: Bool) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        let before = await world.server.asked.count { $0.hasSuffix("/team/channels/\(channel)") }
        await world.server.fail(asker.part, .missing)
        var read = await world.server.hold(asker.part)
        asker.ask(world, feed)
        for count in 1...3 {
            #expect(await until { await read.reached.raised == 1 })
            let release = read.release
            if count < 3 { read = await world.server.hold(asker.part) } else { await world.server.fail("/messages", .unavailable) }
            // One read at a time: this one is waited for.
            if asker == .right { asker.ask(world, feed) }
            await release.raise()
        }
        #expect(await until { feed.isClosed })
        // Nothing is counted before a page is let in, so this one is waited for.
        Task { await world.store.connect() }
        await world.pass(seconds: 2)
        await world.server.heal(except: asker.part)
        #expect(await world.pass(upTo: 61) { !feed.isClosed })
        _ = await closedSeconds(world, of: 5)
        let closings = feed.closings
        if connects {
            await world.store.connect()
        } else {
            feed.endVisit(leaving: false, on: world.screen)
            #expect(await feed.returnToVisit(unread: nil, on: world.screen))
        }
        #expect(await closedSeconds(world, of: 20) == 0)
        #expect(feed.closings == closings && closings == 3)
        if asker == .right { #expect(await world.server.asked.count { $0.hasSuffix("/team/channels/\(channel)") } == before + 3) }
    }

    /// The third refusal of a thread comes after the channel closed for another reason, and came back or not.
    @Test(arguments: [false, true]) func aThreadRefusedAfterAReturnKeepsToItsTries(isBack: Bool) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(Asker.thread.part, .missing)
        var read = await world.server.hold(Asker.thread.part)
        Asker.thread.ask(world, feed)
        for _ in 1...2 {
            #expect(await until { await read.reached.raised == 1 })
            let release = read.release
            read = await world.server.hold(Asker.thread.part)
            await release.raise()
        }
        #expect(await until { await read.reached.raised == 1 })
        let page = await world.server.hold("/messages?")
        feed.noteRefused()
        #expect(await until { await page.reached.raised == 1 })
        if isBack {
            await page.release.raise()
            #expect(await until { !feed.isClosed })
        }
        await read.release.raise()
        await quiet()
        await page.release.raise()
        _ = await closedSeconds(world, of: 100)
        #expect(!feed.isClosed)
        #expect(await world.server.asked.count { $0.contains("/replies") } == 3)
    }

    /// The third refusal of a file comes after the channel closed for another reason and came back.
    @Test func aFileRefusedAfterAReturnKeepsToItsTries() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(Asker.upload.part, .missing)
        var read = await world.server.hold(Asker.upload.part)
        Asker.upload.ask(world, feed)
        for _ in 1...2 {
            #expect(await until { await read.reached.raised == 1 })
            let release = read.release
            read = await world.server.hold(Asker.upload.part)
            await release.raise()
        }
        #expect(await until { await read.reached.raised == 1 })
        feed.noteRefused()
        #expect(await until { !feed.isClosed })
        await read.release.raise()
        _ = await closedSeconds(world, of: 30)
        #expect(await world.server.asked.count { $0.hasSuffix("/upload-url") } == 3)
        #expect(!feed.isClosed && feed.uploads.items.first?.state.failure?.reason == .forbidden)
    }

    /// The reader's press on a message whose marks were given up is a reason to ask for them once more.
    @Test(arguments: [Asker.pin, .save]) fileprivate func aPressAsksOnceMore(asker: Asker) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        let list = asker == .pin ? Asker.pins : .marks
        await world.server.fail(list.part, .missing)
        list.ask(world, feed)
        _ = await closedSeconds(world, of: 10)
        #expect(feed.closings == 3 && !feed.isClosed)
        asker.ask(world, feed)
        _ = await closedSeconds(world, of: 10)
        #expect(feed.closings == 4 && !feed.isClosed)
        await world.server.heal()
        asker.ask(world, feed)
        #expect(await until { await isBack(list, world) })
    }

    /// A press whose answer was lost is told of, although the list that would tell is given up.
    @Test(arguments: [Asker.pin, .save]) fileprivate func aLostPressEndsWithTheTries(asker: Asker) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        let list = asker == .pin ? Asker.pins : .marks
        await world.server.fail(asker.part, .unavailable)
        let press = await world.server.hold(asker.part)
        let told = Flag()
        Task {
            if asker == .pin {
                await feed.pins.pin(messageID: messageID(1), in: world.screen.window)
            } else {
                try? await feed.saved.setSaved(true, messageID: messageID(3))
            }
            await told.raise()
        }
        #expect(await until { await press.reached.raised == 1 })
        await world.server.fail(list.part, .missing)
        list.ask(world, feed)
        for _ in 0..<10 { await world.pass(seconds: 1) }
        #expect(feed.closings == 3 && !feed.isClosed)
        await press.release.raise()
        #expect(await until { await told.raised == 1 })
        if asker == .pin { #expect(!feed.pins.takeNotices(in: world.screen.window).isEmpty) }
    }

    // MARK: without a feed

    private func lists(_ world: RecoveryWorld) async -> Int { await world.server.asked.count { $0.hasSuffix("/BE/channels") } }

    /// The lists were read and nobody has opened the channel: nothing of it shows until they are read once more.
    @Test(arguments: [nil, Fault.unavailable, .limited])
    fileprivate func aRefusalWithoutAFeedHidesTheNameUntilAList(fault: Fault?) async {
        let world = await RecoveryWorld()
        let directory = world.directory
        #expect(directory.title(for: channel) == "general" && directory.reaches(channel))
        let count = await lists(world)
        if let fault { await world.server.fail("/BE/channels", fault) }
        directory.noteRefused(channel, askedAt: SavedOrder.next())
        #expect(directory.title(for: channel) == nil && !directory.reaches(channel) && directory.isClosed(channel))
        if fault != nil {
            for _ in 0..<40 {
                await world.pass(seconds: 1)
                #expect(directory.title(for: channel) == nil)
            }
            await world.server.heal()
            #expect(await world.pass(upTo: 61) { directory.title(for: channel) != nil })
        } else {
            #expect(await world.pass(upTo: 5) { directory.title(for: channel) != nil })
            await world.pass(seconds: 200)
            #expect(await lists(world) == count + 1)
        }
        #expect(directory.reaches(channel) && !directory.isClosed(channel))
        let feed = await world.open()
        #expect(feed.closings == 0 && world.seqs() == [1, 2, 3])
    }

    /// A list that was asked for before the refusal shows nothing.
    @Test(arguments: [false, true]) func anOlderListShowsNothingWithoutAFeed(isFirst: Bool) async {
        let world = await RecoveryWorld()
        if isFirst { await world.directory.load(workspace: "other") }
        let list = await world.server.hold("/BE/channels")
        let load = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await list.reached.raised == 1 })
        world.directory.noteRefused(channel, askedAt: SavedOrder.next())
        await list.release.raise()
        _ = await load.value
        #expect(world.directory.title(for: channel) == nil)
        #expect(await world.pass(upTo: 5) { world.directory.title(for: channel) != nil })
    }

    /// The reader opens the channel before the list comes: closed, until its first page.
    @Test func aFeedMadeAfterARefusalStartsClosed() async {
        let world = await RecoveryWorld()
        await world.server.fail("/BE/channels", .unavailable)
        world.directory.noteRefused(channel, askedAt: SavedOrder.next())
        let page = await world.server.hold("/messages")
        let feed = world.feed
        #expect(feed.isClosed && world.directory.composerBlock(for: feed) == .unavailable)
        let opening = Task { await world.open() }
        #expect(await until { await page.reached.raised == 1 })
        #expect(feed.isClosed && world.shown == [])
        await page.release.raise()
        _ = await opening.value
        #expect(!feed.isClosed && world.seqs() == [1, 2, 3] && world.directory.title(for: channel) == "general")
        #expect(await world.pass(upTo: 5) { feed.pins.pins != nil && feed.saved.mark(of: messageID(2)) != nil })
    }

    /// The saved marks are read for the "Saved" screen too, without a feed.
    @Test func theMarksTellWithoutAFeed() async {
        let world = await RecoveryWorld()
        await world.server.save(more: false)
        let saved = world.directory.savedMessages()
        await saved?.load()
        guard let item = saved?.items?.first else {
            Issue.record("nothing saved")
            return
        }
        for part in [Asker.marks.part, Asker.save.part] { await world.server.fail(part, .missing) }
        await world.server.fail("/BE/channels", .unavailable)
        try? await saved?.remove(item)
        #expect(world.directory.title(for: channel) == nil)
        await world.server.heal()
        for part in [Asker.marks.part, Asker.save.part] { await world.server.fail(part, .missing) }
        #expect(await world.pass(upTo: 61) { world.directory.title(for: channel) != nil })
        await world.pass(seconds: 60)
        let count = await world.server.asked.count
        await world.pass(seconds: 300)
        #expect(await world.server.asked.count == count)
    }

    @Test func aRefusalWithoutAFeedEndsWithTheSignInAndTheWorkspace() async {
        let world = await RecoveryWorld()
        world.directory.noteRefused(channel, askedAt: SavedOrder.next())
        await world.directory.load(workspace: "other")
        await world.directory.load(workspace: "team")
        #expect(!world.directory.isClosed(channel) && world.directory.title(for: channel) != nil)
        world.directory.noteRefused(channel, askedAt: SavedOrder.next())
        world.directory.reset()
        await world.directory.load(workspace: "team")
        #expect(!world.directory.isClosed(channel) && world.directory.title(for: channel) != nil)
    }

    @Test(arguments: [Asker.send, .reply]) fileprivate func aWriteOfAnEarlierSignInClosesNothing(asker: Asker) async {
        let world = await RecoveryWorld()
        let release = await ask(asker, world)
        world.tokens.save(SessionTokens(accessToken: "a2", refreshToken: "r2"))
        world.directory.reset()
        await world.directory.load(workspace: "team")
        await release.raise()
        await quiet()
        #expect(!world.directory.isClosed(channel) && world.directory.title(for: channel) == "general")
    }

    /// Another workspace and back, and nobody opens the channel again: its refusal is heard whoever asked.
    @Test(arguments: Asker.allCases) fileprivate func aRefusalCountsThoughNoFeedIsThere(asker: Asker) async {
        let world = await RecoveryWorld()
        let release = await ask(asker, world)
        let directory = world.directory
        await directory.load(workspace: "other")
        await directory.load(workspace: "team")
        #expect(directory.title(for: channel) == "general" && directory.reaches(channel))
        await world.server.fail("/BE/channels", .unavailable)
        await release.raise()
        #expect(await until { directory.isClosed(channel) })
        for _ in 0..<20 {
            await world.pass(seconds: 1)
            #expect(directory.isClosed(channel) && directory.title(for: channel) == nil && !directory.reaches(channel))
        }
        await world.server.heal()
        #expect(await world.pass(upTo: 61) { directory.title(for: channel) != nil && directory.reaches(channel) })
        await world.open()
        #expect(world.seqs().prefix(3) == [1, 2, 3])
    }

    /// The first lists are on their way when the refusal comes, and the channel is opened before they land.
    @Test(arguments: [false, true]) func aFeedMadeBeforeAnOlderListIsClosed(visits: Bool) async {
        let world = await RecoveryWorld()
        await world.directory.load(workspace: "other")
        let list = await world.server.hold("/BE/channels")
        let load = Task { await world.directory.load(workspace: "team") }
        #expect(await until { await list.reached.raised == 1 })
        world.directory.noteRefused(channel, askedAt: SavedOrder.next())
        for part in ["/messages", "/BE/channels"] { await world.server.fail(part, .unavailable) }
        let feed = world.feed
        #expect(feed.isClosed)
        if visits { Task { await world.open() } }
        await world.pass(seconds: 2)
        await list.release.raise()
        _ = await load.value
        for _ in 0..<40 {
            #expect(feed.isClosed && world.shown == [] && !world.directory.reaches(channel))
            await world.pass(seconds: 1)
        }
        await world.server.heal()
        #expect(await world.pass(upTo: 130) { !feed.isClosed && world.directory.title(for: channel) == "general" })
    }

    /// The checks had come to wait long, and another read opened the channel. A part refused after that closes it for one
    /// read, not for the rest of the pause.
    @Test(arguments: [false, true], [Fault.missing, .unavailable])
    fileprivate func theOpeningEndsThePauseOfTheChecks(byMark: Bool, fault: Fault) async throws {
        for seconds in [5, 30, 70] {
            let world = await RecoveryWorld()
            let feed = await world.open()
            await world.pass(seconds: 3)
            await world.server.fail("/messages", fault)
            if fault == .missing { await feed.loadLatest() } else { feed.noteRefused() }
            #expect(await closedSeconds(world, of: seconds) == seconds)
            await world.server.heal()
            if byMark { try await feed.postReadMark(3) } else { _ = await feed.retryOpen() }
            #expect(await until { !feed.isClosed })
            for _ in 0..<2 {
                #expect(await closedSeconds(world, of: 1) == 0)
                feed.noteRefused()
                #expect(feed.isClosed)
                #expect(await until { !feed.isClosed }, "after \(seconds) s")
            }
        }
    }

    /// The deciding read is out as another one opens the channel, and it fails. What is refused later is asked about at once.
    @Test(arguments: [0, 5, 11, 60], [Fault.unavailable, .offline])
    fileprivate func aDecidingReadThatFailsAfterTheOpeningHoldsUpNothing(seconds: Int, fault: Fault) async throws {
        for (byMark, failures) in [(false, 0), (true, 0), (true, 5)] {
            let world = await RecoveryWorld()
            let feed = await world.open()
            await world.pass(seconds: 3)
            await world.server.fail("afterSeq=0", fault, times: failures + 1)
            if failures == 0 {
                let read = await world.server.hold("afterSeq=0")
                feed.noteRefused()
                #expect(await until { await read.reached.raised == 1 })
                if byMark { try await feed.postReadMark(3) } else { _ = await feed.retryOpen() }
                #expect(await until { !feed.isClosed })
                await read.release.raise()
            } else {
                feed.noteRefused()
                func reads() async -> Int { await world.server.asked.count { $0.contains("afterSeq=0") } }
                let before = await reads()
                #expect(await world.pass(upTo: 100) { await reads() == before + failures })
                await quiet()
                let read = await world.server.hold("afterSeq=0")
                #expect(await world.pass(upTo: 100) { await read.reached.raised == 1 })
                try await feed.postReadMark(3)
                #expect(await until { !feed.isClosed })
                await read.release.raise()
            }
            await quiet()
            #expect(await closedSeconds(world, of: seconds) == 0)
            feed.noteRefused()
            #expect(feed.isClosed)
            #expect(await until { !feed.isClosed }, "by mark \(byMark), after \(failures) failures")
        }
    }

    /// The rows that come back are read again at once too: they may have changed while the channel was closed.
    @Test func theOpeningReadsTheRowsAgainAtOnce() async throws {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail("/messages", .unavailable)
        feed.noteRefused()
        #expect(await closedSeconds(world, of: 70) == 70)
        await world.server.edit(1)
        await world.server.heal()
        try await feed.postReadMark(3)
        #expect(await until { !feed.isClosed && feed.messages.first?.version == 2 })
    }

    /// Refused pages that go on contradicting the marks wait longer each time, though each mark ends the pause there is.
    @Test func anOpeningKeepsWhatMakesThePausesGrow() async throws {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        for _ in 0..<6 {
            feed.noteRefused(askedAt: SavedOrder.next(), of: .page)
            try await feed.postReadMark(3)
            #expect(await until { !feed.isClosed })
            feed.noteRefused()
            #expect(await until { !feed.isClosed })
            #expect(await closedSeconds(world, of: 8) == 0)
        }
        feed.noteRefused(askedAt: SavedOrder.next(), of: .page)
        let closed = await closedSeconds(world, of: 60)
        #expect((10..<60).contains(closed), "\(closed) s")
    }

    /// An answer from before the last refusal says nothing about what the part may be asked for: one try was left.
    @Test(arguments: [Asker.pins, .marks, .right, .thread])
    fileprivate func anOldSuccessGivesNoNewTries(asker: Asker) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(asker.part, .missing, times: 2)
        let (first, second) = await (world.server.hold(asker.part), world.server.hold(asker.part))
        let third = await world.server.hold(asker.part, evenCancelled: true)
        asker.ask(world, feed)
        for refused in [first, second] {
            #expect(await until { await refused.reached.raised == 1 })
            await refused.release.raise()
        }
        #expect(await until { await third.reached.raised == 1 })
        for part in ["/messages?", "/messages$"] { await world.server.fail(part, .unavailable) }
        await world.server.fail(asker.part, .missing)
        let closings = feed.closings
        feed.noteRefused()
        await quiet()
        await third.release.raise()
        await quiet()
        #expect(feed.isClosed)
        await world.server.heal()
        await world.server.fail(asker.part, .missing)
        _ = await closedSeconds(world, of: 100)
        // The other refusal, and at most the one try that was left.
        #expect(!feed.isClosed && feed.closings <= closings + 2)
    }

    /// The channel is lost, and only one part heard it: with no page let in it stays closed, whatever connects.
    @Test(arguments: [Asker.pins, .marks, .right, .thread], [Fault.unavailable, .offline, .limited])
    fileprivate func aLossHeardByOnePartHoldsWithoutPages(asker: Asker, fault: Fault) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        for part in ["/messages?", "/messages$", "/read$"] { await world.server.fail(part, fault) }
        await world.server.fail(asker.part, .missing)
        asker.ask(world, feed)
        #expect(await until { feed.isClosed })
        for _ in 0..<10 {
            #expect(await closedSeconds(world, of: 20) == 20)
            let connect = Task { await world.store.connect() }
            #expect(await closedSeconds(world, of: 1) == 1)
            _ = connect
        }
        await world.server.heal()
        #expect(await world.pass(upTo: 130) { !feed.isClosed })
        #expect(await world.pass(upTo: 10) { await isBack(asker, world) })
    }

    /// Refused parts come one after the other. Each closes the channel for one read, and the wait does not grow.
    @Test func refusedPartsDoNotMakeTheCheckWait() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        for count in 1...10 {
            feed.noteRefused()
            #expect(feed.isClosed && feed.closings == count)
            #expect(await until { !feed.isClosed })
        }
        // Refused pages do.
        for _ in 0..<3 {
            #expect(await world.pass(upTo: 10) { !feed.isClosed })
            feed.noteRefused(askedAt: SavedOrder.next(), of: .page)
        }
        await quiet()
        #expect(feed.isClosed)
        #expect(await world.pass(upTo: 10) { !feed.isClosed })
    }

    /// Nobody asks for the pins of a closed channel.
    @Test(arguments: ["visit", "connect", "event", "panel"]) func aClosedChannelAsksForNoPins(why: String) async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        for part in ["/messages?", "/messages$"] { await world.server.fail(part, .unavailable) }
        feed.noteRefused()
        let count = await world.server.asked.count { $0.hasSuffix("/pins") }
        switch why {
        case "visit":
            feed.endVisit(on: world.screen)
            await world.open()
        case "connect": Task { await world.store.connect() }
        case "event": feed.pins.applyPinRemoved(messageID: messageID(1))
        default: await feed.pins.load()
        }
        await world.pass(seconds: 5)
        #expect(feed.isClosed && !feed.pins.loading)
        #expect(await world.server.asked.count { $0.hasSuffix("/pins") } == count)
        await world.server.heal()
        #expect(await world.pass(upTo: 61) { feed.pins.pins != nil && !feed.isClosed })
    }

    /// The text of an open edit is hidden with the channel, and there again with it.
    @Test func anOpenEditSurvivesAWrongClosing() async throws {
        let world = await RecoveryWorld()
        await world.server.post(by: ada)
        let feed = await world.open()
        await world.pass(seconds: 3)
        feed.changes.beginEdit(messageID(4))
        feed.setComposerText("my new text", editing: try #require(feed.changes.edit?.token))
        await world.server.fail(Asker.pins.part, .missing)
        feed.pins.refetch()
        _ = await closedSeconds(world, of: 30)
        #expect(feed.closings == 3 && !feed.isClosed)
        #expect(feed.changes.edit?.text == "my new text" && feed.changes.edit?.messageID == messageID(4))
        await world.server.heal()
        #expect(await feed.changes.save(token: try #require(feed.changes.edit?.token)) != .refused)
    }

    /// Each return of the channel tries the file again, but a file that is refused each time closes it only so often.
    @Test func aFileRefusedForGoodIsNoFlicker() async {
        let world = await RecoveryWorld()
        let feed = await world.open()
        await world.pass(seconds: 3)
        await world.server.fail(Asker.upload.part, .missing)
        Asker.upload.ask(world, feed)
        for _ in 0..<300 {
            await world.pass(seconds: 1)
            #expect(await until { await world.server.out == 0 })
        }
        #expect(feed.closings == 3 && !feed.isClosed)
        #expect(feed.uploads.items.first?.state.failure?.reason == .forbidden)
    }
}
