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

private let window = UUID()

/// Presses and notices of one window, as most tests have them.
@MainActor
extension ChannelPins {
    func pin(messageID: String) async { await pin(messageID: messageID, in: window) }
    func unpin(messageID: String) async { await unpin(messageID: messageID, in: window) }
    var notice: Notice? {
        get { notices[window]?.last }
        set { notices[window] = newValue.map { [$0] } }
    }
}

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
        /// The press is about a deleted message.
        var isMissing = false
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
    /// The answer that is out is lost after all.
    func lose(_ place: Int) {
        let index = out()[place]
        asked[index].failure = .lost(stored: true)
    }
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
                asked[index].isMissing = true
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
        switch asked[index].failure {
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
        return (response, HTTPBody(Data(asOfApi(status, text).utf8)))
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
        // The feed cannot tell of the access: its pages do not come.
        await world.server.refusePages(503)
        await world.server.fail(.answer(404, "channel.not_found"))
        world.press(4)
        await world.expectOut("pin 4")
        world.pins.refetch()
        await world.expectOut("pin 4", "list")
        // The press was asked before the read: its refusal hides all the same, and nothing more is asked for.
        await world.answer(0)
        #expect(world.pins.pins == nil)
        await world.expectOut("list")
        await world.answer(0)
        #expect(world.pins.pins == nil)
        await world.expectNoneOut()

        // An event waits with it.
        await world.store.handle(await world.server.pin(5))
        #expect(world.pins.pins == nil && !world.pins.loading)
        await world.expectNoneOut()
        await world.server.refusePages(nil)
        await world.feed.loadLatest()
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
        // It would be refused too, and each refusal closes the channel anew.
        await world.expectNoneOut()
        // The channel can be read again: so can the pins, by a read of their own.
        await world.server.forgetFailures()
        await world.server.refusePages(nil)
        await world.feed.loadLatest()
        #expect(world.pins.pins == nil)
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [3])
    }

    /// The refusals of the feed's own pages, which come at any time, and those of the lists lead to no list.
    @Test func listsRefusedOneAfterTheOtherEnd() async {
        let world = await PinWorld()
        let refusal = PinServer.Failure.answer(404, "channel.not_found")
        await world.server.refusePages(404)
        await world.server.fail(refusal, refusal, refusal, refusal, refusal, refusal, refusal, refusal)
        world.pins.refetch()
        await world.expectOut("list")
        world.pins.refetch()
        await world.expectOut("list", "list")
        let lists = await world.server.lists()
        world.feed.noteRefused()
        for _ in 0..<2 {
            await world.answer()
            await world.feed.loadLatest()
        }
        await world.expectNoneOut()
        #expect(await world.server.lists() == lists)
        #expect(world.pins.pins == nil)
    }

    @Test func aSecondRefusalOfTheChannelHidesPinsReadSince() async {
        let world = await PinWorld()
        // The page, then a reaction or a thread; the feed knows of the refusal both times.
        for refuse in [{ _ = await $0.loadLatest() }, { _ = $0.noteRefused(askedAt: SavedOrder.next()) }]
            as [@MainActor (MessageFeed) async -> Void] {
            world.feed.noteRefused()
            await world.server.refusePages(nil)
            await world.feed.loadLatest()
            await world.server.answerAll()
            await quiet()
            #expect(world.shown == [3])
            #expect(!world.feed.accessRefused)
            await world.server.hold()
            await world.server.refusePages(404)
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
        #expect(await eventually { await world.server.lists() == before + 3 })
        await world.expectQuiet()
        #expect(world.pins.pins == nil)
        // A connect asks for nothing, a visit begins anew.
        world.pins.refetch()
        await world.expectQuiet()
        #expect(await world.server.lists() == before + 3)
        await world.server.forgetFailures()
        await world.server.fail(refusal, refusal, refusal, refusal)
        world.pins.renewTries()
        world.pins.refetch()
        for _ in 0..<8 {
            await world.pins.idle()
            await world.feed.loadLatest()
        }
        await world.pins.idle()
        #expect(await eventually { await world.server.lists() == before + 6 })
    }

    /// Each refusal closes the channel, the last one too. Its page opens it, which is worth another list until the tries
    /// are over.
    @Test func theChannelClosesWithEveryRefusalOfTheList() async {
        let world = await PinWorld()
        let refusal = PinServer.Failure.answer(403, "channel.forbidden")
        await world.server.fail(refusal, refusal, refusal)
        func refusedAndOpened() async { await answerAndOpen(world) }
        world.pins.refetch()
        for isLast in [false, true] {
            await world.expectOut("list")
            for _ in 0..<2 {
                await refusedAndOpened()
                await world.expectOut("list")
            }
            await refusedAndOpened()
            await world.expectNoneOut()
            #expect(world.pins.pins == nil)
            // An event brings a list that can be read; the next refusal is news again.
            await world.store.handle(await world.server.pin(4))
            await world.expectOut("list")
            await world.answer()
            #expect(world.shown == [4, 3])
            if isLast { break }
            await world.server.fail(refusal, refusal, refusal)
            await world.store.handle(await world.server.pin(4))
        }
    }

    /// The list is refused, the channel closes, and its page opens it.
    private func answerAndOpen(_ world: PinWorld) async {
        let closings = world.feed.closings
        await world.answer()
        #expect(world.feed.closings == closings + 1)
        // The pause between two checks grows.
        for _ in 0..<7 where world.feed.accessRefused {
            world.clock.advance(by: .seconds(10))
            await quiet()
        }
        #expect(!world.feed.accessRefused)
    }

    /// An event during a list that is then refused is news of its own, also after the tries.
    @Test func anEventDuringARefusedListAsksOnceMore() async {
        let world = await PinWorld()
        let refusal = PinServer.Failure.answer(403, "channel.forbidden")
        await world.server.fail(refusal, refusal, refusal, refusal)
        world.pins.refetch()
        for _ in 0..<3 {
            await world.expectOut("list")
            await answerAndOpen(world)
        }
        await world.expectNoneOut()
        await world.store.handle(await world.server.pin(4))
        await world.expectOut("list")
        await world.store.handle(await world.server.pin(4))
        await answerAndOpen(world)
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [4, 3])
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
        #expect(world.pins.pins == nil)
        await world.expectOut("list")
        #expect(!world.feed.accessRefused)
        await world.answer()
        #expect(world.shown == [3])
    }

    /// A press that was made later and succeeded does not tell whether the access was lost after it.
    @Test func aRefusedListHidesAlsoAfterALaterPressSucceeded() async {
        let world = await PinWorld()
        await world.server.fail(.answer(404, "channel.not_found"))
        world.pins.refetch()
        await world.expectOut("list")
        world.press(4)
        await world.expectOut("list", "pin 4")
        await world.answer(1)
        #expect(world.shown == [4, 3])
        await world.server.fail(.unreachable)
        await world.answer(0)
        #expect(world.pins.pins == nil)
        await world.expectOut("list")
        await world.answer()
        #expect(world.pins.pins == nil)
        world.pins.refetch()
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [4, 3])
    }

    @Test func aRefusedPressHidesAlsoAfterALaterPressSucceeded() async {
        let world = await PinWorld()
        world.pins.attach(to: nil, pause: ListsPause())
        await world.server.fail(.answer(404, "channel.not_found"))
        world.press(4)
        await world.expectOut("pin 4")
        world.press(5)
        await world.expectOut("pin 4", "pin 5")
        await world.answer(1)
        #expect(world.shown == [5, 3])
        await world.answer(0)
        #expect(world.pins.pins == nil)
    }

    @Test func theFeedHearsOfTheRefusalOfAReplacedRead() async {
        let world = await PinWorld()
        await world.server.fail(.answer(500, "internal"), .answer(403, "channel.forbidden"))
        for count in 1...3 {
            world.pins.refetch()
            #expect(await eventually { await world.server.out().count == count })
        }
        // The feed's own reads are over.
        await quiet(rounds: 30)
        let pages = await world.server.pages
        // Any other failure of a replaced read says nothing.
        await world.answer(0)
        await quiet(rounds: 30)
        #expect(world.shown == [3])
        #expect(await world.server.pages == pages)
        await world.answer(0)
        #expect(world.pins.pins == nil)
        #expect(await eventually { await world.server.pages > pages })
    }

    /// Replaced by a later read, which may fail or have been answered before the access was lost: the refusal counts all
    /// the same, until a read asked for after it.
    @Test func theRefusalOfAReplacedReadHides() async {
        for laterAnswers in [false, true] {
            let world = await PinWorld()
            await world.server.fail(.answer(403, "channel.forbidden"))
            world.pins.refetch()
            await world.expectOut("list")
            world.pins.refetch()
            await world.expectOut("list", "list")
            if laterAnswers { await world.answer(1) }
            await world.answer(0)
            #expect(world.pins.pins == nil)
            if !laterAnswers {
                // The page of the feed came, so the next one is out already.
                await world.expectOut("list", "list")
                await world.answer(0)
                #expect(world.pins.pins == nil)
            }
            await world.expectOut("list")
            await world.answer(0)
            #expect(world.shown == [3])
            await world.expectQuiet()
        }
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

    @Test func aLimitedListIsReadOnceAfterThePause() async {
        let world = await PinWorld()
        _ = await world.server.pin(4)
        await world.server.fail(.limited(60_000), .limited(1), .answer(500, "internal"))
        world.pins.refetch()
        await world.expectOut("list")
        await world.answer()
        await world.expectNoneOut()
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
        // Limited again, for a moment only: still no list right after the other.
        await world.answer()
        world.clock.advance(by: .milliseconds(999))
        await world.expectNoneOut()
        world.clock.advance(by: .milliseconds(1))
        await world.expectOut("list")
        // Any other failure is not repeated by itself.
        await world.answer()
        world.clock.advance(by: .seconds(600))
        await world.expectNoneOut()
    }

    @Test func aQueuedReadLooksAtThePauseAgain() async {
        let world = await PinWorld()
        let pause = ListsPause()
        world.pins.attach(to: nil, pause: pause)
        world.pins.refetch()
        #expect(world.pins.loading)
        // Another channel meets the limit before the request has left.
        pause.hold(until: world.clock.now + .seconds(60))
        await world.expectNoneOut()
        #expect(!world.pins.loading)
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [3])
        await world.expectQuiet()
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

    /// The read that took its place has ended already: one more follows the pause, by itself.
    @Test func theLimitOfAReplacedReadIsFollowedByARead() async {
        let world = await PinWorld()
        await world.server.fail(.limited(60_000))
        world.pins.refetch()
        await world.expectOut("list")
        world.pins.refetch()
        await world.expectOut("list", "list")
        await world.answer(1)
        #expect(world.shown == [3])
        await world.answer(0)
        await world.expectNoneOut()
        #expect(world.shown == [3] && world.pins.loadFailure == nil)
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
        await world.answer()
        world.clock.advance(by: .seconds(600))
        await world.expectNoneOut()
    }

    /// Replaced before it left: only the one in its place goes out, and no pause that begins between them can
    /// make the older one end it.
    @Test func aReplacedReadThatNeverLeftIsNotSent() async {
        let world = await PinWorld()
        let before = await world.server.lists()
        world.pins.refetch()
        world.pins.refetch()
        await world.expectOut("list")
        await quiet()
        #expect(await world.server.lists() == before + 1)
        await world.answer()
        #expect(world.shown == [3] && !world.pins.loading)
        await world.expectQuiet()
    }

    /// The socket came back, the read of then failed, and the one from before says "no": that is old news, but the
    /// list is gone, so it is asked for once more.
    @Test func anOldRefusalOfAReplacedReadIsFollowedByARead() async {
        let world = await PinWorld()
        await world.server.fail(.answer(403, "channel.forbidden"), .answer(500, "internal"))
        world.pins.refetch()
        await world.expectOut("list")
        await world.store.connect()
        await world.expectOut("list", "list")
        await world.answer(1)
        // Of after the connect: the old list went with it (UL-1121).
        #expect(world.pins.pins == nil && world.pins.loadFailure != nil)
        await quiet(rounds: 30)
        let pages = await world.server.pages
        await world.answer(0)
        #expect(world.pins.pins == nil)
        await world.expectOut("list")
        // The feed asks for its rows too.
        #expect(await world.server.pages == pages + 1)
        await world.answer()
        #expect(world.shown == [3])
        await world.expectQuiet()
    }

    /// Not of the workspace (`ChannelDirectory.isRefusal`), but this list may not be shown on.
    @Test func aRefusalOfTheAccountHidesTheList() async {
        let world = await PinWorld()
        await world.server.fail(.answer(403, "auth.email_not_verified"))
        world.pins.refetch()
        await world.expectOut("list")
        #expect(world.shown == [3])
        await world.answer()
        #expect(world.pins.pins == nil && world.directory.tasks?.isRefused != true)
    }

    /// The feed heard of the refusal and asks for itself: until it is let in, the pins ask for nothing.
    @Test func aRefusalTheFeedTookWaitsForItsAnswer() async {
        let world = await PinWorld()
        await world.server.fail(.answer(403, "channel.forbidden"), .answer(500, "internal"))
        world.pins.refetch()
        await world.expectOut("list")
        world.pins.refetch()
        await world.expectOut("list", "list")
        await world.answer(1)
        await world.server.refusePages(503)
        await world.answer(0)
        #expect(world.pins.pins == nil)
        await world.expectNoneOut()
        await world.server.refusePages(nil)
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [3])
    }

    /// Only a limit is news of a replaced read.
    @Test func anotherFailureOfAReplacedReadAsksForNothing() async {
        let world = await PinWorld()
        await world.server.fail(.answer(500, "internal"))
        world.pins.refetch()
        await world.expectOut("list")
        world.pins.refetch()
        await world.expectOut("list", "list")
        await world.answer(1)
        await world.answer(0)
        await world.expectNoneOut()
        #expect(world.shown == [3] && world.pins.loadFailure == nil)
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

    @Test func aReadLongerThanTheMemoryIsReadAgain() async {
        // Copies, deletions and pin events, each forgotten while the list is out.
        for forgotten in 0..<3 {
            let world = await PinWorld()
            let other = messageID(5)
            _ = await world.server.pin(4)
            (world.pins.copiesLimit, world.pins.heardLimit) = (2, 1)
            world.pins.refetch()
            await world.expectOut("list")
            switch forgotten {
            case 0:
                await world.store.handle(await world.server.edit(4))
                for seq in [1, 2, 5] {
                    world.pins.learn([
                        FeedMessage(
                            id: messageID(seq), clientMsgId: messageID(seq), seq: Int64(seq), authorId: grace,
                            body: "old", createdAt: .now, version: 9)
                    ])
                }
                #expect(world.pins.copies[messageID(4)] == nil)
            case 1:
                await world.store.handle(await world.server.delete(4))
                world.pins.applyMessageDeleted(messageID: other)
                #expect(world.pins.deleted[messageID(4)] == nil)
                world.pins.copiesLimit = 0
                world.pins.applyMessageUpdated(world.pins.pins![0].message)
            default:
                await world.store.handle(await world.server.unpin(4))
                world.pins.applyPinRemoved(messageID: other)
                #expect(world.pins.heard[messageID(4)] == nil)
            }
            await world.answer()
            #expect(world.shown == [3])
            await world.expectOut("list")
            await world.answer()
            #expect(world.shown == (forgotten == 0 ? [4, 3] : [3]))
            if forgotten == 0 { #expect(world.pins.pins?.first?.message.body == "v2") }
            await world.expectQuiet()
        }
    }

    @Test func aDeletionIsKnownByItsCopyToo() async {
        let world = await PinWorld()
        let late = await world.server.pin(4)
        world.pins.heardLimit = 1
        await world.store.handle(await world.server.delete(4))
        await world.store.handle(late)
        #expect(world.shown == [3])
        world.pins.applyMessageDeleted(messageID: messageID(5))
        #expect(world.pins.deleted[messageID(4)] == nil)
        await world.store.handle(late)
        #expect(world.shown == [3])
    }

    /// What was heard is forgotten, so an answer older than that changes nothing itself.
    @Test func anAnswerOlderThanTheMemoryChangesNothing() async {
        let world = await PinWorld()
        world.pins.heardLimit = 1
        world.press(4)
        await world.expectOut("pin 4")
        await world.store.handle(await world.server.unpin(4))
        world.pins.applyPinRemoved(messageID: messageID(5))
        await world.answer(0)
        #expect(world.shown == [3])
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
        world.pins.noteChannelGranted()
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
        // Without an event too, the list is read once after the pause; the press is not repeated.
        await world.server.fail(.limited(60_000))
        world.press(2)
        await world.expectOut("pin 2")
        await world.answer()
        await world.expectNoneOut()
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
        await world.answer()
        await world.expectQuiet()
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

    /// The list may have been read before the pin was stored.
    @Test func aPinIsShownOverAListAskedForAfterThePress() async {
        for lands in [true, false] {
            let world = await PinWorld()
            // It is stored when it is answered here: the list does not have it.
            world.press(4)
            await world.expectOut("pin 4")
            _ = await world.server.unpin(4)
            world.pins.refetch()
            await world.expectOut("pin 4", "list")
            if lands { await world.answer(1) }
            await world.answer(0)
            #expect(world.shown == [4, 3])
            if !lands { await world.answer(0) }
            #expect(world.shown == [4, 3])
            // The next list decides.
            await world.expectOut("list")
            await world.answer()
            #expect(world.shown == [3])
        }
    }

    @Test func anEventBeforeAnAnsweredListStillOverridesAnOlderPress() async {
        let world = await PinWorld()
        world.press(4)
        await world.expectOut("pin 4")
        await world.store.handle(await world.server.unpin(4))
        await world.expectOut("pin 4", "list")
        await world.answer(1)
        await world.answer(0)
        #expect(world.shown == [3])
    }

    @Test func theLaterOfTwoPressesDecidesInWhateverOrderTheyAreAnswered() async {
        for first in [0, 1] {
            let world = await PinWorld()
            world.press(4)
            await world.expectOut("pin 4")
            world.press(4, on: false)
            await world.expectOut("pin 4", "unpin 4")
            await world.answer(first)
            await world.expectOut(first == 0 ? "unpin 4" : "pin 4", "list")
            await world.answer(0)
            #expect(world.shown == [3])
        }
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

    /// UL-1076: the list was asked for after the press, but the access can have been lost after its answer.
    @Test func anOldRefusalOfAPressHidesUntilTheNextList() async {
        let world = await PinWorld()
        await world.server.fail(.answer(404, "channel.not_found"))
        world.press(3, on: false)
        await world.expectOut("unpin 3")
        world.pins.refetch()
        await world.expectOut("unpin 3", "list")
        await world.answer(1)
        await world.answer(0)
        #expect(world.pins.notice == .unpinFailed)
        #expect(world.pins.pins == nil)
        await world.expectOut("list")
        #expect(!world.feed.accessRefused)
        await world.answer()
        #expect(world.shown == [3])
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

    @Test func aNewerPressDoesNotHideALostOne() async {
        let world = await PinWorld()
        await world.server.fail(.lost(stored: true), .lost(stored: true))
        world.press(4)
        await world.expectOut("pin 4")
        world.press(4, on: false)
        await world.expectOut("pin 4", "unpin 4")
        await world.answer(0)
        await world.expectOut("unpin 4", "list")
        await world.answer(0)
        await world.answer()
        await world.expectOut("list")
        await world.answer()
        // The unpin is as wished. The pin may have been made and taken away, or never made.
        #expect(world.pins.notices[window] == [.unclear])
        #expect(world.shown == [3])
    }

    /// Between two presses for the same thing: what makes the first one unfit to answer for the second.
    enum Between: CaseIterable, Sendable { case nothing, opposite, pressRefused, wishedEvent, otherEvent, list, lost }

    @Test(arguments: Between.allCases, [true, false])
    func aPressJoinsOnlyOneThatCanStillAnswerForIt(between: Between, on: Bool) async {
        let world = await PinWorld()
        let seq = on ? 4 : 3
        let name = on ? "pin 4" : "unpin 3"
        if between == .lost { await world.server.fail(.lost(stored: true)) }
        world.press(seq, on: on)
        await world.expectOut(name)
        switch between {
        case .nothing: break
        case .opposite, .pressRefused:
            if between == .pressRefused { await world.server.fail(.answer(403, "pin.forbidden")) }
            world.press(seq, on: !on)
            await world.expectOut(name, on ? "unpin 4" : "pin 3")
            await world.answer(1)
            await world.expectOut(name, "list")
        case .wishedEvent, .otherEvent:
            let pinned = await world.server.pin(seq)
            let unpinned = await world.server.unpin(seq)
            await world.store.handle((between == .wishedEvent) == on ? pinned : unpinned)
            await world.expectOut(name, "list")
        case .list:
            world.pins.refetch()
            await world.expectOut(name, "list")
            await world.answer(1)
        case .lost:
            await world.answer()
            await world.expectOut("list")
        }
        let before = await world.server.asked.count
        world.press(seq, on: on)
        if between == .nothing {
            await world.expectQuiet()
        } else {
            #expect(await eventually { await world.server.asked.count == before + 1 })
            #expect(await world.server.asked.last?.name == name)
        }
    }

    /// What became of the older press is no news once a newer one is known to have succeeded, in whatever order.
    @Test(arguments: [true, false], [true, false])
    func aLaterSuccessEndsTheDoubtAboutAnOlderPress(lostFirst: Bool, same: Bool) async {
        let world = await PinWorld()
        await world.server.fail(.lost(stored: false))
        world.press(4)
        await world.expectOut("pin 4")
        await world.store.handle(await world.server.pin(5))
        await world.expectOut("pin 4", "list")
        if lostFirst { await world.answer(0) } else { world.pins.applyPinRemoved(messageID: messageID(4)) }
        world.press(4, on: same)
        let second = same ? "pin 4" : "unpin 4"
        if lostFirst { await world.expectOut("list", second) } else { await world.expectOut("pin 4", "list", second) }
        await world.answer(lostFirst ? 1 : 2)
        await world.answer(0)
        await world.server.answerAll()
        await world.pins.idle()
        await world.expectQuiet()
        #expect(world.pins.notices[window] == nil)
        #expect(world.shown == (same ? [4, 5, 3] : [5, 3]))
    }

    @Test func theLastPressOnAMessageIsTheOneThatIsOut() async {
        let world = await PinWorld()
        await world.server.fail(.lost(stored: true))
        world.press(4)
        await world.expectOut("pin 4")
        world.press(4, on: false)
        await world.expectOut("pin 4", "unpin 4")
        // The same wish again is the same request.
        world.press(4, on: false)
        await world.expectQuiet()
        await world.answer(0)
        await world.expectOut("unpin 4", "list")
        // A third press does not make the list say more of the first one.
        world.press(4)
        await world.expectOut("unpin 4", "list", "pin 4")
        await world.answer(1)
        #expect(world.pins.notices[window] == [.unclear])
        // The event is about the last press, so it can be made again.
        await world.store.handle(await world.server.pin(4))
        await world.expectOut("unpin 4", "pin 4", "list")
        world.press(4)
        await world.expectOut("unpin 4", "pin 4", "list", "pin 4")
    }

    @Test func aListIsNotRememberedWithoutEnd() async {
        let world = await PinWorld(pinned: [3, 2, 1])
        world.pins.copiesLimit = 2
        world.pins.refetch()
        await world.expectOut("list")
        await world.answer()
        #expect(world.shown == [3, 2, 1])
        #expect(world.pins.copies.count <= 2)
        await world.expectQuiet()
    }

    @Test func aListFromBeforeTheNewerPressStillTells() async {
        let world = await PinWorld()
        await world.server.fail(.lost(stored: false))
        world.press(4)
        await world.expectOut("pin 4")
        await world.answer()
        await world.expectOut("list")
        world.press(4, on: false)
        await world.expectOut("list", "unpin 4")
        await world.answer(0)
        #expect(world.pins.notices[window] == [.pinFailed])
    }

    @Test func everyLostAnswerIsTold() async {
        let world = await PinWorld()
        await world.server.fail(.lost(stored: false), .lost(stored: false), .lost(stored: false))
        world.press(4)
        await world.expectOut("pin 4")
        world.press(5)
        await world.expectOut("pin 4", "pin 5")
        world.press(3, on: false)
        await world.expectOut("pin 4", "pin 5", "unpin 3")
        for _ in 0..<3 { await world.answer(0) }
        await world.expectOut("list")
        await world.answer()
        await world.expectOut("list")
        await world.answer()
        #expect(world.pins.notices[window] == [.pinFailed, .pinFailed, .unpinFailed])
        // What came while an alert was up is not taken with it.
        #expect(world.pins.takeNotices(in: window, first: 2) == [.pinFailed, .pinFailed])
        #expect(world.pins.takeNotices(in: window) == [.unpinFailed])
        #expect(world.pins.takeNotices(in: window).isEmpty)
    }

    @Test func aNoticeBelongsToTheWindowOfThePress() async {
        let world = await PinWorld()
        let other = UUID()
        await world.server.fail(.answer(403, "pin.forbidden"), .answer(404, "message.not_found"))
        world.press(4)
        await world.expectOut("pin 4")
        Task { await world.pins.pin(messageID: messageID(5), in: other) }
        await world.expectOut("pin 4", "pin 5")
        // Pressed there too: it is one request, and both wait for its answer.
        await world.pins.pin(messageID: messageID(4), in: other)
        await world.answer(0)
        await world.answer(0)
        #expect(world.pins.takeNotices(in: UUID()).isEmpty)
        #expect(world.pins.takeNotices(in: other) == [.forbidden, .messageNotFound])
        // The feed is left and opened again: what it was not told yet stays.
        world.feed.endVisit()
        await world.feed.beginVisit(unread: nil)
        #expect(world.pins.takeNotices(in: window) == [.forbidden])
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
    private var pause = ListsPause()
    private var pins: ChannelPins
    private var log: [String] = []

    /// Whose request each one was.
    private var owners: [ChannelPins] = []
    private var events: [SocketEvent] = []
    private var isUp = true
    private var quietUntil: ContinuousClock.Instant
    /// All of this feed and of nobody before it: where its requests begin, the last refusal, the last list that
    /// came.
    private var (begin, refused, landed) = (0, -1, -1)
    /// Presses whose answers were lost: since when, and the next press on the same message.
    private struct Lost {
        let seq: Int
        let on: Bool
        let index: Int
        let from: Int
        var next: Int?
    }
    private var lost: [Lost] = []
    /// The last press on each message that is known to have succeeded, and the last event about it.
    private var (succeeded, told): ([Int: Int], [Int: Int]) = ([:], [:])
    private var isHidden = false
    /// A limit of this feed: a list has to follow the pause.
    private var owesRead = false
    /// Forgets at once: only what a list brings is right then.
    private var isForgetful: Bool { seed % 3 == 0 }
    private var versions: [Int: Int] = [:]
    private var gone: Set<Int> = []

    init(seed: UInt64) {
        self.seed = seed
        random = SeededRandom(mixing: seed)
        quietUntil = clock.now
        pins = ChannelPins(
            client: client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            channelID: channel, clock: clock)
        settle()
    }

    private func settle() {
        pins.attach(to: nil, pause: pause)
        if isForgetful { (pins.copiesLimit, pins.heardLimit) = (2, 2) }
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
            // A visit.
            pins.renewTries()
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
        // Refused with the channel again and again: no list is waited for.
        if pins.gaveUp { owesRead = false }
        if isHidden { #expect(shown == nil, text) }
        for pin in shown ?? [] {
            let seq = Int(pin.message.seq ?? 0)
            if isForgetful {
                // Whatever is still remembered holds. For the rest an event that is late can bring back an old text or a
                // deleted message, until the list that every event asks for; `run` checks that one.
                #expect(pins.deleted[pin.messageID] == nil, text)
                #expect(pin.message.version >= pins.copies[pin.messageID]?.message.version ?? 0, "an older text: \(text)")
                continue
            }
            #expect(!gone.contains(seq), text)
            #expect(pin.message.version >= versions[seq] ?? 0, "an older text: \(text)")
            versions[seq] = pin.message.version
        }
        #expect(Set(pins.pinnedIDs).count == pins.count, text)
    }

    private func enter() async {
        (begin, refused, landed) = (await server.asked.count, -1, -1)
        (lost, versions, gone, owesRead) = ([], [:], [], false)
        (succeeded, told, isHidden) = ([:], [:], false)
    }

    private func pass(_ time: Duration) async {
        clock.advance(by: time)
        if clock.now >= quietUntil { #expect(await eventually { await !self.pins.isWaiting }, text) }
        await sync()
        if owesRead, clock.now >= quietUntil {
            #expect(await listIsOut(), "no list after the pause: \(text)")
            owesRead = false
        }
    }

    private func hear(_ event: SocketEvent) {
        let now = owners.count
        struct Copy: Decodable { let message: RealtimeMessage }
        struct Added: Decodable { let pin: RealtimePin }
        struct Removed: Decodable { let messageId: String }
        switch event.name {
        case "pin:added":
            let pin = try! event.argument(Added.self).pin.channelPin!
            told[Int(pin.message.seq!)] = now
            pins.applyPinAdded(pin)
        case "pin:removed":
            let id = try! event.argument(Removed.self).messageId
            told[Int(id.suffix(12))!] = now
            pins.applyPinRemoved(messageID: id)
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
        // Only a request that is out, asks for the same and had no news since can answer for this press too.
        let requests = await server.asked
        let last = requests.indices.last { $0 >= begin && requests[$0].name.hasSuffix("pin \(seq)") } ?? -1
        let joins = last >= 0 && requests[last].isOut && requests[last].name == (on ? "pin \(seq)" : "unpin \(seq)")
            && told[seq] ?? -1 <= last && landed < last
        let asked = pins.traffic.asked
        Task { if on { await pins.pin(messageID: messageID(seq)) } else { await pins.unpin(messageID: messageID(seq)) } }
        await quiet(rounds: 1)
        let isSent = pins.traffic.asked > asked
        #expect(isSent != joins, "a press was \(isSent ? "repeated" : "swallowed"): \(text)")
        await sync()
        if isSent {
            for index in lost.indices where lost[index].seq == seq && lost[index].next == nil {
                lost[index].next = owners.count - 1
            }
        }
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
        let before = lost
        var expected: [ChannelPins.Notice] = []
        func due(_ which: (Int) -> Bool) -> [Lost] {
            let found = lost.filter { which($0.from) }
            lost.removeAll { which($0.from) }
            return found
        }
        func unclear(_ which: (Int) -> Bool) {
            expected += due(which).filter { $0.index > succeeded[$0.seq] ?? -1 }.map { _ in .unclear }
        }

        // What it means, by what is known before it.
        let parts = request.name.split(separator: " ")
        let failed: ChannelPins.Notice = parts[0] == "pin" ? .pinFailed : .unpinFailed
        if case .limited? = request.failure {
            // It counts for the sign-in, whichever feed had asked.
            if !isOver(owner) { quietUntil = max(quietUntil, clock.now + .seconds(90)) }
            // Of another feed's limit this one hears when it wants a list.
            if isMine { unclear { $0 > listOut } }
            if isMine { owesRead = true }
        }
        var refuses = false
        if case .answer(let status, _)? = request.failure, status == 404, isMine {
            isHidden = true
            refuses = true
        }
        if refuses {
            refused = asked.count
            unclear { _ in true }
        } else if isCurrent, isList {
            for press in due({ $0 <= index }) {
                if let rows = request.rows {
                    if rows.contains(press.seq) != press.on, press.index > succeeded[press.seq] ?? -1 {
                        expected.append(press.next.map { $0 < index } ?? false ? .unclear : press.on ? .pinFailed : .unpinFailed)
                    }
                } else if press.index > succeeded[press.seq] ?? -1 {
                    expected.append(.unclear)
                }
            }
        }
        let (landedBefore, wasHidden) = (landed, isHidden)
        if isCurrent, isList, request.failure == nil { (landed, isHidden) = (index, false) }
        if isMine, !isList {
            let seq = Int(parts[1])!
            let isMoot = index < succeeded[seq] ?? -1
            switch request.failure {
            case .lost?:
                let next = asked.indices.first { $0 > index && asked[$0].name.hasSuffix(" \(parts[1])") }
                lost.append(Lost(seq: seq, on: parts[0] == "pin", index: index, from: asked.count, next: next))
            case nil where request.isMissing: if !isMoot { expected.append(.messageNotFound) }
            case nil: succeeded[seq] = max(succeeded[seq] ?? -1, index)
            default: if !isMoot { expected.append(failed) }
            }
        }

        let (answered, outdated) = (owner.traffic.answered, owner.traffic.outdated)
        pins.notices = [:]
        await server.answer(index)
        #expect(await eventually { await owner.traffic.answered > answered }, text)
        // The feed, which is not part of this, can read at once.
        if refuses { pins.noteChannelGranted() }
        // The app has forgotten something since that list was asked for.
        if isMine, owner.traffic.outdated > outdated { (lost, expected, landed, isHidden) = (before, [], landedBefore, wasHidden) }
        // With no list out, what is lost waits for the one just asked for; in a pause there is none.
        if clock.now < quietUntil, await !listIsOut() { unclear { _ in true } }
        let told = pins.notices[window] ?? []
        #expect(told.map { "\($0)" }.sorted() == expected.map { "\($0)" }.sorted(), text)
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
            lost = []
            isHidden = true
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
                pause = ListsPause()
                quietUntil = clock.now
                for owner in owners + [old] { over.append(ObjectIdentifier(owner)) }
            }
            pins = ChannelPins(
                client: client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
                channelID: channel, clock: clock)
            // One that went may have had the same address.
            over.removeAll { $0 == ObjectIdentifier(pins) }
            settle()
            events = []
            await enter()
            pins.refetch()
        }
    }
}
