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
    /// The reader may read the channel; the lists name it.
    private var readable = true
    private var listed = true
    private let direct: Bool
    private var faults: [(part: String, left: Int, fault: Fault)] = []
    private var holds: [(part: String, reached: Flag, release: Flag)] = []

    init(direct: Bool) { self.direct = direct }

    var newest: Int { rows.last?.seq ?? 0 }
    var unread: Int { rows.count { $0.seq > pointer && $0.author != ada } }
    /// Not the question whether the channel is lost (UL-945).
    var pages: Int { asked.count { $0.hasPrefix("GET ") && $0.contains("/messages?") && !$0.hasSuffix("?limit=1") || $0.hasSuffix("/messages") && $0.hasPrefix("GET ") } }

    @discardableResult func post(_ count: Int = 1, by author: String = grace) -> Int {
        for _ in 0..<count { rows.append(Row(seq: newest + 1, author: author, key: "key-\(newest + 1)")) }
        return newest
    }
    func edit(_ seq: Int) { rows[seq - 1].version += 1 }
    func read(through seq: Int) { pointer = max(pointer, seq) }
    func set(readable: Bool, listed: Bool? = nil) {
        self.readable = readable
        self.listed = listed ?? self.listed
    }
    /// The next [times] requests whose path contains [part] meet [fault].
    func fail(_ part: String, _ fault: Fault, times: Int = .max) { faults.append((part, times, fault)) }
    func heal() { faults = [] }
    /// The next request whose path contains [part] is answered from the state of now, and the answer
    /// travels until it is released.
    func hold(_ part: String) -> (reached: Flag, release: Flag) {
        let flags = (reached: Flag(), release: Flag())
        holds.append((part, flags.reached, flags.release))
        return flags
    }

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
        if path.hasPrefix("/api/workspaces/"), !path.contains(channel) { return (200, "[]") }
        guard readable else { return (404, #"{"statusCode":404,"code":"channel.not_found","message":"no"}"#) }
        if path.hasSuffix("/members") {
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[{"userId":"\#(grace)","name":"Grace","role":"MEMBER","canRemove":false},{"userId":"\#(ada)","name":"Ada","role":"MEMBER","canRemove":false}]}"#)
        }
        if path.hasSuffix("/read") {
            let seq = body.firstMatch(of: /"seq"\s*:\s*"(\d+)"/).flatMap { Int($0.output.1) } ?? 0
            read(through: min(seq, newest))
            return (200, #"{"channelId":"\#(channel)","lastReadSeq":"\#(pointer)","unreadCount":\#(unread),"mentionCount":0}"#)
        }
        if path.contains("/replies") {
            return (200, #"{"root":\#(wire(rows[0])),"replies":[],"hasMore":false}"#)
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
        var (status, answer) = answer(method, path, text)
        var headers: [HTTPField.Name: String] = [:]
        if let index = faults.firstIndex(where: { path.contains($0.part) && $0.left > 0 }) {
            faults[index].left -= 1
            let fault = faults[index].fault
            (status, answer) = (fault.status, #"{"statusCode":\#(fault.status),"code":"\#(fault.code)","message":"no"}"#)
            headers[.retryAfter] = fault.retryAfter.map(String.init)
        }
        if let index = holds.firstIndex(where: { path.contains($0.part) }) {
            let hold = holds.remove(at: index)
            await hold.reached.raise()
            await hold.release.untilRaised()
        }
        if status == 0 { throw URLError(.notConnectedToInternet) }
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        for (name, value) in headers { response.headerFields[name] = value }
        return (response, HTTPBody(Data(answer.utf8)))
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

    init(_ count: Int = 3, direct: Bool = false) async {
        server = Server(direct: direct)
        let api: SessionClient = client(
            server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
        let outbox = Outbox(client: api.current, accountID: ada, clock: clock)
        self.outbox = outbox
        directory = ChannelDirectory(client: api, outbox: { outbox }, clock: clock)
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

    func arrive(_ seq: Int) async { await store.handle(server.event(seq)) }

    func removed() async {
        await store.handle(SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(channel)"]}]"#)!)
    }

    /// Runs the clock on, a second at a time.
    func pass(seconds: Int) async {
        for _ in 0..<seconds {
            await quiet(rounds: 2)
            clock.advance(by: .seconds(1))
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
}
