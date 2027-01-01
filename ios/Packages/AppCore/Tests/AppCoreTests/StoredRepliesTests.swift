import Foundation
import Testing

@testable import AppCore

/// UL-1045: an unsent reply survives the end of the app, for its author only, goes out once under one key, and
/// never into the channel. Real files; the app can end between any two steps.
@MainActor
struct StoredRepliesTests {
    private let general = World.general
    private let root = World.root

    /// As a row says it.
    private func shown(_ device: Device, _ channel: String = World.general, to root: String = World.root) -> [String] {
        device.app.replies(channel, to: root).map { "\($0.body) \($0.delivery)" }
    }

    private func posts(_ device: Device) async -> [String] { await device.server.replyPosts.map(\.body) }

    private func stored(_ device: Device) async -> [String] { await device.server.replies.map(\.body) }

    /// Refused by the network, so it waits for Retry.
    private func failed(_ text: String, on device: Device, in channel: String = World.general) async throws -> String {
        await device.server.failReplies([.offline])
        let id = try #require(device.app.reply(text, in: channel).id)
        try #require(await until { device.app.replies(channel).last?.delivery == .failed })
        return id
    }

    /// The app ends while its request is out: the server has not seen it, or its answer never comes.
    private func interrupted(_ texts: String..., on device: Device, arrived: Bool = false) async throws -> [String] {
        var ids: [String] = []
        if arrived { await device.server.hold() } else { device.app.life.end(after: 100) }
        for text in texts {
            // The record and the draft are written, the request is not out yet: it goes at the next turn.
            ids.append(try #require(device.app.reply(text).id))
        }
        if arrived { #expect(await until { await device.server.isHolding }) }
        device.app.life.end()
        await device.server.release()
        return ids
    }

    private func files(_ device: Device) -> [String] { device.files.map(\.body) }

    private func removal(_ channel: String) -> SocketEvent {
        SocketEvent(payload: #"["channel:removed",{"channelIds":["\#(channel)"]}]"#)!
    }

    private func enter(_ name: String, on device: Device) async {
        await device.app.signIn(name)
        await device.app.directory.load(workspace: "team")
    }

    // MARK: back after a restart

    enum Left: CaseIterable { case sending, failed, refused, final }

    @Test(arguments: Left.allCases) func aReplyComesBackAfterARestart(left: Left) async throws {
        let device = await Device.started()
        let id: String
        switch left {
        case .sending: id = try await interrupted("mine", on: device)[0]
        case .failed: id = try await failed("mine", on: device)
        case .refused, .final:
            await device.server.answerReply(
                left == .final ? 409 : 403, left == .final ? "message.client_msg_id_reused" : "message.send_forbidden")
            id = try #require(device.app.reply("mine").id)
            #expect(await until { self.shown(device) == ["mine failed"] })
        }
        #expect(device.files.map(\.clientMsgId) == [id])
        let before = await device.server.replyPosts.count
        await device.server.failLists(true)
        await device.restart()
        #expect(shown(device) == [left == .sending ? "mine sending" : "mine failed"])
        #expect(device.app.thread().canRetry(id) == (left != .final))
        #expect(device.app.thread().draft.isEmpty)
        // No message of the channel, anywhere.
        #expect(device.app.unsent().isEmpty && device.app.feed().timeline.isEmpty)
        await device.server.failLists(false)
        await device.app.directory.load(workspace: "team")
        if left != .sending {
            await quiet(rounds: 10)
            #expect(await device.server.replyPosts.count == before)
            #expect(shown(device) == ["mine failed"])
            device.app.directory.retry(id, of: device.app.feed(), thread: device.app.thread())
        }
        guard left != .final else { return #expect(shown(device) == ["mine failed"]) }
        #expect(await until { device.app.replies().isEmpty && device.files.isEmpty })
        #expect(await device.server.replies.map(\.key) == [id])
        #expect(await device.server.posts.isEmpty)
    }

    /// Neither the thread nor its channel is opened.
    @Test func aReplyGoesOutThoughNobodyOpensItsThread() async throws {
        let device = await Device.started()
        let id = try await interrupted("mine", on: device)[0]
        await device.restart()
        #expect(await until { await device.server.replies.map(\.key) == [id] })
        #expect(await until { device.files.isEmpty })
        #expect(device.app.session.outbox?.channels.isEmpty == true)
    }

    /// What an earlier run left goes out before anybody opens the channel. Its refusal closes the channel all the same,
    /// for a message as for a reply.
    @Test(arguments: [false, true]) func aRefusalAfterARestartClosesTheChannel(isReply: Bool) async throws {
        let device = await Device.started()
        device.app.life.end(after: 100)
        _ = try #require(isReply ? device.app.reply("mine").id : device.app.feed().send("mine").id)
        device.app.life.end()
        await device.server.refuseMessages(true, of: general)
        let post = await device.server.gate(isReply ? "/replies" : "/channels/\(general)/messages")
        await device.restart()
        #expect(await until { await post.arrived.raised == 1 })
        let directory = device.app.directory
        #expect(directory.title(for: general) == "general" && !directory.isClosed(general))
        await device.server.failLists(true)
        await post.release.raise()
        #expect(await until { directory.isClosed(general) })
        #expect(directory.title(for: general) == nil && !directory.reaches(general))
        await device.server.failLists(false)
        #expect(await until {
            device.clock.advance(by: .seconds(1))
            return directory.title(for: general) != nil
        })
    }

    /// The question before a leave names it too.
    @Test func aReplyCountsThoughItsThreadWasNotOpened() async throws {
        let device = await Device.started()
        let id = try await failed("mine", on: device)
        await device.restart()
        #expect(device.app.directory.unsent(in: general).messages == 1)
        #expect(device.app.session.outbox?.channels == [general])
        #expect(device.app.session.outbox?.clientMsgIds == [id])
    }

    /// The text is in exactly one place, whenever the app ends.
    @Test func aKillAtEveryStepOfASend() async {
        var (kept, sent) = (0, 0)
        for steps in 0..<12 {
            let device = await Device.started()
            device.app.thread().draft = "once"
            device.app.session.outbox?.saveDrafts()
            device.app.life.end(after: steps)
            _ = device.app.directory.sendReply(of: device.app.thread(), in: device.app.feed())
            _ = await until { device.app.life.over || device.app.replies().isEmpty }
            let arrived = await device.server.replies.count
            await device.server.failLists(true)
            await device.restart()
            let (isDraft, isRow) = (device.app.thread().draft == "once", self.shown(device) == ["once sending"])
            #expect([isDraft, isRow].count { $0 } == 1 || arrived == 1, "\(steps)")
            #expect(!isDraft || arrived == 0, "\(steps)")
            await device.server.failLists(false)
            await device.app.directory.load(workspace: "team")
            #expect(await until { device.app.replies().isEmpty })
            #expect(await stored(device) == (isDraft ? [] : ["once"]), "\(steps)")
            #expect(device.drafts == (isDraft ? ["once"] : []), "\(steps)")
            #expect(await until { device.files.isEmpty })
            #expect(await device.server.posts.isEmpty)
            if isDraft { kept += 1 } else { sent += 1 }
        }
        #expect(kept > 0 && sent > 0)
    }

    /// The server has it, the app did not hear so, more than once.
    @Test func aRestartSendsUnderTheSameKey() async throws {
        let device = await Device.started()
        let id = try await interrupted("mine", on: device, arrived: true)[0]
        for _ in 0..<2 {
            await device.server.hold()
            await device.restart()
            #expect(await until { await device.server.isHolding })
            device.app.life.end()
            await device.server.release()
        }
        await device.restart()
        #expect(await until { device.files.isEmpty })
        #expect(await device.server.replyPosts.map(\.key) == [id, id, id, id])
        #expect(await stored(device) == ["mine"])
    }

    /// The app ends after a press of Retry, before the answer.
    @Test func aPressedRetryIsKept() async throws {
        let device = await Device.started()
        let id = try await failed("mine", on: device)
        device.app.life.end(after: 100)
        device.app.directory.retry(id, of: device.app.feed(), thread: device.app.thread())
        device.app.life.end()
        #expect(device.files.map(\.failed) == [false])
        await device.restart()
        #expect(await until { await self.stored(device) == ["mine"] })
    }

    /// The server may have it from before the restart, further on than what is loaded.
    @Test func aDeletedReplyIsLookedFor() async throws {
        let device = await Device.started()
        let id = try await failed("mine", on: device)
        await device.restart()
        _ = device.app.feed()
        device.app.directory.showThread(ThreadTarget(channelID: general, rootID: root), in: UUID())
        #expect(await until { device.app.feed().threads[self.root]?.root != nil })
        await quiet(rounds: 10)
        let reads = await device.server.threadReads
        #expect(device.app.thread().discard(id))
        #expect(await until { await device.server.threadReads > reads })
    }

    @Test(arguments: [(true, false), (false, true), (true, true)])
    func aSentReplyIsNeitherARowNorADraft(record: Bool, draft: Bool) async {
        let device = await Device.started()
        device.app.thread().draft = "once"
        device.app.session.outbox?.saveDrafts()
        device.app.storage.faults.withLock { $0.delete = record }
        device.app.drafts.faults.withLock { ($0.save, $0.delete) = (draft, draft) }
        _ = device.app.directory.sendReply(of: device.app.thread(), in: device.app.feed())
        #expect(await until { await self.stored(device) == ["once"] && device.app.replies().isEmpty })
        for _ in 0..<2 {
            await device.restart()
            await quiet(rounds: 10)
            #expect(device.app.replies().isEmpty)
            #expect(device.app.thread().draft.isEmpty)
        }
        #expect(await posts(device) == ["once"])
    }

    /// The device could not erase the draft at Send, nor note that it is over: only the record says so, and it
    /// goes with the answer.
    @Test func theDraftGoesBeforeTheRecord() async {
        let device = await Device.started()
        device.app.thread().draft = "once"
        device.app.session.outbox?.saveDrafts()
        device.app.drafts.faults.withLock { ($0.save, $0.delete, $0.saveMarks) = (true, true, true) }
        await device.server.hold()
        _ = device.app.directory.sendReply(of: device.app.thread(), in: device.app.feed())
        #expect(await until { await device.server.isHolding })
        #expect(device.drafts == ["once"])
        device.app.drafts.faults.withLock { $0 = .init() }
        await device.server.release()
        #expect(await until { device.files.isEmpty })
        #expect(device.drafts.isEmpty)
        await device.restart()
        #expect(device.app.thread().draft.isEmpty)
    }

    /// The live event or a read of the thread, also for a reply of an earlier run.
    @Test(arguments: [false, true]) func theServersCopyTakesTheRecord(live: Bool) async throws {
        let device = await Device.started()
        await device.server.failReplies([.answerLost])
        _ = device.app.reply("mine")
        #expect(await until { self.shown(device) == ["mine failed"] })
        await device.restart()
        #expect(device.files.count == 1)
        if live {
            _ = device.app.feed()
            await device.app.realtime.handle(await device.server.event(device.server.replies[0]))
        } else {
            _ = device.app.feed()
            device.app.directory.showThread(ThreadTarget(channelID: general, rootID: root), in: UUID())
        }
        #expect(await until { device.app.replies().isEmpty && device.files.isEmpty })
        #expect(await posts(device).count == 1)
    }

    // MARK: the record

    /// What the app of UL-1044 and before does with a file (`OutboxFiles.content`), as it was then.
    private func isLeftAloneByAnOlderApp(_ data: Data) throws -> Bool {
        struct Version: Decodable { let version: Int }
        return try JSONDecoder().decode(Version.self, from: data).version > 2
    }

    @Test func anOlderAppLeavesAReplyAlone() async throws {
        let device = await Device.started()
        let id = try await failed("mine", on: device)
        _ = device.app.feed().enqueue("in the channel")
        for file in device.files {
            let data = try Data(contentsOf: device.directory.appending(path: "\(file.clientMsgId).json"))
            #expect(try isLeftAloneByAnOlderApp(data) == (file.clientMsgId == id))
            #expect((file.rootId == root) == (file.clientMsgId == id))
        }
        // It could not read the reply at a sign-out, and named the sign-in.
        try device.app.storage.files.saveRevoked(
            RevokedMessages(signIn: "first", clientMsgIds: [], signedOut: ["first"], signIns: ["first": World.ada]))
        device.app.life.end()
        device.keychain.item.withLock { $0 = (nil, "first") }
        await device.restart()
        #expect(device.files.isEmpty)
    }

    /// A root without its version, or the version without a root, would be a message of the channel.
    @Test(arguments: [(1, true), (2, true), (3, false)])
    func aRecordOfTheWrongShapeIsNone(version: Int, hasRoot: Bool) async throws {
        let device = await Device.started()
        let id = try await failed("mine", on: device)
        let file = device.directory.appending(path: "\(id).json")
        var json = try #require(try JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
        json["version"] = version
        json["failed"] = false
        if !hasRoot { json["rootId"] = nil }
        try JSONSerialization.data(withJSONObject: json).write(to: file)
        let before = await posts(device)
        await device.restart()
        await quiet(rounds: 10)
        #expect(device.app.unsent().isEmpty && device.app.replies().isEmpty)
        #expect(await device.server.posts.isEmpty)
        #expect(await posts(device) == before)
    }

    // MARK: when it goes

    @Test func nothingGoesBeforeAListNamesTheChannel() async throws {
        let device = await Device.started()
        _ = try await interrupted("one", "two", on: device)
        await device.server.failLists(true)
        await device.restart()
        // The channel is open on the screen all the same.
        _ = device.app.thread()
        await quiet(rounds: 10)
        #expect(await posts(device).isEmpty)
        #expect(shown(device) == ["one sending", "two sending"])
        await device.server.failLists(false)
        await device.app.directory.load(workspace: "team")
        #expect(await until { await self.stored(device) == ["one", "two"] })
        #expect(await until { device.files.isEmpty })
    }

    /// The lists answer first.
    @Test func theProfileMayComeAfterTheLists() async throws {
        let device = await Device.started()
        _ = try await interrupted("mine", on: device)
        await device.server.failProfile(true)
        await device.restart()
        #expect(device.app.session.outbox == nil)
        await device.server.failProfile(false)
        await device.app.session.refreshProfile()
        #expect(await until { await self.stored(device) == ["mine"] })
    }

    @Test func aRestoredReplyDoesNotGoIntoAnArchive() async throws {
        let device = await Device.started()
        let id = try await interrupted("mine", on: device)[0]
        await device.server.archive(general)
        await device.restart()
        #expect(shown(device) == ["mine failed"])
        #expect(device.files.map(\.failed) == [true])
        device.app.directory.retry(id, of: device.app.feed(), thread: device.app.thread())
        await quiet(rounds: 10)
        #expect(await posts(device).isEmpty)
        #expect(device.app.thread().discard(id))
        #expect(device.files.isEmpty)
    }

    /// Refused to the reader, though the lists still name it: kept unseen, and sent once a read lets them in.
    @Test func aClosedChannelKeepsItsReplies() async throws {
        let device = await Device.started()
        _ = try await interrupted("mine", on: device)
        await device.server.failLists(true)
        await device.restart()
        let feed = device.app.feed()
        await feed.loadLatest()
        // The server's word about its messages only.
        await device.server.refuseMessages(true, of: general)
        feed.noteRefused()
        #expect(feed.isClosed)
        await device.server.failLists(false)
        await device.app.directory.load(workspace: "team")
        await quiet(rounds: 10)
        #expect(feed.isClosed)
        #expect(await posts(device).isEmpty)
        #expect(shown(device) == ["mine sending"])
        await device.server.refuseMessages(false, of: general)
        await device.app.directory.load(workspace: "team")
        #expect(await until { !feed.isClosed })
        #expect(await until { await self.stored(device) == ["mine"] })
    }

    /// Closed and open again before any list of this run came: a read of the messages is no list.
    @Test func anOpenedChannelStillWaitsForTheList() async throws {
        let device = await Device.started()
        _ = try await interrupted("mine", on: device)
        await device.server.failLists(true)
        await device.restart()
        let feed = device.app.feed()
        feed.noteRefused()
        #expect(feed.isClosed)
        await feed.loadLatest()
        #expect(await until { !feed.isClosed })
        await quiet(rounds: 10)
        #expect(await posts(device).isEmpty && shown(device) == ["mine sending"])
    }

    /// The channel closes while the first of two is on its way.
    @Test func aClosedChannelStopsTheQueue() async throws {
        let device = await Device.started()
        await device.server.hold()
        _ = device.app.reply("one")
        _ = device.app.reply("two")
        #expect(await until { await device.server.isHolding })
        device.app.feed().noteRefused()
        await device.server.release()
        #expect(await until { self.shown(device) == ["two failed"] })
        #expect(await posts(device) == ["one"])
        #expect(device.files.map(\.failed) == [true])
    }

    /// Going out with no feed, and then no list names the channel any more.
    @Test func aChannelThatWentFromTheListsStopsTheQueue() async throws {
        let device = await Device.started()
        _ = try await interrupted("one", "two", on: device)
        await device.server.hold()
        await device.restart()
        #expect(await until { await device.server.isHolding })
        await device.server.answerReads((503, "{}"))
        await device.server.close(general)
        await device.app.directory.load(workspace: "team")
        await device.server.release()
        #expect(await until { self.shown(device) == ["two failed"] })
        #expect(await posts(device) == ["one"])
    }

    /// Going out with no feed, and then the channel is archived.
    @Test func anArchiveStopsTheQueueWithoutAFeed() async throws {
        let device = await Device.started()
        _ = try await interrupted("one", "two", on: device)
        await device.server.hold()
        await device.restart()
        #expect(await until { await device.server.isHolding })
        await device.server.archive(general)
        await device.app.directory.load(workspace: "team")
        await device.server.release()
        #expect(await until { self.shown(device) == ["two failed"] })
        #expect(await posts(device) == ["one"])
    }

    @Test func aPressDoesNotWaitForTheList() async throws {
        let device = await Device.started()
        _ = try await interrupted("one", on: device)
        await device.server.failLists(true)
        await device.restart()
        #expect(device.app.reply("two").id != nil)
        // In the order written.
        #expect(await until { await self.stored(device) == ["one", "two"] })
    }

    /// The reader opens a direct message that no list of this run has named, and the lists cannot be read: the
    /// row added for it is no list. The next list that names it lets the reply go.
    @Test func aConversationJustOpenedIsNoList() async throws {
        let device = await Device.started()
        await device.server.makeDirect()
        await device.app.directory.load(workspace: "team")
        device.app.life.end(after: 100)
        _ = device.app.reply("mine", in: World.direct)
        device.app.life.end()
        await device.server.unlistDirect()
        await device.restart()
        #expect(shown(device, World.direct) == ["mine sending"])
        await device.server.failLists(true)
        await device.app.directory.load(workspace: "team")
        device.app.directory.noteOpened(
            Conversation(id: World.direct, people: ["Grace"], isGroup: false, active: true),
            members: [MentionCandidate(userId: World.grace, name: "Grace")])
        _ = device.app.thread(World.direct)
        await device.app.session.refreshProfile()
        device.app.directory.askAboutLostChannels()
        await quiet(rounds: 10)
        #expect(await posts(device).isEmpty)
        #expect(shown(device, World.direct) == ["mine sending"])
        // The failed read is owed, and made by itself.
        await device.server.makeDirect()
        await device.server.failLists(false)
        #expect(await until {
            device.clock.advance(by: .seconds(60))
            return await self.stored(device) == ["mine"]
        })
    }

    @Test func repliesOfAnotherWorkspaceWait() async throws {
        let device = await Device.started()
        _ = try await interrupted("mine", on: device)
        await device.restart(workspace: "side")
        await quiet(rounds: 10)
        #expect(await posts(device).isEmpty)
        #expect(shown(device) == ["mine sending"])
        await device.app.directory.load(workspace: "team")
        #expect(await until { await self.stored(device) == ["mine"] })
    }

    /// Nobody waits for them on a screen, so the reader decides, as about the messages.
    @Test func nothingGoesWhileTheMarksCannotBeRead() async throws {
        let device = await Device.started()
        let id = try await interrupted("mine", on: device)[0]
        device.startFaults.hideMarks = true
        await device.restart()
        await quiet(rounds: 10)
        #expect(shown(device) == ["mine failed"])
        #expect(await posts(device).isEmpty)
        device.app.directory.retry(id, of: device.app.feed(), thread: device.app.thread())
        #expect(await until { await self.stored(device) == ["mine"] })
    }

    // MARK: the order

    @Test func aRetryAfterARestartTakesTheEarlierAlongAndNotTheRefused() async throws {
        let device = await Device.started()
        await device.server.failReplies([.refused, .offline])
        for text in ["refused", "one", "two"] { _ = device.app.reply(text) }
        #expect(await until { self.shown(device) == ["refused failed", "one failed", "two failed"] })
        await device.restart()
        #expect(shown(device) == ["refused failed", "one failed", "two failed"])
        device.app.directory.retry(device.app.replies()[2].id, of: device.app.feed(), thread: device.app.thread())
        #expect(await until { self.shown(device) == ["refused failed"] })
        #expect(await stored(device) == ["one", "two"])
        // Also after one more start, and with a new one.
        await device.restart()
        _ = device.app.reply("three")
        #expect(await until { await self.stored(device) == ["one", "two", "three"] })
        // The app hears of it after the server has it.
        #expect(await until { self.shown(device) == ["refused failed"] })
        device.app.directory.retry(device.app.replies()[0].id, of: device.app.feed(), thread: device.app.thread())
        #expect(await until { device.files.isEmpty })
    }

    /// The app ended while a failure was being stored: the second must not overtake the first.
    @Test func aHalfStoredFailureKeepsTheOrder() async throws {
        let device = await Device.started()
        await device.server.failReplies([.offline])
        for text in ["one", "two"] { _ = device.app.reply(text) }
        #expect(await until { self.shown(device) == ["one failed", "two failed"] })
        var second = device.files[1]
        second.failed = false
        try device.app.storage.save(second)
        await device.restart()
        await quiet(rounds: 10)
        #expect(shown(device) == ["one failed", "two failed"])
        #expect(await posts(device) == ["one"])
        #expect(device.files.map(\.failed) == [true, true])
    }

    // MARK: the limit

    /// It is the user's: the channel's messages and the other threads wait too, also after a restart.
    @Test(arguments: [false, true]) func aLimitToAReplyHoldsTheOthers(restarts: Bool) async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":60000"#, header: nil)
        await device.server.failReplies([.limited])
        _ = device.app.reply("one")
        #expect(await until { self.shown(device) == ["one failed"] })
        if restarts { await device.restart() }
        _ = device.app.reply("two", to: World.otherRoot)
        _ = device.app.feed().send("in the channel")
        _ = device.app.feed(World.random).send("elsewhere")
        #expect(await until { self.shown(device, to: World.otherRoot) == ["two failed"] })
        #expect(await until { device.app.unsent().first?.delivery == .failed })
        // A press inside that time asks nothing either.
        device.app.directory.retry(device.app.replies()[0].id, of: device.app.feed(), thread: device.app.thread())
        #expect(await until { self.shown(device) == ["one failed"] })
        await quiet(rounds: 10)
        #expect(await posts(device) == ["one"])
        #expect(await device.server.posts.isEmpty)
        device.clock.advance(by: .seconds(61))
        #expect(await until { await device.server.posts.count == 2 })
        // Replies are not sent again by the app.
        #expect(shown(device) == ["one failed"])
        device.app.directory.retry(device.app.replies()[0].id, of: device.app.feed(), thread: device.app.thread())
        #expect(await until { await self.stored(device) == ["one"] })
    }

    @Test(arguments: [false, true]) func aShortLimitIsWaitedOutOnce(again: Bool) async throws {
        let device = await Device.started()
        await device.server.failReplies(again ? [.limited, .limited] : [.limited])
        _ = device.app.reply("one")
        _ = device.app.reply("two")
        #expect(await until { device.clock.waiting > 0 })
        #expect(await until { await self.posts(device) == ["one"] })
        #expect(shown(device) == ["one sending", "two sending"])
        #expect(await until {
            device.clock.advance(by: .seconds(1))
            return await self.posts(device).count >= 2
        })
        if again {
            #expect(await until { self.shown(device) == ["one failed", "two failed"] })
            #expect(await posts(device) == ["one", "one"])
        } else {
            #expect(await until { await self.stored(device) == ["one", "two"] })
        }
    }

    /// A 429 that names no time: 10 seconds for everybody, and then no third try by the app.
    @Test(arguments: [false, true]) func aLimitWithoutATimeHoldsTheOthersToo(again: Bool) async throws {
        let device = await Device.started()
        await device.server.limit(body: "", header: nil)
        await device.server.failReplies(again ? [.limited, .limited] : [.limited])
        _ = device.app.reply("one")
        // The draft has a pause of its own since the text was typed; the second one is the limit's.
        #expect(await until { device.clock.waiting == 2 })
        #expect(shown(device) == ["one sending"])
        _ = device.app.reply("two", to: World.otherRoot)
        _ = device.app.feed(World.random).send("elsewhere")
        await quiet(rounds: 10)
        #expect(await posts(device) == ["one"])
        #expect(await device.server.posts.isEmpty)
        device.clock.advance(by: .milliseconds(9_999))
        await quiet(rounds: 10)
        #expect(await posts(device) == ["one"])
        device.clock.advance(by: .milliseconds(1))
        #expect(await until { await self.posts(device).count >= 2 })
        guard again else {
            #expect(await until { await Set(self.stored(device)) == ["one", "two"] })
            return #expect(await until { await device.server.posts.count == 1 })
        }
        await quiet(rounds: 10)
        for _ in 0..<5 {
            device.clock.advance(by: .seconds(60))
            await quiet(rounds: 10)
        }
        #expect(await posts(device).count <= 4)
    }

    /// One is on its way when the other meets the limit: its success is older news. Also after a restart.
    @Test(arguments: [false, true], [false, true])
    func aSuccessOnItsWayDoesNotEndANewerLimit(ofReply: Bool, restarts: Bool) async throws {
        let device = await Device.started()
        await device.server.limit(body: #","retryAfterMs":600000"#, header: nil)
        await device.server.hold()
        if ofReply {
            _ = device.app.feed().send("on its way")
            #expect(await until { await device.server.isHolding })
            await device.server.failReplies([.limited])
            _ = device.app.reply("limited")
            #expect(await until { self.shown(device) == ["limited failed"] })
        } else {
            _ = device.app.reply("on its way")
            #expect(await until { await device.server.isHolding })
            await device.server.fail(.limited)
            _ = device.app.feed().send("limited")
            #expect(await until { device.app.unsent().map(\.delivery) == [.failed] })
        }
        await device.server.release()
        #expect(await until { device.app.everything(self.general).map(\.message.body) == ["limited"] })
        // The time of everybody is over, the channel's is not.
        device.clock.advance(by: .seconds(61))
        if restarts {
            await device.restart()
            // Stored by the phone's clock, which this one does not move.
            device.clock.advance(by: .seconds(61))
        }
        let before = await device.server.allPosts.count
        _ = device.app.feed().send("later")
        _ = device.app.reply("later too")
        await quiet(rounds: 10)
        #expect(await device.server.allPosts.count == before)
        device.clock.advance(by: .seconds(restarts ? 601 : 540))
        #expect(await until { await device.server.bodies().contains("later") })
        // Over, it leaves the device.
        #expect(await until { device.app.storage.files.loadLimit()?.channels?.isEmpty != false })
    }

    /// Two limits of one channel: the later end counts, whichever answer comes last.
    @Test func aShorterLimitDoesNotEndALongerOne() async throws {
        let device = await Device.started()
        await device.server.holdLimit()
        await device.server.fail(.limited)
        _ = device.app.feed().send("on its way")
        #expect(await until { await device.server.isHolding })
        await device.server.limit(body: #","retryAfterMs":600000"#, header: nil)
        await device.server.failReplies([.limited])
        _ = device.app.reply("limited")
        #expect(await until { self.shown(device) == ["limited failed"] })
        await device.server.limit(body: #","retryAfterMs":5000"#, header: nil)
        await device.server.release()
        await quiet(rounds: 10)
        for seconds in [61, 400] {
            device.clock.advance(by: .seconds(seconds))
            await quiet(rounds: 10)
            #expect(await device.server.allPosts.count == 2)
        }
        device.clock.advance(by: .seconds(140))
        #expect(await until { await device.server.bodies() == ["on its way"] })
    }

    @Test(arguments: [false, true]) func aLimitToTheChannelHoldsTheReplies(long: Bool) async throws {
        let device = await Device.started()
        if long { await device.server.limit(body: #","retryAfterMs":60000"#, header: nil) }
        await device.server.fail(.limited)
        _ = device.app.feed().send("in the channel")
        #expect(await until { await device.server.posts.count == 1 && device.clock.waiting > 0 })
        _ = device.app.reply("mine")
        await quiet(rounds: 10)
        #expect(await posts(device).isEmpty)
        #expect(shown(device) == [long ? "mine failed" : "mine sending"])
        guard !long else { return }
        device.clock.advance(by: .seconds(10))
        #expect(await until { await self.stored(device) == ["mine"] })
    }

    // MARK: what the device refuses

    @Test func aReplyThatCannotBeStoredStaysInTheField() async throws {
        let device = await Device.started()
        device.app.storage.faults.withLock { $0.save = true }
        #expect(device.app.reply("full") == .notStored)
        let thread = device.app.thread()
        #expect(thread.draft == "full" && thread.unsent.isEmpty)
        // Agreed to for that text only.
        let reviewed = thread.reviewedDraft
        thread.draft = "full, and more"
        #expect(device.app.directory.sendReply(of: thread, in: device.app.feed(), evenIfNotStored: reviewed) == .notStored)
        #expect(await posts(device).isEmpty)
        let now = thread.reviewedDraft
        #expect(device.app.directory.sendReply(of: thread, in: device.app.feed(), evenIfNotStored: now).id != nil)
        #expect(thread.draft.isEmpty)
        #expect(await until { await self.stored(device) == ["full, and more"] })
    }

    /// The write reports a failure though the record is there: the text is a draft, and no reply.
    @Test func aRecordLeftByAFailedWriteTakesNoLaterText() async {
        let device = await Device.started()
        // On the device already, so the record names it.
        device.app.thread().draft = "full"
        device.app.session.outbox?.saveDrafts()
        device.app.storage.faults.withLock { ($0.saveLate, $0.delete, $0.revoke) = (true, true, true) }
        #expect(device.app.reply("full") == .notStored)
        #expect(device.app.thread().draft == "full")
        // Deleted at once where that works.
        device.app.storage.faults.withLock { ($0.delete, $0.revoke) = (false, false) }
        #expect(device.app.reply("fuller") == .notStored)
        #expect(device.files.map(\.body) == ["full"])
        device.app.thread().draft = "full"
        device.app.session.outbox?.saveDrafts()
        await device.restart()
        #expect(device.app.thread().draft == "full")
    }

    @Test func aDeleteThatTheDeviceRefusesKeepsTheRow() async throws {
        let device = await Device.started()
        // Its failure could not be stored either: a restart would send it.
        await device.server.hold()
        let id = try #require(device.app.reply("mine").id)
        #expect(await until { await device.server.isHolding })
        await device.server.close(general)
        await device.server.release()
        #expect(await until { device.app.replies().isEmpty })
        await device.server.open(general)
        let other = try await failed("other", on: device)
        #expect(other != id)
        device.app.storage.faults.withLock { ($0.delete, $0.revoke) = (true, true) }
        #expect(!device.app.thread().discard(other))
        #expect(shown(device) == ["other failed"])
        await device.restart()
        #expect(shown(device) == ["other failed"])
        // One of the two is enough.
        device.app.storage.faults.withLock { $0.delete = true }
        #expect(device.app.thread().discard(other))
        await device.restart()
        #expect(device.app.replies().isEmpty && device.files.isEmpty)
        #expect(await posts(device) == ["mine", "other"])
    }

    /// The failure was not stored, then the reader deletes it, which fails, then the device writes again.
    @Test func aReplyNotDeletedIsNotSentByItself() async throws {
        let device = await Device.started()
        await device.server.failReplies([.offline])
        await device.server.hold()
        let id = try #require(device.app.reply("mine").id)
        device.app.storage.faults.withLock { $0.save = true }
        #expect(await until { self.shown(device) == ["mine failed"] })
        #expect(device.files.map(\.failed) == [false])
        device.app.storage.faults.withLock { $0 = .init(); ($0.delete, $0.revoke) = (true, true) }
        #expect(!device.app.thread().discard(id))
        await device.server.release()
        await device.restart()
        await quiet(rounds: 10)
        #expect(await posts(device) == ["mine"])
        #expect(shown(device) == ["mine failed"])
    }

    enum Press: CaseIterable { case newReply, retryOfAnother }

    /// The reader asked for it not to go. [recordFails]: nor could that be written then, but once the disk is
    /// well again.
    @Test(arguments: Press.allCases, [(false, false), (true, false), (true, true)])
    func aReplyNotDeletedGoesOnlyByItsOwnRetry(press: Press, _ how: (restarts: Bool, recordFails: Bool)) async throws {
        let device = await Device.started()
        let id = try await failed("unwanted", on: device)
        if press == .retryOfAnother {
            await device.server.failReplies([.offline])
            // Behind it, so it was stopped and not refused.
            await device.server.failReplies([.offline])
            _ = device.app.reply("other")
            #expect(await until { self.shown(device) == ["unwanted failed", "other failed"] })
            await device.server.heal()
        }
        let before = await device.server.replyPosts.count { $0.key == id }
        device.app.storage.faults.withLock { ($0.delete, $0.revoke, $0.save) = (true, true, how.recordFails) }
        #expect(!device.app.thread().discard(id))
        #expect(device.app.thread().mayStillGo(id) == how.recordFails)
        device.app.storage.faults.withLock { $0 = .init() }
        // Every read of the lists writes what is owed.
        if how.recordFails { await device.app.directory.load(workspace: "team") }
        if how.restarts { await device.restart() }
        if press == .retryOfAnother {
            let other = try #require(device.app.replies().last?.id)
            device.app.directory.retry(other, of: device.app.feed(), thread: device.app.thread())
        } else { _ = device.app.reply("other") }
        #expect(await until { await self.stored(device).contains("other") })
        await quiet(rounds: 10)
        #expect(await device.server.replyPosts.count { $0.key == id } == before)
        #expect(await until { self.shown(device) == ["unwanted failed"] })
        device.app.directory.retry(id, of: device.app.feed(), thread: device.app.thread())
        #expect(await until { await self.stored(device) == ["other", "unwanted"] })
        #expect(await until { device.files.isEmpty })
    }

    /// The device takes the record at the second Delete: nothing is owed any more, and the user is told so.
    @Test func theSecondDeleteTellsTheTruth() async throws {
        let device = await Device.started()
        let id = try await failed("unwanted", on: device)
        device.app.storage.faults.withLock { ($0.delete, $0.revoke, $0.save) = (true, true, true) }
        #expect(!device.app.thread().discard(id))
        #expect(device.app.thread().mayStillGo(id))
        device.app.storage.faults.withLock { $0.save = false }
        #expect(!device.app.thread().discard(id))
        #expect(device.files.map(\.refused) == [true])
        #expect(!device.app.thread().mayStillGo(id))
    }

    /// The record said "sending" when the deletion failed, and nothing could be written: once the disk is well,
    /// a restart does not send it.
    @Test func aReplyNotDeletedIsWrittenDownLater() async throws {
        let device = await Device.started()
        await device.server.failReplies([.offline])
        device.app.storage.faults.withLock { ($0.delete, $0.revoke) = (true, true) }
        let id = try #require(device.app.reply("unwanted").id)
        device.app.storage.faults.withLock { $0.save = true }
        #expect(await until { self.shown(device) == ["unwanted failed"] })
        #expect(!device.app.thread().discard(id))
        #expect(device.files.map(\.failed) == [false])
        device.app.storage.faults.withLock { $0 = .init() }
        await device.app.directory.load(workspace: "team")
        #expect(!device.app.thread().mayStillGo(id))
        await device.restart()
        await quiet(rounds: 10)
        #expect(shown(device) == ["unwanted failed"])
        #expect(await posts(device).count == 1)
    }

    // MARK: erased

    @Test(arguments: [false, true]) func aSignOutErasesTheReplies(onItsWay: Bool) async throws {
        let device = await Device.started()
        _ = try await failed("failed", on: device)
        if onItsWay {
            await device.server.hold()
            _ = device.app.reply("sent", to: World.otherRoot)
            #expect(await until { await device.server.isHolding })
        }
        await device.app.signOut()
        #expect(device.files.isEmpty)
        await device.server.release()
        await enter("ada", on: device)
        await quiet(rounds: 10)
        #expect(device.app.session.outbox?.clientMsgIds.isEmpty == true)
        #expect(await posts(device).count == (onItsWay ? 2 : 1))
    }

    /// Their records cannot be read or deleted then: the marks hold them.
    @Test func aSignOutMarksWhatItCannotDelete() async throws {
        let device = await Device.started()
        _ = try await failed("mine", on: device)
        device.app.storage.faults.withLock { ($0.hide, $0.delete, $0.wipe) = (true, true, true) }
        await device.app.signOut()
        #expect(files(device) == ["mine"])
        await enter("ada", on: device)
        device.app.storage.faults.withLock { $0 = .init() }
        #expect(device.app.replies().isEmpty)
        await device.restart()
        #expect(device.app.replies().isEmpty && device.files.isEmpty)
    }

    enum Loss: CaseIterable { case event, leave, asked, beforeTheProfile }

    /// Also of threads that nobody has opened since the start.
    @Test(arguments: Loss.allCases, [false, true]) func aLostChannelTakesItsReplies(loss: Loss, opened: Bool) async throws {
        let device = await Device.started()
        let id = try await failed("mine", on: device)
        _ = try await failed("elsewhere", on: device, in: World.random)
        if loss == .beforeTheProfile { await device.server.failProfile(true) }
        await device.restart()
        if opened, loss != .beforeTheProfile { _ = device.app.thread() }
        await device.server.close(general)
        switch loss {
        case .event: await device.app.realtime.handle(removal(general))
        case .leave: device.app.directory.leftChannel(general)
        case .asked: await device.app.directory.load(workspace: "team")
        case .beforeTheProfile:
            await device.app.realtime.handle(removal(general))
            await device.server.failProfile(false)
            await device.app.session.refreshProfile()
        }
        #expect(await until { self.files(device) == ["elsewhere"] })
        #expect(device.app.replies().isEmpty)
        #expect(shown(device, World.random) == ["elsewhere failed"])
        await device.server.open(general)
        await device.restart()
        #expect(device.app.replies().isEmpty)
        #expect(await device.server.replyPosts.count { $0.key == id } == 1)
    }

    /// Its record could not be read when the channel was removed, and can after the next sign-in, on the same
    /// screens: the server is asked once more.
    @Test func aReplyReadAfterTheRemovalIsAskedAbout() async throws {
        let device = await Device.started()
        _ = try await failed("mine", on: device)
        device.startFaults.hide = true
        await device.restart()
        #expect(device.app.replies().isEmpty)
        await device.server.close(general)
        await device.app.realtime.handle(removal(general))
        device.app.storage.faults.withLock { $0 = .init() }
        await device.app.endSession(forced: true)
        await device.app.signIn("ada")
        #expect(await until { device.files.isEmpty && device.app.replies().isEmpty })
    }

    /// The device neither deletes nor marks: the notes hold them, and the next start erases them.
    @Test func aRemovalTheDeviceRefusesHolds() async throws {
        let device = await Device.started()
        _ = try await interrupted("mine", on: device)
        await device.server.failLists(true)
        await device.restart()
        device.app.storage.faults.withLock { ($0.delete, $0.revoke) = (true, true) }
        await device.app.realtime.handle(removal(general))
        #expect(device.files.map(\.failed) == [true])
        #expect(try device.app.storage.files.loadLeaveNotes()?.owed?.count == 1)
        await device.server.failLists(false)
        await device.restart()
        await quiet(rounds: 10)
        #expect(device.files.isEmpty && device.app.replies().isEmpty)
        #expect(await posts(device).isEmpty)
    }

    /// Nor could the notes be written: with the access back, the reply is in sight and goes only by its own Retry.
    @Test func aRemovedReplyIsNotTakenAlong() async throws {
        let device = await Device.started()
        let id = try await failed("removed", on: device)
        device.app.storage.faults.withLock { ($0.delete, $0.revoke, $0.notes) = (true, true, true) }
        await device.app.realtime.handle(removal(general))
        // Told as lost it would not be in sight (UL-1105).
        device.forgetTold()
        await device.restart()
        #expect(shown(device) == ["removed failed"])
        _ = device.app.reply("new")
        #expect(await until { await self.stored(device).contains("new") })
        await quiet(rounds: 10)
        #expect(await device.server.replyPosts.count { $0.key == id } == 1)
        #expect(await until { self.shown(device) == ["removed failed"] })
    }

    /// The app ends during a leave: what was unsent then is not sent by itself, and goes with the loss.
    @Test(arguments: [false, true]) func aLeaveWithALostAnswerHoldsItsReplies(left: Bool) async throws {
        let device = await Device.started()
        await device.server.hold()
        let id = try #require(device.app.reply("mine").id)
        device.app.session.outbox?.leaveBegan(general)
        #expect(try device.app.storage.files.loadLeaveNotes()?.channels == [general: [id]])
        device.app.life.end()
        await device.server.release()
        let before = await posts(device).count
        if left { await device.server.close(general) }
        await device.restart()
        if left {
            #expect(await until { device.files.isEmpty && device.app.replies().isEmpty })
        } else {
            await quiet(rounds: 10)
            #expect(shown(device) == ["mine failed"])
        }
        #expect(await posts(device).count == before)
    }

    /// The leave did not happen, as a later list says. One other record cannot be read, so notes of messages
    /// that this run does not know would stay.
    @Test func aLeaveThatDidNotHappenHoldsNothing() async throws {
        let device = await Device.started()
        try Data(#"{"version":99}"#.utf8).write(to: device.directory.appending(path: "later.json"))
        await device.restart()
        await device.server.hold()
        let id = try #require(device.app.reply("mine").id)
        device.app.session.outbox?.leaveBegan(general)
        #expect(try device.app.storage.files.loadLeaveNotes()?.channels == [general: [id]])
        device.app.session.outbox?.leaveEnded(general, readableAt: nil)
        await device.app.directory.load(workspace: "team")
        #expect(try device.app.storage.files.loadLeaveNotes()?.channels.isEmpty != false)
        device.app.life.end()
        await device.server.release()
        await device.restart()
        #expect(await until { device.app.replies().isEmpty })
        #expect(await stored(device) == ["mine"])
    }

    /// Held for a note, and the device could not store that at the start: it is neither lost nor sent.
    @Test func aNotedReplyThatCouldNotBeStoredStays() async throws {
        let device = await Device.started()
        await device.server.hold()
        _ = device.app.reply("mine")
        device.app.session.outbox?.leaveBegan(general)
        device.app.life.end()
        await device.server.release()
        let before = await posts(device).count
        device.startFaults.save = true
        await device.server.failLists(true)
        await device.restart()
        #expect(shown(device) == ["mine failed"])
        #expect(device.files.map(\.failed) == [false])
        device.app.storage.faults.withLock { $0 = .init() }
        device.app.session.outbox?.retryNotes()
        #expect(device.files.map(\.failed) == [true])
        #expect(shown(device) == ["mine failed"])
        #expect(await posts(device).count == before)
    }

    /// The notes could not be read at the start; read later, they say that a removal has taken the reply.
    @Test(arguments: [false, true]) func aReplyOwedItsDeletionGoesOnceTheNotesAreRead(retried: Bool) async throws {
        let device = await Device.started()
        let id = try await failed("mine", on: device)
        let notes = StoredLeaveNotes(signIn: "first", accountId: World.ada, channels: [:], owed: [id])
        await device.server.failLists(true)
        try device.app.storage.files.saveLeaveNotes(notes)
        let file = device.directory.appending(path: "leaves.notes")
        let readable = try Data(contentsOf: file)
        try Data("{".utf8).write(to: file)
        // One more that cannot be read now: the notes are not given up.
        try Data(#"{"version":99}"#.utf8).write(to: device.directory.appending(path: "later.json"))
        await device.restart()
        #expect(shown(device) == ["mine failed"])
        if retried {
            await device.server.failReplies([.offline])
            device.app.directory.retry(id, of: device.app.feed(), thread: device.app.thread())
            #expect(await until { await self.posts(device).count == 2 && self.shown(device) == ["mine failed"] })
        }
        try readable.write(to: file)
        device.app.session.outbox?.retryNotes()
        #expect(shown(device) == (retried ? ["mine failed"] : []))
        #expect(files(device) == (retried ? ["mine"] : []))
    }

    // MARK: the session ends by itself

    @Test(arguments: [false, true]) func theSamePersonFindsThemNotSent(refused: Bool) async throws {
        let device = await Device.started()
        let id: String
        if refused {
            await device.server.failReplies([.refused])
            id = try #require(device.app.reply("mine").id)
            #expect(await until { self.shown(device) == ["mine failed"] })
        } else {
            await device.server.failReplies([.offline])
            await device.server.hold()
            id = try #require(device.app.reply("mine").id)
        }
        await device.app.forceOut()
        await device.server.release()
        await quiet(rounds: 10)
        let before = await posts(device).count
        #expect(files(device) == ["mine"])
        await enter("ada", on: device)
        await quiet(rounds: 10)
        #expect(shown(device) == ["mine failed"])
        #expect(await posts(device).count == before)
        let record = try #require(device.files.first)
        #expect(record.signIn == device.app.tokens.session?.key && record.keptSince != nil && record.endedAt == nil)
        #expect(record.refused == (refused ? true : nil) && record.rootId == root)
        // Its failure may not have been taken.
        await device.server.heal()
        device.app.directory.retry(id, of: device.app.feed(), thread: device.app.thread())
        #expect(await until { device.files.isEmpty })
        #expect(await device.server.replies.map(\.key) == [id])
    }

    @Test func anotherPersonNeverSeesThem() async throws {
        let device = await Device.started()
        let id = try await failed("Ada's", on: device)
        await device.app.forceOut()
        await enter("grace", on: device)
        #expect(device.app.thread().unsent.isEmpty && device.app.thread().draft.isEmpty)
        #expect(device.app.directory.unsent(in: general).isEmpty)
        _ = try await failed("Grace's", on: device)
        await device.app.signOut()
        #expect(files(device) == ["Ada's"])
        await enter("ada", on: device)
        #expect(shown(device) == ["Ada's failed"])
        #expect(await device.server.replyPosts.filter { $0.key == id }.map(\.author) == [World.ada])
    }

    @Test(arguments: [29, 31]) func keptForThirtyDays(days: Int) async throws {
        let device = await Device.started()
        _ = try await failed("mine", on: device)
        await device.app.forceOut()
        var record = try #require(device.files.first)
        record.endedAt = Date.now.addingTimeInterval(-Double(days) * 24 * 60 * 60)
        try device.app.storage.save(record)
        await enter("ada", on: device)
        #expect(shown(device) == (days < 30 ? ["mine failed"] : []))
        #expect(files(device) == (days < 30 ? ["mine"] : []))
    }

    /// Another end of the session does not start its days over, and a clock set back does not make them longer.
    @Test(arguments: [(-20, -20), (365, 0)]) func theDaysCountFromTheFirstEnd(first: Int, counted: Int) async throws {
        let began = Date.now
        let device = await Device.started()
        _ = try await failed("mine", on: device)
        var record = device.files[0]
        record.keptSince = Date.now.addingTimeInterval(Double(first) * 24 * 60 * 60)
        try device.app.storage.save(record)
        if first < 0 {
            await device.app.forceOut()
            await enter("ada", on: device)
        } else { await device.restart() }
        let keptSince = try #require(device.files.first?.keptSince)
        // However long the test took.
        #expect((began...Date.now).contains(keptSince.addingTimeInterval(-Double(counted) * 24 * 60 * 60)))
    }

    /// Signed out of, then a start that cannot read who signed out: the record stays of
    /// that sign-in, so the next start erases it, unless the reader has sent it again.
    @Test(arguments: [false, true]) func aStartWithoutTheMarksKeepsWhoseItIs(retried: Bool) async throws {
        let device = await Device.started()
        let id = try await failed("mine", on: device)
        await device.app.forceOut()
        // Its file could not be read at the sign-out, so only the sign-in is named.
        try device.app.storage.files.saveRevoked(
            RevokedMessages(signIn: "first", clientMsgIds: [], signedOut: ["first"], signIns: ["first": World.ada]))
        device.app.storage.faults.withLock { $0.hideMarks = true }
        await enter("ada", on: device)
        #expect(shown(device) == ["mine failed"])
        #expect(device.files.map(\.signIn) == ["first"])
        if retried {
            await device.server.failReplies([.offline])
            device.app.directory.retry(id, of: device.app.feed(), thread: device.app.thread())
            #expect(await until { await self.posts(device).count == 2 && self.shown(device) == ["mine failed"] })
        }
        await device.restart()
        #expect(shown(device) == (retried ? ["mine failed"] : []))
    }

    /// The clock was set back between the two.
    @Test func theOrderDoesNotHangOnTheClock() async throws {
        let device = await Device.started()
        _ = try await failed("one", on: device)
        let old = device.files[0]
        var moved = StoredMessage(
            clientMsgId: old.clientMsgId, channelId: old.channelId, authorId: old.authorId, signIn: old.signIn,
            body: old.body, createdAt: Date.now.addingTimeInterval(3600), failed: true
        ).asReply(to: root)
        moved.drafts = old.drafts
        try device.app.storage.save(moved)
        await device.restart()
        await device.server.failReplies([.offline])
        _ = device.app.reply("two")
        #expect(await until { self.shown(device) == ["one failed", "two failed"] })
        await device.restart()
        #expect(shown(device) == ["one failed", "two failed"])
    }

    /// Nobody can see it in a channel that is lost: the server is asked while no list can say so.
    @Test func anOldReplyIsAskedAboutWithoutLists() async throws {
        let device = await Device.started()
        _ = try await failed("mine", on: device)
        var record = device.files[0]
        record.keptSince = Date.now.addingTimeInterval(-31 * 24 * 60 * 60)
        try device.app.storage.save(record)
        await device.server.failLists(true)
        await device.server.close(general)
        await device.restart()
        #expect(await until { device.files.isEmpty && device.app.replies().isEmpty })
    }

    /// The request was on its way when the server ended the session.
    @Test(arguments: [false, true]) func aLateAnswerAfterTheSessionEndedDropsTheRecord(back: Bool) async throws {
        let device = await Device.started()
        await device.server.hold()
        _ = device.app.reply("mine")
        #expect(await until { await device.server.isHolding })
        await device.app.forceOut()
        #expect(files(device) == ["mine"])
        if back {
            await enter("ada", on: device)
            #expect(shown(device) == ["mine failed"])
        }
        await device.server.release()
        #expect(await until { device.files.isEmpty && device.app.replies().isEmpty })
        #expect(await posts(device) == ["mine"])
    }

    /// The answer that says "not stored" of a reply that is erased writes nothing.
    @Test func aLateFailureBringsNothingBack() async throws {
        let device = await Device.started()
        let gate = await device.server.gate("/replies")
        await device.server.failReplies([.unavailable])
        let composer = device.app.thread()
        composer.draft = "mine"
        _ = device.app.directory.sendReply(of: composer, in: device.app.feed())
        await gate.arrived.untilRaised()
        await device.app.realtime.handle(removal(general))
        #expect(device.files.isEmpty)
        await gate.release.raise()
        await quiet(rounds: 10)
        #expect(device.files.isEmpty && composer.unsent.isEmpty)
    }
}
