import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let secondChannel = "0190f5c4-0000-7000-8000-0000000000c2"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"

private func messageID(_ seq: Int) -> String { String(format: "0190f5c4-0000-7000-9000-%012d", seq) }

private func event(_ name: String, _ argument: String) -> SocketEvent {
    SocketEvent(payload: #"["\#(name)",\#(argument)]"#)!
}

/// The server: what is pinned and what the messages say. A pins request is answered from what is true when it
/// comes, and the answer goes out when the test lets it.
private actor PinServer: ClientTransport {
    enum Failure: Sendable {
        case answer(Int, String)
        case limited(Int)
        /// No answer comes; the change is made or not.
        case lost(stored: Bool)
        /// It never reached the server.
        case unreachable
        case unreadable
    }

    struct Request: Sendable {
        /// "list", "pin 3", "unpin 3"; of the other channel with a "b " before it.
        let name: String
        /// What a list says, when it says something.
        var rows: [Int]?
        var failure: Failure?
        var isOut = true
    }

    private(set) var asked: [Request] = []
    private var gates: [Int: CheckedContinuation<Void, Never>] = [:]
    private var holds = false
    private var failures: [Failure] = []
    /// By message, when it was pinned.
    private var pinned: [Int: Int] = [:]
    private var pins = 0
    private var versions: [Int: Int] = [:]
    private var gone: Set<Int> = []
    private var pageRefusal: Int?
    private var isListed = true
    private(set) var pages = 0

    init(pinned rows: [Int]) {
        for (index, seq) in rows.reversed().enumerated() { pinned[seq] = index + 1 }
        pins = rows.count
    }

    private func put(_ seq: Int) {
        guard pinned[seq] == nil else { return }
        pins += 1
        pinned[seq] = pins
    }

    // MARK: what the test does

    func hold() { holds = true }
    func fail(_ failures: Failure...) { self.failures += failures }
    func forgetFailures() { failures = [] }
    func refusePages(_ status: Int?) { pageRefusal = status }
    func unlist() { isListed = false }
    var rows: [Int] { pinned.sorted { $0.value > $1.value }.map(\.key) }
    func isGone(_ seq: Int) -> Bool { gone.contains(seq) }
    func lists() -> Int { asked.count { $0.name == "list" } }
    /// The held requests, the oldest first.
    func out() -> [Int] { gates.keys.sorted() }
    func names() -> [String] { out().map { asked[$0].name } }
    func answer(_ index: Int) {
        asked[index].isOut = false
        gates.removeValue(forKey: index)?.resume()
    }
    func answerAll() {
        holds = false
        for index in out() { answer(index) }
    }

    /// Somebody else's change, and the event of it.
    func pin(_ seq: Int) -> SocketEvent {
        put(seq)
        return event("pin:added", #"{"pin":\#(pinJSON(seq))}"#)
    }
    func unpin(_ seq: Int) -> SocketEvent {
        pinned[seq] = nil
        return event("pin:removed", #"{"channelId":"\#(channel)","messageId":"\#(messageID(seq))"}"#)
    }
    func edit(_ seq: Int) -> SocketEvent {
        versions[seq, default: 1] += 1
        return event("message:updated", #"{"message":\#(messageJSON(seq))}"#)
    }
    func delete(_ seq: Int) -> SocketEvent {
        versions[seq, default: 1] += 1
        gone.insert(seq)
        pinned[seq] = nil
        return event("message:deleted", #"{"message":\#(messageJSON(seq))}"#)
    }

    // MARK: answers

    private func messageJSON(_ seq: Int) -> String {
        let version = versions[seq] ?? 1
        let deletedAt = gone.contains(seq) ? #""2026-12-10T10:05:00.000Z""# : "null"
        return #"{"id":"\#(messageID(seq))","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"\#(messageID(seq))","body":"\#(gone.contains(seq) ? "" : "v\(version)")","createdAt":"2026-12-10T10:00:00.000Z","version":\#(version),"editedAt":null,"deletedAt":\#(deletedAt),"deletedByModerator":false}"#
    }

    private func pinJSON(_ seq: Int) -> String {
        let at = pinned[seq] ?? 0
        let time = String(format: "%02d:%02d:%02d", 10 + at / 3600, at / 60 % 60, at % 60)
        return #"{"channelId":"\#(channel)","messageId":"\#(messageID(seq))","pinnedById":"\#(grace)","pinnedAt":"2026-12-10T\#(time).000Z","message":\#(messageJSON(seq))}"#
    }

    private func answerPins(_ method: String, _ path: String) async throws -> (Int, String) {
        let seq = Int(path.suffix(12)) ?? 0
        let isOther = path.contains(secondChannel)
        let name = (isOther ? "b " : "") + (method == "GET" ? "list" : method == "PUT" ? "pin \(seq)" : "unpin \(seq)")
        let failure = failures.isEmpty ? nil : failures.removeFirst()
        let index = asked.count
        asked.append(Request(name: name, failure: failure))
        let stores: Bool
        switch failure {
        case nil, .unreadable?, .lost(stored: true)?: stores = true
        default: stores = false
        }
        var (status, body) = (200, "")
        if stores, method == "PUT" {
            if gone.contains(seq) {
                (status, body) = (404, #"{"code":"message.not_found"}"#)
            } else {
                put(seq)
                body = pinJSON(seq)
            }
        } else if stores, method == "DELETE" {
            pinned[seq] = nil
            status = 204
        } else if method == "GET" {
            let rows = isOther ? [] : rows
            body = #"{"pins":[\#(rows.map(pinJSON).joined(separator: ","))]}"#
            if failure == nil { asked[index].rows = rows }
        }
        if holds { await withCheckedContinuation { gates[index] = $0 } } else { asked[index].isOut = false }
        switch failure {
        case .answer(let status, let code)?: return (status, #"{"code":"\#(code)"}"#)
        case .limited(let ms)?: return (429, #"{"code":"request.rate_limited","retryAfterMs":\#(ms)}"#)
        case .lost?: throw URLError(.networkConnectionLost)
        case .unreachable?: throw URLError(.notConnectedToInternet)
        case .unreadable?: return (200, "<html>")
        case nil: return (status, body)
        }
    }

    private func answer(_ method: String, _ path: String) async throws -> (Int, String) {
        if path.contains("/pins") { return try await answerPins(method, path) }
        if path.contains("/messages") {
            pages += 1
            if let pageRefusal { return (pageRefusal, #"{"code":"channel.not_found"}"#) }
            if path.contains(secondChannel) || path.contains("Seq=") && !path.contains("afterSeq=0") {
                return (200, #"{"messages":[],"hasMore":false}"#)
            }
            return (200, #"{"messages":[\#((1...5).map(messageJSON).joined(separator: ","))],"hasMore":false}"#)
        }
        if path.hasSuffix("/projects") {
            return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
        }
        if path.hasSuffix("/team/projects/BE/channels") {
            let ids = (isListed ? [channel] : []) + [secondChannel]
            let rows = ids.map {
                #"{"id":"\#($0)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"5","unreadCount":0,"mentionCount":0}"#
            }
            return (200, "[\(rows.joined(separator: ","))]")
        }
        if path.hasPrefix("/api/workspaces/") { return (200, "[]") }
        return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let (status, text) = try await answer(request.method.rawValue, request.path ?? "")
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(text.utf8)))
    }
}

@MainActor
private func seqs(_ pins: ChannelPins) -> [Int]? { pins.pins?.compactMap { $0.message.seq.map(Int.init) } }

/// The app from the lists down to the pins of one channel on screen, everything read and quiet.
@MainActor
private final class PinWorld {
    let server: PinServer
    let directory: ChannelDirectory
    let store: RealtimeStore
    let feed: MessageFeed
    let clock = ManualClock()
    var pins: ChannelPins { feed.pins }
    var shown: [Int]? { seqs(pins) }

    init(pinned: [Int] = [3]) async {
        server = PinServer(pinned: pinned)
        directory = ChannelDirectory(
            client: client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            clock: clock)
        await directory.load(workspace: "team")
        feed = directory.feed(for: channel, authorID: ada)!
        store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            currentUserID: { ada }, token: { "a1" }, refreshToken: {})
        await store.connect()
        await feed.beginVisit(unread: nil)
        await pins.idle()
        #expect(await eventually { await self.feed.unverifiedSeqsForTests.isEmpty })
        #expect(shown == pinned)
        await server.hold()
    }

    /// Waits until exactly these requests are out, the oldest first.
    func expectOut(_ names: String..., at location: SourceLocation = #_sourceLocation) async {
        let isThere = await eventually { await self.server.names() == names }
        let there = await server.names()
        #expect(isThere, "\(there) are out", sourceLocation: location)
    }

    /// Answers the request that is out at this place, and waits until the app has taken the answer.
    func answer(_ place: Int = 0, at location: SourceLocation = #_sourceLocation) async {
        let out = await server.out()
        guard out.indices.contains(place) else {
            Issue.record("nothing is out there", sourceLocation: location)
            return
        }
        let answered = pins.traffic.answered
        await server.answer(out[place])
        #expect(await eventually { await self.pins.traffic.answered > answered }, sourceLocation: location)
    }

    func press(_ seq: Int, on: Bool = true) {
        Task { if on { await pins.pin(messageID: messageID(seq)) } else { await pins.unpin(messageID: messageID(seq)) } }
    }

    func expectNoneOut(at location: SourceLocation = #_sourceLocation) async {
        await quiet(rounds: 15)
        #expect(await server.names() == [], sourceLocation: location)
    }

    /// No more requests about pins than there are now.
    func expectQuiet(at location: SourceLocation = #_sourceLocation) async {
        let asked = await server.asked.count
        await quiet(rounds: 15)
        #expect(await server.asked.count == asked, sourceLocation: location)
    }
}

@MainActor
struct ChannelPinsOrderTests {
    // MARK: refusals

    @Test(arguments: [403, 404]) func aRefusedListHidesEverything(status: Int) async {
        let world = await PinWorld()
        await world.server.refusePages(status)
        await world.server.fail(.answer(status, "channel.not_found"))
        world.pins.refetch()
        await world.expectOut("list")
        await world.answer()
        #expect(world.pins.pins == nil)
        #expect(world.pins.count == 0)
        #expect(!world.pins.isPinned(messageID(3)))
        #expect(world.pins.loadFailure != nil)
        #expect(!world.pins.loading)
        // The rest of the channel hides what a refusal hides.
        #expect(world.feed.accessRefused)
        await world.expectQuiet()
    }

    @Test func onlyAReadAskedAfterTheRefusalBringsThePinsBack() async {
        let world = await PinWorld()
        // Without the feed, whose own pages would tell of the access too.
        world.pins.attach(to: nil, pause: PinsPause())
        await world.server.fail(.answer(404, "channel.not_found"))
        world.press(4)
        await world.expectOut("pin 4")
        world.pins.refetch()
        await world.expectOut("pin 4", "list")
        await world.server.fail(.answer(404, "channel.not_found"))
        // The press was asked before the read: its refusal hides all the same, and the read is asked once more.
        await world.answer(0)
        #expect(world.pins.pins == nil)
        await world.expectOut("list", "list")
        await world.answer(0)
        #expect(world.pins.pins == nil)
        await world.answer(0)
        #expect(world.pins.pins == nil)

        await world.store.handle(await world.server.pin(5))
        #expect(world.pins.pins == nil)
        await world.expectOut("list")
        #expect(world.pins.pins == nil)
        await world.answer()
        #expect(world.shown == [5, 3])
    }

    @Test func anAnswerOfAPressBringsNothingBack() async {
        let world = await PinWorld()
        world.press(4)
        await world.expectOut("pin 4")
        world.pins.noteChannelRefused()
        await world.answer()
        #expect(world.pins.pins == nil)
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [4, 3])
    }

    @Test func anAnswerAskedBeforeTheChannelsRefusalShowsNothing() async {
        let world = await PinWorld()
        world.pins.refetch()
        await world.expectOut("list")
        world.feed.noteRefused()
        #expect(world.pins.pins == nil)
        await world.expectOut("list", "list")
        await world.answer(0)
        #expect(world.pins.pins == nil)
        await world.answer(0)
        #expect(world.shown == [3])
    }

    @Test func aRefusalOfTheChannelHidesThePins() async {
        let world = await PinWorld()
        let refusal = PinServer.Failure.answer(404, "channel.not_found")
        await world.server.refusePages(404)
        await world.server.fail(refusal, refusal, refusal, refusal)
        await world.feed.loadLatest()
        #expect(world.pins.pins == nil)
        // The list shown may have been newer than the refusal, so it is asked for once more.
        #expect(await eventually { await !world.server.out().isEmpty })
        await world.server.answerAll()
        await world.pins.idle()
        await world.expectQuiet()
        #expect(world.pins.pins == nil)
        // The channel can be read again: so can the pins, by a read of their own.
        await world.server.hold()
        await world.server.forgetFailures()
        await world.server.refusePages(nil)
        await world.feed.loadLatest()
        #expect(world.pins.pins == nil)
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [3])
    }

    @Test func aSecondRefusalOfTheChannelHidesPinsReadSince() async {
        let world = await PinWorld()
        await world.server.refusePages(404)
        // The page, then a reaction or a thread; the feed knows of the refusal both times.
        for refuse in [{ _ = await $0.loadLatest() }, { _ = $0.noteRefused(askedAt: $0.accessMoment) }]
            as [@MainActor (MessageFeed) async -> Void] {
            await world.feed.loadLatest()
            await quiet()
            world.pins.refetch()
            await world.server.answerAll()
            await world.pins.idle()
            #expect(world.shown == [3])
            #expect(world.feed.accessRefused)
            await world.server.hold()
            await refuse(world.feed)
            #expect(world.pins.pins == nil)
        }
    }

    @Test func aListRefusedForGoodIsNotAskedWithoutEnd() async {
        let world = await PinWorld()
        let before = await world.server.lists()
        let refusal = PinServer.Failure.answer(403, "channel.forbidden")
        await world.server.fail(refusal, refusal, refusal, refusal)
        await world.server.answerAll()
        world.pins.refetch()
        // The rows of the feed can be read all the time, and each such answer is a reason to try again.
        for _ in 0..<8 {
            await world.pins.idle()
            await world.feed.loadLatest()
        }
        await world.pins.idle()
        #expect(await eventually { await world.server.lists() == before + 4 })
        await world.expectQuiet()
        #expect(world.pins.pins == nil)
        // A connect begins anew.
        await world.server.fail(refusal, refusal, refusal, refusal)
        world.pins.refetch()
        for _ in 0..<8 {
            await world.pins.idle()
            await world.feed.loadLatest()
        }
        await world.pins.idle()
        #expect(await eventually { await world.server.lists() == before + 8 })
    }

    @Test func theFeedHearsOfEachRefusalOnce() async {
        let world = await PinWorld()
        let refusal = PinServer.Failure.answer(403, "channel.forbidden")
        await world.server.fail(refusal, refusal)
        world.pins.refetch()
        for isLast in [false, true] {
            // The feed hears of it and reads its rows again by itself. They come, so the list is worth another try.
            var pages = await world.server.pages
            await world.expectOut("list")
            await world.answer()
            await world.expectOut("list")
            #expect(await world.server.pages > pages)
            await quiet()
            // Still refused: that is no news.
            pages = await world.server.pages
            await world.answer()
            await world.expectNoneOut()
            #expect(await world.server.pages == pages)
            #expect(world.pins.pins == nil)
            // An event brings a list that can be read; the next refusal is news again.
            await world.store.handle(await world.server.pin(4))
            await world.expectOut("list")
            await world.answer()
            #expect(world.shown == [4, 3])
            if isLast { break }
            await world.server.fail(refusal, refusal)
            await world.store.handle(await world.server.pin(4))
        }
    }

    /// The channel came back after the press was made: its own read decides.
    @Test func aRefusalFromBeforeAReturnAsksOnceMore() async {
        let world = await PinWorld()
        await world.server.fail(.answer(404, "channel.not_found"), .answer(500, "internal"))
        world.press(4)
        await world.expectOut("pin 4")
        await world.store.connect()
        await world.expectOut("pin 4", "list")
        await world.answer(1)
        await world.answer(0)
        #expect(!world.feed.accessRefused)
        #expect(world.pins.pins == nil)
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [3])
    }

    @Test func anOlderRefusalDoesNotHide() async {
        let world = await PinWorld()
        await world.server.fail(.answer(404, "channel.not_found"))
        world.pins.refetch()
        await world.expectOut("list")
        world.press(4)
        await world.expectOut("list", "pin 4")
        await world.answer(1)
        await world.answer(0)
        #expect(world.shown == [4, 3])
        #expect(!world.feed.accessRefused)
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [4, 3])
        #expect(world.pins.loadFailure == nil)
    }

    @Test func aRemovalTakesThePinsAtOnce() async {
        let world = await PinWorld()
        world.pins.refetch()
        await world.expectOut("list")
        await world.server.unlist()
        world.directory.forget(channels: [channel])
        #expect(world.pins.pins == nil)
        #expect(world.pins.count == 0)
        #expect(!world.pins.loading)
        #expect(world.pins.loadFailure != nil)
        await world.answer()
        #expect(world.pins.pins == nil)
        // The screen asks for the channel again: a new feed, which knows nothing.
        let next = world.directory.feed(for: channel, authorID: ada)!
        #expect(next !== world.feed)
        #expect(next.pins.pins == nil)
    }

    @Test func aRemovalByItsEventTakesThePins() async {
        let world = await PinWorld()
        await world.server.unlist()
        await world.store.handle(
            event("channel:removed", #"{"channelIds":["\#(channel)"],"workspaceSlug":"team","reason":"member_removed"}"#))
        #expect(world.pins.pins == nil)
        #expect(world.directory.keptFeed(channel) == nil)
    }

    @Test func aSignOutAndAnotherWorkspaceLeaveNothing() async {
        for end in [{ $0.reset() }, { $0.leaveWorkspace() }] as [@MainActor (ChannelDirectory) -> Void] {
            let world = await PinWorld()
            await world.server.fail(.lost(stored: false))
            world.press(4)
            await world.expectOut("pin 4")
            world.pins.notice = .forbidden
            end(world.directory)
            #expect(world.pins.pins == nil)
            #expect(world.pins.notice == nil)
            await world.answer()
            #expect(world.pins.notice == nil)
            await world.expectQuiet()
        }
    }

    @Test func nothingComesBackAfterTheEnd() async {
        let world = await PinWorld()
        world.pins.refetch()
        await world.expectOut("list")
        world.press(4)
        await world.expectOut("list", "pin 4")
        await world.server.fail(.answer(500, "internal"))
        world.press(5)
        await world.expectOut("list", "pin 4", "pin 5")
        world.pins.retire()
        for _ in 0..<3 { await world.answer() }
        let added = await world.server.pin(2)
        await world.store.handle(added)
        world.pins.applyMessageDeleted(messageID: messageID(3))
        world.pins.noteChannelRefused()
        world.pins.noteChannelGranted()
        world.pins.refetch()
        await world.pins.load()
        world.press(1)
        #expect(world.pins.pins == nil)
        #expect(world.pins.notice == nil)
        #expect(!world.pins.loading)
        await world.expectQuiet()
    }

    // MARK: reads

    @Test func anEventDuringTheReadIsLaidOverItsAnswer() async {
        let world = await PinWorld(pinned: [3, 2])
        world.pins.refetch()
        await world.expectOut("list")
        await world.store.handle(await world.server.pin(4))
        await world.store.handle(await world.server.unpin(2))
        #expect(world.shown == [4, 3])
        await world.answer()
        #expect(world.shown == [4, 3])
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [4, 3])
        await world.expectQuiet()
    }

    @Test func aBurstOfEventsCostsOneReadMore() async {
        let world = await PinWorld()
        world.pins.refetch()
        await world.expectOut("list")
        for seq in [1, 2, 4, 5] { await world.store.handle(await world.server.pin(seq)) }
        await world.answer()
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [5, 4, 2, 1, 3])
        await world.expectQuiet()
    }

    @Test func aReconnectReplacesTheReadThatIsOut() async {
        let world = await PinWorld()
        world.pins.refetch()
        await world.expectOut("list")
        // Its event was missed.
        _ = await world.server.pin(4)
        await world.store.connect()
        await world.expectOut("list", "list")
        await world.answer(1)
        #expect(world.shown == [4, 3])
        await world.answer(0)
        #expect(world.shown == [4, 3])
        await world.expectQuiet()
    }

    @Test func aFailedReadIsNotRepeatedByItself() async {
        let world = await PinWorld()
        await world.server.fail(.answer(503, "unavailable"), .unreachable, .unreadable)
        for _ in 0..<3 {
            world.pins.refetch()
            await world.expectOut("list")
            await world.answer()
            #expect(world.shown == [3])
            #expect(world.pins.loadFailure != nil)
            await world.expectQuiet()
        }
    }

    @Test func closingTheSheetDoesNotStopTheRead() async {
        let world = await PinWorld()
        _ = await world.server.pin(4)
        let sheet = Task { await world.pins.load() }
        await world.expectOut("list")
        sheet.cancel()
        // Opened again, it joins that read.
        let next = Task { await world.pins.load() }
        await world.expectQuiet()
        await world.answer()
        await next.value
        #expect(world.shown == [4, 3])
        #expect(world.pins.loadFailure == nil)
        await world.expectQuiet()
    }

    @Test func aQuickWayThereAndBackShowsTheRightPins() async {
        let world = await PinWorld()
        let other = world.directory.feed(for: secondChannel, authorID: ada)!
        _ = await world.server.pin(4)
        await world.feed.beginVisit(unread: nil)
        await other.beginVisit(unread: nil)
        await world.feed.beginVisit(unread: nil)
        await world.server.answerAll()
        await world.pins.idle()
        await other.pins.idle()
        #expect(world.shown == [4, 3])
        #expect(seqs(other.pins) == [])
        #expect(!world.pins.loading && !other.pins.loading)
    }

    // MARK: the server's limit

    @Test func readsWaitForAllOfTheServersTime() async {
        let world = await PinWorld()
        await world.server.fail(.limited(7_200_000))
        world.pins.refetch()
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [3])
        for seq in [4, 5] { await world.store.handle(await world.server.pin(seq)) }
        #expect(world.shown == [5, 4, 3])
        await world.store.connect()
        await world.pins.load()
        world.clock.advance(by: .seconds(7199))
        await world.expectQuiet()
        #expect(await world.server.out().isEmpty)
        world.clock.advance(by: .seconds(1))
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [5, 4, 3])
        #expect(world.pins.loadFailure == nil)
        await world.expectQuiet()
    }

    @Test func aReadFromBeforeThePauseMayFinish() async {
        let world = await PinWorld()
        _ = await world.server.pin(4)
        world.pins.refetch()
        await world.expectOut("list")
        await world.server.fail(.limited(60_000))
        world.press(5)
        await world.expectOut("list", "pin 5")
        await world.answer(1)
        world.pins.refetch()
        #expect(world.pins.loading)
        await world.answer()
        #expect(world.shown == [4, 3])
        await world.expectQuiet()
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
    }

    @Test func aLimitWithoutATimeStillHoldsTheReadsBack() async {
        let world = await PinWorld()
        await world.server.fail(.answer(429, "request.rate_limited"))
        world.pins.refetch()
        await world.expectOut("list")
        await world.store.handle(await world.server.pin(4))
        await world.answer()
        world.clock.advance(by: .seconds(9))
        await world.expectNoneOut()
        world.clock.advance(by: .seconds(1))
        await world.expectOut("list")
    }

    @Test func theLimitOfAReplacedReadCounts() async {
        let world = await PinWorld()
        await world.server.fail(.limited(60_000), .answer(500, "internal"))
        world.pins.refetch()
        await world.expectOut("list")
        world.pins.refetch()
        await world.expectOut("list", "list")
        await world.answer(0)
        await world.answer(0)
        await world.store.handle(await world.server.pin(4))
        await world.expectQuiet()
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
    }

    @Test func aShorterLimitDoesNotCutALongerOne() async {
        let world = await PinWorld()
        await world.server.fail(.limited(90_000))
        world.pins.refetch()
        await world.expectOut("list")
        await world.answer()
        await world.server.fail(.limited(1_000))
        world.press(4)
        await world.expectOut("pin 4")
        await world.answer()
        await world.store.handle(await world.server.pin(5))
        world.clock.advance(by: .seconds(89))
        await world.expectQuiet()
        world.clock.advance(by: .seconds(1))
        await world.expectOut("list")
    }

    @Test func thePauseIsOfTheSignInAndNotOfOneChannel() async {
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let (server, clock) = (PinServer(pinned: [3]), ManualClock())
        let session: SessionClient = client(server, tokens)
        let outbox = Outbox(client: session.current, accountID: ada)
        let directory = ChannelDirectory(client: session, outbox: { outbox }, clock: clock)
        await directory.load(workspace: "team")
        let first = directory.feed(for: channel, authorID: ada)!
        await server.fail(.limited(60_000))
        await first.pins.load()
        #expect(first.pins.loadFailure != nil)
        let second = directory.feed(for: secondChannel, authorID: ada)!
        await second.beginVisit(unread: nil)
        // Nothing is on its way, so nothing may turn without end.
        #expect(second.pins.loadFailure != nil)
        #expect(!second.pins.loading)
        #expect(await server.asked.map(\.name) == ["list"])
        clock.advance(by: .seconds(60))
        #expect(await eventually { await second.pins.pins == [] })
        #expect(await server.asked.map(\.name) == ["list", "b list"])
    }

    @Test func afterThePauseOnlyAFeedOnScreenReads() async {
        let world = await PinWorld()
        let screen = MessageFeed.ReadingScreen(window: UUID(), id: UUID())
        world.feed.endVisit()
        await world.server.answerAll()
        await world.feed.beginVisit(unread: nil, on: screen)
        await world.pins.idle()
        await world.server.hold()
        await world.server.fail(.limited(60_000))
        world.pins.refetch()
        await world.expectOut("list")
        await world.answer()
        await world.store.handle(await world.server.pin(4))
        // A thread covers it.
        world.feed.endVisit(leaving: false, on: screen)
        world.clock.advance(by: .seconds(60))
        #expect(await eventually { await !world.pins.isWaiting })
        await world.expectNoneOut()
        #expect(await world.feed.returnToVisit(unread: nil, on: screen))
        await world.expectOut("list")
    }

    // MARK: copies

    @Test func aCopyFromTheFeedIsShownAndKept() async {
        let world = await PinWorld()
        _ = await world.server.edit(3)
        await world.feed.loadLatest()
        #expect(world.pins.pins?.first?.message.body == "v2")
        await world.expectQuiet()
    }

    @Test func aLateEventDoesNotBringTheOldTextBack() async {
        let world = await PinWorld()
        let added = await world.server.pin(4)
        _ = await world.server.edit(4)
        await world.feed.loadLatest()
        world.pins.refetch()
        await world.expectOut("list")
        await world.store.handle(added)
        #expect(world.shown == [4, 3])
        #expect(world.pins.pins?.first?.message.body == "v2")
        await world.answer()
        #expect(world.pins.pins?.first?.message.body == "v2")
    }

    @Test func anOlderListDoesNotBringTheOldTextBack() async {
        let world = await PinWorld()
        world.pins.copiesLimit = 1
        world.pins.refetch()
        await world.expectOut("list")
        await world.store.handle(await world.server.edit(3))
        // More copies than are kept: the one on screen is not forgotten.
        world.pins.applyMessageUpdated(FeedMessage(
            id: messageID(5), clientMsgId: messageID(5), seq: 5, authorId: grace, body: "v9", createdAt: .now, version: 9))
        await world.answer()
        #expect(world.pins.pins?.first?.message.body == "v2")
        #expect(world.pins.copies.count <= 1)
    }

    @Test func theTextShownIsNeverReplacedByAnOlderOne() async {
        let world = await PinWorld()
        let old = world.pins.pins![0]
        world.pins.copiesLimit = 1
        for late in [{ $0.applyPinAdded(old) }, { $0.applyMessageUpdated(old.message) }] as [@MainActor (ChannelPins) -> Void] {
            await world.store.handle(await world.server.edit(3))
            let body = world.pins.pins?.first?.message.body
            world.pins.applyMessageUpdated(FeedMessage(
                id: messageID(5), clientMsgId: messageID(5), seq: 5, authorId: grace, body: "v9", createdAt: .now,
                version: 9))
            #expect(world.pins.copies[old.messageID] == nil)
            late(world.pins)
            #expect(world.pins.pins?.first?.message.body == body)
        }
    }

    @Test func theTextOfAPinTakenAwayIsRemembered() async {
        let world = await PinWorld()
        let late = await world.server.pin(4)
        _ = await world.server.edit(4)
        let newer = await world.server.pin(4)
        let removed = await world.server.unpin(4)
        // No list is loaded that would know the text.
        world.pins.noteChannelRefused()
        await world.expectOut("list")
        for event in [newer, removed, late] { await world.store.handle(event) }
        await world.answer()
        #expect(world.pins.pins?.first?.message.body == "v2")
    }

    @Test func aDeletedMessageNeverComesBack() async {
        let world = await PinWorld()
        let added = await world.server.pin(4)
        world.pins.refetch()
        await world.expectOut("list")
        await world.store.handle(await world.server.delete(4))
        await world.store.handle(added)
        #expect(world.shown == [3])
        await world.answer()
        #expect(world.shown == [3])
        await world.expectOut("list")
        // Learned from a page.
        _ = await world.server.delete(3)
        await world.feed.loadLatest()
        #expect(world.shown == [])
    }

    // MARK: presses

    @Test func aPressGoesOutDuringThePause() async {
        let world = await PinWorld()
        await world.server.fail(.limited(60_000))
        world.pins.refetch()
        await world.expectOut("list")
        await world.answer()
        world.press(4)
        await world.expectOut("pin 4")
        await world.answer()
        #expect(world.shown == [4, 3])
        #expect(world.pins.notice == nil)
        await world.expectQuiet()
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
    }

    @Test func aLimitedPressHoldsTheReadsBack() async {
        let world = await PinWorld()
        await world.server.fail(.limited(60_000))
        world.press(4)
        await world.expectOut("pin 4")
        await world.answer()
        #expect(world.pins.notice == .pinFailed)
        await world.store.handle(await world.server.pin(5))
        await world.expectNoneOut()
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
        await world.answer()
        // By itself it asks for no list.
        await world.server.fail(.limited(60_000))
        world.press(2)
        await world.expectOut("pin 2")
        await world.answer()
        world.clock.advance(by: .seconds(60))
        await world.expectNoneOut()
        #expect(await world.server.asked.count { $0.name == "pin 4" } == 1)
    }

    @Test func aSecondPressWhileTheFirstIsOutSendsNothing() async {
        let world = await PinWorld()
        world.press(4)
        await world.expectOut("pin 4")
        world.press(4)
        await world.expectQuiet()
        // The other wish is a press of its own.
        world.press(4, on: false)
        await world.expectOut("pin 4", "unpin 4")
    }

    @Test func aPressCanBeRepeatedOnceItsEventCame() async {
        let world = await PinWorld()
        world.press(4)
        await world.expectOut("pin 4")
        await world.store.handle(await world.server.pin(4))
        await world.store.handle(await world.server.unpin(4))
        await world.expectOut("pin 4", "list")
        world.press(4)
        await world.expectOut("pin 4", "list", "pin 4")
    }

    @Test func anAnswerNeverOverridesALaterEvent() async {
        let world = await PinWorld()
        world.press(4)
        await world.expectOut("pin 4")
        await world.store.handle(await world.server.unpin(4))
        await world.expectOut("pin 4", "list")
        await world.answer(0)
        #expect(world.shown == [3])
    }

    @Test func anAnswerNeverOverridesAListAskedLater() async {
        let world = await PinWorld()
        world.press(4)
        await world.expectOut("pin 4")
        // Its event was missed.
        _ = await world.server.unpin(4)
        world.pins.refetch()
        await world.expectOut("pin 4", "list")
        await world.answer(1)
        #expect(world.shown == [3])
        await world.answer(0)
        #expect(world.shown == [3])
    }

    @Test func aPressRefusedByTheChannelHidesThePins() async {
        let world = await PinWorld()
        await world.server.refusePages(404)
        await world.server.fail(.answer(404, "channel.not_found"))
        world.press(4)
        await world.expectOut("pin 4")
        await world.answer()
        #expect(world.pins.notice == .pinFailed)
        #expect(world.pins.pins == nil)
        #expect(world.feed.accessRefused)
        await world.expectQuiet()
    }

    @Test func anOldRefusalOfAPressHidesNothing() async {
        let world = await PinWorld()
        await world.server.fail(.answer(404, "channel.not_found"))
        world.press(3, on: false)
        await world.expectOut("unpin 3")
        world.pins.refetch()
        await world.expectOut("unpin 3", "list")
        await world.answer(1)
        await world.answer(0)
        #expect(world.pins.notice == .unpinFailed)
        #expect(world.shown == [3])
        #expect(!world.feed.accessRefused)
        await world.expectOut("list")
    }

    @Test func aRefusalAboutTheMessageHidesNothing() async {
        let world = await PinWorld()
        await world.server.fail(.answer(404, "message.not_found"))
        world.press(4)
        await world.expectOut("pin 4")
        await world.answer()
        #expect(world.pins.notice == .messageNotFound)
        #expect(world.shown == [3])
        await world.expectOut("list")
    }

    @Test func aPressThatNeverLeftFailsAtOnce() async {
        let world = await PinWorld()
        await world.server.fail(.unreachable)
        world.press(3, on: false)
        await world.expectOut("unpin 3")
        await world.answer()
        #expect(world.pins.notice == .unpinFailed)
        await world.expectNoneOut()
    }

    fileprivate struct Lost: Sendable {
        let on: Bool
        let failure: PinServer.Failure
        var list: PinServer.Failure?
        let notice: ChannelPins.Notice?
    }

    @Test(arguments: [
        Lost(on: true, failure: .lost(stored: true), notice: nil),
        Lost(on: true, failure: .lost(stored: false), notice: .pinFailed),
        Lost(on: false, failure: .lost(stored: true), notice: nil),
        Lost(on: false, failure: .lost(stored: false), notice: .unpinFailed),
        Lost(on: true, failure: .unreadable, notice: nil),
        Lost(on: true, failure: .answer(503, "unavailable"), notice: .pinFailed),
        Lost(on: true, failure: .answer(408, "timeout"), notice: .pinFailed),
        Lost(on: true, failure: .lost(stored: true), list: .answer(503, "unavailable"), notice: .unclear),
        Lost(on: true, failure: .lost(stored: true), list: .unreachable, notice: .unclear),
    ]) private func aLostAnswerIsSettledByTheNextList(_ lost: Lost) async {
        let world = await PinWorld()
        world.pins.refetch()
        await world.expectOut("list")
        await world.server.fail(lost.failure)
        world.press(lost.on ? 4 : 3, on: lost.on)
        await world.expectOut("list", lost.on ? "pin 4" : "unpin 3")
        await world.answer(1)
        // The list that is out was asked for before: it tells nothing.
        await world.answer(0)
        #expect(world.pins.notice == nil)
        await world.expectOut("list")
        #expect(world.pins.notice == nil)
        if let list = lost.list {
            // The one that would tell fails.
            await world.server.fail(list)
            world.pins.refetch()
            await world.expectOut("list", "list")
            await world.answer(0)
            #expect(world.pins.notice == nil)
        }
        await world.answer()
        #expect(world.pins.notice == lost.notice)
        await world.expectQuiet()
    }

    @Test func anOlderListThatFailsDoesNotSettleALostAnswer() async {
        let world = await PinWorld()
        await world.server.fail(.answer(500, "internal"), .lost(stored: true))
        world.pins.refetch()
        await world.expectOut("list")
        world.press(4)
        await world.expectOut("list", "pin 4")
        await world.answer(1)
        await world.answer(0)
        #expect(world.pins.notice == nil)
        await world.expectOut("list")
        await world.answer()
        #expect(world.pins.notice == nil)
        #expect(world.shown == [4, 3])
    }

    @Test func anEventDoesNotSettleALostAnswer() async {
        let world = await PinWorld()
        await world.server.fail(.lost(stored: false))
        world.press(4)
        await world.expectOut("pin 4")
        await world.answer()
        await world.expectOut("list")
        // Somebody else pins it after that list was read.
        await world.store.handle(await world.server.pin(4))
        #expect(world.shown == [4, 3])
        await world.answer()
        #expect(world.pins.notice == .pinFailed)
        #expect(world.shown == [4, 3])
    }

    @Test func aLostAnswerIsToldWhenNoReadCanCome() async {
        // The pause is there already.
        var world = await PinWorld()
        await world.server.fail(.limited(60_000), .lost(stored: true))
        world.pins.refetch()
        await world.expectOut("list")
        await world.answer()
        world.press(4)
        await world.expectOut("pin 4")
        await world.answer()
        #expect(world.pins.notice == .unclear)
        world.pins.notice = nil
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
        await world.answer()
        #expect(world.pins.notice == nil)
        #expect(world.shown == [4, 3])

        // It begins while only a list from before the loss is out.
        world = await PinWorld()
        await world.server.fail(.limited(60_000), .answer(500, "internal"), .lost(stored: true))
        world.pins.refetch()
        await world.expectOut("list")
        world.pins.refetch()
        await world.expectOut("list", "list")
        world.press(4)
        await world.expectOut("list", "list", "pin 4")
        await world.answer(2)
        #expect(world.pins.notice == nil)
        await world.answer(0)
        #expect(world.pins.notice == .unclear)

        // The channel is refused meanwhile.
        world = await PinWorld()
        await world.server.fail(.lost(stored: true))
        world.press(4)
        await world.expectOut("pin 4")
        await world.answer()
        await world.expectOut("list")
        world.feed.noteRefused()
        #expect(world.pins.notice == .unclear)
    }

    @Test func aNewerPressTakesThePlaceOfALostOne() async {
        let world = await PinWorld()
        await world.server.fail(.lost(stored: true))
        world.press(4)
        await world.expectOut("pin 4")
        await world.answer()
        await world.expectOut("list")
        world.press(4, on: false)
        await world.expectOut("list", "unpin 4")
        await world.answer(1)
        await world.answer(0)
        await world.expectOut("list")
        await world.answer()
        #expect(world.pins.notice == nil)
        #expect(world.shown == [3])
    }

    // MARK: any order

    @Test(arguments: 0..<150) func anyOrderEndsAtTheServersList(seed: UInt64) async {
        await PinChaos(seed: seed).run()
    }
}

/// Events, answers, presses, refusals, limits, reconnects and ends in random order. What may show is worked out from
/// the server's side of it.
@MainActor
private final class PinChaos {
    private let seed: UInt64
    private var random: SeededRandom
    private let server = PinServer(pinned: [2, 1])
    private let clock = ManualClock()
    private var pause = PinsPause()
    private var pins: ChannelPins
    private var log: [String] = []

    /// Whose request each one was.
    private var owners: [ChannelPins] = []
    private var events: [SocketEvent] = []
    private var isUp = true
    private var quietUntil: ContinuousClock.Instant
    /// All of this feed and of nobody before it: where its requests begin, the last refusal, the last list that
    /// came, and the newest request answered in full.
    private var (begin, refused, landed, proved) = (0, -1, -1, -1)
    private var lost: [Int: (on: Bool, from: Int)] = [:]
    private var versions: [Int: Int] = [:]
    private var gone: Set<Int> = []

    init(seed: UInt64) {
        self.seed = seed
        random = SeededRandom(mixing: seed)
        quietUntil = clock.now
        pins = ChannelPins(
            client: client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            channelID: channel, clock: clock)
        pins.attach(to: nil, pause: pause)
    }

    private var text: Comment { "seed \(seed): \(log.joined(separator: ", "))" }

    func run() async {
        await server.hold()
        pins.refetch()
        await sync()
        for _ in 0..<45 {
            pins.notice = nil
            await step()
            await sync()
            check()
        }
        // All that was asked for comes, and one more list.
        await server.forgetFailures()
        events = []
        // A limit among the answers begins one more pause.
        for _ in 0..<2 {
            await pass(.seconds(200))
            pins.refetch()
            await sync()
            while let index = await server.out().first { await receive(index) }
        }
        let rows = await server.rows
        #expect(seqs(pins) == rows, text)
        #expect(pins.loadFailure == nil && !pins.loading, text)
        log.append("end")
        check()
    }

    private func pick(_ count: Int) -> Int { Int.random(in: 0..<count, using: &random) }

    /// Until every request made has reached the server.
    private func sync() async {
        let before = owners.count
        var made: Int { owners.filter { $0 !== pins }.count + pins.traffic.asked }
        #expect(await eventually { await self.server.asked.count >= made }, text)
        let asked = await server.asked
        for _ in before..<max(before, asked.count) { owners.append(pins) }
        if clock.now < quietUntil {
            #expect(!asked[before...].contains { $0.name == "list" }, "a list during the pause: \(text)")
        }
    }

    private func check() {
        let shown = pins.pins
        if refused > landed { #expect(shown == nil, text) }
        for pin in shown ?? [] {
            let seq = Int(pin.message.seq ?? 0)
            #expect(!gone.contains(seq), text)
            #expect(pin.message.version >= versions[seq] ?? 0, "an older text: \(text)")
            versions[seq] = pin.message.version
        }
        #expect(Set(pins.pinnedIDs).count == pins.count, text)
    }

    private func enter() async {
        (begin, refused, landed, proved) = (await server.asked.count, -1, -1, -1)
        (lost, versions, gone) = ([:], [:], [])
    }

    private func pass(_ time: Duration) async {
        clock.advance(by: time)
        if clock.now >= quietUntil { #expect(await eventually { await !self.pins.isWaiting }, text) }
        await sync()
    }

    private func hear(_ event: SocketEvent) {
        struct Copy: Decodable { let message: RealtimeMessage }
        struct Added: Decodable { let pin: RealtimePin }
        struct Removed: Decodable { let messageId: String }
        switch event.name {
        case "pin:added":
            pins.applyPinAdded(try! event.argument(Added.self).pin.channelPin!)
        case "pin:removed":
            pins.applyPinRemoved(messageID: try! event.argument(Removed.self).messageId)
        default:
            let message = try! event.argument(Copy.self).message.feedMessage!
            let seq = Int(message.seq!)
            if event.name == "message:deleted" {
                gone.insert(seq)
                pins.applyMessageDeleted(messageID: message.id)
            } else {
                versions[seq] = max(versions[seq] ?? 0, message.version)
                pins.applyMessageUpdated(message)
            }
        }
    }

    private func press(_ seq: Int, on: Bool) async {
        switch pick(8) {
        case 0: await server.fail(.lost(stored: true))
        case 1: await server.fail(.lost(stored: false))
        case 2: await server.fail(.limited(90_000))
        case 3: await server.fail(.answer(404, "channel.not_found"))
        case 4: await server.fail(.unreachable)
        default: break
        }
        let asked = pins.traffic.asked
        Task { if on { await pins.pin(messageID: messageID(seq)) } else { await pins.unpin(messageID: messageID(seq)) } }
        await quiet(rounds: 1)
        // A later wish takes the place of the one before.
        if pins.traffic.asked > asked { lost[seq] = nil }
        await sync()
        await server.forgetFailures()
    }

    private func receive(_ index: Int) async {
        let asked = await server.asked
        let (request, owner) = (asked[index], owners[index])
        log.append("answer \(index) \(request.name) \(request.failure.map { "\($0)" } ?? "")")
        let isMine = owner === pins
        let isList = request.name == "list"
        let lastList = asked.lastIndex { $0.name == "list" }
        // One that a later read has replaced says nothing.
        let isCurrent = isMine && (!isList || index == lastList && index >= refused)
        /// A list that is out and can still tell.
        let listOut = lastList.flatMap { asked[$0].isOut && $0 != index && $0 >= max(begin, refused) ? $0 : nil } ?? -1
        var expected: ChannelPins.Notice??
        func due(_ which: (Int) -> Bool) -> [(seq: Int, on: Bool)] {
            let ids = lost.filter { which($0.value.from) }
            for id in ids.keys { lost[id] = nil }
            return ids.map { ($0.key, $0.value.on) }
        }

        // What it means, by what is known before it.
        if case .limited? = request.failure {
            // It counts for the sign-in, whichever feed had asked.
            if !isOver(owner) { quietUntil = max(quietUntil, clock.now + .seconds(90)) }
            // Of another feed's limit this one hears when it wants a list.
            if isMine, !due({ $0 > listOut }).isEmpty, isList { expected = .some(.unclear) }
        }
        var refuses = false
        if case .answer(let status, _)? = request.failure, status == 404 { refuses = isCurrent && index > proved }
        if refuses {
            refused = asked.count
            let told = !due { _ in true }.isEmpty
            if isList { expected = .some(told ? .unclear : nil) }
        } else if isCurrent, isList {
            let settled = due { $0 <= index }
            if let rows = request.rows {
                expected = .some(settled.contains { rows.contains($0.seq) != $0.on } ? .pinFailed : nil)
            } else if !settled.isEmpty || expected == nil {
                expected = .some(settled.isEmpty ? nil : .unclear)
            }
        }
        if isCurrent, request.failure == nil {
            proved = max(proved, index)
            if isList { landed = index }
        }
        if isMine, !isList, case .lost? = request.failure {
            let parts = request.name.split(separator: " ")
            let isLatest = !asked[(index + 1)...].contains { $0.name.hasSuffix(" \(parts[1])") }
            if isLatest {
                if clock.now < quietUntil, listOut < 0 {
                    expected = .some(.unclear)
                } else {
                    lost[Int(parts[1])!] = (parts[0] == "pin", asked.count)
                }
            }
        }

        let answered = owner.traffic.answered
        pins.notice = nil
        await server.answer(index)
        #expect(await eventually { await owner.traffic.answered > answered }, text)
        // With no list out, what is lost waits for the one just asked for; in a pause there is none.
        if clock.now < quietUntil, await !listIsOut(), !lost.isEmpty {
            _ = due { _ in true }
            expected = .some(.unclear)
        }
        if case .some(let expected) = expected {
            #expect((pins.notice == nil) == (expected == nil), "\(String(describing: pins.notice)): \(text)")
        }
        if !isMine { #expect(owner.pins == nil && owner.notice == nil, text) }
        await sync()
        check()
    }

    private func listIsOut() async -> Bool {
        let asked = await server.asked
        return asked[max(begin, refused)...].last { $0.name == "list" }?.isOut == true
    }

    private var over: [ObjectIdentifier] = []
    /// Of an earlier sign-in.
    private func isOver(_ owner: ChannelPins) -> Bool { over.contains(ObjectIdentifier(owner)) }

    private func step() async {
        let seq = 1 + pick(4)
        let isAlive = await !server.isGone(seq)
        switch pick(20) {
        case 0, 1:
            guard isAlive else { return }
            log.append("they pin \(seq)")
            events.append(await server.pin(seq))
        case 2:
            guard isAlive else { return }
            log.append("they unpin \(seq)")
            events.append(await server.unpin(seq))
        case 3:
            guard isAlive else { return }
            log.append("they edit \(seq)")
            events.append(await server.edit(seq))
        case 4:
            guard isAlive, pick(3) == 0 else { return }
            log.append("they delete \(seq)")
            events.append(await server.delete(seq))
        case 5...7:
            guard isUp, !events.isEmpty else { return }
            // Now and then out of order.
            let event = events.remove(at: pick(4) == 0 ? events.count - 1 : 0)
            log.append("hears \(event.name)")
            hear(event)
        case 8...12:
            let out = await server.out()
            if let index = out.randomElement(using: &random) { await receive(index) }
        case 13:
            log.append("the next fails")
            let failures: [PinServer.Failure] = [
                .answer(503, "unavailable"), .unreachable, .answer(404, "channel.not_found"), .limited(90_000),
            ]
            await server.forgetFailures()
            await server.fail(failures.randomElement(using: &random)!)
            pins.refetch()
            await sync()
            await server.forgetFailures()
        case 14:
            log.append("pin \(seq)")
            await press(seq, on: true)
        case 15:
            log.append("unpin \(seq)")
            await press(seq, on: false)
        case 16:
            log.append(isUp ? "drop" : "connect")
            isUp.toggle()
            if isUp { pins.refetch() } else { events = [] }
        case 17:
            log.append("the channel is refused")
            refused = await server.asked.count
            lost = [:]
            pins.noteChannelRefused()
            if pick(2) == 0 { pins.noteChannelGranted() }
        case 18:
            log.append("40 seconds")
            await pass(.seconds(40))
        default:
            guard pick(3) == 0 else { return }
            let isSignOut = pick(2) == 0
            log.append(isSignOut ? "another sign-in" : "removed and back")
            let old = pins
            old.retire()
            #expect(old.pins == nil && old.notice == nil, text)
            if isSignOut {
                pause = PinsPause()
                quietUntil = clock.now
                for owner in owners + [old] { over.append(ObjectIdentifier(owner)) }
            }
            pins = ChannelPins(
                client: client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
                channelID: channel, clock: clock)
            pins.attach(to: nil, pause: pause)
            events = []
            await enter()
            pins.refetch()
        }
    }
}
