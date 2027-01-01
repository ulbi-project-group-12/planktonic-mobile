import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let messagesPath = "/api/channels/\(channel)/messages"

private func messageID(_ seq: Int) -> String { String(format: "0190f5c4-0000-7000-9000-%012d", seq) }

private func wireMessage(
    _ seq: Int, author: String = grace, body: String = "hi", version: Int = 1, deleted: Bool = false,
    reactions: String? = nil, image: Bool = false
) -> String {
    let deletedAt = deleted ? #""2026-12-10T10:05:00.000Z""# : "null"
    let chips = reactions.map { #","reactions":\#($0)"# } ?? ""
    let file = image
        ? #","attachments":[{"fileId":"0190f5c4-0000-7000-8000-0000000000f1","name":"p.png","mime":"image/png","size":1200,"status":"PENDING","width":null,"height":null}]"#
        : ""
    return #"{"id":"\#(messageID(seq))","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(author)","clientMsgId":"\#(messageID(seq))","body":"\#(body)","createdAt":"2026-12-10T10:00:00.000Z","version":\#(version),"editedAt":null,"deletedAt":\#(deletedAt),"deletedByModerator":false\#(chips)\#(file)}"#
}

private func event(_ name: String, _ argument: String) -> SocketEvent {
    SocketEvent(payload: #"["\#(name)",\#(argument)]"#)!
}

/// The server: who put what. An answer is made when the request comes and goes out when the test lets it.
private actor ReactionServer: ClientTransport {
    /// What the lists say the channel is.
    enum Listing: Sendable { case channel, direct(active: Bool), nothing }
    enum Failure: Sendable { case answer(Int, String), lost, lostAfterStoring }

    struct Held { let go: CheckedContinuation<Void, Never> }

    private var newest: Int
    private let pageSize: Int
    private var chips: [Int: [(emoji: String, people: [String])]] = [:]
    private var deleted: Set<Int> = []
    private var omitted: Set<Int> = []
    private var imaged: Int?
    private var failures: [Failure] = []
    private var pageRefusal: (Int, String)?
    private var archived = false
    private var listing = Listing.channel
    private var holding: (@Sendable (String) -> Bool)?
    private var held: [Held] = []
    /// Method and path of every request about messages.
    private(set) var sent: [String] = []
    private(set) var listReads = 0

    init(messages: Int, pageSize: Int) {
        newest = messages
        self.pageSize = pageSize
    }

    // MARK: what the test does

    /// The `reaction:changed` of a change made now.
    @discardableResult
    func react(_ user: String, _ emoji: String, on seq: Int, _ put: Bool = true) -> SocketEvent {
        change(user, emoji, on: seq, put)
        let reacted = chips[seq]?.first { $0.emoji == emoji }?.people.contains(user) ?? false
        let counts = (chips[seq] ?? []).map { #"{"emoji":"\#($0.emoji)","count":\#($0.people.count)}"# }
        return event(
            "reaction:changed",
            #"{"channelId":"\#(channel)","messageId":"\#(messageID(seq))","actorId":"\#(user)","emoji":"\#(emoji)","added":\#(put),"actorReacted":\#(reacted),"reactions":[\#(counts.joined(separator: ","))]}"#)
    }

    func addMessage() { newest += 1 }
    /// Leaves it out of every page.
    func omit(_ seq: Int) { omitted.insert(seq) }
    /// An image that the server has not looked at yet.
    func attachImage(to seq: Int) { imaged = seq }
    func delete(_ seq: Int) { deleted.insert(seq) }
    func fail(_ failures: Failure...) { self.failures += failures }
    func refusePages(_ status: Int, _ code: String) { pageRefusal = (status, #"{"code":"\#(code)"}"#) }
    func allowPages() { pageRefusal = nil }
    func setArchived() { archived = true }
    func list(as listing: Listing) { self.listing = listing }
    /// The requests whose "METHOD path" fits wait from now on.
    func hold(_ which: @escaping @Sendable (String) -> Bool) { holding = which }
    func holdToggles() { hold { $0.contains("/reactions/") } }
    func waiting() -> Int { held.count }
    /// Lets the first one that waits go, and holds the others and new ones on.
    func releaseOne() { if !held.isEmpty { held.removeFirst().go.resume() } }
    func releaseLast() { held.popLast()?.go.resume() }
    func release() {
        holding = nil
        for one in held { one.go.resume() }
        held = []
    }

    // MARK: answers

    private func change(_ user: String, _ emoji: String, on seq: Int, _ put: Bool) {
        var list = chips[seq] ?? []
        if let index = list.firstIndex(where: { $0.emoji == emoji }) {
            list[index].people.removeAll { $0 == user }
            if put { list[index].people.append(user) }
            if list[index].people.isEmpty { list.remove(at: index) }
        } else if put {
            list.append((emoji, [user]))
        }
        chips[seq] = list
    }

    private func summary(_ seq: Int) -> String {
        let list = (chips[seq] ?? []).map {
            #"{"emoji":"\#($0.emoji)","count":\#($0.people.count),"mine":\#($0.people.contains(ada))}"#
        }
        return "[\(list.joined(separator: ","))]"
    }

    private func page(_ query: [String: String]) -> String {
        let limit = query["limit"].flatMap(Int.init) ?? pageSize
        let all = Array(1...newest)
        var rows: [Int]
        var (more, after) = (false, "")
        if let from = query["afterSeq"].flatMap(Int.init) {
            let rest = all.filter { $0 > from }
            rows = Array(rest.prefix(limit))
            more = rest.count > limit
        } else if let around = query["aroundSeq"].flatMap(Int.init) {
            rows = all.filter { abs($0 - around) <= 1 }
            more = rows.first != 1
            after = #","hasMoreAfter":\#(rows.last != newest)"#
        } else {
            let rest = query["beforeSeq"].flatMap(Int.init).map { before in all.filter { $0 < before } } ?? all
            rows = Array(rest.suffix(limit))
            more = rest.count > limit
        }
        let messages = rows.filter { !omitted.contains($0) }.map { seq in
            let gone = deleted.contains(seq)
            let has = !gone && !(chips[seq] ?? []).isEmpty
            return wireMessage(seq, version: gone ? 2 : 1, deleted: gone, reactions: has ? summary(seq) : nil, image: seq == imaged)
        }
        return #"{"messages":[\#(messages.joined(separator: ","))],"hasMore":\#(more)\#(after)}"#
    }

    private func toggle(_ path: String, put: Bool) throws -> (Int, String) {
        let parts = path.split(separator: "/")
        let emoji = String(parts.last!).removingPercentEncoding!
        let seq = Int(parts[parts.count - 3].suffix(12))!
        if !failures.isEmpty {
            switch failures.removeFirst() {
            case .answer(200, _): break
            case .answer(let status, let code): return (status, #"{"code":"\#(code)"}"#)
            case .lost: throw URLError(.timedOut)
            case .lostAfterStoring:
                change(ada, emoji, on: seq, put)
                throw URLError(.networkConnectionLost)
            }
        }
        change(ada, emoji, on: seq, put)
        return (200, #"{"messageId":"\#(messageID(seq))","reactions":\#(summary(seq))}"#)
    }

    private func answer(_ method: String, _ path: String) throws -> (Int, String) {
        if path.contains("/reactions/") { return try toggle(path, put: method == "PUT") }
        if path.hasPrefix(messagesPath) {
            if method == "DELETE" { return (403, #"{"code":"message.delete_forbidden"}"#) }
            if let pageRefusal { return pageRefusal }
            let items = URLComponents(string: path)?.queryItems ?? []
            return (200, page(Dictionary(items.map { ($0.name, $0.value ?? "") }, uniquingKeysWith: { $1 })))
        }
        if path.hasSuffix("/projects") {
            return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
        }
        if path.hasSuffix("/projects/BE/channels") {
            listReads += 1
            guard case .channel = listing else { return (200, "[]") }
            let at = archived ? #""2026-12-10T10:00:00.000Z""# : "null"
            return (200, #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":\#(at),"lastReadSeq":"\#(newest)","unreadCount":0,"mentionCount":0}]"#)
        }
        if path.hasSuffix("/pins") { return (200, #"{"pins":[]}"#) }
        if path.hasSuffix("/direct-messages"), case .direct(let active) = listing {
            return (200, #"[{"channelId":"\#(channel)","peer":{"userId":"\#(grace)","name":"Grace","active":\#(active)},"lastReadSeq":"\#(newest)","unreadCount":0,"mentionCount":0}]"#)
        }
        if path.hasPrefix("/api/workspaces/team/") { return (200, "[]") }
        return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let (method, path) = (request.method.rawValue, request.path ?? "")
        if path.hasPrefix(messagesPath) { sent.append("\(method) \(path)") }
        let result = Result { try answer(method, path) }
        if holding?("\(method) \(path)") == true {
            await withCheckedContinuation { held.append(Held(go: $0)) }
        }
        let (status, text) = try result.get()
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, text).utf8)))
    }
}

/// Every way in that brings a page.
enum ReadWay: CaseIterable { case latest, older, newer, window, catchUp, pastEnd, verified, attachments }

@MainActor
private final class ReactionWorld {
    let server: ReactionServer
    let directory: ChannelDirectory
    let store: RealtimeStore
    let feed: MessageFeed
    let clock = ManualClock()

    /// [messages] in the channel, the last [pageSize] of them loaded, on screen.
    init(messages: Int = 3, pageSize: Int = 50, prepare: (ReactionServer) async -> Void = { _ in }) async {
        let server = ReactionServer(messages: messages, pageSize: pageSize)
        await prepare(server)
        self.server = server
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
        #expect(await eventually { await feed.unverifiedSeqsForTests.isEmpty })
    }

    /// Also those that a closed channel hides: nothing may show under them either.
    var rows: [FeedMessage] { feed.isClosed ? feed.messages : feed.timeline }
    func row(_ seq: Int) -> FeedMessage { rows.first { $0.seq == Int64(seq) }! }
    /// "👍2*": two people, the reader among them.
    func chips(_ seq: Int) -> String {
        guard let row = rows.first(where: { $0.seq == Int64(seq) }) else { return "no row" }
        return feed.reactions(of: row).map { "\($0.emoji)\($0.count)\($0.mine ? "*" : "")" }.joined(separator: " ")
    }
    func tap(_ emoji: String, _ seq: Int) { feed.toggleReaction(emoji, on: row(seq)) }
    func hear(_ events: SocketEvent...) async { for event in events { await store.handle(event) } }

    func read(_ way: ReadWay) async {
        switch way {
        case .latest: await feed.loadLatest()
        case .older: await feed.loadOlder()
        case .newer: await feed.loadNewer()
        case .window: _ = await feed.jumpTo(seq: 2)
        case .catchUp: await feed.catchUp()
        case .verified:
            feed.noteReconnected()
            feed.rereadDoubtful()
        case .pastEnd:
            // More is unread than the rows explain.
            feed.updateReadState(ChannelUnread(lastReadSeq: 9, unreadCount: 1, mentionCount: 0))
            #expect(await eventually { self.clock.waiting > 0 })
            clock.advance(by: .seconds(1))
        case .attachments:
            // An image without a size is asked for again.
            #expect(await eventually { self.clock.waiting > 0 })
            clock.advance(by: .seconds(2))
        }
    }

    func toggles() async -> [String] {
        await server.sent.filter { $0.contains("/reactions/") }.map { line in
            let parts = line.split(separator: "/")
            return "\(line.prefix { $0 != " " }) \(Int(parts[parts.count - 3].suffix(12))!) \(String(parts.last!).removingPercentEncoding!)"
        }
    }
    func reads() async -> Int { await server.sent.count { $0.hasPrefix("GET") } }
    func waits(_ count: Int = 1) async { #expect(await eventually { await server.waiting() == count }) }
    func shows(_ seq: Int, _ expected: String) async {
        let came = await eventually { await chips(seq) == expected }
        #expect(came, "\(chips(seq)) instead of \(expected)")
    }
    /// Lets everything that is under way end.
    func settle() async {
        await quiet(rounds: 15)
        #expect(feed.unverifiedSeqsForTests.isEmpty)
    }
}

struct ReactionToggleTests {
    private func chip(_ emoji: String, _ count: Int, _ mine: Bool = false) -> Reaction {
        Reaction(emoji: emoji, count: count, mine: mine)
    }

    /// The cases of the web's `toggle-reaction.test.ts`.
    @Test func itPutsAndTakesBack() {
        #expect([chip("👍", 2)].toggling("🎉", on: true) == [chip("👍", 2), chip("🎉", 1, true)])
        #expect([chip("👍", 2)].toggling("👍", on: true) == [chip("👍", 3, true)])
        #expect([chip("👍", 3, true)].toggling("👍", on: false) == [chip("👍", 2)])
        #expect([chip("👍", 1, true)].toggling("👍", on: false) == [])
    }

    @Test func aRepeatedStepChangesNothing() {
        let chips = [chip("👍", 1, true)]
        #expect(chips.toggling("👍", on: true) == chips)
        #expect(chips.toggling("🎉", on: false) == chips)
        #expect([chip("👍", 1)].toggling("👍", on: false) == [chip("👍", 1)])
    }

    @Test func toggleIsItsOwnInverse() {
        let chips = [chip("👍", 2), chip("🚀", 1, true)]
        for emoji in ["👍", "🎉"] {
            #expect(chips.toggling(emoji, on: true).toggling(emoji, on: false) == chips)
        }
    }

    @Test func theSetIsTheWebs() {
        #expect(Reaction.offered == ["👍", "👎", "❤️", "😂", "🎉", "🙏", "👀", "🔥", "🚀", "✅", "❌", "🤔", "😮", "😢", "👏", "💯"])
        #expect(Set(Reaction.offered).count == 16)
        #expect(Reaction.offered[2].unicodeScalars.map(\.value) == [0x2764, 0xFE0F])
    }
}

@MainActor
struct ChannelReactionsTests {
    // MARK: the reader's taps

    @Test func aTapShowsAtOnceAndTheAnswerStays() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        #expect(world.chips(3) == "👍1")
        await world.server.holdToggles()
        world.tap("👍", 3)
        #expect(world.chips(3) == "👍2*")
        world.tap("🎉", 2)
        #expect(world.chips(2) == "🎉1*")
        await world.server.release()
        await world.settle()
        #expect(world.chips(3) == "👍2*")
        #expect(world.chips(2) == "🎉1*")
        #expect(await world.toggles() == ["PUT 3 👍", "PUT 2 🎉"])
        #expect(world.feed.reactions.notice == nil)
    }

    @Test func aTapOnOnesOwnTakesItBack() async {
        let world = await ReactionWorld {
            await $0.react(ada, "👍", on: 3)
            await $0.react(grace, "👍", on: 3)
        }
        #expect(world.chips(3) == "👍2*")
        world.tap("👍", 3)
        #expect(world.chips(3) == "👍1")
        await world.settle()
        #expect(world.chips(3) == "👍1")
        #expect(await world.toggles() == ["DELETE 3 👍"])
    }

    /// The second waits for the first one's answer, or the server could end with the opposite.
    @Test func togglesOfOneChannelGoOutInTapOrder() async {
        let world = await ReactionWorld()
        await world.server.holdToggles()
        world.tap("👍", 3)
        world.tap("👍", 3)
        world.tap("🎉", 1)
        #expect(world.chips(3) == "")
        await world.waits()
        await quiet(rounds: 5)
        #expect(await world.toggles() == ["PUT 3 👍"])
        await world.server.release()
        await world.settle()
        #expect(await world.toggles() == ["PUT 3 👍", "DELETE 3 👍", "PUT 1 🎉"])
        #expect(world.chips(3) == "")
        #expect(world.chips(1) == "🎉1*")
    }

    @Test func anAnswerDoesNotWipeALaterQueuedToggle() async {
        let world = await ReactionWorld()
        await world.server.holdToggles()
        world.tap("👍", 3)
        world.tap("🎉", 3)
        await world.waits()
        await world.server.releaseOne()
        await world.waits()
        #expect(await world.toggles().count == 2)
        #expect(world.chips(3) == "👍1* 🎉1*")
        await world.server.release()
        await world.settle()
        #expect(world.chips(3) == "👍1* 🎉1*")
    }

    /// Not to the chips of before the tap: another one that changed meanwhile stays.
    @Test func aFailedToggleReturnsToWhetherTheReaderHadIt_notToASnapshot() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.fail(.answer(429, "request.rate_limited"))
        await world.server.holdToggles()
        world.tap("👍", 3)
        world.tap("🚀", 3)
        await world.waits()
        await world.hear(world.server.react(grace, "🎉", on: 3))
        #expect(world.chips(3) == "👍2* 🎉1 🚀1*")
        await world.server.releaseOne()
        await world.shows(3, "👍1 🎉1 🚀1*")
        #expect(world.feed.reactions.notice == .failed)
        await world.server.release()
        await world.settle()
        #expect(world.chips(3) == "👍1 🎉1 🚀1*")
    }

    @Test func putThenTakeBackThatBothFailEndWhereTheyBegan() async {
        let world = await ReactionWorld { await $0.react(ada, "🎉", on: 3) }
        await world.server.fail(.answer(429, "x"), .answer(429, "x"), .answer(429, "x"), .answer(429, "x"))
        for emoji in ["👍", "👍", "🎉", "🎉"] { world.tap(emoji, 3) }
        await world.settle()
        #expect(await world.toggles().count == 4)
        #expect(world.chips(3) == "🎉1*")
    }

    /// The put was stored, so the failed take-back leaves it.
    @Test func aTakeBackThatFailsAfterItsPutLeavesThePut() async {
        let world = await ReactionWorld()
        await world.server.fail(.answer(200, ""), .answer(429, "x"))
        world.tap("👍", 3)
        world.tap("👍", 3)
        #expect(world.chips(3) == "")
        await world.settle()
        #expect(world.chips(3) == "👍1*")
    }

    @Test(arguments: [400, 409, 429]) func aRefusedTapIsNotReadAgain(status: Int) async {
        let world = await ReactionWorld()
        let reads = await world.reads()
        await world.server.fail(.answer(status, "x"))
        world.tap("👍", 3)
        #expect(world.chips(3) == "👍1*")
        await world.shows(3, "")
        await world.settle()
        #expect(world.feed.reactions.notice == .failed)
        #expect(await world.reads() == reads)
    }

    /// No answer says nothing about what is stored: the message is read again, until that succeeds.
    @Test func aTapWhoseAnswerIsLostIsReadAgain() async {
        let world = await ReactionWorld()
        await world.server.fail(.lostAfterStoring)
        await world.server.refusePages(500, "x")
        world.tap("👍", 3)
        await world.shows(3, "")
        #expect(world.feed.reactions.notice == .failed)
        #expect(await eventually { world.clock.waiting > 0 })
        await world.server.allowPages()
        world.clock.advance(by: .seconds(1))
        await world.shows(3, "👍1*")
    }

    /// The next page of any kind has it.
    @Test func aPageSettlesALostAnswer() async {
        let world = await ReactionWorld()
        await world.server.fail(.lostAfterStoring)
        await world.server.refusePages(500, "x")
        world.tap("👍", 3)
        #expect(await eventually { world.clock.waiting > 0 })
        await world.server.allowPages()
        await world.feed.loadLatest()
        #expect(world.chips(3) == "👍1*")
        #expect(world.feed.unverifiedSeqsForTests.isEmpty)
    }

    /// The rows were being read again when the answer got lost.
    @Test func aDoubtDuringTheReadOfTheRowsIsReadAgain() async {
        let world = await ReactionWorld()
        await world.server.hold { $0.hasPrefix("GET") }
        world.feed.noteReconnected()
        world.feed.rereadDoubtful()
        await world.waits()
        await world.server.fail(.lostAfterStoring)
        world.tap("👍", 3)
        #expect(await eventually { await world.feed.reactions.notice != nil })
        await world.server.release()
        await world.shows(3, "👍1*")
    }

    /// The server leaves the message out: asking again would never end.
    @Test func aMessageThatNoPageHasIsAskedForOnce() async {
        let world = await ReactionWorld()
        let reads = await world.reads()
        await world.server.omit(2)
        await world.server.fail(.lost)
        world.tap("👍", 2)
        await world.settle()
        #expect(await world.reads() == reads + 1)
    }

    @Test func aServerErrorIsReadAgainToo() async {
        let world = await ReactionWorld()
        let reads = await world.reads()
        await world.server.fail(.answer(503, "x"))
        world.tap("👍", 3)
        #expect(await eventually { await world.reads() == reads + 1 })
        await world.settle()
        #expect(world.chips(3) == "")
    }

    @Test func aForbiddenChannelStopsTheQueueWithOneNotice() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.fail(.answer(403, "message.react_forbidden"))
        world.tap("👍", 3)
        world.tap("🎉", 2)
        await world.shows(3, "👍1")
        await world.settle()
        #expect(world.chips(2) == "")
        #expect(world.feed.reactions.notice == .forbidden)
        #expect(await world.toggles().count == 1)
        // Reading goes on.
        #expect(world.feed.takesReactions)
    }

    @Test func aMissingMessageIsReadAgain() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.delete(3)
        await world.server.fail(.answer(404, "message.not_found"))
        world.tap("🎉", 3)
        #expect(await eventually { await world.row(3).deletedAt != nil })
        #expect(world.chips(3) == "")
        #expect(world.feed.reactions.notice == .messageNotFound)
        #expect(world.feed.takesReactions)
    }

    // MARK: live changes

    @Test func anEventOfSomebodyElseShowsAtOnce() async {
        let world = await ReactionWorld { await $0.react(ada, "👍", on: 3) }
        await world.hear(world.server.react(grace, "👍", on: 3), world.server.react(grace, "🎉", on: 3))
        #expect(world.chips(3) == "👍2* 🎉1")
        await world.hear(world.server.react(grace, "👍", on: 3, false))
        #expect(world.chips(3) == "👍1* 🎉1")
    }

    @Test func anEventKeepsMineExceptForTheActorsOwnEmoji() async {
        let world = await ReactionWorld { await $0.react(ada, "👍", on: 3) }
        // The reader on another device.
        await world.hear(world.server.react(ada, "🎉", on: 3))
        #expect(world.chips(3) == "👍1* 🎉1*")
        await world.hear(world.server.react(grace, "🎉", on: 3))
        #expect(world.chips(3) == "👍1* 🎉2*")
        await world.hear(world.server.react(ada, "🎉", on: 3, false))
        #expect(world.chips(3) == "👍1* 🎉1")
    }

    /// Its own event comes before the answer. It says the same, so nothing is read again.
    @Test func anEventDoesNotCountTheReadersOwnPutTwice() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        let reads = await world.reads()
        await world.server.holdToggles()
        world.tap("👍", 3)
        await world.waits()
        await world.hear(world.server.react(ada, "👍", on: 3))
        #expect(world.chips(3) == "👍2*")
        await world.server.release()
        await world.settle()
        #expect(world.chips(3) == "👍2*")
        #expect(await world.reads() == reads)
    }

    /// Somebody else's change is in the event and not in the answer: one of them is older.
    @Test func anEventOfOnesOwnWithOtherCountsIsReadAgain() async {
        let world = await ReactionWorld()
        await world.server.holdToggles()
        world.tap("👍", 3)
        await world.waits()
        _ = await world.server.react(grace, "👍", on: 3)
        await world.hear(world.server.react(ada, "👍", on: 3))
        await world.server.release()
        await world.settle()
        #expect(world.chips(3) == "👍2*")
    }

    /// The count of somebody else's event may have the reader's put in it or not.
    @Test func anEventDuringAToggleKeepsTheChipOfTheToggle() async {
        let world = await ReactionWorld()
        await world.server.holdToggles()
        world.tap("👍", 3)
        await world.waits()
        await world.hear(world.server.react(grace, "🎉", on: 3))
        #expect(world.chips(3) == "🎉1 👍1*")
        await world.server.release()
        await world.settle()
        #expect(world.chips(3) == "👍1* 🎉1")
    }

    /// The answer was made before the event's change: writing it all would take 🎉 off again.
    @Test func anEventDuringAToggleMakesTheLastSettleReadAgain() async {
        let world = await ReactionWorld()
        let reads = await world.reads()
        await world.server.holdToggles()
        world.tap("👍", 3)
        await world.waits()
        await world.hear(world.server.react(grace, "👍", on: 3), world.server.react(grace, "🎉", on: 3))
        #expect(world.chips(3) == "🎉1 👍1*")
        await world.server.hold { $0.hasPrefix("GET") }
        await world.server.releaseOne()
        await world.waits()
        // The read is on its way, and 🎉 did not blink.
        #expect(world.chips(3) == "🎉1 👍1*")
        await world.server.release()
        await world.shows(3, "👍2* 🎉1")
        await world.settle()
        #expect(await world.reads() == reads + 1)
    }

    /// The event was there before the second request, so that one's answer has it.
    @Test func aLaterAnswerSettlesWhatAnEarlierOneLeftOpen() async {
        let world = await ReactionWorld()
        let reads = await world.reads()
        await world.server.holdToggles()
        world.tap("👍", 3)
        world.tap("🚀", 3)
        await world.waits()
        await world.hear(world.server.react(grace, "🎉", on: 3))
        await world.server.release()
        await world.settle()
        #expect(world.chips(3) == "👍1* 🎉1 🚀1*")
        #expect(await world.reads() == reads)
    }

    @Test(arguments: [(429, "x"), (403, "message.reaction_forbidden"), (403, "auth.email_not_verified")])
    func aRefusedTapWithAnEventMeanwhileIsReadAgain(status: Int, code: String) async {
        let world = await ReactionWorld()
        await world.server.fail(.answer(status, code))
        await world.server.holdToggles()
        world.tap("👍", 3)
        await world.waits()
        await world.hear(world.server.react(grace, "👍", on: 3))
        #expect(world.chips(3) == "👍1*")
        await world.server.release()
        await world.shows(3, "👍1")
    }

    /// A page read while the tap was out may be the one that was asked for before it was doubted.
    @Test func aPageAskedForBeforeTheDoubtDoesNotSettleIt() async {
        let world = await ReactionWorld()
        await world.server.fail(.lostAfterStoring)
        await world.server.hold { !$0.hasPrefix("DELETE") }
        let reading = Task { await world.feed.loadLatest() }
        await world.waits(1)
        world.tap("👍", 3)
        await world.waits(2)
        let reads = await world.reads()
        // The answer to the tap is lost first, then the old page comes.
        await world.server.hold { _ in false }
        await world.server.releaseLast()
        await world.shows(3, "")
        await world.server.release()
        _ = await reading.value
        await world.shows(3, "👍1*")
        #expect(await world.reads() > reads)
    }

    // MARK: pages and events (UL-903)

    /// Every way in that brings a page, asked for before a change and answered after it.
    @Test(arguments: ReadWay.allCases, [true, false])
    func aPageAskedForBeforeAnEventDoesNotBringOldCountsBack(read: ReadWay, own: Bool) async {
        let world = await ReactionWorld(messages: 9, pageSize: 3) {
            for seq in 1...10 { await $0.react(ada, "👍", on: seq) }
            if read == .attachments { await $0.attachImage(to: 8) }
        }
        let seq = read == .older ? 5 : read == .newer ? 7 : read == .window ? 2 : [.catchUp, .pastEnd].contains(read) ? 10 : 8
        if seq == 10 { await world.server.addMessage() }
        if read == .newer { #expect(await world.feed.jumpTo(seq: 5)) }
        #expect(await eventually { await world.feed.unverifiedSeqsForTests.isEmpty })
        await world.server.hold { $0.hasPrefix("GET") }
        let reading = Task { await world.read(read) }
        await world.waits()
        await world.hear(world.server.react(grace, "👍", on: seq))
        await world.hear(world.server.react(grace, "🎉", on: seq))
        if own { await world.hear(world.server.react(ada, "👍", on: seq, false)) }
        await world.server.releaseOne()
        let expected = own ? "👍1 🎉1" : "👍2* 🎉1"
        #expect(await eventually { await world.chips(seq) == expected })
        await world.server.release()
        _ = await reading.value
        await world.settle()
        #expect(world.chips(seq) == expected)
    }

    /// Whatever was heard before the request is in the answer: the page wins, also with an empty list.
    @Test func aPageAskedForAfterAnEventIsTaken() async {
        let world = await ReactionWorld()
        await world.hear(world.server.react(grace, "👍", on: 3))
        // Its event is lost.
        _ = await world.server.react(grace, "👍", on: 3, false)
        #expect(world.chips(3) == "👍1")
        await world.feed.loadLatest()
        #expect(world.chips(3) == "")
    }

    /// Asked for before the tap, answered after its answer.
    @Test func aPageAskedForBeforeATapDoesNotTakeItBack() async {
        let world = await ReactionWorld { await $0.react(grace, "🎉", on: 3) }
        await world.server.hold { $0.hasPrefix("GET") }
        let reading = Task { await world.feed.loadLatest() }
        await world.waits()
        world.tap("👍", 3)
        world.tap("🎉", 3)
        #expect(await eventually { await world.toggles().count == 2 })
        await quiet(rounds: 5)
        await world.server.release()
        _ = await reading.value
        #expect(world.chips(3) == "🎉2* 👍1*")
    }

    /// The page has the put already, or not yet: the chip counts the reader once.
    @Test func aPageDuringATapCountsTheReaderOnce() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.holdToggles()
        world.tap("👍", 3)
        await world.waits()
        await world.feed.loadLatest()
        #expect(world.chips(3) == "👍2*")
        await world.server.release()
        await world.settle()
        #expect(world.chips(3) == "👍2*")
    }

    /// The change of somebody else has the counts of all, maybe with the reader's put in them.
    @Test func aPageOfBeforeAnEventDuringATapCountsTheReaderOnce() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.hold { !$0.hasPrefix("DELETE") }
        let reading = Task { await world.feed.loadLatest() }
        await world.waits()
        world.tap("👍", 3)
        await world.waits(2)
        await world.hear(world.server.react(grace, "🎉", on: 3))
        await world.server.releaseOne()
        await reading.value
        #expect(world.chips(3) == "👍2* 🎉1")
        await world.server.release()
        await world.settle()
        #expect(world.chips(3) == "👍2* 🎉1")
    }

    /// The answer is from before a change on the reader's other device; an older page takes that too.
    @Test func anAnswerDoesNotUndoALaterChangeOfOnesOwn() async {
        let world = await ReactionWorld { await $0.react(grace, "🎉", on: 3) }
        await world.server.hold { !$0.hasPrefix("DELETE") }
        let reading = Task { await world.feed.loadLatest() }
        await world.waits()
        world.tap("👍", 3)
        await world.waits(2)
        await world.hear(world.server.react(ada, "🎉", on: 3))
        await world.server.releaseLast()
        await quiet(rounds: 5)
        #expect(world.chips(3) == "🎉2* 👍1*")
        await world.server.releaseOne()
        await reading.value
        #expect(world.chips(3) == "🎉2* 👍1*")
        await world.server.release()
        await world.settle()
        #expect(world.chips(3) == "🎉2* 👍1*")
    }

    /// More changes than are kept: the page on its way is read again.
    @Test func moreChangesThanAreKeptRepeatThePage() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3)
        world.feed.pendingChangesLimit = 2
        await world.server.hold { $0.contains("beforeSeq") }
        let reading = Task { await world.feed.loadOlder() }
        await world.waits()
        for seq in [4, 5, 6, 1] { await world.hear(world.server.react(grace, "👍", on: seq)) }
        await world.server.release()
        await reading.value
        for seq in 4...6 { await world.shows(seq, "👍1") }
    }

    /// The answer to a tap is one more change to keep.
    @Test func aTapThatFillsWhatIsKeptRepeatsThePage() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3)
        world.feed.pendingChangesLimit = 2
        await world.server.hold { $0.contains("beforeSeq") }
        let reading = Task { await world.feed.loadOlder() }
        await world.waits()
        for seq in [4, 5] { await world.hear(world.server.react(grace, "👍", on: seq)) }
        world.tap("👍", 9)
        await quiet(rounds: 10)
        #expect(await world.toggles() == ["PUT 9 👍"])
        await world.server.release()
        await reading.value
        for seq in 4...5 { await world.shows(seq, "👍1") }
        #expect(world.chips(9) == "👍1*")
    }

    /// The read for an image brings the reactions of its rows too.
    @Test func theReadForAnImageBringsReactions() async {
        let world = await ReactionWorld { await $0.attachImage(to: 2) }
        _ = await world.server.react(grace, "👍", on: 2)
        await world.read(.attachments)
        await world.shows(2, "👍1")
    }

    /// The events of the absence are lost; the re-read of the loaded rows brings the chips (UL-831).
    @Test(arguments: [false, true]) func aReconnectBringsWhatWasMissed(window: Bool) async {
        let world = await ReactionWorld(messages: 9, pageSize: 3)
        if window { #expect(await world.feed.jumpTo(seq: 2)) } else { await world.feed.loadOlder() }
        let seq = window ? 2 : 4
        world.store.apply(.reconnecting)
        _ = await world.server.react(grace, "👍", on: seq)
        await world.store.connect()
        await world.shows(seq, "👍1")
    }

    @Test func aJumpShowsTheChipsOfItsWindow() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3) {
            await $0.react(grace, "👍", on: 2)
            await $0.react(grace, "🎉", on: 9)
        }
        #expect(world.chips(9) == "🎉1")
        #expect(await world.feed.jumpTo(seq: 2))
        #expect(world.chips(2) == "👍1")
        #expect(world.feed.reactions.shown(messageID(9)).isEmpty)
        // 9 is not shown; its event is lost, and the way back reads it.
        _ = await world.server.react(grace, "🎉", on: 9, false)
        #expect(await world.feed.jumpToLatest())
        #expect(world.chips(9) == "")
    }

    // MARK: edits and deletions

    @Test func anEditEventKeepsTheChips() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.hear(event("message:updated", #"{"message":\#(wireMessage(3, body: "new", version: 2))}"#))
        #expect(world.row(3).body == "new")
        #expect(world.chips(3) == "👍1")
    }

    @Test func noChipsOnATombstone() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.holdToggles()
        world.tap("🎉", 2)
        world.tap("🎉", 3)
        await world.waits()
        await world.server.delete(3)
        await world.hear(event("message:deleted", #"{"message":\#(wireMessage(3, body: "", version: 2, deleted: true))}"#))
        #expect(world.chips(3) == "")
        #expect(!world.feed.canReact(to: world.row(3)))
        await world.hear(world.server.react(grace, "🔥", on: 3))
        #expect(world.chips(3) == "")
        world.tap("👍", 3)
        await world.server.release()
        await world.settle()
        // The tap that waited has nothing to go to any more, and nobody is told.
        #expect(await world.toggles() == ["PUT 2 🎉"])
        #expect(world.feed.reactions.notice == nil)
    }

    /// The tap was out when the message went: its 404 is no news.
    @Test func aDeletionDuringATapSaysNothing() async {
        let world = await ReactionWorld()
        await world.server.fail(.answer(404, "message.not_found"))
        await world.server.holdToggles()
        world.tap("👍", 3)
        await world.waits()
        await world.server.delete(3)
        await world.hear(event("message:deleted", #"{"message":\#(wireMessage(3, body: "", version: 2, deleted: true))}"#))
        await world.server.release()
        await world.settle()
        #expect(world.feed.reactions.notice == nil)
    }

    @Test func aRefusedDeletionBringsTheChipsBack() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.hold { $0.hasPrefix("DELETE") }
        let deleting = Task { await world.feed.changes.delete(world.row(3)) }
        await world.waits()
        #expect(world.chips(3) == "")
        #expect(!world.feed.canReact(to: world.row(3)))
        await world.server.release()
        #expect(await deleting.value == false)
        #expect(world.chips(3) == "👍1")
    }

    // MARK: where nobody can react

    @Test func chipsAreNotButtonsInAnArchivedChannel() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.holdToggles()
        world.tap("👍", 3)
        world.tap("🎉", 3)
        await world.waits()
        await world.server.setArchived()
        await world.directory.load(workspace: "team")
        #expect(!world.feed.takesReactions)
        world.tap("🚀", 3)
        await world.server.release()
        await world.shows(3, "👍2*")
        await world.settle()
        // What waited is not sent.
        #expect(await world.toggles() == ["PUT 3 👍"])
        #expect(world.feed.reactions.notice == .forbidden)
    }

    @Test func nobodyReactsInADirectMessageWhosePeerLeft() async {
        let world = await ReactionWorld {
            await $0.list(as: .direct(active: true))
            await $0.react(grace, "👍", on: 3)
        }
        #expect(world.feed.canReact(to: world.row(3)))
        await world.server.list(as: .direct(active: false))
        await world.directory.load(workspace: "team")
        #expect(!world.feed.canReact(to: world.row(3)))
        #expect(world.chips(3) == "👍1")
        world.tap("👍", 3)
        await world.settle()
        #expect(await world.toggles().isEmpty)
        #expect(world.feed.reactions.notice == nil)
    }

    /// The lists do not name it: what waits is not sent.
    @Test func anUnlistedChannelTakesNone() async {
        let world = await ReactionWorld()
        await world.server.holdToggles()
        world.tap("👍", 3)
        world.tap("🎉", 3)
        await world.waits()
        await world.server.list(as: .nothing)
        await world.directory.load(workspace: "team")
        #expect(!world.feed.takesReactions)
        await world.server.release()
        await world.shows(3, "👍1*")
        #expect(await world.toggles() == ["PUT 3 👍"])
    }

    @Test func aMessageInTheOutboxTakesNone() async {
        let world = await ReactionWorld()
        let unsent = FeedMessage(
            id: "x", clientMsgId: "x", seq: nil, authorId: ada, body: "hi", createdAt: .now, delivery: .sending)
        #expect(!world.feed.canReact(to: unsent))
        #expect(world.feed.reactions(of: unsent).isEmpty)
    }

    // MARK: access

    /// Nothing shows, also from late events and older pages, until a read asked for later succeeds.
    @Test(arguments: [(403, "channel.forbidden"), (404, "channel.not_found")])
    func aRefusedChannelShowsNothingUntilItIsRead(status: Int, code: String) async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.fail(.answer(status, code))
        await world.server.hold { !$0.hasPrefix("GET") || $0.contains("afterSeq") == false }
        let old = Task { await world.feed.loadLatest() }
        await world.waits()
        await world.server.refusePages(status, code)
        world.tap("🎉", 3)
        world.tap("🎉", 2)
        await world.waits(2)
        await world.server.releaseLast()
        await world.shows(3, "")
        #expect(!world.feed.takesReactions)
        await world.hear(world.server.react(grace, "🚀", on: 3))
        #expect(world.chips(3) == "")
        // The page of before the refusal.
        await world.server.release()
        _ = await old.value
        #expect(world.chips(3) == "")
        world.tap("👍", 3)
        #expect(await world.toggles() == ["PUT 3 🎉"])
        await world.server.allowPages()
        #expect(await eventually { await world.clock.waiting > 0 })
        world.clock.advance(by: .seconds(60))
        await world.shows(3, "👍1 🚀1")
        #expect(world.chips(2) == "")
        #expect(world.feed.takesReactions)
    }

    /// Any page tells the same.
    @Test(arguments: ReadWay.allCases) func aRefusedPageHidesTheChips(read: ReadWay) async {
        let world = await ReactionWorld(messages: 9, pageSize: 3) {
            await $0.react(grace, "👍", on: 8)
            if read == .attachments { await $0.attachImage(to: 8) }
        }
        if read == .newer {
            await world.server.react(grace, "👍", on: 5)
            #expect(await world.feed.jumpTo(seq: 5))
        }
        let seq = read == .newer ? 5 : 8
        #expect(world.chips(seq) == "👍1")
        await world.server.refusePages(404, "channel.not_found")
        await world.read(read)
        await world.shows(seq, "")
        #expect(!world.feed.takesReactions)
        await world.server.allowPages()
        #expect(await eventually { world.clock.waiting > 0 })
        world.clock.advance(by: .seconds(60))
        await world.shows(seq, "👍1")
    }

    /// The channel was read after the request went out: the refusal hides it all the same, and the read it asks for
    /// brings it back unless the channel is really gone.
    @Test(arguments: [true, false]) func aRefusalOlderThanAReadHidesUntilTheNextRead(gone: Bool) async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.fail(.answer(404, "channel.not_found"))
        await world.server.holdToggles()
        world.tap("🎉", 3)
        await world.waits()
        await world.feed.loadLatest()
        if gone { await world.server.refusePages(404, "channel.not_found") }
        await world.server.hold { $0.contains("/messages?") }
        await world.server.releaseOne()
        await world.waits()
        #expect(world.chips(3) == "")
        #expect(!world.feed.takesReactions)
        await world.server.release()
        await world.shows(3, gone ? "" : "👍1")
        if !gone { await world.settle() }
        #expect(await eventually { await world.feed.takesReactions == !gone })
        #expect(world.feed.reactions.notice == .failed)
    }

    /// A refusal of the account is not one of the channel.
    @Test func aRefusalOfTheAccountHidesNothing() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.server.fail(.answer(403, "auth.email_not_verified"))
        let reads = await world.reads()
        world.tap("🎉", 3)
        #expect(await eventually { await world.feed.reactions.notice == .failed })
        await world.shows(3, "👍1")
        #expect(world.feed.takesReactions)
        await quiet()
        #expect(await world.reads() == reads)
    }

    /// Every further refusal says nothing new.
    @Test func refusalsInARowReloadTheListsOnce() async {
        let world = await ReactionWorld()
        await world.server.refusePages(404, "channel.not_found")
        let (lists, reads) = (await world.server.listReads, await world.reads())
        let asked = world.directory.listsAsked
        await world.feed.loadLatest()
        for _ in 0..<5 {
            await quiet(rounds: 5)
            world.clock.advance(by: .seconds(61))
            // A refusal heard while the lists are still out rightly asks for them once more.
            #expect(await eventually { await world.directory.listsAnswered(after: asked) })
        }
        await quiet(rounds: 5)
        #expect(await world.reads() >= reads + 5)
        #expect(await world.server.listReads == lists + 1)
    }

    /// The refusal dropped the tap, but its request is still out; its answer is not the next one's.
    @Test func theAnswerOfADroppedTapDoesNotTakeTheNext() async {
        let world = await ReactionWorld()
        await world.server.holdToggles()
        world.tap("👍", 3)
        await world.waits()
        await world.server.refusePages(404, "channel.not_found")
        await world.feed.loadLatest()
        await world.server.allowPages()
        await world.feed.loadLatest()
        #expect(world.feed.takesReactions)
        world.tap("🎉", 2)
        await world.server.release()
        #expect(await eventually { await world.toggles() == ["PUT 3 👍", "PUT 2 🎉"] })
        await world.settle()
        #expect(world.chips(2) == "🎉1*")
    }

    /// The refused page is older than one that the server gave, but was heard later.
    @Test func anOldRefusedPageHidesTheChipsUntilTheNext() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3) { await $0.react(grace, "👍", on: 8) }
        await world.server.refusePages(404, "channel.not_found")
        await world.server.hold { $0.contains("beforeSeq") }
        let old = Task { await world.feed.loadOlder() }
        await world.waits()
        await world.server.allowPages()
        await world.feed.loadLatest()
        await world.server.hold { $0.hasPrefix("GET") }
        await world.server.releaseOne()
        await old.value
        #expect(world.chips(8) == "")
        #expect(!world.feed.takesReactions)
        await world.server.release()
        await world.shows(8, "👍1")
        #expect(world.feed.takesReactions)
    }

    /// The newest page lets the reader in again, but does not have this row: what an old page and an
    /// event said of it waits for its own read, which knows whose the reactions are.
    @Test func aRowNotReadSinceTheRefusalShowsNothing() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3) { await $0.react(ada, "👍", on: 4) }
        await world.feed.loadOlder()
        #expect(world.chips(4) == "👍1*")
        await world.server.hold { $0.hasPrefix("GET") }
        world.feed.noteReconnected()
        world.feed.rereadDoubtful()
        await world.waits()
        await world.server.fail(.answer(404, "channel.not_found"))
        world.tap("🎉", 9)
        await world.shows(4, "")
        let newest = Task { await world.feed.loadLatest() }
        await world.waits(2)
        await world.server.releaseOne()
        await quiet(rounds: 5)
        await world.server.releaseLast()
        await newest.value
        #expect(world.feed.takesReactions)
        #expect(world.chips(4) == "")
        await world.hear(world.server.react(grace, "🚀", on: 5))
        await world.server.release()
        await world.shows(4, "👍1*")
        await world.shows(5, "🚀1")
    }

    @Test func anEventAfterTheRefusalWaitsForTheRead() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3) { await $0.react(ada, "👍", on: 4) }
        await world.feed.loadOlder()
        await world.server.fail(.answer(404, "channel.not_found"))
        await world.server.hold { $0.contains("/messages") && $0.hasPrefix("GET") }
        world.tap("🎉", 9)
        await world.waits()
        await world.hear(world.server.react(grace, "👍", on: 4))
        #expect(world.chips(4) == "")
        await world.server.release()
        await world.shows(4, "👍2*")
    }

    /// The page was asked for before changes were forgotten; that says nothing about the access.
    @Test func forgottenChangesDoNotMakeARefusalOld() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3) { await $0.react(grace, "👍", on: 8) }
        world.feed.pendingChangesLimit = 2
        await world.server.refusePages(404, "channel.not_found")
        await world.server.hold { $0.contains("beforeSeq") }
        let reading = Task { await world.feed.loadOlder() }
        await world.waits()
        for seq in 1...3 { await world.hear(world.server.react(grace, "👍", on: seq)) }
        await world.server.release()
        await reading.value
        #expect(!world.feed.takesReactions)
        #expect(world.chips(8) == "")
    }

    /// Also when the socket or the channel came back after the page was asked for: the access can have been lost since.
    @Test(arguments: [false, true]) func aRefusalOfBeforeAReturnHidesUntilTheNextRead(listed: Bool) async {
        let world = await ReactionWorld(messages: 9, pageSize: 3)
        await world.server.refusePages(404, "channel.not_found")
        await world.server.hold { $0.contains("beforeSeq") }
        let reading = Task { await world.feed.loadOlder() }
        await world.waits()
        await world.server.allowPages()
        await world.server.hold { $0.hasPrefix("GET /api/channels") }
        if listed {
            world.feed.suspend()
            world.feed.resume()
        } else {
            world.feed.noteReconnected()
        }
        await world.server.releaseOne()
        await reading.value
        #expect(!world.feed.takesReactions)
        await world.server.release()
        #expect(await eventually { await world.feed.takesReactions })
    }

    // MARK: own marks that are not known

    /// Rows 4 to 9 after a refusal, let in again by the newest page. The read of the older ones waits.
    private func worldWithUnreadRows(prepare: (ReactionServer) async -> Void) async -> ReactionWorld {
        let world = await ReactionWorld(messages: 9, pageSize: 3, prepare: prepare)
        await world.feed.loadOlder()
        await world.server.fail(.answer(404, "channel.not_found"))
        await world.server.hold { $0.hasPrefix("GET \(messagesPath)") }
        world.tap("🎉", 9)
        await world.waits()
        let newest = Task { await world.feed.loadLatest() }
        await world.waits(2)
        await world.server.releaseLast()
        await newest.value
        #expect(world.feed.takesReactions)
        return world
    }

    /// Or a tap on the reader's own chip would put it once more.
    @Test func anEventAfterTheReturnShowsNothingOfAnUnreadRow() async {
        let world = await worldWithUnreadRows { await $0.react(ada, "👍", on: 4) }
        await world.hear(world.server.react(grace, "🎉", on: 4))
        #expect(world.chips(4) == "")
        // Nor does an edit, which brings a copy without reactions.
        await world.hear(event("message:updated", #"{"message":\#(wireMessage(4, body: "new", version: 2))}"#))
        #expect(world.chips(4) == "")
        await world.server.release()
        await world.shows(4, "👍1* 🎉1")
        world.tap("👍", 4)
        await world.settle()
        #expect(await world.toggles().last == "DELETE 4 👍")
    }

    /// The picker shows no mark, so the reader means to put it: the server keeps the one there.
    @Test func aTapOnAnUnreadRowPuts() async {
        let world = await worldWithUnreadRows {
            await $0.react(ada, "🚀", on: 4)
            await $0.react(ada, "👍", on: 4)
        }
        world.tap("👍", 4)
        #expect(await eventually { await world.toggles().last == "PUT 4 👍" })
        // The answer knows all the marks.
        await world.shows(4, "🚀1* 👍1*")
        await world.server.release()
        await world.settle()
        #expect(world.chips(4) == "🚀1* 👍1*")
    }

    @Test func anAnswerTellsTheMarksOfAnUnreadRowAlsoAfterAnEvent() async {
        let world = await worldWithUnreadRows { await $0.react(ada, "🚀", on: 4) }
        // The lists beside the feed and the right to moderate are read again by now too.
        await world.server.hold { $0.hasPrefix("PUT") }
        world.tap("👍", 4)
        await world.waits(2)
        await world.hear(world.server.react(grace, "🎉", on: 4))
        await world.server.releaseLast()
        await world.shows(4, "🚀1* 👍1* 🎉1")
        await world.server.release()
        await world.settle()
        #expect(world.chips(4) == "🚀1* 👍1* 🎉1")
    }

    /// The reader took 👍 back on another device, and that is forgotten: the older page must not mark it.
    @Test func aPageOlderThanForgottenChangesShowsNoMarks() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3) { await $0.react(ada, "👍", on: 4) }
        world.feed.pendingChangesLimit = 2
        await world.server.hold { $0.hasPrefix("GET") }
        let reading = Task { await world.feed.loadOlder() }
        await world.waits()
        await world.hear(world.server.react(ada, "👍", on: 4, false))
        for seq in [4, 5, 6] { await world.hear(world.server.react(grace, "🎉", on: seq)) }
        await world.server.releaseOne()
        await reading.value
        await world.waits()
        #expect(world.chips(4) == "")
        await world.server.release()
        await world.shows(4, "🎉1")
    }

    @Test func anEventOfAMessageNotLoadedIsNoChip() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3)
        await world.hear(world.server.react(grace, "👍", on: 2))
        #expect(world.feed.reactions.shown(messageID(2)).isEmpty)
    }

    /// No page brought it, but nothing about it was missed.
    @Test func aLiveMessageShowsItsReactions() async {
        let world = await ReactionWorld()
        await world.server.addMessage()
        // Of two devices' events this one was faster than the message.
        await world.hear(world.server.react(ada, "🎉", on: 4))
        await world.hear(event("message:new", #"{"message":\#(wireMessage(4))}"#))
        #expect(world.chips(4) == "🎉1*")
        await world.hear(world.server.react(grace, "👍", on: 4))
        #expect(world.chips(4) == "🎉1* 👍1")
    }

    @Test func aLiveMessageOfARefusedChannelWaitsForARead() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3)
        await world.server.refusePages(404, "channel.not_found")
        await world.feed.loadLatest()
        await world.server.addMessage()
        await world.hear(event("message:new", #"{"message":\#(wireMessage(10))}"#))
        await world.hear(world.server.react(grace, "👍", on: 10))
        #expect(world.chips(10) == "")
        await world.server.allowPages()
        #expect(await eventually { world.clock.waiting > 0 })
        // The first page ends at 9.
        world.clock.advance(by: .seconds(60))
        await world.shows(10, "👍1")
    }

    // MARK: the end of the feed

    enum End: CaseIterable { case removed, signOut, workspace }

    @Test(arguments: End.allCases) func aQueuedToggleIsNeverSentAfterTheEnd(end: End) async {
        let world = await ReactionWorld()
        await world.server.holdToggles()
        world.tap("👍", 3)
        world.tap("🎉", 3)
        await world.waits()
        let row = world.row(3)
        switch end {
        case .removed: await world.hear(event("channel:removed", #"{"channelIds":["\#(channel)"]}"#))
        case .signOut: world.directory.reset()
        case .workspace: await world.directory.load(workspace: "other")
        }
        #expect(world.feed.reactions(of: row).isEmpty)
        await world.server.release()
        await quiet(rounds: 15)
        #expect(await world.toggles() == ["PUT 3 👍"])
        // The late answer, an event and a tap change nothing.
        world.feed.apply(
            ReactionChange(
                messageID: messageID(3), actorID: grace, emoji: "🚀", actorReacted: true,
                counts: [ReactionCount(emoji: "🚀", count: 1)]))
        world.feed.toggleReaction("🚀", on: row)
        #expect(world.feed.reactions.shown(messageID(3)).isEmpty)
        #expect(world.feed.reactions.notice == nil)
        #expect(await world.toggles().count == 1)
    }

    @Test func aLatePageAfterTheEndBringsNoReactions() async {
        let world = await ReactionWorld(messages: 9, pageSize: 3) { await $0.react(grace, "👍", on: 5) }
        await world.server.hold { $0.contains("beforeSeq") }
        let reading = Task { await world.feed.loadOlder() }
        await world.waits()
        world.directory.reset()
        await world.server.release()
        await reading.value
        #expect(world.feed.reactions.shown(messageID(5)).isEmpty)
    }

    @Test func aLateFailureAfterTheEndSaysNothing() async {
        let world = await ReactionWorld()
        await world.server.fail(.answer(403, "message.react_forbidden"))
        await world.server.holdToggles()
        world.tap("👍", 3)
        await world.waits()
        world.directory.reset()
        await world.server.release()
        await quiet(rounds: 15)
        #expect(world.feed.reactions.notice == nil)
    }

    /// The next account's feed is another one, and `mine` is per reader.
    @Test func anotherAccountStartsAfresh() async {
        let world = await ReactionWorld()
        await world.server.holdToggles()
        world.tap("👍", 3)
        await world.waits()
        world.directory.reset()
        await world.directory.load(workspace: "team")
        let next = world.directory.feed(for: channel, authorID: grace)!
        await world.server.release()
        await quiet(rounds: 15)
        #expect(next !== world.feed)
        #expect(next.reactions.shown(messageID(3)).isEmpty)
    }

    /// Leaving the channel is no end: the reader tapped, and it goes out.
    @Test func leavingTheChannelKeepsWhatWasTapped() async {
        let world = await ReactionWorld()
        await world.server.holdToggles()
        world.tap("👍", 3)
        world.tap("🎉", 3)
        await world.waits()
        world.feed.endVisit()
        await world.server.release()
        #expect(await eventually { await world.toggles().count == 2 })
        await world.shows(3, "👍1* 🎉1*")
    }

    // MARK: the wire

    /// A variation selector, a joined sequence, a skin tone, a keycap: each goes out as it is.
    @Test(arguments: ["❤️", "👩‍💻", "👍🏽", "#️⃣", "🇨🇿"]) func theEmojiIsPercentEncodedInThePath(emoji: String) async {
        let world = await ReactionWorld()
        world.tap(emoji, 3)
        await world.settle()
        let encoded = emoji.utf8.map { byte in
            byte == 0x23 ? "%23" : String(format: "%%%02X", byte)
        }.joined()
        #expect(await world.server.sent.contains("PUT \(messagesPath)/\(messageID(3))/reactions/\(encoded)"))
        #expect(world.chips(3) == "\(emoji)1*")
    }

    @Test func aDamagedEventIsIgnored() async {
        let world = await ReactionWorld { await $0.react(grace, "👍", on: 3) }
        await world.hear(
            event("reaction:changed", #"{"channelId":"\#(channel)","messageId":"\#(messageID(3))"}"#),
            event("reaction:changed", #"{"channelId":"\#(channel)","messageId":"\#(messageID(3))","actorId":"\#(grace)","emoji":"👍","actorReacted":true,"reactions":"no"}"#))
        #expect(world.chips(3) == "👍1")
    }
}
