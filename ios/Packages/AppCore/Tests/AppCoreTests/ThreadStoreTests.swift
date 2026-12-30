import Foundation
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let messagesPath = "/api/channels/\(channel)/messages"
private let rootID = messageID(1)
private let repliesPath = "\(messagesPath)/\(rootID)/replies"

private func messageID(_ seq: Int) -> String { String(format: "0190f5c4-0000-7000-9000-%012d", seq) }
private func replyID(_ seq: Int) -> String { String(format: "0190f5c4-0000-7000-a000-%012d", seq) }

private func wireThread(_ count: Int) -> String {
    #"{"replyCount":\#(count),"lastReplyAt":"2026-12-10T11:00:00.000Z","recentReplierIds":["\#(grace)"]}"#
}

private func wireMessage(
    _ seq: Int, body: String = "hi", version: Int = 1, deleted: Bool = false, thread: Int? = nil
) -> String {
    let deletedAt = deleted ? #""2026-12-10T10:05:00.000Z""# : "null"
    let summary = thread.map { #","thread":\#(wireThread($0))"# } ?? ""
    return #"{"id":"\#(messageID(seq))","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"\#(messageID(seq))","body":"\#(body)","createdAt":"2026-12-10T10:00:00.000Z","version":\#(version),"editedAt":null,"deletedAt":\#(deletedAt),"deletedByModerator":false\#(summary)}"#
}

private func wireReply(
    _ seq: Int, body: String = "re", version: Int = 1, deleted: Bool = false, parent: String = rootID
) -> String {
    let deletedAt = deleted ? #""2026-12-10T10:05:00.000Z""# : "null"
    return #"{"id":"\#(replyID(seq))","parentId":"\#(parent)","threadSeq":\#(seq),"channelId":"\#(channel)","authorId":"\#(grace)","clientMsgId":"\#(replyID(seq))","body":"\#(body)","createdAt":"2026-12-10T10:00:00.000Z","version":\#(version),"editedAt":null,"deletedAt":\#(deletedAt),"deletedByModerator":false,"tasks":[]}"#
}

private func event(_ name: String, _ argument: String) -> SocketEvent {
    SocketEvent(payload: #"["\#(name)",\#(argument)]"#)!
}

private func newReply(_ seq: Int, parent: String = rootID, count: Int? = nil) -> SocketEvent {
    event("thread:reply:new", #"{"reply":\#(wireReply(seq, parent: parent)),"thread":\#(wireThread(count ?? seq))}"#)
}

private func changedReply(_ seq: Int, body: String = "new", version: Int = 2) -> SocketEvent {
    event("thread:reply:updated", #"{"reply":\#(wireReply(seq, body: body, version: version))}"#)
}

private func deletedReply(_ seq: Int, version: Int = 2) -> SocketEvent {
    event("thread:reply:deleted", #"{"reply":\#(wireReply(seq, body: "", version: version, deleted: true))}"#)
}

/// The server's thread. An answer is made when the request comes and goes out when the test lets it.
private actor ThreadServer {
    var replies: [Int: String] = [:]
    var root = wireMessage(1)
    /// Every page says that more follow.
    var alwaysMore = false
    /// Pages of the feed fail, so its own check does not open a refused channel again.
    private(set) var feedFails = false
    private var refusal: (Int, String)?
    private var failsAfter: Int?
    private var holding = false
    private var held: [CheckedContinuation<Void, Never>] = []
    /// The most requests that were out at once.
    private(set) var most = 0
    var isHolding: Bool { !held.isEmpty }

    init(replies count: Int) {
        for seq in stride(from: 1, through: count, by: 1) { replies[seq] = wireReply(seq) }
    }

    func set(_ seq: Int, _ reply: String) { replies[seq] = reply }
    func post(_ seqs: ClosedRange<Int>) { for seq in seqs { replies[seq] = wireReply(seq) } }
    func set(root: String) { self.root = root }
    func setAlwaysMore() { alwaysMore = true }
    func setFeed(fails: Bool) { feedFails = fails }
    func refuse(_ status: Int, _ code: String) {
        refusal = (status, #"{"statusCode":\#(status),"code":"\#(code)","message":"no"}"#)
    }
    /// Pages after [seq] fail, the ones before it do not.
    func fail(after seq: Int) { failsAfter = seq }
    func allow() { (refusal, failsAfter) = (nil, nil) }
    func hold() { holding = true }
    func release() {
        holding = false
        for one in held { one.resume() }
        held = []
    }

    func answer(_ path: String) async -> (Int, String) {
        let query = URLComponents(string: path)?.queryItems ?? []
        let after = Int(query.first { $0.name == "afterThreadSeq" }?.value ?? "") ?? 0
        let limit = Int(query.first { $0.name == "limit" }?.value ?? "") ?? 50
        let rest = replies.filter { $0.key > after }.sorted { $0.key < $1.key }
        let page = rest.prefix(limit).map(\.value).joined(separator: ",")
        let more = rest.count > limit || alwaysMore
        if let failsAfter, after >= failsAfter { return (500, "{}") }
        let answer = refusal ?? (200, #"{"root":\#(root),"replies":[\#(page)],"hasMore":\#(more)}"#)
        if holding {
            await withCheckedContinuation {
                held.append($0)
                most = max(most, held.count)
            }
        }
        return answer
    }
}

@MainActor
private struct ThreadWorld {
    let server: ThreadServer
    let transport: ScriptedTransport
    let store: RealtimeStore
    let directory: ChannelDirectory
    let feed: MessageFeed
    let clock = ManualClock()
    let window = UUID()

    init(replies: Int, messages: String = wireMessage(1), connected: Bool = true, windowsFail: Bool = false) async {
        let server = ThreadServer(replies: replies)
        self.server = server
        transport = ScriptedTransport { path, _, _ in
            if path.hasPrefix(repliesPath) { return await server.answer(path) }
            if windowsFail, path.contains("aroundSeq") { return (500, "{}") }
            if path.hasPrefix(messagesPath), await server.feedFails { return (500, "{}") }
            if path.hasPrefix(messagesPath) { return (200, #"{"messages":[\#(messages)],"hasMore":false}"#) }
            if path.hasSuffix("/pins") { return (200, #"{"pins":[]}"#) }
            if path.hasPrefix("/api/workspaces/team/") { return (200, "[]") }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        directory = ChannelDirectory(client: client(transport, tokens), clock: clock)
        await directory.load(workspace: "team")
        feed = directory.feed(for: channel, authorID: ada)!
        await feed.loadLatest()
        store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            token: { "a1" }, refreshToken: {})
        if connected { await store.connect() }
    }

    @discardableResult
    func open() -> ThreadStore {
        directory.showThread(ThreadTarget(channelID: channel, rootID: rootID), in: window)
        return feed.threads[rootID]!
    }

    func opened() async -> ThreadStore {
        let thread = open()
        #expect(await eventually { await thread.root != nil })
        return thread
    }

    func reads() async -> [String] {
        await transport.sent.map(\.path).filter { $0.hasPrefix(repliesPath) }.map { path in
            let items = URLComponents(string: path)?.queryItems ?? []
            return items.first { $0.name == "afterThreadSeq" }?.value ?? "?"
        }
    }

    func handle(_ events: SocketEvent...) async { for event in events { await store.handle(event) } }
}

@MainActor
private func seqs(_ thread: ThreadStore) -> [Int] { thread.replies.map(\.threadSeq) }

@MainActor
struct ThreadStoreTests {
    // MARK: reading and paging

    @Test func aNewerRootReachesThePins() async {
        let world = await ThreadWorld(replies: 1)
        let old = world.feed.messages[0]
        await world.server.set(root: wireMessage(1, body: "edited", version: 2))
        _ = await world.opened()
        await world.feed.pins.load()
        // Of an event that is late.
        world.feed.pins.applyPinAdded(
            ChannelPin(channelID: channel, messageID: old.id, pinnedByID: ada, pinnedAt: .now, message: old))
        #expect(world.feed.pins.pins?.first?.message.body == "edited")
    }

    @Test func itReadsThePagesInOrder() async {
        let world = await ThreadWorld(replies: 60)
        let thread = await world.opened()
        #expect(seqs(thread) == Array(1...50))
        #expect(thread.hasMore)
        thread.loadMore()
        #expect(await eventually { await !thread.loadingMore })
        #expect(seqs(thread) == Array(1...60))
        #expect(!thread.hasMore)
        #expect(await world.reads() == ["0", "50"])
    }

    @Test func theEndIsReadAcrossPages() async {
        let world = await ThreadWorld(replies: 260)
        let thread = await world.opened()
        thread.loadToEnd()
        #expect(await eventually { await !thread.hasMore })
        #expect(seqs(thread) == Array(1...260))
        #expect(await world.reads() == ["0", "50", "150", "250"])
    }

    @Test func aPageThatBringsNothingEndsTheThread() async {
        let world = await ThreadWorld(replies: 2)
        await world.server.setAlwaysMore()
        let thread = await world.opened()
        thread.loadToEnd()
        #expect(await eventually { await !thread.hasMore })
        await quiet()
        #expect(await world.reads() == ["0", "2"])
    }

    @Test func aFailedPageIsAskedForAgainOnlyByTheReader() async {
        let world = await ThreadWorld(replies: 60)
        let thread = await world.opened()
        await world.server.refuse(500, "internal")
        thread.loadMore()
        #expect(await eventually { await thread.moreFailed })
        await quiet()
        #expect(await world.reads() == ["0", "50"])
        #expect(seqs(thread).count == 50)
        await world.server.allow()
        thread.loadMore()
        #expect(!thread.moreFailed)
        #expect(await eventually { await !thread.hasMore })
    }

    @Test func aFailedOpeningOffersAnotherTry() async {
        let world = await ThreadWorld(replies: 1)
        await world.server.refuse(500, "internal")
        let thread = world.open()
        #expect(await eventually { await thread.failure == .notLoaded })
        #expect(!thread.loading)
        await world.server.allow()
        thread.reload()
        #expect(thread.loading)
        #expect(await eventually { await thread.root != nil })
        #expect(seqs(thread) == [1])
    }

    // MARK: the counter and the channel's rows

    @Test func aReplyNeverEntersTheChannelRowsOrTheUnreadCount() async {
        let world = await ThreadWorld(replies: 0)
        let unread = world.directory.unread(for: channel)
        let total = world.directory.totalUnreadCount
        await world.handle(newReply(1))
        #expect(world.feed.messages.map(\.id) == [rootID])
        #expect(world.feed.messages[0].thread?.replyCount == 1)
        #expect(world.feed.messages[0].thread?.recentReplierIDs == [grace])
        #expect(world.directory.unread(for: channel) == unread)
        #expect(world.directory.totalUnreadCount == total)
        #expect(world.feed.newBelowCount == 0)
    }

    @Test func aReadBringsTheCounterOfTheRow() async {
        let world = await ThreadWorld(replies: 0, messages: wireMessage(1, thread: 4))
        #expect(world.feed.messages[0].thread?.replyCount == 4)
        await world.server.set(root: wireMessage(1, thread: 7))
        _ = await world.opened()
        #expect(world.feed.messages[0].thread?.replyCount == 7)
    }

    @Test func aSmallerReplyCountNeverReplacesAGreaterOne() async {
        let world = await ThreadWorld(replies: 0)
        await world.handle(newReply(3), newReply(2))
        #expect(world.feed.messages[0].thread?.replyCount == 3)
        await world.feed.loadLatest()
        #expect(world.feed.messages[0].thread?.replyCount == 3)
    }

    @Test func aSmallerReplyCountNeverReplacesAGreaterOneAlsoWhenTheMessageVersionIsNewer() async {
        let world = await ThreadWorld(replies: 0, messages: wireMessage(1, body: "edited", version: 9, thread: 2))
        await world.handle(newReply(5))
        await world.feed.loadLatest()
        #expect(world.feed.messages[0].body == "edited")
        #expect(world.feed.messages[0].thread?.replyCount == 5)
    }

    @Test func aGreaterCountIsTakenFromAnOlderCopyOfTheMessage() async {
        let world = await ThreadWorld(replies: 0, messages: wireMessage(1, thread: 6))
        await world.handle(event("message:updated", #"{"message":\#(wireMessage(1, body: "later", version: 3))}"#))
        await world.handle(newReply(5))
        await world.feed.loadLatest()
        #expect(world.feed.messages[0].body == "later")
        #expect(world.feed.messages[0].thread?.replyCount == 6)
    }

    @Test func anEditEventKeepsTheSummary() async {
        let world = await ThreadWorld(replies: 0, messages: wireMessage(1, thread: 2))
        await world.handle(event("message:updated", #"{"message":\#(wireMessage(1, body: "b", version: 2))}"#))
        #expect(world.feed.messages[0].body == "b")
        #expect(world.feed.messages[0].thread?.replyCount == 2)
        await world.handle(
            event("message:deleted", #"{"message":\#(wireMessage(1, body: "", version: 3, deleted: true))}"#))
        #expect(world.feed.messages[0].deletedAt != nil)
        #expect(world.feed.messages[0].thread?.replyCount == 2)
    }

    @Test func aWriteAnswerKeepsTheSummary() async {
        let world = await ThreadWorld(replies: 0, messages: wireMessage(1, thread: 2))
        // What `MessageChanges.apply` does with the answer of an edit.
        world.feed.replace(
            FeedMessage(
                id: rootID, clientMsgId: rootID, seq: 1, authorId: grace, body: "b", createdAt: .now, version: 2))
        #expect(world.feed.messages[0].body == "b")
        #expect(world.feed.messages[0].thread?.replyCount == 2)
    }

    @Test func aCountHeardBeforeItsMessageWaitsForIt() async {
        let world = await ThreadWorld(replies: 0, messages: "")
        await world.handle(newReply(4))
        await world.feed.receive(
            FeedMessage(id: rootID, clientMsgId: rootID, seq: 1, authorId: grace, body: "hi", createdAt: .now, version: 1))
        #expect(world.feed.messages.first?.thread?.replyCount == 4)
    }

    // MARK: live replies

    @Test func aLiveReplyJoinsTheLoadedEnd() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.handle(newReply(3), changedReply(2), deletedReply(1))
        #expect(seqs(thread) == [1, 2, 3])
        #expect(thread.replies[1].message.body == "new")
        #expect(thread.replies[0].message.deletedAt != nil)
        #expect(thread.root?.thread?.replyCount == 3)
        await quiet()
        #expect(await world.reads() == ["0"])
    }

    @Test func aReplyOfAnotherThreadChangesNothingHere() async {
        let world = await ThreadWorld(replies: 1)
        let thread = await world.opened()
        await world.handle(newReply(2, parent: messageID(7)))
        await quiet()
        #expect(seqs(thread) == [1])
        #expect(await world.reads() == ["0"])
    }

    @Test func aLiveReplyIsNotAppendedBeforeTheLastPage() async {
        let world = await ThreadWorld(replies: 60)
        let thread = await world.opened()
        await world.server.post(61...61)
        await world.handle(newReply(61))
        #expect(seqs(thread) == Array(1...50))
        #expect(thread.newestKnown == 61)
        thread.loadMore()
        #expect(await eventually { await !thread.hasMore })
        #expect(seqs(thread) == Array(1...61))
    }

    @Test func noCatchUpWhileTheEndIsNotLoaded() async {
        let world = await ThreadWorld(replies: 60)
        _ = await world.opened()
        await world.handle(newReply(62), newReply(64))
        await quiet()
        #expect(await world.reads() == ["0"])
    }

    @Test func aGapInThreadSeqReadsFromTheFirstHole() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.server.post(3...4)
        await world.handle(newReply(4))
        #expect(await eventually { await seqs(thread) == [1, 2, 3, 4] })
        #expect(await world.reads() == ["0", "2"])
    }

    @Test func aBurstPastAGapIsOneRead() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.server.post(3...40)
        for seq in 4...40 { await world.handle(newReply(seq)) }
        #expect(await eventually { await seqs(thread) == Array(1...40) })
        await quiet()
        #expect(await world.reads().count <= 3)
    }

    @Test func aGapTheServerDoesNotFillIsAskedForOnce() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.handle(newReply(9))
        #expect(await eventually { await thread.newestKnown == 2 })
        await quiet()
        #expect(await world.reads() == ["0", "2"])
    }

    @Test func anOlderVersionNeverReplacesANewerReply() async {
        let world = await ThreadWorld(replies: 1)
        let thread = await world.opened()
        await world.handle(changedReply(1, body: "third", version: 3), changedReply(1, body: "second", version: 2))
        #expect(thread.replies[0].message.body == "third")
        await world.handle(deletedReply(1, version: 4), changedReply(1, body: "back", version: 5))
        #expect(thread.replies[0].message.deletedAt != nil)
    }

    // MARK: events while a page is on its way

    @Test func aReplyDuringTheFirstReadIsReadAfterIt() async {
        let world = await ThreadWorld(replies: 2)
        await world.server.hold()
        let thread = world.open()
        #expect(await eventually { await world.server.isHolding })
        await world.server.post(3...3)
        await world.handle(newReply(3))
        await world.server.release()
        #expect(await eventually { await seqs(thread) == [1, 2, 3] })
        #expect(await world.reads() == ["0", "2"])
    }

    @Test func aPageReadBeforeAnEditOfAnUnloadedReplyDoesNotBringTheOldTextBack() async {
        let world = await ThreadWorld(replies: 60)
        let thread = await world.opened()
        await world.server.hold()
        thread.loadMore()
        #expect(await eventually { await world.server.isHolding })
        await world.handle(changedReply(55))
        await world.server.release()
        #expect(await eventually { await !thread.hasMore })
        #expect(thread.replies[54].message.body == "new")
        #expect(thread.replies[53].message.body == "re")
    }

    @Test func aDeletedReplyStaysDeletedAfterALatePage() async {
        let world = await ThreadWorld(replies: 2)
        await world.server.hold()
        let thread = world.open()
        #expect(await eventually { await world.server.isHolding })
        await world.handle(deletedReply(2))
        await world.server.release()
        #expect(await eventually { await thread.root != nil })
        #expect(thread.replies[1].message.deletedAt != nil)
        #expect(thread.replies[1].message.body == "")
    }

    @Test func aReplyDeletedDuringAReReadStaysDeleted() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.server.hold()
        await world.store.connect()
        #expect(await eventually { await world.server.isHolding })
        await world.handle(deletedReply(1), newReply(3))
        await world.server.release()
        #expect(await eventually { await world.reads().count == 2 })
        await quiet()
        #expect(thread.replies[0].message.deletedAt != nil)
        #expect(seqs(thread) == [1, 2, 3])
    }

    @Test func tooManyChangesDuringAReadRepeatTheRead() async {
        let world = await ThreadWorld(replies: 2)
        await world.server.hold()
        let thread = world.open()
        #expect(await eventually { await world.server.isHolding })
        // The first one would be lost if only the newest were kept.
        await world.handle(changedReply(1))
        for seq in 1000...(1000 + ThreadStore.heldChangesLimit) { await world.handle(changedReply(seq)) }
        await world.server.set(1, wireReply(1, body: "new", version: 2))
        await world.server.release()
        #expect(await eventually { await world.clock.waiting > 0 })
        #expect(thread.root == nil)
        world.clock.advance(by: .seconds(1))
        #expect(await eventually { await thread.root != nil })
        #expect(thread.replies[0].message.body == "new")
        #expect(await world.reads() == ["0", "0"])
    }

    @Test func theRootFollowsItsOwnEvents() async {
        let world = await ThreadWorld(replies: 1)
        await world.server.hold()
        let thread = world.open()
        #expect(await eventually { await world.server.isHolding })
        await world.handle(event("message:updated", #"{"message":\#(wireMessage(1, body: "during", version: 2))}"#))
        await world.server.release()
        #expect(await eventually { await thread.root != nil })
        #expect(thread.root?.body == "during")
        await world.handle(event("message:updated", #"{"message":\#(wireMessage(1, body: "after", version: 3))}"#))
        #expect(thread.root?.body == "after")
    }

    @Test func aDeletedRootKeepsItsThread() async {
        let world = await ThreadWorld(replies: 2, messages: wireMessage(1, thread: 2))
        await world.server.set(root: wireMessage(1, thread: 2))
        let thread = await world.opened()
        await world.handle(
            event("message:deleted", #"{"message":\#(wireMessage(1, body: "", version: 2, deleted: true))}"#))
        #expect(thread.root?.deletedAt != nil)
        #expect(thread.root?.thread?.replyCount == 2)
        #expect(seqs(thread) == [1, 2])
        #expect(world.feed.messages[0].thread?.replyCount == 2)
    }

    // MARK: reconnect

    @Test func aReconnectCatchesTheOpenThreadUp() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.server.set(1, wireReply(1, body: "missed", version: 2))
        await world.server.set(2, wireReply(2, body: "", version: 2, deleted: true))
        await world.server.post(3...4)
        await world.store.connect()
        #expect(await eventually { await seqs(thread) == [1, 2, 3, 4] })
        #expect(thread.replies[0].message.body == "missed")
        #expect(thread.replies[1].message.deletedAt != nil)
        #expect(await world.reads() == ["0", "0"])
    }

    @Test func aReconnectReadsNoFurtherThanTheReaderWas() async {
        let world = await ThreadWorld(replies: 300)
        let thread = await world.opened()
        await world.store.connect()
        #expect(await eventually { await world.reads().count == 2 })
        await quiet()
        // One page of up to 100 covers the 50 rows; the rest waits for the reader.
        #expect(await world.reads() == ["0", "0"])
        #expect(thread.hasMore)
        #expect(!thread.loadingMore)
    }

    @Test func aLongAbsenceIsReadWithinReason() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.server.post(3...900)
        await world.store.connect()
        #expect(await eventually { await thread.replies.count == 100 * ThreadStore.catchUpPages })
        await quiet()
        #expect(await world.reads().count == 1 + ThreadStore.catchUpPages)
        #expect(thread.hasMore)
        #expect(!thread.loadingMore)
    }

    @Test func aReconnectDuringAReadReadsOnceMore() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.server.hold()
        await world.store.connect()
        #expect(await eventually { await world.server.isHolding })
        await world.server.set(1, wireReply(1, body: "missed", version: 2))
        await world.store.connect()
        await world.store.connect()
        #expect(await world.reads().count == 2)
        await world.server.release()
        #expect(await eventually { await thread.replies[0].message.body == "missed" })
        await quiet()
        #expect(await world.reads() == ["0", "0", "0"])
    }

    @Test func aStormOfReconnectsInSeveralWindowsIsOneCatchUpAtATime() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        for _ in 0..<3 {
            world.directory.showThread(ThreadTarget(channelID: channel, rootID: rootID), in: UUID())
        }
        await world.server.hold()
        for _ in 0..<20 {
            world.store.apply(.reconnecting)
            await world.store.connect()
        }
        #expect(await eventually { await world.server.isHolding })
        await quiet()
        #expect(await world.server.most == 1)
        #expect(await world.reads() == ["0", "0"])
        await world.server.post(3...3)
        await world.server.release()
        #expect(await eventually { await seqs(thread) == [1, 2, 3] })
        await quiet()
        // The one under way, and one for all the reconnects since.
        #expect(await world.reads() == ["0", "0", "0"])
        #expect(await world.server.most == 1)
    }

    /// 2 replies were the whole thread, 898 came meanwhile, and the second page of the catch-up fails.
    private func catchUpWithAFailedPage() async -> (ThreadWorld, ThreadStore) {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.server.post(3...900)
        await world.server.fail(after: 100)
        await world.store.connect()
        #expect(await eventually { await world.reads() == ["0", "0", "100"] })
        #expect(await eventually { await !thread.loadingMore })
        return (world, thread)
    }

    @Test func aFailedPageOfACatchUpIsReadAgainByItself() async {
        let (world, thread) = await catchUpWithAFailedPage()
        // Not the reader's failure.
        #expect(!thread.moreFailed)
        await quiet()
        #expect(await world.reads().count == 3)
        await world.server.allow()
        world.clock.advance(by: .seconds(1))
        // The pages it had left, no more.
        #expect(await eventually { await thread.replies.count == 100 * ThreadStore.catchUpPages })
        await quiet()
        #expect(await world.reads() == ["0", "0", "100", "100", "200", "300", "400"])
        #expect(thread.hasMore)
        #expect(!thread.loadingMore)
    }

    @Test func theReaderNeedNotWaitForACatchUp() async {
        let (world, thread) = await catchUpWithAFailedPage()
        thread.loadMore()
        // Now it is the reader's page: it fails for them, and only they ask again.
        #expect(await eventually { await thread.moreFailed })
        await world.server.allow()
        world.clock.advance(by: .seconds(120))
        await quiet()
        #expect(await world.reads() == ["0", "0", "100", "100"])
        #expect(!thread.loadingMore)
        thread.loadMore()
        #expect(await eventually { await thread.replies.count == 150 })
        await quiet()
        #expect(await world.reads().count == 5)
    }

    @Test func aFailedCatchUpWaitsLongerEachTime() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.server.refuse(500, "internal")
        await world.store.connect()
        #expect(await eventually { await world.reads().count == 2 })
        #expect(await eventually { await world.clock.waiting > 0 })
        await quiet()
        #expect(await world.reads().count == 2)
        #expect(seqs(thread) == [1, 2])
        world.clock.advance(by: .seconds(1))
        #expect(await eventually { await world.reads().count == 3 })
        await quiet()
        world.clock.advance(by: .seconds(1))
        await quiet()
        #expect(await world.reads().count == 3)
        await world.server.allow()
        await world.server.post(3...3)
        world.clock.advance(by: .seconds(1))
        #expect(await eventually { await seqs(thread) == [1, 2, 3] })
    }

    // MARK: refusals and endings

    @Test func aMissingRootSaysNotAvailable() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        await world.server.refuse(404, "message.not_found")
        await world.store.connect()
        #expect(await eventually { await thread.failure == .notAvailable })
        #expect(thread.root == nil)
        #expect(thread.replies.isEmpty)
        // Nothing of it comes back with an event, only with a read.
        await world.handle(newReply(3), changedReply(1))
        await quiet()
        #expect(thread.root == nil)
        #expect(thread.replies.isEmpty)
        await world.server.allow()
        await world.store.connect()
        #expect(await eventually { await thread.root != nil })
        #expect(thread.failure == nil)
        #expect(seqs(thread) == [1, 2])
    }

    @Test(arguments: [(403, "forbidden"), (404, "channel.not_found")])
    func aRefusedChannelIsTreatedAsTheFeedTreatsIt(status: Int, code: String) async {
        let world = await ThreadWorld(replies: 2)
        await world.server.refuse(status, code)
        await world.server.setFeed(fails: true)
        let thread = world.open()
        #expect(await eventually { await thread.failure == .notAvailable })
        #expect(world.feed.accessRefused)
    }

    @Test func onlyAReadOfTheChannelTakesARefusalBack() async {
        let world = await ThreadWorld(replies: 2)
        await world.server.refuse(403, "forbidden")
        await world.server.setFeed(fails: true)
        let thread = world.open()
        #expect(await eventually { await world.feed.accessRefused })
        await world.handle(newReply(3))
        #expect(world.feed.accessRefused)
        #expect(thread.root == nil)
        await world.server.setFeed(fails: false)
        await world.feed.loadLatest()
        #expect(!world.feed.accessRefused)
    }

    @Test func aRefusalOlderThanAReadOfTheChannelHidesUntilTheNextRead() async {
        let world = await ThreadWorld(replies: 2)
        await world.server.refuse(403, "forbidden")
        await world.server.hold()
        let thread = world.open()
        #expect(await eventually { await world.server.isHolding })
        await world.server.allow()
        await world.feed.loadLatest()
        await world.server.release()
        #expect(await eventually { await thread.root != nil })
        #expect(!world.feed.accessRefused)
        #expect(thread.failure == nil)
        #expect(await world.reads() == ["0", "0"])
    }

    @Test(arguments: [(403, "forbidden"), (500, "internal")])
    func anAnswerOlderThanAReconnectIsAskedForAgain(status: Int, code: String) async {
        let world = await ThreadWorld(replies: 2)
        await world.server.refuse(status, code)
        await world.server.hold()
        let thread = world.open()
        #expect(await eventually { await world.server.isHolding })
        await world.server.allow()
        await world.store.connect()
        await world.server.release()
        #expect(await eventually { await thread.root != nil })
        #expect(!world.feed.accessRefused)
        #expect(thread.failure == nil)
    }

    @Test func aRefusalOlderThanAReconnectClosesUntilTheChannelIsRead() async {
        let world = await ThreadWorld(replies: 2)
        await world.server.refuse(403, "forbidden")
        await world.server.hold()
        let thread = world.open()
        #expect(await eventually { await world.server.isHolding })
        await world.server.allow()
        // Connected again, and no read of the channel has come back yet.
        let grantedAt = world.feed.grantedAt
        world.feed.noteReconnected()
        await world.server.release()
        #expect(await eventually { await thread.root != nil })
        #expect(world.feed.grantedAt > grantedAt)
        #expect(!world.feed.accessRefused)
    }

    /// "The message is not there" closes no channel. An old one is asked again.
    @Test(arguments: ["reconnect", "success"]) func anOldAnswerAboutTheMessageIsAskedForAgain(since: String) async {
        let world = await ThreadWorld(replies: 2)
        await world.server.refuse(404, "message.not_found")
        await world.server.hold()
        let thread = world.open()
        #expect(await eventually { await world.server.isHolding })
        await world.server.allow()
        if since == "reconnect" { thread.noteReconnected() } else { world.feed.noteGranted(askedAt: SavedOrder.next()) }
        await world.server.release()
        #expect(await eventually { await thread.root != nil })
        #expect(!world.feed.accessRefused)
    }

    @Test func aRefusalKeepsWhatWasNotSent() async {
        let world = await ThreadWorld(replies: 2)
        #expect(world.feed.send("mine").id != nil)
        #expect(await eventually { await world.feed.timeline.last?.delivery == .failed })
        let lists = await world.transport.count("/api/workspaces/team/projects")
        await world.server.refuse(403, "forbidden")
        await world.server.setFeed(fails: true)
        _ = world.open()
        #expect(await eventually { await world.feed.accessRefused })
        // The refusal has the lists read again; they do not name the channel.
        #expect(await eventually {
            world.clock.advance(by: .seconds(5))
            return await world.transport.count("/api/workspaces/team/projects") > lists
        })
        await quiet()
        #expect(world.feed.timeline.isEmpty)
        #expect(world.feed.outbox.last?.body == "mine")
        await world.server.setFeed(fails: false)
        await world.feed.loadLatest()
        #expect(world.feed.timeline.last?.body == "mine")
    }

    @Test func aMissingMessageDoesNotAccuseTheChannel() async {
        let world = await ThreadWorld(replies: 2)
        await world.server.refuse(404, "message.not_found")
        let thread = world.open()
        #expect(await eventually { await thread.failure == .notAvailable })
        #expect(!world.feed.accessRefused)
    }

    @Test func aLateAnswerAfterRetireChangesNothing() async {
        let world = await ThreadWorld(replies: 2)
        await world.server.set(root: wireMessage(1, thread: 2))
        await world.server.hold()
        let thread = world.open()
        #expect(await eventually { await world.server.isHolding })
        world.directory.showThread(nil, in: world.window)
        #expect(world.feed.threads.isEmpty)
        await world.server.release()
        await quiet()
        #expect(thread.root == nil)
        #expect(world.feed.messages[0].thread == nil)
        thread.receive(
            ThreadReply(threadSeq: 1, message: world.feed.messages[0]),
            summary: ThreadSummary(replyCount: 1, lastReplyAt: .now, recentReplierIDs: []))
        await quiet()
        #expect(await world.reads() == ["0"])
    }

    @Test func aRemovedChannelClosesItsThread() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        #expect(world.directory.shownThread(in: world.window) != nil)
        await world.handle(event("channel:removed", #"{"channelIds":["\#(channel)"]}"#))
        #expect(world.directory.shownThread(in: world.window) == nil)
        #expect(world.feed.threads.isEmpty)
        thread.reload()
        await world.handle(newReply(3))
        // Somebody who still holds the store changes nothing either.
        thread.receive(
            ThreadReply(threadSeq: 3, message: reply(3).message),
            summary: ThreadSummary(replyCount: 3, lastReplyAt: .now, recentReplierIDs: []))
        await quiet()
        #expect(seqs(thread) == [1, 2])
        #expect(await world.reads() == ["0"])
    }

    @Test func aSignOutEndsTheThread() async {
        let world = await ThreadWorld(replies: 2)
        _ = await world.opened()
        world.directory.reset()
        #expect(world.directory.shownThread(in: world.window) == nil)
        #expect(world.feed.threads.isEmpty)
    }

    @Test func twoWindowsShareAThreadUntilTheLastLeavesIt() async {
        let world = await ThreadWorld(replies: 2)
        let thread = await world.opened()
        let other = UUID()
        let target = ThreadTarget(channelID: channel.uppercased(), rootID: rootID)
        #expect(world.directory.showThread(target, in: other))
        #expect(world.feed.threads[rootID] === thread)
        world.directory.showThread(nil, in: world.window)
        #expect(world.feed.threads[rootID] === thread)
        world.directory.windowClosed(other)
        #expect(world.feed.threads.isEmpty)
        #expect(!world.directory.showThread(ThreadTarget(channelID: "none", rootID: rootID), in: other))
    }

    @Test func anotherThreadInTheWindowEndsTheFirst() async {
        let world = await ThreadWorld(replies: 2)
        _ = await world.opened()
        world.directory.showThread(ThreadTarget(channelID: channel, rootID: messageID(2)), in: world.window)
        #expect(Array(world.feed.threads.keys) == [messageID(2)])
    }

    // MARK: over the feed on a phone

    private func latestReads(_ world: ThreadWorld) async -> Int { await world.transport.count(messagesPath) }

    @Test func theWayBackFromAThreadOpensNothingAnew() async {
        let world = await ThreadWorld(replies: 2)
        let screen = MessageFeed.ReadingScreen(window: world.window)
        await world.feed.beginVisit(unread: nil, on: screen)
        world.feed.endVisit(leaving: false, on: screen)
        let (reads, token) = (await latestReads(world), world.feed.jumpToken)
        // Rows whose check a reconnect asked for wait while nobody looks.
        world.store.apply(.reconnecting)
        world.feed.noteReconnected()
        await quiet()
        let checks = "\(messagesPath)?afterSeq=0"
        #expect(await world.transport.count(checks) == 0)
        #expect(await world.feed.returnToVisit(unread: nil, on: screen))
        #expect(await eventually { await world.transport.count(checks) == 1 })
        #expect(await latestReads(world) == reads)
        #expect(world.feed.jumpToken == token)
    }

    @Test func theWayBackToAFeedThatNeverOpenedOpensIt() async {
        let world = await ThreadWorld(replies: 2)
        let fresh = world.directory.feed(for: messageID(9), authorID: ada)!
        #expect(!fresh.loadedOnce)
        #expect(await !fresh.returnToVisit(unread: nil, on: MessageFeed.ReadingScreen(window: world.window)))
        #expect(fresh.loadedOnce || fresh.loadFailure != nil)
    }

    @Test func theWayBackAfterLeavingTheChannelBeginsAVisit() async {
        let world = await ThreadWorld(replies: 2)
        let screen = MessageFeed.ReadingScreen(window: world.window)
        await world.feed.beginVisit(unread: nil, on: screen)
        world.feed.endVisit(leaving: true, on: screen)
        let (reads, pins) = (await latestReads(world), await pinReads(world))
        #expect(await !world.feed.returnToVisit(unread: ChannelUnread(lastReadSeq: 0, unreadCount: 1), on: screen))
        #expect(await latestReads(world) == reads + 1)
        #expect(await eventually { await pinReads(world) == pins + 1 })
        // The divider of the new visit.
        #expect(world.feed.firstUnreadSeq == 1)
        // The same with a thread over the feed at the time.
        world.feed.endVisit(leaving: false, on: screen)
        world.feed.leftUnderThread(in: world.window)
        #expect(await !world.feed.returnToVisit(unread: nil, on: screen))
        #expect(await latestReads(world) == reads + 2)
    }

    private func pinReads(_ world: ThreadWorld) async -> Int {
        await world.transport.count("/api/channels/\(channel)/pins")
    }

    @Test func aChannelListedAgainUnderAThreadIsCaughtUpOnTheWayBack() async {
        let world = await ThreadWorld(replies: 2)
        let screen = MessageFeed.ReadingScreen(window: world.window)
        await world.feed.beginVisit(unread: nil, on: screen)
        await quiet()
        world.feed.endVisit(leaving: false, on: screen)
        let (reads, pins) = (await latestReads(world), await pinReads(world))
        world.feed.suspend()
        world.feed.resume()
        await quiet()
        #expect(await pinReads(world) == pins)
        #expect(await world.feed.returnToVisit(unread: nil, on: screen))
        #expect(await eventually { await pinReads(world) == pins + 1 })
        #expect(await eventually { await latestReads(world) == reads + 1 })
        // Once: the next way back has nothing to make up for.
        world.feed.endVisit(leaving: false, on: screen)
        #expect(await world.feed.returnToVisit(unread: nil, on: screen))
        await quiet()
        #expect(await pinReads(world) == pins + 1)
    }

    @Test(arguments: [false, true]) func listsReadUnderAThreadHaveTheRightsReadOnTheWayBack(loaded: Bool) async {
        let world = await ThreadWorld(replies: 2)
        let screen = MessageFeed.ReadingScreen(window: world.window)
        await world.feed.beginVisit(unread: nil, on: screen)
        await quiet()
        world.feed.endVisit(leaving: false, on: screen)
        if loaded { world.feed.noteListsLoaded() }
        await quiet()
        let sent = await world.transport.sent.count
        #expect(await world.feed.returnToVisit(unread: nil, on: screen))
        await quiet()
        #expect(await (world.transport.sent.count > sent) == loaded)
    }

    @Test func leavingPastTheThreadLeavesTheFeedUnderIt() async {
        let world = await ThreadWorld(replies: 2, windowsFail: true)
        let screen = MessageFeed.ReadingScreen(window: world.window)
        let other = MessageFeed.ReadingScreen(window: UUID())
        await world.feed.beginVisit(unread: nil, target: 75, on: screen)
        #expect(world.feed.failedTarget == 75)
        // Covered by the thread, the channel stays open and keeps the place it could not reach.
        world.feed.endVisit(leaving: false, on: screen)
        #expect(world.feed.failedTarget == 75)
        // Another window's way out is not this one's.
        world.feed.leftUnderThread(in: other.window)
        #expect(world.feed.failedTarget == 75)
        world.feed.leftUnderThread(in: world.window)
        #expect(world.feed.failedTarget == nil)
    }

    // MARK: following

    @Test func aThreadLineUnderARowThatWasThereMovesTheEnd() {
        func row(_ id: String, replies: Int? = nil) -> FeedMessage {
            FeedMessage(
                id: id, clientMsgId: id, seq: 1, authorId: grace, body: "", createdAt: .now,
                thread: replies.map { ThreadSummary(replyCount: $0, lastReplyAt: .now, recentReplierIDs: []) })
        }
        func lines(_ rows: [FeedMessage], reactions: Int = 0, onA: Int = 0) -> FeedRowLines {
            FeedRowLines(rows) { row in
                (0..<(row.id == "b" ? reactions : onA)).map { Reaction(emoji: "\($0)", count: 1, mine: false) }
            }
        }
        let before = lines([row("a"), row("b")])
        #expect(lines([row("a"), row("b", replies: 1)]).grew(since: before))
        // One more reply changes no height; an older page and a new message have their own rules.
        #expect(!lines([row("a"), row("b", replies: 2)]).grew(since: lines([row("a"), row("b", replies: 1)])))
        #expect(!lines([row("z", replies: 1), row("a"), row("b")]).grew(since: before))
        #expect(!lines([row("a"), row("b", replies: 1), row("c")]).grew(since: before))
        // A reaction under a row, and one more that may not fit beside it.
        #expect(lines([row("a"), row("b")], reactions: 1).grew(since: before))
        #expect(lines([row("a"), row("b")], reactions: 2).grew(since: lines([row("a"), row("b")], reactions: 1)))
        #expect(!before.grew(since: lines([row("a"), row("b")], reactions: 1)))
        // One read took a reaction, or a line, from a row and gave another row its first.
        #expect(lines([row("a"), row("b")], reactions: 1, onA: 1).grew(since: lines([row("a"), row("b")], onA: 2)))
        #expect(lines([row("a"), row("b", replies: 1)]).grew(since: lines([row("a", replies: 1), row("b")])))
    }

    private func reply(_ seq: Int, by author: String = grace) -> ThreadReply {
        ThreadReply(
            threadSeq: seq,
            message: FeedMessage(id: replyID(seq), clientMsgId: "", seq: nil, authorId: author, body: "", createdAt: .now))
    }

    @Test func aReaderAwayFromTheEndSeesHowManyAreNew() {
        var follow = ThreadFollow()
        follow.shown(loadedThrough: 2, newestKnown: 2)
        follow.moved(atEnd: false, growth: 0)
        #expect(follow.newCount(in: [reply(1), reply(2)], newestKnown: 2, readerID: ada) == 0)
        let replies = [reply(1), reply(2), reply(3), reply(4, by: ada)]
        follow.shown(loadedThrough: 4, newestKnown: 5)
        // The fifth is not loaded yet, the fourth is the reader's own.
        #expect(follow.newCount(in: replies, newestKnown: 5, readerID: ada) == 2)
        follow.moved(atEnd: true, growth: 0)
        follow.shown(loadedThrough: 5, newestKnown: 5)
        #expect(follow.newCount(in: replies, newestKnown: 5, readerID: ada) == 0)
    }

    @Test func aPageTheReaderAskedForLeavesThemWhereTheyAre() {
        var follow = ThreadFollow()
        // At the end of a page that failed: the button is there with the error over it.
        follow.moved(atEnd: true, growth: 0)
        follow.stay()
        // The error goes, the list becomes shorter and is moved back into its bounds.
        follow.moved(atEnd: true, growth: -20, loading: true)
        #expect(!follow.following)
        follow.moved(atEnd: true, growth: 0, loading: true)
        #expect(!follow.following)
        // The page is in.
        follow.moved(atEnd: false, growth: 900)
        #expect(!follow.following)
        follow.moved(atEnd: true, growth: 0)
        #expect(follow.following)
    }

    @Test func aShorterListTakesNobodyToTheEnd() {
        var follow = ThreadFollow()
        follow.moved(atEnd: false, growth: 0)
        follow.moved(atEnd: true, growth: -20)
        #expect(!follow.following)
        // Everything fits: that is the end.
        follow.moved(atEnd: true, growth: 10)
        #expect(follow.following)
        follow.moved(atEnd: false, growth: -20)
        #expect(follow.following)
    }

    @Test func aGrowingListKeepsFollowingUntilTheReaderLeaves() {
        var follow = ThreadFollow()
        follow.moved(atEnd: true, growth: 0)
        follow.moved(atEnd: false, growth: 60)
        #expect(follow.following)
        follow.moved(atEnd: false, growth: 0)
        #expect(!follow.following)
        follow.goToEnd()
        #expect(follow.following)
        follow.stay()
        #expect(!follow.following)
    }
}
