import Foundation
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let messagesPath = "/api/channels/\(channel)/messages"
private let rootID = "0190f5c4-0000-7000-9000-000000000001"
private let otherRootID = "0190f5c4-0000-7000-9000-000000000002"

private func replyID(_ seq: Int) -> String { String(format: "0190f5c4-0000-7000-a000-%012d", seq) }

private struct Row: Sendable {
    var seq: Int
    var key: String
    var author = grace
    var body: String
    var version = 1
    var deleted = false
    var parent = rootID

    init(_ seq: Int, key: String? = nil, author: String = grace, body: String = "re", parent: String = rootID) {
        (self.seq, self.author, self.body, self.parent) = (seq, author, body, parent)
        self.key = key ?? replyID(seq)
    }

    func edited(_ body: String, version: Int = 2) -> Row {
        var row = self
        (row.body, row.version) = (body, version)
        return row
    }

    func gone(version: Int = 2) -> Row {
        var row = edited("", version: version)
        row.deleted = true
        return row
    }

    var wire: String {
        let gone = deleted ? #""2026-12-10T10:05:00.000Z""# : "null"
        let text = String(decoding: try! JSONEncoder().encode(body), as: UTF8.self)
        return #"{"id":"\#(replyID(seq))","parentId":"\#(parent)","threadSeq":\#(seq),"channelId":"\#(channel)","authorId":"\#(author)","clientMsgId":"\#(key)","body":\#(text),"createdAt":"2026-12-10T10:00:00.000Z","version":\#(version),"editedAt":null,"deletedAt":\#(gone),"deletedByModerator":false,"tasks":[]}"#
    }
}

private func wireRoot(_ id: String = rootID, seq: Int = 1, replies: Int = 0) -> String {
    let thread = #"{"replyCount":\#(replies),"lastReplyAt":"2026-12-10T11:00:00.000Z","recentReplierIds":["\#(grace)"]}"#
    return #"{"id":"\#(id)","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"\#(id)","body":"root","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false\#(replies > 0 ? #","thread":\#(thread)"# : "")}"#
}

private func newReply(_ row: Row) -> SocketEvent {
    let thread = #"{"replyCount":\#(row.seq),"lastReplyAt":"2026-12-10T11:00:00.000Z","recentReplierIds":["\#(grace)"]}"#
    return SocketEvent(payload: #"["thread:reply:new",{"reply":\#(row.wire),"thread":\#(thread)}]"#)!
}

private func changed(_ row: Row) -> SocketEvent {
    SocketEvent(payload: #"["thread:reply:\#(row.deleted ? "deleted" : "updated")",{"reply":\#(row.wire)}]"#)!
}

private let removal = SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(channel)"]}]"#)!

/// The api's rules for one thread, and for a second, empty one: a key is stored once, an edit needs the
/// current version. What is stored happens when the request comes; the answer goes out when the test lets it.
private actor ReplyServer {
    enum Fate: Sendable {
        /// Stored, but the answer is a 500 (`lost`) or cannot be read (`garbled`).
        case lost, garbled
        /// Not stored.
        case refused(Int, String)
    }

    struct Post: Decodable, Equatable {
        let clientMsgId: String
        let body: String
    }
    private struct Edit: Decodable {
        let body: String
        let version: Int
    }

    var rows: [Int: Row] = [:]
    var archived = false
    var moderates = false
    var lost = false
    private(set) var posts: [Post] = []
    private(set) var edits = 0
    private(set) var deletions = 0
    private(set) var reads: [String] = []
    /// For the next writes, one each.
    private var fates: [Fate] = []
    private var readRefusal: (Int, String)?
    private var holdsWrites = false
    private var holdsReads = false
    private var held: [CheckedContinuation<Void, Never>] = []
    var isHolding: Bool { !held.isEmpty }

    /// What a page of the channel says of the root; nil: the page does not reach it.
    private(set) var pageCount: Int?
    func page(_ count: Int?) { pageCount = count }

    init(replies: Int) {
        pageCount = replies
        for seq in stride(from: 1, through: replies, by: 1) { rows[seq] = Row(seq) }
    }

    func put(_ row: Row) { rows[row.seq] = row }
    func next(_ fates: Fate...) { self.fates += fates }
    func refuseReads(_ status: Int, _ code: String) { readRefusal = (status, code) }
    func allowReads() { readRefusal = nil }
    func holdWrites() { holdsWrites = true }
    func holdReads() { holdsReads = true }
    func archive() { archived = true }
    func lose() { lost = true }
    func letModerate() { moderates = true }
    func releaseFirst() { held.removeFirst().resume() }
    var holding: Int { held.count }
    func release() {
        (holdsWrites, holdsReads) = (false, false)
        for one in held { one.resume() }
        held = []
    }

    private func refusal(_ status: Int, _ code: String) -> (Int, String) {
        (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"no"}"#)
    }

    func answer(_ path: String, _ raw: String) async -> (Int, String) {
        let parts = path.split(separator: "?")[0].split(separator: "/").map(String.init)
        let root = parts[4]
        if path.contains("?") {
            let result = read(path, root: root)
            if holdsReads { await withCheckedContinuation { held.append($0) } }
            return result
        }
        let result = write(root: root, id: parts.count > 6 ? parts[6] : nil, raw)
        if holdsWrites { await withCheckedContinuation { held.append($0) } }
        return result
    }

    private func read(_ path: String, root: String) -> (Int, String) {
        let query = URLComponents(string: path)?.queryItems ?? []
        let after = Int(query.first { $0.name == "afterThreadSeq" }?.value ?? "") ?? 0
        let limit = Int(query.first { $0.name == "limit" }?.value ?? "") ?? 50
        reads.append("\(after)")
        if let readRefusal { return refusal(readRefusal.0, readRefusal.1) }
        let rest = rows.values.filter { $0.parent == root && $0.seq > after }.sorted { $0.seq < $1.seq }
        let page = rest.prefix(limit).map(\.wire).joined(separator: ",")
        let head = root == rootID ? wireRoot(replies: rows.count) : wireRoot(root, seq: 2)
        return (200, #"{"root":\#(head),"replies":[\#(page)],"hasMore":\#(rest.count > limit)}"#)
    }

    private func write(root: String, id: String?, _ raw: String) -> (Int, String) {
        let post = try? JSONDecoder().decode(Post.self, from: Data(raw.utf8))
        let edit = try? JSONDecoder().decode(Edit.self, from: Data(raw.utf8))
        if let post { posts.append(post) } else if edit != nil { edits += 1 } else { deletions += 1 }
        let fate = fates.isEmpty ? nil : fates.removeFirst()
        if case .refused(let status, let code)? = fate { return refusal(status, code) }
        let result: (Int, String)
        if let post {
            let stored = rows.values.first { $0.key == post.clientMsgId }
                ?? Row(
                    (rows.values.filter { $0.parent == root }.map(\.seq).max() ?? 0) + 1, key: post.clientMsgId,
                    author: ada, body: post.body, parent: root)
            rows[stored.seq] = stored
            result = (201, stored.wire)
        } else {
            guard let row = rows.values.first(where: { replyID($0.seq) == id }), !row.deleted else {
                return refusal(404, "message.not_found")
            }
            if let edit, edit.version != row.version { return refusal(409, "message.version_conflict") }
            let new = edit.map { row.edited($0.body, version: row.version + 1) } ?? row.gone(version: row.version + 1)
            rows[row.seq] = new
            result = (200, new.wire)
        }
        switch fate {
        case .lost?: return (500, "{}")
        case .garbled?: return (result.0, "{}")
        default: return result
        }
    }
}

/// The outbox of the sign-in, as `SessionStore` has it.
@MainActor
private final class SignIn {
    var outbox: Outbox?
}

@MainActor
private struct ReplyWorld {
    let signIn = SignIn()
    let session: SessionClient
    let server: ReplyServer
    let transport: ScriptedTransport
    let store: RealtimeStore
    let directory: ChannelDirectory
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let clock = ManualClock()
    let window = UUID()

    init(replies: Int = 2) async {
        let server = ReplyServer(replies: replies)
        self.server = server
        transport = ScriptedTransport { path, _, body in
            if path.hasPrefix(messagesPath + "/") { return await server.answer(path, body) }
            if path.hasPrefix(messagesPath) {
                if await server.lost {
                    return (404, #"{"statusCode":404,"code":"channel.not_found","message":"no"}"#)
                }
                let root = await server.pageCount.map { wireRoot(replies: $0) + "," } ?? ""
                return (200, #"{"messages":[\#(root)\#(wireRoot(otherRootID, seq: 2))],"hasMore":false}"#)
            }
            if path.hasSuffix("/pins") { return (200, #"{"pins":[]}"#) }
            if path == "/api/workspaces/team" {
                return (200, #"{"id":"0190f5c4-0000-7000-8000-0000000000f1","name":"team","slug":"team","role":"MEMBER","canCreateProject":false}"#)
            }
            if path == "/api/workspaces/team/projects" {
                return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
            }
            if path == "/api/workspaces/team/projects/BE/channels" {
                let date = await server.archived ? #""2026-12-10T10:00:00.000Z""# : "null"
                return (200, #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":\#(date),"lastReadSeq":"2","unreadCount":0,"mentionCount":0}]"#)
            }
            if path == "/api/workspaces/team/channels/\(channel)" {
                return (200, #"{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"canManageChannel":\#(await server.moderates),"projectKey":"BE"}"#)
            }
            if path.hasSuffix("/members") {
                return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[{"userId":"\#(grace)","name":"Grace","role":"MEMBER","canRemove":false}]}"#)
            }
            return (200, "[]")
        }
        session = client(transport, tokens)
        let signIn = signIn
        signIn.outbox = Outbox(client: session.current, accountID: ada, clock: clock)
        directory = ChannelDirectory(client: session, outbox: { signIn.outbox }, clock: clock)
        await directory.load(workspace: "team")
        await directory.feed(for: channel, authorID: ada)!.loadLatest()
        store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            token: { "a1" }, refreshToken: {})
        await store.connect()
        show(rootID)
        let thread = feed.threads[rootID]!
        #expect(await eventually { await thread.root != nil })
    }

    /// Of the workspace that is open now.
    var feed: MessageFeed { directory.feed(for: channel, authorID: ada)! }

    func leaveWorkspace() async { await directory.load(workspace: "other") }

    /// Back in the workspace, with the channel and its thread read.
    func comeBack() async {
        await directory.load(workspace: "team")
        await feed.loadLatest()
        show(rootID)
        let thread = feed.threads[rootID]!
        #expect(await eventually { await thread.root != nil })
    }

    func show(_ root: String?) {
        directory.showThread(root.map { ThreadTarget(channelID: channel, rootID: $0) }, in: window)
    }

    /// Closed and opened again, or another one.
    func reopen(_ root: String = rootID) async {
        show(nil)
        show(root)
        let thread = feed.threads[root]!
        #expect(await eventually { await thread.root != nil })
    }

    var thread: ThreadStore { feed.threads[rootID]! }
    var composer: ThreadComposer { feed.threadComposers[rootID]! }

    @discardableResult
    func send(_ text: String) -> String? {
        composer.draft = text
        return directory.sendReply(of: composer, in: feed).id
    }

    /// What the thread shows, from the top on.
    var shown: [String] {
        guard feed.threads[rootID]?.root != nil else { return [] }
        return (thread.replies + thread.ahead).map { composer.changes.shown($0.message) }.map { message in
            message.deletedAt == nil ? message.body : "deleted"
        } + composer.unsent.map { "\($0.body) \($0.delivery)" }
    }

    func handle(_ events: SocketEvent...) async { for event in events { await store.handle(event) } }

    func edit(_ seq: Int, to text: String) {
        composer.changes.beginEdit(replyID(seq))
        composer.setComposerText(text, editing: composer.changes.edit?.token)
    }

    func save(over version: Int? = nil) async -> MessageChanges.SaveOutcome {
        await directory.saveEdit(
            of: feed, thread: composer, token: composer.changes.edit?.token ?? 0, over: version)
    }

    func settles(_ condition: @MainActor @Sendable @escaping () -> Bool) async -> Bool {
        await eventually { await condition() }
    }
}

private func own(_ seq: Int, _ body: String = "mine", key: String? = nil) -> Row {
    Row(seq, key: key, author: ada, body: body)
}

@MainActor
struct ThreadComposerTests {
    // MARK: sending

    @Test func aReplyShowsAtOnceAndGivesWayToTheStoredCopy() async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        let id = world.send("mine")
        #expect(id != nil)
        #expect(world.composer.draft.isEmpty)
        #expect(world.shown == ["re", "re", "mine sending"])
        #expect(await eventually { await world.server.isHolding })
        await world.server.release()
        #expect(await world.settles { world.shown == ["re", "re", "mine"] })
        #expect(world.thread.replies.map(\.threadSeq) == [1, 2, 3])
        #expect(await world.server.posts.map(\.clientMsgId) == [id])
        // The counter does not wait for the event.
        #expect(world.feed.messages[0].thread?.replyCount == 3)
        #expect(world.feed.messages[0].thread?.recentReplierIDs == [ada, grace])
        #expect(world.feed.messages.count == 2)
    }

    @Test func theFirstReplyMakesTheThreadLine() async {
        let world = await ReplyWorld(replies: 0)
        world.send("mine")
        #expect(await world.settles { world.feed.messages[0].thread?.replyCount == 1 })
        #expect(world.shown == ["mine"])
    }

    @Test(arguments: [false, true]) func theLiveEventAndTheAnswerMakeOneRow(eventFirst: Bool) async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        let id = world.send("mine")
        #expect(await eventually { await world.server.isHolding })
        if eventFirst {
            await world.handle(newReply(own(3, key: id)))
            #expect(world.shown == ["re", "re", "mine"])
        }
        await world.server.release()
        #expect(await world.settles { world.composer.unsent.isEmpty })
        await world.handle(newReply(own(3, key: id)))
        await quiet()
        #expect(world.shown == ["re", "re", "mine"])
        #expect(await world.server.posts.count == 1)
    }

    /// A reply of somebody else under the same key is not this one.
    @Test func onlyTheReadersOwnReplyConfirms() async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        let id = world.send("mine")
        await world.handle(newReply(Row(3, key: id, body: "hers")))
        #expect(world.shown == ["re", "re", "hers", "mine sending"])
        await world.server.release()
    }

    @Test(arguments: [false, true]) func aRetryAfterALostAnswerSendsTheSameKey(garbled: Bool) async {
        let world = await ReplyWorld()
        await world.server.next(garbled ? .garbled : .lost)
        let id = world.send("mine")!
        #expect(await world.settles { world.shown.last == "mine failed" })
        world.directory.retry(id, of: world.feed, thread: world.composer)
        // Twice pressed.
        world.directory.retry(id, of: world.feed, thread: world.composer)
        #expect(world.shown.last == "mine sending")
        #expect(await world.settles { world.shown == ["re", "re", "mine"] })
        #expect(await world.server.posts.map(\.clientMsgId) == [id, id])
        #expect(await world.server.rows.count == 3)
    }

    @Test func theEventOfALostAnswerTakesTheFailedRow() async {
        let world = await ReplyWorld()
        await world.server.next(.lost)
        let id = world.send("mine")
        #expect(await world.settles { world.shown.last == "mine failed" })
        await world.handle(newReply(own(3, key: id)))
        #expect(world.shown == ["re", "re", "mine"])
    }

    @Test func aFailureOfAReplyThatHasComeStopsNothing() async {
        let world = await ReplyWorld()
        await world.server.next(.lost)
        await world.server.holdWrites()
        let id = world.send("one")
        world.send("two")
        #expect(await eventually { await world.server.isHolding })
        await world.handle(newReply(own(3, "one", key: id)))
        await world.server.release()
        #expect(await world.settles { world.shown == ["re", "re", "one", "two"] })
    }

    @Test func aReadAfterAReconnectTakesTheFailedRow() async {
        let world = await ReplyWorld()
        await world.server.next(.lost)
        world.send("mine")
        #expect(await world.settles { world.shown.last == "mine failed" })
        world.directory.noteDisconnected()
        world.directory.noteReconnected()
        #expect(await world.settles { world.shown == ["re", "re", "mine"] })
        #expect(await world.server.posts.count == 1)
    }

    @Test func repliesKeepTheirOrder() async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("one")
        world.send("two")
        #expect(await eventually { await world.server.isHolding })
        await quiet()
        #expect(await world.server.posts.map(\.body) == ["one"])
        await world.server.release()
        #expect(await world.settles { world.shown == ["re", "re", "one", "two"] })
    }

    /// A 429 is waited out first: `StoredRepliesTests`.
    @Test(arguments: [(503, "server.unavailable"), (500, "server.internal")])
    func afterAFailureThoseBehindDoNotOvertake(status: Int, code: String) async {
        let world = await ReplyWorld()
        await world.server.next(.refused(status, code))
        let one = world.send("one")!
        let two = world.send("two")!
        #expect(await world.settles { world.shown == ["re", "re", "one failed", "two failed"] })
        await quiet()
        #expect(await world.server.posts.count == 1)
        world.directory.retry(one, of: world.feed, thread: world.composer)
        world.directory.retry(two, of: world.feed, thread: world.composer)
        #expect(await world.settles { world.shown == ["re", "re", "one", "two"] })
        #expect(await world.server.posts.map(\.clientMsgId) == [one, one, two])
    }

    @Test func aRetryOfTheLaterOneTakesTheEarlierAlong() async {
        let world = await ReplyWorld()
        await world.server.next(.refused(403, "message.send_forbidden"), .refused(500, "server.internal"))
        let refused = world.send("refused")!
        let one = world.send("one")!
        let two = world.send("two")!
        #expect(await world.settles { world.composer.unsent.map(\.delivery) == [.failed, .failed, .failed] })
        world.directory.retry(two, of: world.feed, thread: world.composer)
        #expect(await world.settles { world.shown == ["re", "re", "one", "two", "refused failed"] })
        #expect(await world.server.posts.map(\.clientMsgId) == [refused, one, one, two])
        // Asked for by itself it goes, and is one of those from then on.
        await world.server.next(.refused(500, "server.internal"))
        world.directory.retry(refused, of: world.feed, thread: world.composer)
        #expect(await world.settles { world.shown.last == "refused failed" })
        world.send("last")
        #expect(await world.settles { world.shown.suffix(2) == ["refused", "last"] })
    }

    /// As in the channel, where a new message waits behind those that will be sent again.
    @Test(arguments: [false, true]) func aNewReplyDoesNotOvertakeTheFailedOnes(stored: Bool) async {
        let world = await ReplyWorld()
        await world.server.next(.refused(403, "message.send_forbidden"), stored ? .lost : .refused(500, "server.internal"))
        let refused = world.send("refused")!
        let one = world.send("one")!
        let two = world.send("two")!
        #expect(await world.settles { world.composer.unsent.map(\.delivery) == [.failed, .failed, .failed] })
        let three = world.send("three")!
        #expect(await world.settles { world.shown == ["re", "re", "one", "two", "three", "refused failed"] })
        #expect(await world.server.posts.map(\.clientMsgId) == [refused, one, one, two, three])
        #expect(await world.server.rows.count == 5)
    }

    @Test func aRefusedReplyStaysWithItsTextAndTheNextGoesOn() async {
        let world = await ReplyWorld()
        await world.server.next(.refused(403, "message.send_forbidden"))
        let one = world.send("one")!
        world.send("two")
        #expect(await world.settles { world.shown == ["re", "re", "two", "one failed"] })
        // Reading goes on: the refusal is about writing.
        #expect(world.thread.failure == nil)
        #expect(await world.server.reads == ["0"])
        #expect(world.composer.canRetry(one))
        world.composer.discard(one)
        #expect(world.shown == ["re", "re", "two"])
        await quiet()
        #expect(await world.server.reads == ["0"])
    }

    @Test func aReusedKeyFailsForGood() async {
        let world = await ReplyWorld()
        await world.server.next(.refused(409, "message.client_msg_id_reused"))
        let id = world.send("mine")!
        #expect(await world.settles { world.shown.last == "mine failed" })
        #expect(!world.composer.canRetry(id))
        world.directory.retry(id, of: world.feed, thread: world.composer)
        #expect(world.shown.last == "mine failed")
        world.composer.discard(id)
        #expect(world.shown == ["re", "re"])
    }

    @Test func aDiscardedReplyThatWasStoredAfterAllShows() async {
        let world = await ReplyWorld()
        await world.server.next(.lost)
        let id = world.send("mine")!
        // Not while it is on its way.
        world.composer.discard(id)
        #expect(world.composer.unsent.count == 1)
        #expect(await world.settles { world.shown.last == "mine failed" })
        world.composer.discard(id)
        #expect(await world.settles { world.shown == ["re", "re", "mine"] })
    }

    // MARK: pages

    @Test func anOwnReplyPastTheLoadedPagesIsReadUpTo() async throws {
        let world = await ReplyWorld(replies: 160)
        #expect(world.thread.replies.count == 50)
        await world.server.holdReads()
        world.send("mine")
        #expect(await world.settles { world.composer.unsent.isEmpty })
        // Not among the rows: the pages before it are not there.
        #expect(world.thread.replies.count == 50)
        #expect(world.thread.ahead.map(\.threadSeq) == [161])
        #expect(world.thread.hasMore)
        // It takes changes there too.
        let key = try #require(world.thread.ahead.first).message.clientMsgId
        await world.handle(changed(own(161, key: key).edited("mine2")))
        #expect(world.shown.last == "mine2")
        await world.server.release()
        #expect(await world.settles { !world.thread.hasMore })
        #expect(world.thread.replies.map(\.threadSeq) == Array(1...161))
        #expect(world.thread.ahead.isEmpty)
        #expect(world.shown.last == "mine2")
    }

    @Test func anOwnReplyAfterAMissedOneWaitsForIt() async {
        let world = await ReplyWorld()
        await world.server.put(Row(3, body: "missed"))
        world.send("mine")
        #expect(await world.settles { world.shown == ["re", "re", "missed", "mine"] })
        #expect(world.thread.replies.map(\.threadSeq) == [1, 2, 3, 4])
        #expect(world.thread.ahead.isEmpty)
    }

    @Test func aMissedReplyThatComesLiveLetsTheOwnOneIn() async {
        let world = await ReplyWorld()
        world.feed.noteDisconnected()
        await world.server.put(Row(3, body: "missed"))
        world.send("mine")
        #expect(await world.settles { world.thread.ahead.count == 1 })
        #expect(world.shown == ["re", "re", "mine"])
        await world.handle(newReply(Row(3, body: "missed")))
        #expect(world.thread.replies.map(\.threadSeq) == [1, 2, 3, 4])
        #expect(world.thread.ahead.isEmpty)
    }

    @Test func aReplySentBeforeTheThreadWasOpenedAgainIsReadUpTo() async {
        let world = await ReplyWorld(replies: 120)
        await world.server.holdWrites()
        let id = world.send("mine")
        #expect(await eventually { await world.server.isHolding })
        world.show(nil)
        await world.server.holdReads()
        world.show(rootID)
        await world.handle(newReply(own(121, key: id)))
        #expect(world.composer.unsent.isEmpty)
        // Hidden until the thread is read.
        #expect(world.shown.isEmpty)
        await world.server.release()
        #expect(await world.settles { world.thread.replies.count == 121 })
        #expect(world.thread.replies.last?.message.body == "mine")
    }

    // MARK: closed, opened again, elsewhere

    @Test func whatIsWrittenOutlivesTheOpenThread() async {
        let world = await ReplyWorld()
        await world.server.put(own(3))
        await world.handle(newReply(own(3)))
        await world.server.next(.refused(500, "server.internal"))
        world.send("failed")
        #expect(await world.settles { world.shown.last == "failed failed" })
        world.composer.draft = "half"
        world.edit(3, to: "edited")
        #expect(world.composer.composerText == "edited")

        await world.reopen(otherRootID)
        #expect(world.feed.threadComposers[otherRootID]?.draft == "")
        #expect(world.feed.threadComposers[otherRootID]?.unsent.isEmpty == true)
        await world.feed.loadLatest()
        await world.reopen()
        #expect(world.shown.last == "failed failed")
        #expect(world.composer.composerText == "edited")
        world.composer.changes.cancelEdit()
        #expect(world.composer.composerText == "half")
        #expect(world.feed.draft.isEmpty)
    }

    @Test func aLateAnswerDoesNotReachTheThreadOpenedMeanwhile() async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("mine")
        #expect(await eventually { await world.server.isHolding })
        await world.reopen(otherRootID)
        await world.server.release()
        #expect(await world.settles { world.composer.unsent.isEmpty })
        #expect(world.feed.threads[otherRootID]?.replies.isEmpty == true)
        #expect(world.feed.messages[1].thread == nil)
        #expect(world.feed.messages[0].thread?.replyCount == 3)
        await world.reopen()
        #expect(world.shown == ["re", "re", "mine"])
    }

    // MARK: refusals

    nonisolated private static let threadRefusals = [
        (404, "channel.not_found"), (404, "message.not_found"), (403, "forbidden"),
    ]

    @Test(arguments: threadRefusals)
    func aRefusedThreadShowsNothingUntilARead(status: Int, code: String) async {
        let world = await ReplyWorld()
        await world.server.next(.refused(status, code))
        await world.server.refuseReads(status, code)
        world.send("mine")
        #expect(await world.settles { world.thread.failure == .notAvailable })
        #expect(world.thread.root == nil)
        #expect(world.thread.replies.isEmpty)
        #expect(await eventually { await world.server.reads.count >= 2 })
        // An event is no read.
        await world.handle(newReply(Row(3)))
        await quiet()
        #expect(world.thread.root == nil)
        // Only a refusal of the channel itself accuses it. The pages are let in, so it does not stay closed.
        #expect((world.feed.closings > 0) == (code != "message.not_found") && !world.feed.accessRefused)

        await world.server.allowReads()
        await world.server.put(Row(3))
        // The tries of the thread are used up, until something is heard of it.
        await world.handle(newReply(Row(3)))
        world.directory.noteReconnected()
        // As `RealtimeStore` after a reconnect: the channel is asked first, and tells the thread.
        await world.feed.catchUp()
        #expect(await world.settles { world.shown == ["re", "re", "re", "mine failed"] })
    }

    @Test func aRefusalThatARereadDoesNotShareBringsTheThreadBack() async {
        let world = await ReplyWorld()
        await world.server.next(.refused(404, "channel.not_found"))
        world.send("mine")
        #expect(await world.settles { world.shown == ["re", "re", "mine failed"] })
        #expect(await world.server.reads == ["0", "0"])
        #expect(!world.feed.accessRefused)
    }

    @Test func aReadFromBeforeTheRefusalProvesNothing() async {
        let world = await ReplyWorld(replies: 60)
        await world.server.holdReads()
        world.thread.loadMore()
        #expect(await eventually { await world.server.isHolding })
        await world.server.next(.refused(404, "channel.not_found"))
        await world.server.refuseReads(404, "channel.not_found")
        // The pages too, or the channel is open again after the next one.
        await world.server.lose()
        world.send("mine")
        #expect(await world.settles { world.thread.failure == .notAvailable })
        await world.server.release()
        #expect(await world.settles { world.feed.accessRefused })
        #expect(world.thread.root == nil)
        #expect(world.thread.replies.isEmpty)
    }

    @Test func aLateAnswerShowsNothingOfARefusedThread() async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("mine")
        #expect(await eventually { await world.server.isHolding })
        await world.server.refuseReads(404, "channel.not_found")
        world.feed.noteReconnected()
        #expect(await world.settles { world.thread.failure == .notAvailable })
        await world.server.release()
        #expect(await world.settles { world.composer.unsent.isEmpty })
        #expect(world.thread.root == nil)
        #expect(world.shown.isEmpty)
    }

    @Test func anArchivedChannelTakesNothing() async {
        let world = await ReplyWorld()
        await world.server.put(own(3))
        await world.handle(newReply(own(3)))
        world.edit(3, to: "edited")
        await world.server.archive()
        await world.directory.load(workspace: "team")
        #expect(await world.save() == .refused)
        world.composer.changes.cancelEdit()
        #expect(world.send("mine") == nil)
        #expect(world.composer.draft == "mine")
        #expect(world.composer.unsent.isEmpty)
        let actions = world.composer.changes.actions(
            for: world.thread.replies[2].message, blocked: world.directory.composerBlock(for: world.feed) != nil)
        #expect(actions == .init(edit: false, delete: false))
        #expect(await world.server.posts.isEmpty)
        #expect(await world.server.edits == 0)
    }

    /// The row and the question were there before the archive.
    @Test func anArchiveStopsARetryAndADeletion() async {
        let world = await withOwnReply()
        await world.server.next(.refused(500, "server.internal"))
        let id = world.send("failed")!
        #expect(await world.settles { world.shown.last == "failed failed" })
        _ = world.feed.send("in the channel")
        #expect(await world.settles { world.feed.outbox.first?.delivery == .failed })
        let inChannel = world.feed.outbox[0].clientMsgId
        await world.server.archive()
        await world.directory.load(workspace: "team")
        world.directory.retry(id, of: world.feed, thread: world.composer)
        world.directory.retry(inChannel, of: world.feed)
        #expect(world.shown.last == "failed failed")
        #expect(world.feed.outbox[0].delivery == .failed)
        #expect(await !world.directory.delete(world.thread.replies[2].message, of: world.feed, thread: world.composer))
        await quiet()
        #expect(await world.server.posts.count == 1)
        #expect(await world.server.deletions == 0)
        // It is only on this device.
        world.composer.discard(id)
        #expect(world.composer.unsent.isEmpty)
    }

    /// Learned while the first of two was on its way: nobody pressed anything for the second since.
    @Test(arguments: [false, true]) func anArchiveStopsTheQueue(away: Bool) async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("one")
        world.send("two")
        #expect(await eventually { await world.server.isHolding })
        await world.server.archive()
        await world.directory.load(workspace: "team")
        let composer = world.composer
        if away { await world.leaveWorkspace() }
        await world.server.release()
        #expect(await world.settles { composer.unsent.map(\.delivery) == [.failed] })
        await quiet()
        #expect(composer.unsent.map(\.body) == ["two"])
        #expect(await world.server.posts.map(\.body) == ["one"])
    }

    /// The thread was opened from a search and closed before the answer.
    @Test(arguments: [2, 3]) func theCounterWaitsForARootThatIsNotLoaded(pageCount: Int) async {
        let world = await ReplyWorld()
        await world.server.page(nil)
        await world.leaveWorkspace()
        await world.comeBack()
        #expect(world.feed.messages.map(\.id) == [otherRootID])
        await world.server.holdWrites()
        world.send("mine")
        #expect(await eventually { await world.server.isHolding })
        let composer = world.composer
        world.show(nil)
        await world.server.release()
        #expect(await world.settles { composer.unsent.isEmpty })
        await world.server.page(pageCount)
        await world.feed.loadLatest()
        #expect(world.feed.messages[0].thread?.replyCount == 3)
        // Of equal counts the server's names more of the repliers.
        #expect(world.feed.messages[0].thread?.recentReplierIDs == (pageCount == 3 ? [grace] : [ada, grace]))
    }

    /// A leave asks again for whatever its question did not name.
    @Test func anotherEditIsNotCoveredByTheQuestion() async {
        let world = await withOwnReply()
        await world.server.put(own(4))
        await world.handle(newReply(own(4)))
        world.edit(3, to: "edited")
        let told = world.directory.unsent(in: channel)
        world.composer.setComposerText("edited more", editing: world.composer.changes.edit?.token)
        #expect(world.directory.unsent(in: channel).isCovered(by: told))
        world.composer.changes.cancelEdit()
        #expect(world.directory.unsent(in: channel).isCovered(by: told))
        world.edit(4, to: "edited")
        #expect(!world.directory.unsent(in: channel).isCovered(by: told))
    }

    /// The same text with a mention picked is another body.
    @Test func aPickedMentionIsAChangeOfTheDraft() async {
        let world = await ReplyWorld()
        world.composer.draft = "@Grace"
        let before = world.directory.membership(of: channel)
        world.composer.recordMentionPick(label: "Grace", userId: grace)
        #expect(world.directory.membership(of: channel) != before)
    }

    /// Each of them alone keeps the thread's work for the return.
    @Test func anOpenEditIsKept() async {
        let world = await withOwnReply()
        world.edit(3, to: "edited")
        await world.leaveWorkspace()
        await world.comeBack()
        #expect(world.composer.composerText == "edited")
    }

    @Test func aChangeOnItsWayIsKept() async {
        let world = await withOwnReply()
        await world.server.next(.refused(500, "server.internal"))
        await world.server.holdWrites()
        let (composer, message) = (world.composer, world.thread.replies[2].message)
        let deleting = Task { await composer.changes.delete(message) }
        #expect(await eventually { await world.server.isHolding })
        await world.leaveWorkspace()
        await world.server.release()
        #expect(await !deleting.value)
        // Its failure is told after the return.
        await world.comeBack()
        #expect(world.composer.changes.notice == .deleteFailed(message))
    }

    @Test func aThreadWithNothingWrittenIsNotKept() async {
        let world = await ReplyWorld()
        await world.leaveWorkspace()
        #expect(world.signIn.outbox?.threadComposers.isEmpty == true)
    }

    // MARK: the channel is lost, the session ends

    @Test func aRemovalDuringASendTakesEverything() async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("one")
        world.send("two")
        world.composer.draft = "half"
        #expect(await eventually { await world.server.isHolding })
        let (composer, before) = (world.composer, world.feed)
        await world.handle(removal)
        await world.server.release()
        await quiet()
        #expect(composer.unsent.isEmpty)
        #expect(composer.draft.isEmpty)
        #expect(await world.server.posts.map(\.body) == ["one"])
        // The feed of the next access starts clean.
        let feed = world.directory.feed(for: channel, authorID: ada)!
        #expect(feed !== before)
        #expect(feed.threadComposers.isEmpty)
        #expect(world.directory.unsent(in: channel).isEmpty)
    }

    @Test(arguments: [false, true]) func aRemovalDuringAChangeLeavesNoTrace(deleting: Bool) async {
        let world = await ReplyWorld()
        await world.server.put(own(3))
        await world.handle(newReply(own(3)))
        let (composer, thread) = (world.composer, world.thread)
        await world.server.holdWrites()
        if !deleting { world.edit(3, to: "edited") }
        let change = Task {
            if deleting { _ = await composer.changes.delete(thread.replies[2].message) } else { _ = await world.save() }
        }
        #expect(await eventually { await world.server.isHolding })
        await world.handle(removal)
        await world.server.release()
        await change.value
        #expect(composer.changes.edit == nil)
        #expect(composer.changes.pending.isEmpty)
        #expect(composer.changes.notice == nil)
        #expect(thread.replies[2].message.version == 1)
    }

    @Test func aSignOutDuringASendSendsNothingMore() async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("one")
        world.send("two")
        #expect(await eventually { await world.server.isHolding })
        let composer = world.composer
        // Another account signs in while the answer is on its way.
        world.tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
        world.signIn.outbox?.retire()
        world.signIn.outbox = Outbox(client: world.session.current, accountID: grace, clock: world.clock)
        world.directory.reset()
        await world.directory.load(workspace: "team")
        let next = world.directory.feed(for: channel, authorID: grace)!
        await next.loadLatest()
        await world.server.release()
        await quiet()
        #expect(composer.unsent.isEmpty)
        #expect(await world.server.posts.map(\.body) == ["one"])
        #expect(next.threadComposers.isEmpty)
        #expect(next.messages[0].thread?.replyCount == 2)
    }

    // MARK: another workspace

    enum Outcome: Sendable, CaseIterable { case stored, serverError, refused, limited, lostAnswer, garbled }

    /// [back]: the reader is in the first workspace again when the answer comes.
    @Test(arguments: Outcome.allCases, [false, true])
    func aReplySentBeforeAnotherWorkspaceComesBack(outcome: Outcome, back: Bool) async {
        let world = await ReplyWorld()
        switch outcome {
        case .stored: break
        case .serverError: await world.server.next(.refused(500, "server.internal"))
        case .refused: await world.server.next(.refused(403, "message.send_forbidden"))
        case .limited: await world.server.next(.refused(429, "request.rate_limited"))
        case .lostAnswer: await world.server.next(.lost)
        case .garbled: await world.server.next(.garbled)
        }
        await world.server.holdWrites()
        let one = world.send("one")!
        let two = world.send("two")!
        #expect(await eventually { await world.server.isHolding })
        let before = world.feed
        await world.leaveWorkspace()
        #expect(before.threadComposers.isEmpty)
        if back {
            await world.comeBack()
            #expect(world.feed !== before)
            // A lost answer: the read has the reply already.
            #expect(world.composer.unsent.last?.delivery == .sending)
        }
        await world.server.release()
        let composer = world.signIn.outbox!.threadComposers[channel]![rootID]!
        if outcome == .limited {
            // The limit is waited out, in another workspace too.
            #expect(await eventually { world.clock.waiting > 0 })
            world.clock.advance(by: .seconds(10))
            #expect(await world.settles { composer.unsent.isEmpty })
        }
        #expect(await world.settles { composer.unsent.allSatisfy { $0.delivery == .failed } })
        await quiet()
        if !back { await world.comeBack() }

        let stops = outcome == .serverError || (!back && [.lostAnswer, .garbled].contains(outcome))
        let shown =
            switch outcome {
            case .stored, .limited: ["re", "re", "one", "two"]
            case .refused: ["re", "re", "two", "one failed"]
            case .lostAnswer, .garbled: ["re", "re", "one", stops ? "two failed" : "two"]
            case .serverError: ["re", "re", "one failed", "two failed"]
            }
        #expect(await world.settles { world.shown == shown })
        #expect(await world.server.posts.map(\.clientMsgId) == (stops ? [one] : outcome == .limited ? [one, one, two] : [one, two]))
        #expect(world.feed.messages[0].thread?.replyCount == world.thread.replies.count)

        // What is left goes out under its own key.
        for reply in world.composer.unsent { world.composer.retry(reply.id) }
        #expect(await world.settles { world.composer.unsent.isEmpty })
        #expect(await Set(world.server.rows.values.map(\.key)).isSuperset(of: [one, two]))
        #expect(await world.server.rows.count == 4)
        #expect(Set(world.shown.suffix(2)) == ["one", "two"])
    }

    @Test func whatIsWrittenOutlivesAnotherWorkspace() async {
        let world = await withOwnReply()
        await world.server.next(.refused(500, "server.internal"))
        world.send("failed")
        #expect(await world.settles { world.shown.last == "failed failed" })
        world.composer.draft = "half"
        world.edit(3, to: "edited")
        await world.leaveWorkspace()
        // Closed there: nothing new goes out.
        let composer = world.signIn.outbox!.threadComposers[channel]![rootID]!
        composer.retry(composer.unsent[0].id)
        #expect(composer.unsent.map(\.delivery) == [.failed])
        // The question before a leave still names it.
        #expect(world.directory.unsent(in: channel).messages == 1)
        #expect(world.directory.unsent(in: channel).draft)
        await world.comeBack()
        #expect(world.shown.last == "failed failed")
        #expect(world.composer.composerText == "edited")
        #expect(await world.save() == .saved)
        #expect(world.shown == ["re", "re", "edited", "failed failed"])
        #expect(world.composer.draft == "half")
        #expect(await world.server.posts.count == 1)
    }

    /// The right belongs to the feed of now.
    @Test func moderationIsAskedOfTheNewFeed() async {
        let world = await ReplyWorld()
        world.composer.draft = "half"
        await world.leaveWorkspace()
        await world.comeBack()
        #expect(world.composer.draft == "half")
        await world.server.letModerate()
        world.feed.changes.refreshModeration()
        await world.feed.changes.moderationRead?.value
        #expect(world.composer.changes.canModerate)
    }

    /// Two windows of one thread, one of which goes to another workspace and back.
    @Test func bothWindowsHaveTheSameReplies() async {
        let world = await ReplyWorld()
        let other = UUID()
        let target = ThreadTarget(channelID: channel, rootID: rootID)
        world.directory.showThread(target, in: other)
        await world.server.next(.refused(500, "server.internal"))
        await world.server.holdWrites()
        world.send("mine")
        #expect(await eventually { await world.server.isHolding })
        await world.leaveWorkspace()
        await world.comeBack()
        world.directory.showThread(target, in: other)
        let composer = world.composer
        world.show(nil)
        await world.server.release()
        #expect(await world.settles { world.shown.last == "mine failed" })
        #expect(world.composer === composer)
        #expect(await world.server.posts.count == 1)
    }

    /// As with the channel's messages. When the server ended the session, the answer is waited for.
    @Test(arguments: [false, true]) func aSignOutGivesUpTheReplyOnItsWay(byServer: Bool) async throws {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("mine")
        #expect(await eventually { await world.server.isHolding })
        let sender = try #require(world.composer.sender)
        world.signIn.outbox?.retire(awaitingAnswers: byServer)
        #expect(sender.isCancelled == !byServer)
        await world.server.release()
    }

    /// Between the end of the sign-in and that of its feeds.
    @Test func nothingIsWrittenAfterTheSignIn() async {
        let world = await ReplyWorld()
        world.signIn.outbox?.retire()
        world.show(nil)
        world.show(rootID)
        #expect(world.feed.threadComposers.isEmpty)
    }

    @Test func aSignOutInAnotherWorkspaceDropsTheReplies() async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("one")
        world.send("two")
        world.composer.draft = "half"
        #expect(await eventually { await world.server.isHolding })
        await world.leaveWorkspace()
        let ended = world.signIn.outbox!
        let composer = ended.threadComposers[channel]![rootID]!
        ended.retire()
        #expect(ended.threadComposers.isEmpty)
        world.signIn.outbox = Outbox(client: world.session.current, accountID: grace, clock: world.clock)
        world.directory.reset()
        await world.directory.load(workspace: "team")
        let next = world.directory.feed(for: channel, authorID: grace)!
        await next.loadLatest()
        next.showThread(rootID, in: world.window)
        await world.server.release()
        await quiet()
        #expect(composer.unsent.isEmpty)
        #expect(composer.draft.isEmpty)
        #expect(next.threadComposers[rootID]?.unsent.isEmpty == true)
        #expect(next.threadComposers[rootID]?.draft == "")
        #expect(await world.server.posts.map(\.body) == ["one"])
    }

    /// The event, a leave, or the server's word about a channel that no list has here.
    @Test(arguments: [false, true]) func aLossInAnotherWorkspaceDropsTheReplies(asked: Bool) async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("one")
        world.send("two")
        #expect(await eventually { await world.server.isHolding })
        if asked { await world.server.lose() }
        await world.leaveWorkspace()
        let outbox = world.signIn.outbox!
        if !asked { await world.handle(removal) }
        #expect(await world.settles { outbox.threadComposers.isEmpty })
        await world.server.release()
        await quiet()
        #expect(world.directory.unsent(in: channel).isEmpty)
        #expect(await world.server.posts.map(\.body) == ["one"])
    }

    /// The lists had lost the channel when the workspace was left.
    @Test func aChannelOutOfTheListsSendsNothingFromAnotherWorkspace() async {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("one")
        world.send("two")
        #expect(await eventually { await world.server.isHolding })
        world.feed.suspend()
        await world.leaveWorkspace()
        await world.server.release()
        let composer = world.signIn.outbox!.threadComposers[channel]![rootID]!
        #expect(await world.settles { composer.unsent.map(\.body) == ["two"] && composer.unsent[0].delivery == .failed })
        await quiet()
        #expect(await world.server.posts.count == 1)
    }

    /// A retry is answered with the reply as stored, however old: the counter does not go back.
    @Test func anOldReplyDoesNotTakeTheCounterBack() async {
        let world = await ReplyWorld()
        await world.server.next(.lost)
        let id = world.send("mine")!
        #expect(await world.settles { world.shown.last == "mine failed" })
        // Closed: no read finds the reply before the retry does.
        let composer = world.composer
        world.show(nil)
        await world.server.put(Row(4))
        await world.handle(newReply(Row(4)))
        #expect(world.feed.messages[0].thread?.replyCount == 4)
        composer.retry(id)
        #expect(await world.settles { composer.unsent.isEmpty })
        #expect(await world.server.posts.count == 2)
        #expect(world.feed.messages[0].thread?.replyCount == 4)
        #expect(world.feed.messages[0].thread?.recentReplierIDs == [grace])
    }

    @Test func aChannelOutOfTheListsSendsNothing() async throws {
        let world = await ReplyWorld()
        await world.server.holdWrites()
        world.send("one")
        world.send("two")
        #expect(await eventually { await world.server.isHolding })
        world.feed.suspend()
        #expect(world.send("three") == nil)
        #expect(world.composer.draft == "three")
        await world.server.release()
        #expect(await world.settles { world.composer.unsent.map(\.delivery) == [.failed] })
        #expect(await world.server.posts.count == 1)
        world.directory.retry(try #require(world.composer.unsent.first).id, of: world.feed, thread: world.composer)
        #expect(world.composer.unsent.map(\.delivery) == [.failed])
    }

    /// The rule of UL-945: what is written or answered in a channel is a sign of this membership.
    @Test func aReplyCountsForTheMembership() async {
        let world = await ReplyWorld()
        let empty = world.directory.membership(of: channel)
        #expect(world.directory.unsent(in: channel).isEmpty)
        world.composer.draft = "half"
        let typed = world.directory.membership(of: channel)
        #expect(typed != empty)
        #expect(!typed.isOnlyRemoved(since: empty))
        #expect(world.directory.unsent(in: channel).draft)

        await world.server.next(.refused(403, "message.send_forbidden"))
        let id = world.send("mine")!
        #expect(world.directory.unsent(in: channel).messages == 1)
        #expect(await world.settles { world.shown.last == "mine failed" })
        world.composer.discard(id)
        // Nothing is left of it, and yet somebody wrote here.
        #expect(world.directory.unsent(in: channel).isEmpty)
        #expect(world.directory.membership(of: channel) != empty)

        let seen = world.directory.sightings.count(in: channel)
        world.send("mine")
        #expect(await world.settles { world.shown.last == "mine" })
        #expect(world.directory.sightings.count(in: channel) > seen)

        let before = world.directory.membership(of: channel)
        world.edit(3, to: "edited")
        #expect(world.directory.membership(of: channel) != before)
        #expect(world.directory.unsent(in: channel).draft)
    }

    /// After a removal the next feed may take text before a list has the channel again.
    @Test func aReplyTypedAfterARemovalIsOfTheNextMembership() async throws {
        let world = await ReplyWorld()
        let asked = world.directory.membership(of: channel)
        // Without the event, which reads the lists again; an answer from inside would be a sign too.
        world.directory.forget(channels: [channel])
        await world.server.holdReads()
        #expect(world.directory.membership(of: channel).isOnlyRemoved(since: asked))
        let feed = try #require(world.directory.feed(for: channel, authorID: ada))
        feed.showThread(rootID, in: world.window)
        #expect(world.directory.membership(of: channel).isOnlyRemoved(since: asked))
        try #require(feed.threadComposers[rootID]).draft = "half"
        #expect(!world.directory.membership(of: channel).isOnlyRemoved(since: asked))
        await world.server.release()
    }

    // MARK: the field

    @Test func mentionsAreEncodedAndCounted() async {
        let world = await ReplyWorld()
        #expect(world.composer.mentionCandidates.map(\.userId) == [grace])
        world.composer.draft = "@Grace"
        world.composer.recordMentionPick(label: "Grace", userId: grace)
        world.feed.draft = "@Grace"
        #expect(world.composer.composerBody == "<@\(grace)>")
        // The channel's field has its own picks.
        #expect(world.feed.composerBody == "@Grace")
        let text = "@Grace " + String(repeating: "a", count: MessageFeed.maxLength - 20)
        world.composer.draft = text
        #expect(world.directory.sendReply(of: world.composer, in: world.feed) == .refused)
        #expect(world.composer.draft == text)
        world.composer.draft = "@Grace"
        #expect(world.directory.sendReply(of: world.composer, in: world.feed) != nil)
        #expect(world.composer.mentionPicks.isEmpty)
        #expect(await eventually { await world.server.posts.map(\.body) == ["<@\(grace)>"] })
        #expect(world.send(" \n ") == nil)
    }

    // MARK: edits and deletions

    private func withOwnReply() async -> ReplyWorld {
        let world = await ReplyWorld()
        await world.server.put(own(3))
        await world.handle(newReply(own(3)))
        return world
    }

    @Test(arguments: [false, true]) func anEditShowsAtOnceAndOnce(eventFirst: Bool) async {
        let world = await withOwnReply()
        world.composer.draft = "half"
        world.edit(3, to: "edited")
        // Nothing else goes out under the editor.
        #expect(world.directory.sendReply(of: world.composer, in: world.feed) == .refused)
        await world.server.holdWrites()
        let saving = Task { await world.save() }
        #expect(await eventually { await world.server.isHolding })
        #expect(world.shown == ["re", "re", "edited"])
        if eventFirst { await world.handle(changed(own(3).edited("edited"))) }
        // A later edit, from another device, is never taken back by the answer.
        await world.handle(changed(own(3).edited("later", version: 3)))
        await world.server.release()
        #expect(await saving.value == .saved)
        #expect(world.shown == ["re", "re", "later"])
        #expect(world.composer.changes.edit == nil)
        #expect(world.composer.draft == "half")
    }

    @Test func aConflictShowsTheNewerCopyAndSavesOverIt() async {
        let world = await withOwnReply()
        world.edit(3, to: "edited")
        await world.server.put(own(3).edited("elsewhere"))
        #expect(await world.save() == .failed)
        #expect(world.composer.changes.edit?.problem == .conflict)
        #expect(world.composer.changes.edit?.latest?.body == "elsewhere")
        #expect(world.composer.composerText == "edited")
        #expect(world.shown.last == "elsewhere")
        #expect(await world.server.reads.last == "2")
        #expect(await world.save(over: 2) == .saved)
        #expect(world.shown.last == "edited")
    }

    @Test func anEditWithALostAnswerIsFoundOut() async {
        let world = await withOwnReply()
        await world.server.next(.lost)
        world.edit(3, to: "edited")
        #expect(await world.save() == .failed)
        #expect(world.composer.changes.edit?.problem == .failed)
        #expect(world.composer.composerText == "edited")
        // The next try meets its own text.
        #expect(await world.save() == .saved)
        #expect(world.shown.last == "edited")
    }

    @Test(arguments: [403, 429, 500]) func aFailedEditKeepsItsText(status: Int) async {
        let world = await withOwnReply()
        await world.server.next(.refused(status, status == 403 ? "message.edit_forbidden" : "x"))
        world.edit(3, to: "edited")
        #expect(await world.save() == .failed)
        #expect(world.composer.changes.edit?.problem == (status == 403 ? .forbidden : .failed))
        #expect(world.composer.composerText == "edited")
        #expect(world.shown == ["re", "re", "mine"])
        #expect(world.thread.failure == nil)
    }

    @Test func anEditOfADeletedReplyEnds() async {
        let world = await withOwnReply()
        world.edit(3, to: "edited")
        await world.server.put(own(3).gone())
        _ = await world.save()
        #expect(world.composer.changes.edit == nil)
        #expect(world.composer.changes.notice == .deletedWhileEditing)
        #expect(world.shown.last == "deleted")
        // About the reply only.
        #expect(world.thread.failure == nil)
    }

    @Test(arguments: [false, true]) func aRefusedChangeOfALostChannelHidesTheThread(deleting: Bool) async {
        let world = await withOwnReply()
        if !deleting { world.edit(3, to: "edited") }
        await world.server.next(.refused(404, "channel.not_found"))
        await world.server.refuseReads(404, "channel.not_found")
        // The pages too, or the channel is open again after the next one.
        await world.server.lose()
        if deleting {
            #expect(await !world.composer.changes.delete(world.thread.replies[2].message))
        } else {
            #expect(await world.save() == .failed)
            #expect(world.composer.composerText == "edited")
        }
        #expect(world.shown.isEmpty)
        #expect(await world.settles { world.feed.accessRefused })
    }

    /// The reply is gone, and the read that asks for it is refused.
    @Test func aRefusedReadOfOneReplyHidesTheThread() async {
        let world = await withOwnReply()
        world.edit(3, to: "edited")
        await world.server.next(.refused(404, "message.not_found"))
        await world.server.refuseReads(404, "channel.not_found")
        #expect(await world.save() == .failed)
        #expect(world.shown.isEmpty)
    }

    @Test func anEditGoesOnWithItsThreadClosed() async {
        let world = await withOwnReply()
        world.edit(3, to: "edited")
        await world.server.holdWrites()
        let saving = Task { await world.save() }
        #expect(await eventually { await world.server.isHolding })
        await world.reopen(otherRootID)
        await world.server.release()
        #expect(await saving.value == .saved)
        #expect(world.feed.threads[otherRootID]?.replies.isEmpty == true)
        await world.reopen()
        #expect(world.shown.last == "edited")
    }

    @Test func aReplyDeletedWhileItsThreadIsClosedEndsTheEdit() async {
        let world = await withOwnReply()
        world.edit(3, to: "edited")
        world.show(nil)
        await world.handle(changed(own(3).gone()))
        #expect(world.composer.changes.edit == nil)
        #expect(world.composer.changes.notice == .deletedWhileEditing)
    }

    @Test(arguments: [false, true]) func aDeletionStaysFinal(eventFirst: Bool) async {
        let world = await withOwnReply()
        await world.server.holdWrites()
        let message = world.thread.replies[2].message
        let deleting = Task { await world.composer.changes.delete(message) }
        #expect(await eventually { await world.server.isHolding })
        #expect(world.shown.last == "deleted")
        if eventFirst { await world.handle(changed(own(3).gone())) }
        await world.server.release()
        #expect(await deleting.value)
        // A late edit does not bring it back, and it still counts.
        await world.handle(changed(own(3).edited("late", version: 9)))
        #expect(world.shown.last == "deleted")
        #expect(world.feed.messages[0].thread?.replyCount == 3)
    }

    /// The event is the answer that got lost, and no thread is open to hold it.
    @Test func aDeletionConfirmedWithItsThreadClosedHasNotFailed() async {
        let world = await withOwnReply()
        await world.server.next(.lost)
        await world.server.holdWrites()
        let (composer, message) = (world.composer, world.thread.replies[2].message)
        let deleting = Task { await composer.changes.delete(message) }
        #expect(await eventually { await world.server.isHolding })
        world.show(nil)
        await world.handle(changed(own(3).gone()))
        await world.server.release()
        #expect(await deleting.value)
        #expect(composer.changes.notice == nil)
        #expect(composer.changes.heard.isEmpty)
    }

    /// The save still reads the newer copy when the reader has given the edit up and deletes the reply.
    @Test func anOlderSaveTakesNothingFromADeletion() async {
        let world = await withOwnReply()
        world.edit(3, to: "edited")
        await world.server.next(.refused(409, "message.version_conflict"), .lost)
        await world.server.holdReads()
        let (composer, message) = (world.composer, world.thread.replies[2].message)
        let saving = Task { await world.save() }
        #expect(await eventually { await world.server.holding == 1 })
        composer.changes.cancelEdit()
        #expect(composer.changes.edit == nil)
        await world.server.holdWrites()
        let deleting = Task { await composer.changes.delete(message) }
        #expect(await eventually { await world.server.holding == 2 })
        world.show(nil)
        await world.handle(changed(own(3).gone()))
        await world.server.releaseFirst()
        #expect(await saving.value == .superseded)
        await world.server.release()
        #expect(await deleting.value)
        #expect(composer.changes.notice == nil)
        #expect(composer.changes.heard.isEmpty)
    }

    @Test func anEditConfirmedWithItsThreadClosedHasNotFailed() async {
        let world = await withOwnReply()
        world.edit(3, to: "edited")
        await world.server.next(.lost)
        await world.server.holdWrites()
        let composer = world.composer
        let saving = Task { await world.save() }
        #expect(await eventually { await world.server.isHolding })
        world.show(nil)
        await world.handle(changed(own(3).edited("edited")))
        // Heard late, an older copy changes nothing.
        await world.handle(changed(own(3)))
        await world.server.release()
        #expect(await saving.value == .saved)
        #expect(composer.changes.edit == nil)
        #expect(composer.changes.heard.isEmpty)
    }

    @Test(arguments: [403, 429, 500]) func aRefusedDeletionBringsTheRowBack(status: Int) async {
        let world = await withOwnReply()
        await world.server.next(.refused(status, status == 403 ? "message.delete_forbidden" : "x"))
        let message = world.thread.replies[2].message
        #expect(await !world.composer.changes.delete(message))
        #expect(world.shown.last == "mine")
        #expect(world.composer.changes.notice == (status == 403 ? .deleteForbidden : .deleteFailed(message)))
    }

    @Test func aDeletionWithALostAnswerIsFoundOutByTheNextTry() async {
        let world = await withOwnReply()
        await world.server.next(.lost)
        let message = world.thread.replies[2].message
        #expect(await !world.composer.changes.delete(message))
        // "Try again" in another thread's time.
        await world.server.holdReads()
        world.show(nil)
        world.show(rootID)
        let retry = Task { await world.composer.changes.delete(message) }
        #expect(await eventually { await world.server.deletions == 2 })
        await world.server.release()
        #expect(await retry.value)
        #expect(await world.settles { world.shown.last == "deleted" })
    }

    @Test func theMenuFollowsTheRights() async {
        let world = await withOwnReply()
        let changes = world.composer.changes
        let (hers, mine) = (world.thread.replies[0].message, world.thread.replies[2].message)
        #expect(changes.actions(for: hers, blocked: false) == .init(edit: false, delete: false))
        #expect(changes.actions(for: mine, blocked: false) == .init(edit: true, delete: true))
        changes.beginEdit(hers.id)
        #expect(changes.edit == nil)
        // The channel's moderators may delete, as on the web.
        await world.server.letModerate()
        world.feed.changes.refreshModeration()
        await world.feed.changes.moderationRead?.value
        #expect(changes.actions(for: hers, blocked: false) == .init(edit: false, delete: true))
        // A refusal takes the right back everywhere.
        await world.server.next(.refused(403, "message.delete_forbidden"))
        #expect(await !changes.delete(hers))
        #expect(!world.feed.changes.canModerate)
        await world.feed.changes.moderationRead?.value
        #expect(changes.canModerate)
    }

    @Test func aReplyChangedDuringAReReadStaysChanged() async {
        let world = await withOwnReply()
        await world.server.holdReads()
        world.feed.noteReconnected()
        #expect(await eventually { await world.server.isHolding })
        world.edit(3, to: "edited")
        #expect(await world.save() == .saved)
        await world.server.release()
        await quiet()
        #expect(world.shown.last == "edited")
    }
}
