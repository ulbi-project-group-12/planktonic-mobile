import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"

private func messageID(_ seq: Int) -> String { String(format: "0190f5c4-0000-7000-9000-%012d", seq) }

private func event(_ name: String, _ argument: String) -> SocketEvent {
    SocketEvent(payload: #"["\#(name)",\#(argument)]"#)!
}

/// A channel of three messages. Every request about it is answered twice over: what the answer says is fixed at one moment
/// (`serve`), and it comes back at another (`send back`), both in any order.
private actor RefusalServer: ClientTransport {
    enum Kind { case page, mark, thread, pins, pin, reaction, marks, save, members, right, send, reply, list, leave, lookup }
    /// The leave that asks, by its number. What it starts has the number too, so only its own requests count, until its end.
    @TaskLocal static var leave: Int?
    private var overLeaves: Set<Int> = []
    func end(leave: Int) { overLeaves.insert(leave) }
    struct Request {
        let kind: Kind
        let line: String
        var leave: Int?
        var answer: (status: Int, text: String)?
        var isOut = true
        var isLetIn: Bool { answer.map { (200..<300).contains($0.status) } ?? false }
        var isRefused: Bool { answer.map { $0.text.contains("channel.not_found") } ?? false }
    }

    private(set) var asked: [Request] = []
    private var gates: [Int: CheckedContinuation<Void, Never>] = [:]
    private var isHolding = false
    private var holdsLists = false
    private var isReadable = true
    private var faults: [Int] = []
    private var pinned: Set<Int> = [2]
    private(set) var hasReacted = false
    private(set) var hasSaved = false

    func hold(lists: Bool = false) { (isHolding, holdsLists) = (true, lists) }
    func set(readable: Bool) { isReadable = readable }
    /// The next request served meets this status instead.
    func fail(_ status: Int) { faults.append(status) }
    func heal() { faults = [] }
    var out: [Int] { gates.keys.sorted() }
    var unserved: [Int] { out.filter { asked[$0].answer == nil } }
    var pins: Set<Int> { pinned }
    var names: [String] { asked.map(\.line) }

    func serve(_ index: Int) {
        guard asked[index].answer == nil else { return }
        let request = asked[index]
        if let status = faults.popLast() {
            let limit = status == 429 ? #","retryAfterMs":40000"# : ""
            asked[index].answer = (status, #"{"code":"\#(status == 429 ? "request.rate_limited" : "server.internal")"\#(limit)}"#)
        } else if !isReadable, request.kind != .list {
            asked[index].answer = (404, #"{"code":"channel.not_found"}"#)
        } else {
            asked[index].answer = answer(request)
        }
    }

    func sendBack(_ index: Int) {
        serve(index)
        asked[index].isOut = false
        gates.removeValue(forKey: index)?.resume()
    }

    private var chips: String {
        #"[{"emoji":"👍","count":1,"mine":false}\#(hasReacted ? #",{"emoji":"🎉","count":1,"mine":true}"# : "")]"#
    }

    /// What everybody hears of a reaction that was stored.
    func reactionEvent(_ index: Int) -> SocketEvent {
        let on = asked[index].line.hasPrefix("PUT")
        let counts = #"{"emoji":"👍","count":1}\#(hasReacted ? #",{"emoji":"🎉","count":1}"# : "")"#
        return event(
            "reaction:changed",
            #"{"channelId":"\#(channel)","messageId":"\#(messageID(1))","actorId":"\#(ada)","emoji":"🎉","added":\#(on),"actorReacted":\#(hasReacted),"reactions":[\#(counts)]}"#)
    }

    private func message(_ seq: Int, extras: Bool = false) -> String {
        let more = extras && seq == 1 ? #","reactions":\#(chips)"# : ""
        return #"{"id":"\#(messageID(seq))","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"\#(messageID(seq))","body":"m\#(seq)","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false\#(more)}"#
    }

    private func pin(_ seq: Int) -> String {
        #"{"channelId":"\#(channel)","messageId":"\#(messageID(seq))","pinnedById":"\#(grace)","pinnedAt":"2026-12-10T10:00:0\#(seq).000Z","message":\#(message(seq))}"#
    }

    private func answer(_ request: Request) -> (Int, String) {
        let line = request.line
        switch request.kind {
        case .page:
            func number(_ name: String) -> Int? {
                line.components(separatedBy: name + "=").dropFirst().first.flatMap { Int($0.prefix { $0.isNumber }) }
            }
            let rows = (1...3).filter { $0 > number("afterSeq") ?? 0 && $0 < number("beforeSeq") ?? .max }
            return (200, #"{"messages":[\#(rows.prefix(number("limit") ?? 50).map { message($0, extras: true) }.joined(separator: ","))],"hasMore":false}"#)
        case .marks:
            return (200, #"{"messageIds":["\#(messageID(2))"\#(hasSaved ? #","\#(messageID(3))""# : "")]}"#)
        case .save:
            hasSaved = line.hasPrefix("PUT")
            return (204, "")
        case .members: return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        case .right: return (503, "")
        // The outbox tries again by itself, whatever feeds there are.
        case .send, .reply: return (503, "")
        case .list: return (200, other(line))
        // In trouble, so that the leave asks for the channel itself, or a plain refusal.
        case .leave: return request.leave!.isMultiple(of: 2) ? (503, "") : (403, #"{"code":"channel.leave_forbidden"}"#)
        case .lookup:
            return (200, #"{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"canManageChannel":false}"#)
        case .mark:
            return (200, #"{"channelId":"\#(channel)","lastReadSeq":"3","unreadCount":0,"mentionCount":0}"#)
        case .thread:
            return (200, #"{"root":\#(message(1)),"replies":[],"hasMore":false}"#)
        case .pins:
            return (200, #"{"pins":[\#(pinned.sorted(by: >).map(pin).joined(separator: ","))]}"#)
        case .pin:
            let seq = Int(line.suffix(12))!
            guard line.hasPrefix("PUT") else {
                pinned.remove(seq)
                return (204, "")
            }
            pinned.insert(seq)
            return (200, pin(seq))
        case .reaction:
            hasReacted = line.hasPrefix("PUT")
            return (200, #"{"messageId":"\#(messageID(1))","reactions":\#(chips)}"#)
        }
    }

    private func other(_ path: String) -> String {
        if path.hasSuffix("/projects") {
            return #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#
        }
        if path.hasSuffix("/projects/BE/channels"), !path.contains("/workspaces/other/") {
            return #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"3","unreadCount":0,"mentionCount":0}]"#
        }
        return "[]"
    }

    private func kind(_ path: String, isPost: Bool) -> Kind? {
        if holdsLists, path.hasSuffix("/workspaces/team/projects/BE/channels") { return .list }
        if isPost, path.hasSuffix("/channels/\(channel)/messages") { return .send }
        if isPost, path.hasSuffix("/replies") { return .reply }
        if path.contains("/reactions/") { return .reaction }
        if path.hasSuffix("/channels/\(channel)/saved-messages") { return .marks }
        if path.hasSuffix("/saved") { return .save }
        if path.hasSuffix("/channels/\(channel)/members") { return .members }
        if path.hasSuffix("/channels/\(channel)/leave") { return .leave }
        if path.hasSuffix("/channels/\(channel)") { return Self.leave.map(overLeaves.contains) ?? true ? .right : .lookup }
        if path.contains("/replies") { return .thread }
        if path.hasSuffix("/pins") { return .pins }
        if path.contains("/pins/") { return .pin }
        if path.hasSuffix("/read") { return .mark }
        return path.contains("/messages") ? .page : nil
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        let path = request.path ?? ""
        var answer = (status: 200, text: "")
        if let kind = kind(path, isPost: request.method == .post) {
            let index = asked.count
            asked.append(Request(kind: kind, line: "\(request.method.rawValue) \(path)", leave: [.leave, .lookup].contains(kind) ? Self.leave : nil))
            stopAtCap(asked.count, limit: 2_000)
            // The names are asked for once, unless they are refused: that answer is out from the start.
            if isHolding || kind == .members { await withCheckedContinuation { gates[index] = $0 } } else { sendBack(index) }
            answer = asked[index].answer!
        } else {
            answer.text = other(path)
        }
        if answer.status == 0 { throw URLError(.networkConnectionLost) }
        var response = HTTPResponse(status: .init(code: answer.status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(answer.text.utf8)))
    }
}

/// UL-1076. The server fixes what it answers at one moment and the app hears it at another. A refusal counts from when it
/// is heard: all that landed before goes, whatever the order of asking, and only what is asked for from then on shows again.
@MainActor
private final class RefusalChaos {
    private let seed: UInt64
    private var random: SeededRandom
    private let server = RefusalServer()
    private let clock = ManualClock()
    private let screen = MessageFeed.ReadingScreen(window: UUID())
    private let directory: ChannelDirectory
    private let store: RealtimeStore
    private var feed: MessageFeed!
    private var log: [String] = []
    private var isHere = true
    /// Requests from this number on were made after the last refusal was heard.
    private var from = 0
    /// Whether a refusal has been heard, whoever asked, with no page or read mark let in since.
    private var isRefused = false
    /// The newest request of each kind that was let in and came.
    private var landed: [RefusalServer.Kind: Int] = [:]
    /// No list of pins is asked for before this.
    private var pinsHeldUntil: ContinuousClock.Instant?

    init(seed: UInt64) {
        self.seed = seed
        random = SeededRandom(mixing: seed)
        directory = ChannelDirectory(
            client: client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))), clock: clock)
        store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            currentUserID: { ada }, token: { "a1" }, refreshToken: {})
    }

    private var text: Comment { "seed \(seed): \(log.joined(separator: ", "))" }
    private func pick(_ count: Int) -> Int { Int.random(in: 0..<count, using: &random) }

    func run() async {
        await directory.load(workspace: "team")
        feed = directory.feed(for: channel, authorID: ada)!
        // Both wait for the names, which are answered later.
        Task { await store.connect() }
        await quiet()
        Task { await visit() }
        directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: screen.window)
        feed.draft = "typed"
        #expect(await until { self.isWhole }, "\(text) \(state)")
        feed.noteVisible(seq: 3, on: screen)
        for (index, request) in await server.asked.enumerated() where request.isLetIn { landed[request.kind] = index }
        await server.hold()
        for _ in 0..<40 {
            await step()
            await quiet(rounds: 2)
            check()
        }
        await server.heal()
        await server.set(readable: true)
        if !isHere { await enter() }
        // By itself: nobody presses anything, but for a thread that met no connection.
        let isBack = await goOn(seconds: 200) {
            if self.thread?.failure == .notLoaded { self.thread?.reload() }
            return self.isWhole
        }
        #expect(isBack, "it does not come back: \(text) \(state)")
        _ = await goOn(seconds: 130, step: 10) { false }
        // The marks do not ask again after a lost answer, but with the next visit.
        feed.saved.refetch()
        _ = await goOn(seconds: 20, step: 10) { false }
        let count = await server.asked.count
        _ = await goOn(seconds: 130, step: 10) { false }
        let (pins, hasReacted, hasSaved) = await (server.pins, server.hasReacted, server.hasSaved)
        #expect(feed.saved.isSaved(messageID(2)) && feed.saved.mark(of: messageID(3)) == hasSaved, text)
        #expect(isWhole && feed.draft == "typed" && feed.reactions.shown(messageID(1)).has("🎉") == hasReacted, text)
        #expect(Set(feed.pins.pinnedIDs) == Set(pins.map(messageID)), text)
        #expect(await server.asked.count == count, "it goes on asking: \(text)")
        #expect(count < 500, "\(count) requests: \(text)")
    }

    private var state: String {
        "closed \(feed.isClosed), \(feed.timeline.count) rows, pins \(feed.pins.pins?.count ?? -1), thread \(thread?.root != nil), chips \(feed.reactions.shown(messageID(1)).map(\.emoji)), name \(!directory.hidesName(channel))"
    }
    private var thread: ThreadStore? { feed.threads[messageID(1)] }
    private var isWhole: Bool {
        !feed.isClosed && feed.timeline.count == 3 && feed.pins.pins != nil && thread?.root != nil
            && feed.reactions.shown(messageID(1)).contains { $0.emoji == "👍" } && !directory.hidesName(channel)
    }

    private func visit() async {
        feed.setReadingActive(true, on: screen)
        await feed.beginVisit(unread: directory.unread(for: channel), on: screen)
        feed.noteVisible(seq: 3, on: screen)
    }

    private func enter() async {
        isHere = true
        Task { await visit() }
        directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(1)), in: screen.window)
        await quiet(rounds: 2)
    }

    /// Answers whatever is asked and runs the clock on, a second at a time.
    private func goOn(seconds: Int, step: Int = 1, until isDone: @MainActor () -> Bool) async -> Bool {
        for _ in 0..<seconds / step {
            for _ in 0..<20 {
                await quiet(rounds: 2)
                guard let index = await server.out.first else { break }
                await answer(index)
            }
            check()
            if isDone() { return true }
            clock.advance(by: .seconds(step))
        }
        return isDone()
    }

    /// The answer comes, and what may show from now on is worked out from it.
    private func answer(_ index: Int) async {
        let next = await server.asked.count
        await server.sendBack(index)
        let request = await server.asked[index]
        log.append("\(index) \(request.kind) \(request.answer!.status)")
        if request.kind == .reaction, request.isLetIn { await store.handle(await server.reactionEvent(index)) }
        if [.pins, .pin].contains(request.kind), request.answer?.status == 429 { pinsHeldUntil = clock.now + .seconds(40) }
        if request.isRefused {
            (from, isRefused) = (next, true)
        } else if request.isLetIn {
            landed[request.kind] = max(landed[request.kind] ?? -1, index)
            if index >= from, request.kind == .page || request.kind == .mark { isRefused = false }
        }
        let isClosed = isRefused
        if isClosed { #expect(await until { self.feed.isClosed }, "a refusal was not heard: \(text)") }
        await quiet(rounds: 2)
    }

    private func check() {
        // The reader's own tap shows at once.
        let chips = feed.reactions.shown(messageID(1)).filter { $0.emoji != "🎉" }
        if isRefused {
            #expect(feed.isClosed && directory.isClosed(channel), "open after a refusal: \(text)")
            #expect(feed.timeline.isEmpty && thread?.root == nil && chips.isEmpty && !feed.takesReactions, "\(text) \(state)")
        }
        if landed[.pins] ?? -1 < from { #expect(feed.pins.pins == nil, "old pins: \(text)") }
        if feed.saved.mark(of: messageID(2)) == true { #expect(landed[.marks] ?? -1 >= from, "old marks: \(text)") }
        if thread?.root != nil { #expect(landed[.thread] ?? -1 >= from, "an old thread: \(text)") }
        if !chips.isEmpty { #expect(max(landed[.page] ?? -1, landed[.reaction] ?? -1) >= from, "old chips: \(text)") }
        #expect(feed.draft == "typed", text)
    }

    private func step() async {
        let lists = await server.asked.count { $0.kind == .pins }
        let mayAsk = pinsHeldUntil.map { clock.now >= $0 } ?? true
        switch pick(24) {
        case 0...5:
            if let index = await server.out.randomElement(using: &random) { await answer(index) }
        case 6...8:
            // Answered now, heard later.
            if let index = await server.unserved.randomElement(using: &random) {
                log.append("serves \(index)")
                await server.serve(index)
            }
        case 9, 10:
            log.append("access lost")
            await server.set(readable: false)
        case 11, 12:
            log.append("access back")
            await server.set(readable: true)
        case 13:
            let status = [429, 503, 0][pick(3)]
            log.append("fails \(status)")
            await server.fail(status)
        case 14:
            log.append("connects again")
            store.apply(.reconnecting)
            directory.noteDisconnected()
            Task { await store.connect() }
        case 15:
            log.append("loads")
            Task { await feed.loadLatest() }
        case 16:
            log.append("marks")
            Task { _ = await feed.markAllRead().value; try? await feed.postReadMark(3) }
        case 17:
            log.append("reacts")
            if feed.takesReactions { feed.reactions.toggle("🎉", on: messageID(1)) }
        case 18:
            let on = pick(2) == 0
            log.append(on ? "pins" : "unpins")
            let pins = feed.pins
            Task { if on { await pins.pin(messageID: messageID(3), in: screen.window) } else { await pins.unpin(messageID: messageID(3), in: screen.window) } }
        case 19:
            let on = pick(2) == 0
            log.append(on ? "saves" : "forgets")
            Task { try? await feed.saved.setSaved(on, messageID: messageID(3)) }
        case 20:
            log.append("reads the marks")
            feed.saved.refetch()
        case 21:
            log.append("lists")
            Task { await directory.load(workspace: "team") }
        case 22:
            log.append(isHere ? "leaves" : "comes")
            if isHere {
                isHere = false
                feed.readingEnded(on: screen)
                feed.endVisit(on: screen)
            } else {
                await enter()
            }
        default:
            let seconds = [1, 5, 40][pick(3)]
            log.append("\(seconds) s")
            clock.advance(by: .seconds(seconds))
            return
        }
        await quiet(rounds: 2)
        if !mayAsk { #expect(await server.asked.count { $0.kind == .pins } == lists, "a list of pins in the pause: \(text)") }
    }
}

/// UL-1076. The same without a feed that is always there: messages and replies outlive it, lists of any age land, and a feed
/// is made at any moment. After a refusal the channel has no name, is no target and shows nothing until something asked
/// for later was let in: a list for the name, a page or a read mark for all of it.
@MainActor
private final class AccessChaos {
    private let seed: UInt64
    private var random: SeededRandom
    private let server = RefusalServer()
    private let clock = ManualClock()
    private let screen = MessageFeed.ReadingScreen(window: UUID())
    private let directory: ChannelDirectory
    private let outbox: Outbox
    private var log: [String] = []
    private var isHere = false
    /// Requests from this number on were made after the last refusal was heard; nil: none was.
    private var from: Int?
    /// Nothing asked for since was let in: no page and no read mark; no list either.
    private var (isRefused, isUnnamed) = (false, false)
    /// No feed was there when a later list named the channel, or another workspace came: the refusal is forgotten, with all
    /// that was known.
    private var isFresh = false
    private var (leaves, leavesMade) = ([Int: ChannelLeave](), 0)
    /// What waits for the leaves that are out: the number of the next request when it was heard. Not sure: a closed channel
    /// does not show whether its feed heard it, which waits for nothing.
    private var held: (from: Int, isSure: Bool)?

    init(seed: UInt64) {
        self.seed = seed
        random = SeededRandom(mixing: seed)
        let session: SessionClient = client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
        let outbox = Outbox(client: session.current, accountID: ada, clock: clock)
        self.outbox = outbox
        directory = ChannelDirectory(client: session, outbox: { outbox }, clock: clock)
    }

    private var text: Comment { "seed \(seed): \(log.joined(separator: ", "))" }
    private func pick(_ count: Int) -> Int { Int.random(in: 0..<count, using: &random) }
    private var feed: MessageFeed? { directory.keptFeed(channel) }

    func run() async {
        await directory.load(workspace: "team")
        if pick(2) == 0 { visit() }
        await quiet()
        await server.hold(lists: true)
        for _ in 0..<60 {
            await step()
            await quiet(rounds: 2)
            check()
        }
        await server.heal()
        await server.set(readable: true)
        _ = await goOn(seconds: 1) { false }
        // By itself without a feed. One that is off screen has asked once for each list, and lists that failed wait for a
        // connection.
        if feed != nil || directory.loadFailure != nil { Task { await directory.load(workspace: "team") } }
        let isNamed = await goOn(seconds: 200) { self.directory.title(for: channel) == "general" && self.directory.reaches(channel) }
        #expect(isNamed, "no name: \(text)")
        if feed == nil || !isHere { visit() }
        let isBack = await goOn(seconds: 200) {
            guard let feed = self.feed, !feed.isClosed else { return false }
            // The first page met a server in trouble: the reader presses "Try again". Not for a refusal that is over.
            if let failure = feed.loadFailure, failure != .workspaceNotFound { Task { await feed.retryOpen() } }
            return feed.timeline.count { $0.seq != nil } == 3
        }
        #expect(isBack, "it does not come back: \(text)")
        // A message the server is in trouble with goes on for so long.
        _ = await goOn(seconds: 6_000, step: 60) { false }
        let count = await server.asked.count
        _ = await goOn(seconds: 600, step: 60) { false }
        #expect(await server.asked.count == count, "it goes on asking: \(text)")
        #expect(directory.title(for: channel) == "general" && feed?.isClosed == false, text)
    }

    private func visit() {
        isHere = true
        guard let feed = directory.feed(for: channel, authorID: ada) else { return }
        feed.setReadingActive(true, on: screen)
        Task { await feed.beginVisit(unread: directory.unread(for: channel), on: screen) }
    }

    private func goOn(seconds: Int, step: Int = 1, until isDone: @MainActor () -> Bool) async -> Bool {
        for _ in 0..<seconds / step {
            for _ in 0..<20 {
                await quiet(rounds: 2)
                guard let index = await server.out.first else { break }
                await answer(index)
            }
            check()
            if isDone() { return true }
            clock.advance(by: .seconds(step))
        }
        return isDone()
    }

    private func answer(_ index: Int) async {
        let next = await server.asked.count
        let wasClosed = directory.isClosed(channel)
        await server.sendBack(index)
        let request = await server.asked[index]
        log.append("\(index) \(request.kind) \(request.answer!.status)")
        if let leave = request.leave { return await ended(leave, request, index: index, next: next, wasClosed: wasClosed) }
        if request.isRefused {
            await quiet(rounds: 2)
            if leaves.isEmpty || [.send, .reply].contains(request.kind) {
                await heard(next)
            } else if wasClosed {
                held = (next, false)
            } else if directory.isClosed(channel) {
                refused(next)
            } else {
                held = (next, true)
            }
        } else if request.isLetIn, index >= from ?? 0 {
            if [.page, .mark].contains(request.kind) { (isRefused, isUnnamed) = (false, false) }
            if request.kind == .list {
                isUnnamed = false
                // Its next feed starts open, and empty.
                if feed == nil { isFresh = true }
            }
        }
        await quiet(rounds: 2)
    }

    private func heard(_ next: Int) async {
        // The leaves decide first, and the channel stays as it is.
        guard leaves.isEmpty else { return held = (next, true) }
        refused(next)
        #expect(await until { self.directory.isClosed(channel) }, "a refusal was not heard: \(text)")
    }

    /// An answer to a leave: it asks again, or it is over.
    private func ended(_ number: Int, _ request: RefusalServer.Request, index: Int, next: Int, wasClosed: Bool) async {
        guard let leave = leaves[number] else { return }
        if request.isRefused { held = (next, true) }
        if request.kind == .lookup, request.isLetIn, let held, index >= held.from { self.held = nil }
        var asksAgain = false
        #expect(await until {
            asksAgain = await self.server.asked.dropFirst(next).contains { $0.leave == number }
            return asksAgain || leave.left || leave.leaveFailed
        }, "leave \(number) hangs: \(text)")
        guard !asksAgain else { return }
        leaves[number] = nil
        await server.end(leave: number)
        log.append("leave \(number) \(leave.left ? "works" : "fails")")
        if leave.left {
            // The channel is gone from the device, until a list names it again.
            (held, isRefused, isUnnamed, isFresh) = (nil, false, false, true)
        } else if held == nil || !leaves.isEmpty {
            #expect(directory.isClosed(channel) == wasClosed, "closed by what is over or still waits: \(text)")
        } else if let held {
            self.held = nil
            guard held.isSure else { return }
            refused(next)
            #expect(directory.isClosed(channel), "a refusal was lost with the leaves: \(text)")
        }
    }

    private func refused(_ next: Int) { (from, isRefused, isUnnamed, isFresh) = (next, true, true, false) }

    private func check() {
        if isRefused {
            #expect(isFresh || directory.isClosed(channel), "open after a refusal: \(text)")
            #expect(isFresh || feed?.isClosed != false, "its feed is open after a refusal: \(text)")
            let rows = feed?.timeline.count { $0.seq != nil } ?? 0
            #expect(rows == 0, "\(rows) rows after a refusal: \(text)")
            #expect(isFresh || feed?.pins.pins == nil && feed?.threads[messageID(1)]?.root == nil, "parts after a refusal: \(text)")
        }
        if isUnnamed {
            #expect(directory.title(for: channel) == nil, "a name after a refusal: \(text)")
            #expect(!directory.searchableChannels.values.joined().contains { $0.id == channel }, "found after a refusal: \(text)")
            #expect(isFresh || !directory.reaches(channel), "a target after a refusal: \(text)")
        }
    }

    private func step() async {
        // The channel may have been found lost, and its feed gone with the visit.
        if feed == nil { isHere = false }
        switch pick(28) {
        case 0...6:
            if let index = await server.out.randomElement(using: &random) { await answer(index) }
        case 7, 8:
            if let index = await server.unserved.randomElement(using: &random) {
                log.append("serves \(index)")
                await server.serve(index)
            }
        case 9, 10:
            log.append("access lost")
            await server.set(readable: false)
        case 11, 12:
            log.append("access back")
            await server.set(readable: true)
        case 13:
            let status = [429, 503, 0][pick(3)]
            log.append("fails \(status)")
            await server.fail(status)
        case 14, 15:
            log.append("lists")
            Task { await directory.load(workspace: "team") }
        case 16:
            log.append("another workspace and back")
            isHere = false
            isFresh = true
            await directory.load(workspace: "other")
            Task { await directory.load(workspace: "team") }
        case 17:
            log.append("makes a feed")
            _ = directory.feed(for: channel, authorID: ada)
        case 18:
            log.append(isHere ? "leaves" : "comes")
            if isHere, let feed {
                isHere = false
                feed.readingEnded(on: screen)
                feed.endVisit(on: screen)
            } else {
                visit()
            }
        case 19:
            guard let feed, !feed.isClosed else { return }
            log.append("sends")
            _ = feed.send("hello")
        case 20:
            guard let feed, !feed.isClosed else { return }
            log.append("replies")
            outbox.openComposer(of: messageID(1), in: feed)
            guard let composer = feed.threadComposers[messageID(1)] else { return }
            composer.draft = "a reply"
            _ = composer.send()
        case 21:
            guard let feed else { return }
            log.append("marks, tries again")
            Task { try? await feed.postReadMark(3) }
            Task { _ = await feed.retryOpen() }
        case 22:
            log.append("a screen is refused")
            let next = await server.asked.count
            directory.noteRefused(channel, askedAt: SavedOrder.next())
            await heard(next)
        case 23...25:
            guard leaves.count < 2, let ticket = directory.requestTicket() else { return }
            leavesMade += 1
            let (number, leave) = (leavesMade, ChannelLeave(directory: directory, ticket: ticket, channelID: channel))
            log.append("leave \(number)")
            leaves[number] = leave
            Task { await RefusalServer.$leave.withValue(number) { await leave.leave(closing: AppNavigation()) } }
            #expect(await until { await self.server.asked.contains { $0.leave == number } }, text)
        default:
            let seconds = [1, 5, 70][pick(3)]
            log.append("\(seconds) s")
            clock.advance(by: .seconds(seconds))
        }
        await quiet(rounds: 2)
    }
}

@MainActor
struct RefusalOrderTests {
    /// 400 orders too.
    @Test(arguments: 0..<40) func aRefusalHidesTheChannelWithAFeedOrWithout(part: UInt64) async {
        for seed in 0..<10 { await AccessChaos(seed: part * 10 + UInt64(seed)).run() }
    }

    /// 400 orders, 40 of them at a time.
    @Test(arguments: 0..<40) func anyOrderShowsNothingFromBeforeARefusal(part: UInt64) async {
        for seed in 0..<10 { await RefusalChaos(seed: part * 10 + UInt64(seed)).run() }
    }
}
