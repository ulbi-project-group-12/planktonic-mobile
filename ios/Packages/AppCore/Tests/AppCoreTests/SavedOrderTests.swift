import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

/// The server: what is saved, and who may read what. A request is answered from what is true when it comes, and the
/// answer goes out when the test lets it.
private actor SavedTruth: ClientTransport {
    enum Fault: Sendable {
        case status(Int, String = "")
        case limited(Int)
        /// No answer comes; the change is made or not.
        case lost(done: Bool)
        case unreachable
    }
    struct Request: Sendable {
        /// "ids 1", "list", "PUT 3", "DELETE 3".
        let name: String
        var fault: Fault?
        /// What a read says is saved.
        var rows: [Int] = []
        var isOut = true
        var isRead: Bool { name.hasPrefix("ids") || name == "list" }
        var isDone: Bool { fault == nil }
        var isRefusal: Bool { if case .status(404, "channel.not_found")? = fault { true } else { false } }
        var isLost: Bool { if case .lost? = fault { true } else { false } }
    }

    private(set) var asked: [Request] = []
    /// The newest save first.
    private(set) var saved: [Int]
    private(set) var closed: Set<Int> = []
    private var isGone = false
    private var hasMore = false
    private var faults: [Fault] = []
    private var gates: [Int: CheckedContinuation<Void, Never>] = [:]
    private var holds = true

    init(_ saved: [Int]) { self.saved = saved }

    func fail(_ faults: Fault...) { self.faults += faults }
    func heal() { faults = [] }
    func set(_ seq: Int, _ on: Bool) {
        guard saved.contains(seq) != on else { return }
        if on { saved.insert(seq, at: 0) } else { saved.removeAll { $0 == seq } }
    }
    func close(_ channel: Int, _ on: Bool = true) { if on { closed.insert(channel) } else { closed.remove(channel) } }
    func setMore(_ more: Bool) { hasMore = more }
    func closeWorkspace(_ on: Bool) { isGone = on }
    var open: [Int] { saved.filter { !closed.contains(channelOf($0)) } }
    /// The held requests, the oldest first.
    func out() -> [Int] { gates.keys.sorted() }
    func names() -> [String] { out().map { asked[$0].name } }
    /// The server comes to a held request only now, and the access is lost.
    func refuse(_ index: Int) { asked[index].fault = .status(404, "channel.not_found") }
    func answer(_ index: Int) {
        asked[index].isOut = false
        gates.removeValue(forKey: index)?.resume()
    }
    func hold(_ on: Bool) {
        holds = on
        if !on { for index in out() { answer(index) } }
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let path = String((request.path ?? "").prefix { $0 != "?" })
        if path.hasSuffix("/members") { return reply(200, "[]") }
        if path.hasSuffix("/messages") { return reply(200, #"{"messages":[],"hasMore":false}"#) }
        if path.hasSuffix("/pins") { return reply(200, #"{"pins":[]}"#) }
        guard path.contains("/saved") else { return reply(503, "") }
        let channel = path.contains(otherChannel) ? 2 : 1
        let isWrite = path.hasSuffix("/saved")
        let seq = isWrite ? Int(path.dropLast("/saved".count).suffix(12)) ?? 0 : 0
        let isList = path.hasPrefix("/api/workspaces")
        let name = isList ? "list" : isWrite ? "\(request.method.rawValue) \(seq)" : "ids \(channel)"
        var fault = faults.isEmpty ? nil : faults.removeFirst()
        if fault == nil, isList ? isGone : closed.contains(channel) { fault = .status(404, "channel.not_found") }
        if isWrite {
            switch fault {
            case nil, .lost(true): set(seq, request.method == .put)
            default: break
            }
        }
        asked.append(Request(name: name, fault: fault, rows: isList ? open : saved.filter { channelOf($0) == channel }))
        let index = asked.count - 1
        if holds { await withCheckedContinuation { gates[index] = $0 } } else { asked[index].isOut = false }
        try Task.checkCancellation()
        let rows = asked[index].rows
        switch asked[index].fault {
        case .status(let status, let code): return reply(status, #"{"statusCode":\#(status),"code":"\#(code)","message":"no"}"#)
        case .limited(let seconds): return reply(429, #"{"statusCode":429,"retryAfterSeconds":\#(seconds),"message":"slow"}"#)
        case .lost: throw URLError(.networkConnectionLost)
        case .unreachable: throw URLError(.notConnectedToInternet)
        case nil: break
        }
        if isWrite { return reply(204, "") }
        if isList {
            let items = rows.map { itemJSON($0, channel: channelOf($0) == 2 ? otherChannel : savedChannel) }
            return reply(200, #"{"items":[\#(items.joined(separator: ","))],"nextCursor":\#(hasMore ? #""more""# : "null")}"#)
        }
        return reply(200, #"{"messageIds":[\#(rows.map { #""\#(savedMessageID($0))""# }.joined(separator: ","))]}"#)
    }

    private func reply(_ status: Int, _ body: String) -> (HTTPResponse, HTTPBody?) {
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(body.utf8)))
    }
}

/// Messages 1 to 3 are of the first channel, the others of the second.
private func channelOf(_ seq: Int) -> Int { seq > 3 ? 2 : 1 }

/// Both channels and the list, joined as `ChannelDirectory` does it.
@MainActor
private final class SavedWorld {
    enum Told: Equatable { case nothing, failure(SavedFailure), ended }
    /// What a press came to; nil while it is out.
    final class Press { var told: Told? }

    let server: SavedTruth
    let clock = ManualClock()
    let client: Client
    private(set) var stores: [Int: ChannelSavedMessages] = [:]
    private(set) var list: SavedMessagesList!
    let pause = ListsPause()
    private var unstarted = 0

    init(_ saved: [Int] = [2, 1]) {
        server = SavedTruth(saved)
        client = AppCoreTests.client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
        for (channel, id) in [(1, savedChannel), (2, otherChannel)] {
            stores[channel] = ChannelSavedMessages(
                client: client, channelID: id, clock: clock, pause: pause,
                onWriteSettled: { [weak self] _ in self?.list.savedWriteSettled() },
                onAccess: { [weak self] in self?.list.noteAccess(id, isOpen: $0) })
        }
        list = SavedMessagesList(
            client: client, workspaceSlug: savedSlug, clock: clock, pause: pause,
            channelSaves: { [unowned self] in stores[$0 == otherChannel ? 2 : 1]! },
            allSaves: { [unowned self] in Array(stores.values) })
    }

    var saved: ChannelSavedMessages { stores[1]! }
    func mark(_ seq: Int) -> Bool? { stores[channelOf(seq)]!.mark(of: savedMessageID(seq)) }
    var marks: [Bool?] { [1, 2, 3].map(mark) }
    var rows: [Int]? { list.items?.map { Int($0.message.seq ?? 0) } }

    @discardableResult
    func press(_ seq: Int, _ on: Bool) async -> Press {
        let press = Press()
        start { [self] in
            do {
                try await stores[channelOf(seq)]!.setSaved(on, messageID: savedMessageID(seq))
                press.told = .nothing
            } catch {
                press.told = (error as? SavedFailure).map(Told.failure) ?? .ended
            }
        }
        await settle()
        return press
    }

    func start(_ work: @escaping @MainActor () async -> Void) {
        unstarted += 1
        Task {
            unstarted -= 1
            await work()
        }
    }

    /// Until every request that is out has come to the server, and every timer waits.
    func settle(sourceLocation: SourceLocation = #_sourceLocation) async {
        for _ in 0..<200_000 {
            let out = stores.values.reduce(list.out) { $0 + $1.out }
            let timers = stores.values.count(where: \.isWaiting) + (list.isWaiting ? 1 : 0)
            if unstarted == 0, await server.out().count == out, clock.waiting == timers {
                // What waits for an answer gets its turn too.
                for _ in 0..<5 { await Task.yield() }
                if unstarted == 0, stores.values.reduce(list.out, { $0 + $1.out }) == out { return }
            }
            await Task.yield()
        }
        Issue.record("It never settled: \(await server.names()), \(unstarted) \(stores.values.map(\.out)) \(list.out), timers \(clock.waiting) \(stores.values.map(\.isWaiting)) \(list.isWaiting)", sourceLocation: sourceLocation)
    }

    func expectOut(_ names: String..., sourceLocation: SourceLocation = #_sourceLocation) async {
        await settle(sourceLocation: sourceLocation)
        #expect(await server.names() == names, sourceLocation: sourceLocation)
    }

    /// Lets the held request at [place] be answered.
    func answer(_ place: Int = 0) async {
        await settle()
        let out = await server.out()
        guard out.indices.contains(place) else {
            Issue.record("Nothing is out")
            return
        }
        await server.answer(out[place])
        await settle()
    }

    /// Answers what is out, and what follows from it.
    func answerAll() async {
        await settle()
        while await !server.out().isEmpty { await answer() }
    }

    func load() async {
        start { [self] in await list.load() }
        await settle()
    }

    func loadMore() async {
        start { [self] in await list.loadMore() }
        await settle()
    }

    /// Both channels and the list have been read.
    func open() async {
        for store in stores.values { store.refetch() }
        await load()
        await answerAll()
    }
}

@MainActor
struct SavedOrderTests {
    // MARK: unknown

    @Test func whatWasNotReadIsUnknown() async {
        let world = SavedWorld()
        #expect(world.marks == [nil, nil, nil])
        await world.server.fail(.status(503))
        world.saved.refetch()
        await world.answer()
        #expect(world.marks == [nil, nil, nil])
        // A press tells of its own message only.
        await world.press(3, true)
        #expect(world.marks == [nil, nil, true])
        await world.server.fail(.status(503), .status(503))
        await world.answerAll()
        #expect(world.marks == [nil, nil, true])
        world.saved.refetch()
        await world.answerAll()
        #expect(world.marks == [true, true, true])
    }

    // MARK: refusals

    @Test func onlyAReadAskedAfterTheRefusalShowsAgain() async {
        let world = SavedWorld([4, 2, 1])
        await world.open()
        #expect(world.marks == [true, true, false] && world.rows == [4, 2, 1])
        // An older list is out while the ids are refused.
        await world.load()
        await world.server.close(1)
        world.saved.refetch()
        await world.expectOut("list", "ids 1")
        await world.server.close(1, false)
        await world.answer(1)
        #expect(world.marks == [nil, nil, nil] && world.rows == [4] && !world.list.refused.isEmpty)
        #expect(world.mark(4) == true)
        await world.expectOut("list", "list")
        await world.answer()
        #expect(world.rows == [4])
        await world.answer()
        #expect(world.rows == [4, 2, 1] && world.list.refused.isEmpty)
        #expect(world.marks == [true, true, nil])
    }

    /// Refused while the first list is on its way: its rows stay hidden, and one more list is read.
    @Test func theFirstListCanBeOlderThanARefusal() async {
        let world = SavedWorld()
        await world.load()
        world.saved.noteChannelRefused(askedAt: SavedOrder.next())
        await world.answer()
        #expect(world.rows == [] && !world.list.refused.isEmpty)
        await world.expectOut("list")
        await world.answer()
        #expect(world.rows == [2, 1] && world.list.refused.isEmpty)
        await world.expectOut()
    }

    /// The list was asked for after the ids, but the server answered it before the access was lost.
    @Test func aRefusalHidesWhatWasAskedForLaterToo() async {
        let world = SavedWorld([4, 2, 1])
        world.saved.refetch()
        await world.load()
        await world.expectOut("ids 1", "list")
        await world.server.refuse(0)
        await world.server.close(1)
        await world.answer(1)
        #expect(world.rows == [4, 2, 1] && world.marks == [true, true, nil])
        await world.server.fail(.status(503), .limited(60))
        await world.answer()
        // At once, and also while nothing can be read.
        #expect(world.rows == [4] && world.marks == [nil, nil, nil] && !world.list.refused.isEmpty)
        await world.answerAll()
        #expect(world.rows == [4] && world.marks == [nil, nil, nil])
        world.clock.advance(by: .seconds(60))
        await world.answerAll()
        await world.server.close(1, false)
        world.saved.refetch()
        await world.answerAll()
        #expect(world.rows == [4, 2, 1] && world.marks == [true, true, false] && world.list.refused.isEmpty)
    }

    /// The feed was refused by a request older than what is known here: one more read tells.
    @Test func anOlderRefusalIsCheckedByOneRead() async {
        let world = SavedWorld()
        let old = SavedOrder.next()
        await world.open()
        world.saved.noteChannelRefused(askedAt: old)
        #expect(world.marks == [nil, nil, nil] && world.rows == [])
        await world.expectOut("ids 1", "list")
        await world.answerAll()
        #expect(world.marks == [true, true, false] && world.rows == [2, 1])
        // Let in by a request older than the refusal: that shows nothing, but the ids are asked for.
        world.saved.noteChannelRefused(askedAt: SavedOrder.next())
        await world.answerAll()
        world.saved.noteChannelGranted(askedAt: old)
        #expect(world.marks == [true, true, nil])
        await world.expectOut("ids 1")
        await world.answerAll()
        #expect(world.marks == [true, true, false] && world.rows == [2, 1])
        // Nothing is hidden: another page of the feed asks for nothing.
        world.saved.noteChannelGranted(askedAt: SavedOrder.next())
        await world.expectOut()
    }

    /// A refused read that was asked for before the newest refusal hides what was read since until the next read.
    @Test func aRefusalThatComesLateHidesUntilTheNextRead() async {
        let world = SavedWorld()
        await world.open()
        await world.server.fail(.status(404, "channel.not_found"))
        world.saved.refetch()
        await world.expectOut("ids 1")
        world.saved.noteChannelRefused(askedAt: SavedOrder.next())
        await world.expectOut("ids 1", "list")
        await world.answer(1)
        #expect(world.rows == [2, 1])
        await world.answer()
        #expect(world.rows == [] && world.marks == [nil, nil, nil])
        await world.expectOut("ids 1", "list")
        await world.answerAll()
        #expect(world.rows == [2, 1] && world.marks == [true, true, false])
    }

    /// The ids were on their way when the refusal of a press was heard. Their success tells nothing; one more read does.
    @Test func idsFromBeforeARefusalAreAskedForAgain() async {
        let world = SavedWorld()
        await world.open()
        world.saved.refetch()
        await world.expectOut("ids 1")
        await world.server.fail(.status(404, "channel.not_found"))
        await world.press(3, true)
        await world.answer(1)
        await world.server.hold(true)
        #expect(world.marks == [nil, nil, nil])
        await world.answer()
        #expect(world.saved.mark(of: savedMessageID(1)) == nil)
        await world.answerAll()
        #expect(world.marks == [true, true, false] && world.rows == [2, 1])
    }

    /// The older of two reads of the ids is refused after the newer one came.
    @Test func theRefusalOfOlderIdsIsCheckedByOneRead() async {
        let world = SavedWorld()
        world.saved.refetch()
        await world.settle()
        world.saved.refetch()
        await world.expectOut("ids 1", "ids 1")
        await world.server.refuse(0)
        await world.answer(1)
        #expect(world.marks == [true, true, false])
        await world.answer()
        #expect(world.marks == [nil, nil, nil])
        await world.expectOut("ids 1")
        await world.answer()
        #expect(world.marks == [true, true, false])
        await world.expectOut()
    }

    /// The list could not be read after the refusal either.
    @Test func theReturnOfTheFeedReadsTheListToo() async {
        let world = SavedWorld()
        let old = SavedOrder.next()
        await world.open()
        await world.server.fail(.status(503))
        world.saved.noteChannelRefused(askedAt: SavedOrder.next())
        await world.answerAll()
        #expect(world.rows == [])
        // Let in before the refusal was heard: the ids have to tell first.
        await world.server.fail(.status(503))
        world.saved.noteChannelGranted(askedAt: old)
        await world.expectOut("ids 1")
        await world.answer()
        #expect(world.list.refused == [savedChannel])
        world.saved.noteChannelGranted(askedAt: SavedOrder.next())
        await world.settle()
        #expect(await world.server.names().sorted() == ["ids 1", "list"])
        await world.answerAll()
        #expect(world.rows == [2, 1])
    }

    /// The refusal of a read that another one has replaced counts too, and the later one brings the marks back.
    @Test func theRefusalOfAReplacedReadHides() async {
        let world = SavedWorld()
        await world.open()
        await world.server.close(1)
        world.saved.refetch()
        await world.settle()
        await world.server.close(1, false)
        world.saved.refetch()
        await world.expectOut("ids 1", "ids 1")
        await world.answer()
        #expect(world.marks == [nil, nil, nil] && world.rows == [])
        // Asked for before the refusal was heard: that may be from before the loss.
        await world.answer()
        #expect(world.marks == [nil, nil, nil])
        await world.answerAll()
        #expect(world.marks == [true, true, false] && world.rows == [2, 1])
    }

    /// The list could not be read after the refusal: the next ids that come send it once more.
    @Test func theMarksBringTheirRowsBack() async {
        let world = SavedWorld()
        await world.open()
        await world.server.fail(.status(404, "channel.not_found"), .status(503))
        world.saved.refetch()
        await world.answerAll()
        #expect(world.marks == [nil, nil, nil] && world.rows == [])
        world.saved.refetch()
        await world.answerAll()
        #expect(world.marks == [true, true, false] && world.rows == [2, 1])
    }

    @Test(arguments: ["message.not_found", "pin.forbidden", "auth.forbidden", "platform.blocked"])
    func aRefusalOfSomethingElseHidesNothing(code: String) async {
        let world = SavedWorld()
        await world.open()
        await world.server.fail(.status(code == "message.not_found" ? 404 : 403, code))
        let press = await world.press(3, true)
        await world.answerAll()
        #expect(press.told == .failure(code == "message.not_found" ? .messageNotFound : .failed))
        #expect(world.marks == [true, true, false] && world.rows == [2, 1])
        // A message that is gone is in no list: its removal is done.
        await world.server.fail(.status(404, "message.not_found"))
        let removal = await world.press(1, false)
        await world.answer()
        #expect(world.mark(1) == false && world.rows == [2])
        await world.answerAll()
        #expect(removal.told == .nothing)
    }

    @Test func aRefusedPressHidesTheChannel() async {
        let world = SavedWorld()
        await world.open()
        await world.server.close(1)
        let press = await world.press(3, true)
        await world.answer()
        #expect(press.told == .failure(.failed) && world.marks == [nil, nil, nil] && world.rows == [])
        await world.answerAll()
        #expect(world.rows == [] && world.marks == [nil, nil, nil])
    }

    /// The answer to a press made before the refusal shows no mark, also when an older refusal comes last.
    @Test func aPressFromBeforeTheRefusalShowsNothing() async {
        let world = SavedWorld()
        let old = SavedOrder.next()
        await world.open()
        await world.press(3, true)
        await world.server.fail(.status(503), .status(503), .status(503))
        world.saved.noteChannelRefused(askedAt: SavedOrder.next())
        world.saved.noteChannelRefused(askedAt: old)
        await world.expectOut("PUT 3", "list")
        await world.answer()
        await world.answerAll()
        #expect(world.marks == [nil, nil, nil])
    }

    /// The read that would have told of the lost answer counts no more. The next one tells, or is refused.
    @Test func aRefusalEndsTheWaitForALostAnswer() async {
        let world = SavedWorld()
        await world.open()
        await world.server.fail(.lost(done: true))
        let press = await world.press(3, true)
        await world.answer()
        await world.expectOut("ids 1")
        #expect(press.told == nil)
        world.saved.noteChannelRefused(askedAt: SavedOrder.next())
        await world.server.close(1)
        await world.answer()
        #expect(press.told == nil && world.marks == [nil, nil, nil])
        await world.answerAll()
        #expect(press.told == .failure(.unclear))
    }

    @Test func aRemovalEndsThePressesWithoutAWord() async {
        let world = SavedWorld()
        await world.open()
        await world.server.fail(.status(409))
        let press = await world.press(3, true)
        world.saved.noteRemoved()
        world.list.forget(channels: [savedChannel])
        #expect(world.rows == [] && world.mark(1) == nil)
        await world.answerAll()
        #expect(press.told == .ended)
    }

    @Test func aRefusedWorkspaceShowsNoRows() async {
        let world = SavedWorld()
        await world.open()
        await world.server.closeWorkspace(true)
        await world.load()
        await world.server.closeWorkspace(false)
        // The older refusal comes after a newer list: it takes nothing back.
        await world.load()
        await world.answer(1)
        await world.answer()
        #expect(world.rows == [2, 1])
        await world.server.closeWorkspace(true)
        await world.load()
        await world.answer()
        #expect(world.rows == nil && world.list.loadFailure != nil && !world.list.hasMore)
    }

    // MARK: with the feed

    @Test func theFeedAndItsMarksShareARefusal() async {
        let world = SavedWorld()
        let feed = MessageFeed(
            client: world.client, workspaceSlug: savedSlug, channelID: savedChannel, authorID: savedAuthor,
            saved: world.saved, clock: world.clock)
        let screen = MessageFeed.ReadingScreen(window: UUID())
        world.start { await feed.beginVisit(unread: nil, on: screen) }
        try? await savedEventually { await world.server.names() == ["ids 1"] }
        await world.server.hold(false)
        try? await savedEventually { world.marks == [true, true, false] }
        await world.server.hold(true)
        feed.noteRefused()
        #expect(feed.accessRefused && world.marks == [nil, nil, nil])
        await world.server.fail(.status(404, "channel.not_found"), .status(404, "channel.not_found"), .status(404, "channel.not_found"))
        // The rest of the channel can be read, the marks cannot: three tries.
        for _ in 0..<3 {
            feed.noteGranted(askedAt: SavedOrder.next())
            try? await savedEventually { await world.server.names() == ["ids 1"] }
            await world.server.hold(false)
            try? await savedEventually { world.saved.out == 0 }
            await world.server.hold(true)
        }
        let asked = await world.server.asked.count
        feed.noteGranted(askedAt: SavedOrder.next())
        for _ in 0..<200 { await Task.yield() }
        #expect(await world.server.asked.count == asked && world.marks == [nil, nil, nil])
        // A connect does not ask, the next visit does.
        world.saved.refetch()
        #expect(world.saved.out == 0)
        world.saved.renewTries()
        world.saved.refetch()
        try? await savedEventually { await world.server.names() == ["ids 1"] }
        await world.server.hold(false)
        try? await savedEventually { world.marks == [true, true, false] }
        feed.retire()
    }

    // MARK: lost answers

    @Test(arguments: [true, false]) func aReadAskedAfterTheLostAnswerDecides(done: Bool) async {
        let world = SavedWorld()
        await world.open()
        // One that was out before the press tells nothing of it.
        world.saved.refetch()
        await world.expectOut("ids 1")
        await world.server.fail(.lost(done: done))
        let press = await world.press(1, false)
        #expect(world.mark(1) == false && world.rows == [2])
        await world.answer(1)
        #expect(world.mark(1) == nil && press.told == nil)
        await world.answer()
        #expect(press.told == nil && world.mark(1) == nil && world.mark(2) == true)
        await world.expectOut("ids 1")
        await world.answerAll()
        #expect(press.told == (done ? .nothing : .failure(.failed)))
        #expect(world.mark(1) == !done && world.rows == (done ? [2] : [2, 1]))
    }

    @Test func aLostAnswerThatNoReadTellsOfStaysUnknown() async {
        let world = SavedWorld()
        await world.open()
        await world.server.fail(.lost(done: true), .status(503), .status(503))
        let press = await world.press(1, false)
        await world.answerAll()
        #expect(press.told == .failure(.unclear))
        #expect(world.mark(1) == nil && world.mark(2) == true && world.rows == [2, 1])
    }

    @Test func aPressThatNeverLeftFailsAtOnce() async {
        let world = SavedWorld()
        await world.open()
        await world.server.fail(.unreachable)
        let press = await world.press(1, false)
        await world.answer()
        #expect(press.told == .failure(.failed) && world.mark(1) == true)
        await world.expectOut("list")
    }

    // MARK: 429

    @Test func readsWaitForAllOfTheServersTimeAndPressesDoNot() async {
        let world = SavedWorld([4, 2, 1])
        await world.open()
        await world.server.fail(.limited(100_000))
        world.saved.refetch()
        await world.answer()
        world.stores[2]!.refetch()
        world.list.refetch()
        await world.expectOut()
        let press = await world.press(3, true)
        await world.expectOut("PUT 3")
        await world.answer()
        #expect(press.told == .nothing && world.marks == [true, true, true])
        await world.expectOut()
        // The reader opens the list, or asks for more.
        await world.load()
        await world.expectOut("list")
        await world.answer()
        #expect(world.rows == [3, 4, 2, 1])
        // A shorter pause does not end the longer one.
        await world.server.fail(.limited(5))
        await world.press(3, false)
        await world.answer()
        world.clock.advance(by: .seconds(99_999))
        world.saved.refetch()
        await world.expectOut()
        world.clock.advance(by: .seconds(1))
        await world.settle()
        #expect(await world.server.names().sorted() == ["ids 1", "ids 2", "list"])
        await world.answerAll()
        await world.expectOut()
    }

    @Test func aLimitedReadIsMadeOnceAfterThePause() async {
        let world = SavedWorld()
        await world.server.fail(.limited(60))
        world.saved.refetch()
        await world.answer()
        #expect(world.marks == [nil, nil, nil] && world.saved.loadFailure != nil)
        world.clock.advance(by: .seconds(60))
        await world.expectOut("ids 1")
        await world.answer()
        #expect(world.marks == [true, true, false])
        await world.expectOut()
    }

    /// The read that is out when a pause begins still counts, also when the channel asks for another one.
    @Test func aPauseKeepsTheReadThatIsOut() async {
        let world = SavedWorld()
        world.saved.refetch()
        await world.expectOut("ids 1")
        await world.server.fail(.limited(60))
        await world.load()
        await world.answer(1)
        world.saved.refetch()
        await world.answer()
        #expect(world.marks == [true, true, false])
        await world.expectOut()
    }

    @Test func aLimitedPressAndALimitedListHoldTheReadsToo() async {
        for name in ["PUT 3", "list"] {
            let world = SavedWorld()
            await world.open()
            await world.server.fail(.limited(60))
            if name == "list" { await world.load() } else { await world.press(3, true) }
            await world.expectOut(name)
            await world.answer()
            world.saved.refetch()
            await world.expectOut()
            #expect(world.marks == [true, true, false] && world.rows == [2, 1])
            world.clock.advance(by: .seconds(60))
            await world.settle()
            #expect(await world.server.names().sorted() == ["ids 1", "list"])
            await world.answerAll()
        }
    }

    @Test func aLostAnswerIsToldAtOnceWhenNoReadCanCome() async {
        let world = SavedWorld()
        await world.open()
        // The pause was there before, or it begins with the read that would have told.
        await world.server.fail(.lost(done: true), .limited(60))
        let first = await world.press(1, false)
        await world.answer()
        await world.answerAll()
        #expect(first.told == .failure(.unclear) && world.mark(1) == nil)
        await world.server.fail(.lost(done: true))
        let second = await world.press(2, false)
        await world.answer()
        #expect(second.told == .failure(.unclear) && world.mark(2) == nil)
    }

    // MARK: presses

    @Test func theLastWishGoesAfterTheRequestThatIsOut() async {
        let world = SavedWorld()
        await world.open()
        let first = await world.press(3, true)
        let second = await world.press(3, false)
        let third = await world.press(3, true)
        let last = await world.press(3, false)
        await world.expectOut("PUT 3")
        #expect(world.mark(3) == false)
        // Refused: the last wish goes all the same, and nobody is told of the first.
        await world.answer()
        #expect(await world.server.names() == ["DELETE 3"])
        await world.answerAll()
        #expect([first, second, third, last].allSatisfy { $0.told == .nothing })
        #expect(await world.server.saved == [2, 1] && world.mark(3) == false)
        // Back to what is out: nothing more goes.
        await world.press(3, true)
        await world.press(3, false)
        await world.press(3, true)
        await world.answer()
        #expect(await !world.server.names().contains("DELETE 3"))
        await world.answerAll()
        #expect(world.marks == [true, true, true])
    }

    @Test func everyWindowThatWantedTheLastWishIsTold() async {
        let world = SavedWorld()
        await world.open()
        await world.server.fail(.status(409))
        let presses = [await world.press(3, true), await world.press(3, true)]
        await world.answerAll()
        #expect(presses.allSatisfy { $0.told == .failure(.failed) } && world.mark(3) == false)
        // The first wish is over; only the last one failed.
        let first = await world.press(3, true)
        await world.server.fail(.status(409))
        let last = await world.press(3, false)
        await world.answerAll()
        #expect(first.told == .nothing && last.told == .failure(.failed) && world.mark(3) == true)
    }

    @Test func theEndOfTheWorkspaceDropsWhatWaits() async {
        let world = SavedWorld()
        await world.open()
        let first = await world.press(3, true)
        let second = await world.press(3, false)
        for store in world.stores.values { store.retire() }
        world.list.retire()
        await world.answerAll()
        #expect(first.told == .ended && second.told == .ended)
        #expect(world.marks == [nil, nil, nil] && world.rows == nil)
        #expect(await world.server.asked.last?.name == "PUT 3")
    }

    // MARK: the list and the marks agree

    @Test func theListAndTheMarksTellEachOther() async {
        let world = SavedWorld()
        await world.open()
        // Removed on another device: a whole list without it makes the channel read again.
        await world.server.set(1, false)
        await world.load()
        await world.answerAll()
        #expect(world.marks == [false, true, false] && world.rows == [2])
        // Saved there again, and then on a page that is not read.
        await world.server.set(1, true)
        await world.load()
        await world.answerAll()
        #expect(world.mark(1) == true)
        await world.server.set(1, false)
        await world.server.setMore(true)
        await world.load()
        await world.answerAll()
        #expect(world.mark(1) == true && world.rows == [2])
        // The ids of the channel tell the list.
        await world.server.set(2, false)
        world.saved.refetch()
        await world.answerAll()
        #expect(world.marks == [false, false, false] && world.rows == [])
    }

    /// The first list there is, and nothing on screen before: what it lacks is looked up in every channel.
    @Test func theFirstWholeListChecksTheMarksToo() async {
        let world = SavedWorld([4, 2, 1])
        let old = SavedOrder.next()
        for store in world.stores.values { store.refetch() }
        await world.answerAll()
        await world.server.set(1, false)
        // A list asked for before the ids tells nothing of them.
        #expect(!world.saved.noteWhole([], readAt: old))
        await world.load()
        await world.answer()
        #expect(world.rows == [4, 2])
        await world.expectOut("ids 1")
        await world.answerAll()
        #expect(world.marks == [false, true, false])
    }

    /// The whole list lacks a channel that turns out to be refused: "Saved" says so, and reads again on its return.
    @Test func aChannelThatTheListLacksCanBeRefused() async {
        let world = SavedWorld([4, 2, 1])
        await world.open()
        await world.server.close(1)
        await world.load()
        await world.answer()
        #expect(world.rows == [4] && world.list.refused.isEmpty)
        await world.answerAll()
        #expect(world.marks == [nil, nil, nil] && !world.list.refused.isEmpty)
        await world.server.close(1, false)
        world.saved.noteChannelGranted(askedAt: SavedOrder.next())
        await world.answerAll()
        #expect(world.rows == [4, 2, 1] && world.list.refused.isEmpty)
    }

    /// Removed from the channel and back in it: what is asked for from then on shows, in the open list too.
    @Test func aReturnAfterARemovalShowsAgain() async {
        let world = SavedWorld([4, 2, 1])
        await world.open()
        world.saved.refetch()
        world.saved.noteRemoved()
        world.list.forget(channels: [savedChannel])
        await world.answerAll()
        #expect(world.rows == [4, 2, 1] && world.marks == [true, true, false])
    }

    // MARK: pages

    /// The span of two pages is read again by itself, and a 429 comes with the first page.
    @Test func aPauseHoldsTheNextPageToo() async {
        let world = SavedWorld()
        await world.server.setMore(true)
        await world.load()
        await world.answerAll()
        await world.loadMore()
        await world.answerAll()
        world.list.refetch()
        await world.expectOut("list")
        world.pause.hold(until: world.clock.now + .seconds(60))
        await world.answer()
        await world.expectOut()
        #expect(world.rows == [2, 1] && !world.list.loading)
        // The reader does not wait for it.
        world.start { await world.list.catchUp() }
        await world.expectOut("list")
        await world.answer()
        await world.expectOut("list")
        await world.answer()
        world.clock.advance(by: .seconds(60))
        await world.expectOut("list")
        await world.answerAll()
    }

    /// The 429 of another list comes after a read was decided on and before it left.
    @Test func aQueuedReadLooksAtThePauseAgain() async {
        let world = SavedWorld()
        world.saved.refetch()
        world.list.refetch()
        world.pause.hold(until: world.clock.now + .seconds(60))
        await world.expectOut()
        world.clock.advance(by: .seconds(60))
        await world.settle()
        #expect(await world.server.names().sorted() == ["ids 1", "list"])
        await world.answerAll()
        #expect(world.marks == [true, true, false] && world.rows == [2, 1])
    }

    /// The channel was refused before the second page was asked for: that one shows its row.
    @Test func everyPageCountsFromItsOwnMoment() async {
        let world = SavedWorld([4])
        await world.server.setMore(true)
        await world.load()
        await world.answerAll()
        await world.loadMore()
        await world.answerAll()
        world.list.refetch()
        await world.expectOut("list")
        world.saved.noteChannelRefused(askedAt: SavedOrder.next())
        await world.server.set(1, true)
        await world.answer()
        await world.expectOut("list")
        await world.answer()
        #expect(world.rows == [4, 1] && world.mark(1) == true && world.list.refused.isEmpty)
        await world.expectOut()
    }

    // MARK: a press and a read that cross

    /// Ids asked for after the press say otherwise and come first: which came last to the server is not known.
    @Test(arguments: [true, false]) func aPressAnsweredAfterLaterIdsIsLookedUp(on: Bool) async {
        let world = SavedWorld([2, 1])
        await world.open()
        let seq = on ? 3 : 1
        let press = await world.press(seq, on)
        await world.server.set(seq, !on)
        world.saved.refetch()
        await world.expectOut("\(on ? "PUT" : "DELETE") \(seq)", "ids 1")
        await world.answer(1)
        #expect(world.mark(seq) == on)
        await world.answer()
        #expect(world.mark(seq) == nil)
        // The row of a removal does not come back for the moment.
        #expect(world.rows == (on ? [2, 1] : [2]))
        await world.answerAll()
        #expect(press.told == .nothing && world.mark(seq) == !on)
    }

    /// The sheet of one window closes while another one waits for the same list.
    @Test func aListGoesOnWhenItsWindowCloses() async {
        let world = SavedWorld()
        let sheet = Task { await world.list.load() }
        await world.server.hold(true)
        try? await savedEventually { await world.server.names() == ["list"] }
        sheet.cancel()
        await world.answer()
        #expect(world.rows == [2, 1])
    }

    @Test func allThatAsksAtOnceIsOneRead() async {
        let world = SavedWorld()
        world.saved.refetch()
        world.saved.refetch()
        await world.expectOut("ids 1")
        await world.answerAll()
        world.list.refetch()
        world.list.refetch()
        await world.expectOut("list")
        await world.answerAll()
        #expect(world.rows == [2, 1])
    }

    // MARK: any order

    @Test(arguments: 0..<400) func anyOrderEndsAtTheServersTruth(seed: Int) async {
        await SavedChaos(seed: UInt64(seed)).run(steps: 40)
    }
}

/// Presses, other devices, refusals, lost, limited and late answers in random order. What may show is worked out from
/// the server's side of it.
@MainActor
private final class SavedChaos {
    private let seed: UInt64
    private var random: SeededRandom
    private let world = SavedWorld([5, 4, 2, 1])
    private var log: [String] = []
    /// By channel: how many requests had been asked for when its newest refusal was heard.
    private var refused: [Int: Int] = [:]
    /// By request: how many had been asked for when it was answered.
    private var askedBy: [Int: Int] = [:]
    /// Ids that a later read had replaced by the time they came.
    private var replaced: Set<Int> = []
    /// The answers in the order they were let go.
    private var answered: [Int] = []
    private var lastWish: [Int: Bool] = [:]
    private var pausedUntil: ContinuousClock.Instant?
    private var failed = false

    init(seed: UInt64) {
        self.seed = seed
        random = SeededRandom(mixing: seed)
    }

    private func pick(_ range: ClosedRange<Int>) -> Int { Int.random(in: range, using: &random) }

    func run(steps: Int) async {
        for _ in 0..<steps {
            let before = await world.server.asked.count
            let wasPaused = isPaused
            let isPersonal = await step()
            await world.settle()
            let asked = await world.server.asked
            if wasPaused, isPaused, !isPersonal {
                expect(!asked[before...].contains(where: \.isRead), "an automatic read during the pause")
            }
            await check(asked)
            if failed { return }
        }
        await end()
    }

    private var isPaused: Bool { pausedUntil.map { $0 > world.clock.now } ?? false }

    /// True when the reader asked for a list.
    private func step() async -> Bool {
        let (seq, channel) = (pick(1...6), pick(1...2))
        switch pick(0...17) {
        case 0...2:
            let on = pick(0...1) == 0
            log.append("press \(seq) \(on)")
            lastWish[seq] = on
            await world.press(seq, on)
        case 3...8:
            let out = await world.server.out()
            guard let index = out.randomElement(using: &random) else { return false }
            log.append("answer \(index)")
            await answer(index)
        case 9:
            let faults: [SavedTruth.Fault] = [
                .lost(done: true), .lost(done: false), .limited(pick(5...50)), .status(503), .status(409), .unreachable,
            ]
            let fault = faults[pick(0...5)]
            log.append("fault \(fault)")
            await world.server.fail(fault)
        case 10:
            let on = pick(0...1) == 0
            log.append("elsewhere \(seq) \(on)")
            await world.server.set(seq, on)
        case 11:
            let isClosed = await world.server.closed.contains(channel)
            log.append("closed \(channel) \(!isClosed)")
            await world.server.close(channel, !isClosed)
        case 12:
            // A page of the feed, asked for now.
            let isClosed = await world.server.closed.contains(channel)
            log.append("feed \(channel) refused \(isClosed)")
            if isClosed {
                refused[channel] = await world.server.asked.count
                world.stores[channel]!.noteChannelRefused(askedAt: SavedOrder.next())
            } else {
                world.stores[channel]!.noteChannelGranted(askedAt: SavedOrder.next())
            }
        case 13:
            log.append("connect")
            for store in world.stores.values { store.refetch() }
            world.list.refetch()
        case 14:
            log.append("load")
            await world.load()
            return true
        case 15:
            let more = pick(0...1) == 0
            log.append("more \(more)")
            await world.server.setMore(more)
        case 16:
            log.append("load more")
            await world.loadMore()
            return true
        default:
            let seconds = pick(1...40)
            log.append("advance \(seconds)")
            world.clock.advance(by: .seconds(seconds))
        }
        return false
    }

    private func answer(_ index: Int) async {
        var request = await world.server.asked[index]
        // The server may have come to it only after the access was lost.
        let isClosed = await world.server.closed.contains { request.name == "ids \($0)" }
        if isClosed, request.isDone, pick(0...1) == 0 {
            log.append("refused late")
            await world.server.refuse(index)
            request = await world.server.asked[index]
        }
        if case .limited(let seconds)? = request.fault {
            pausedUntil = max(pausedUntil ?? world.clock.now, world.clock.now + .seconds(seconds))
        }
        let asked = await world.server.asked
        answered.append(index)
        askedBy[index] = asked.count
        if asked[(index + 1)...].contains(where: { $0.name == request.name }) { replaced.insert(index) }
        if request.isRefusal, let number = request.name.split(separator: " ").last.flatMap({ Int($0) }) {
            refused[request.name.hasPrefix("ids") ? number : channelOf(number)] = asked.count
        }
        await world.server.answer(index)
    }

    /// What an answer says of a message.
    private struct Evidence {
        let saved: Bool
        let isWrite: Bool
        let index: Int
        /// A read tells of when it was asked for, a write of when it was answered.
        let time: Int
        /// In the order of the answers.
        let place: Int
        let isReplaced: Bool

        /// Whether this one takes the place of [other], or leaves it in doubt.
        func overrules(_ other: Evidence) -> Bool {
            guard saved != other.saved, !isReplaced else { return false }
            return time > other.time || other.isWrite && !isWrite && index > other.index && place < other.place
        }
    }

    private func evidence(of seq: Int, _ asked: [SavedTruth.Request]) -> [Evidence] {
        answered.enumerated().compactMap { place, index in
            let request = asked[index]
            guard request.isDone, index >= refused[channelOf(seq)] ?? 0 else { return nil }
            @MainActor func says(_ saved: Bool, isWrite: Bool = false) -> Evidence {
                Evidence(
                    saved: saved, isWrite: isWrite, index: index, time: isWrite ? askedBy[index]! : index, place: place,
                    isReplaced: replaced.contains(index))
            }
            switch request.name {
            case "ids \(channelOf(seq))": return says(request.rows.contains(seq))
            // One that lacks it may be a page of more, or the channel is closed.
            case "list": return request.rows.contains(seq) ? says(true) : nil
            case "PUT \(seq)": return says(true, isWrite: true)
            case "DELETE \(seq)": return says(false, isWrite: true)
            default: return nil
            }
        }
    }

    private func check(_ asked: [SavedTruth.Request]) async {
        let writes = asked.filter { $0.isOut && !$0.isRead }.compactMap { $0.name.split(separator: " ").last }
        expect(Set(writes).count == writes.count, "two requests for one message")
        for seq in 1...6 {
            let mark = world.mark(seq)
            let known = evidence(of: seq, asked)
            if world.rows?.contains(seq) == true {
                expect(known.contains { asked[$0.index].name == "list" }, "\(seq): a row without a list since the refusal")
            }
            // Of a press that is out the wish shows.
            guard !writes.contains("\(seq)") else {
                expect(mark == lastWish[seq], "\(seq): the last wish does not show")
                continue
            }
            if let mark {
                expect(
                    known.contains { one in one.saved == mark && !known.contains { $0.overrules(one) } },
                    "\(seq): \(mark) against the newest answer, or without one since the refusal")
            }
            // Nothing but an answer about it to what was asked for later tells what became of a lost one.
            if let lost = answered.last(where: { asked[$0].isLost && asked[$0].name.hasSuffix(" \(seq)") && !asked[$0].isRead }),
                !known.contains(where: { $0.index >= askedBy[lost]! })
            {
                expect(mark == nil, "\(seq): \(String(describing: mark)) after a lost answer")
            }
            if world.rows?.contains(seq) == true { expect(mark != false, "\(seq): a row that is not saved") }
        }
    }

    private func end() async {
        await world.server.heal()
        await world.server.setMore(false)
        for channel in 1...2 { await world.server.close(channel, false) }
        world.clock.advance(by: .seconds(60))
        await world.settle()
        while let index = await world.server.out().first {
            await answer(index)
            await world.settle()
            if isPaused { world.clock.advance(by: .seconds(60)) }
        }
        // The last request of every message was for its last wish.
        let asked = await world.server.asked
        for (seq, wish) in lastWish {
            let last = asked.last { !$0.isRead && $0.name.hasSuffix(" \(seq)") }
            expect(last?.name == "\(wish ? "PUT" : "DELETE") \(seq)", "\(seq): the last wish did not go out")
        }
        for store in world.stores.values { store.refetch() }
        await world.load()
        await world.answerAll()
        let saved = await world.server.saved
        for seq in 1...6 { expect(world.mark(seq) == saved.contains(seq), "\(seq): not the server's truth at the end") }
        expect(world.rows == saved, "the list \(String(describing: world.rows)) is not \(saved)")
        await world.expectOut()
    }

    private func expect(_ condition: Bool, _ text: String) {
        guard !condition, !failed else { return }
        failed = true
        Issue.record("seed \(seed): \(text)\n\(log.joined(separator: "\n"))")
    }
}
