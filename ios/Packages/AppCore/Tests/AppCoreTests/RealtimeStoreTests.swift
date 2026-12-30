import Foundation
import Testing

@testable import AppCore

private let channel = "0190f5c4-0000-7000-8000-0000000000c1"
private let ada = "00000000-0000-4000-8000-000000000001"
private let grace = "00000000-0000-4000-8000-000000000002"
private let messagesPath = "/api/channels/\(channel)/messages"
private let pinsPath = "/api/channels/\(channel)/pins"

private func wireMessage(seq: Int, body: String = "hi", author: String = grace, deleted: Bool = false, edited: Bool = false) -> String {
    let id = String(format: "0190f5c4-0000-7000-9000-%012d", seq)
    let key = String(format: "0190f5c4-0000-7000-8000-%012d", seq)
    let deletedAt = deleted ? #""2026-12-10T10:05:00.000Z""# : "null"
    let editedAt = edited ? #""2026-12-10T10:04:00.000Z""# : "null"
    return #"{"id":"\#(id)","seq":"\#(seq)","channelId":"\#(channel)","authorId":"\#(author)","clientMsgId":"\#(key)","body":"\#(body)","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":\#(editedAt),"deletedAt":\#(deletedAt),"deletedByModerator":false}"#
}

private func page(_ seqs: ClosedRange<Int>, hasMore: Bool) -> String {
    #"{"messages":[\#(seqs.map { wireMessage(seq: $0) }.joined(separator: ","))],"hasMore":\#(hasMore)}"#
}

private func pinMessageID(_ seq: Int) -> String {
    String(format: "0190f5c4-0000-7000-9000-%012d", seq)
}

private func wirePin(seq: Int) -> String {
    #"{"channelId":"\#(channel)","messageId":"\#(pinMessageID(seq))","pinnedById":"\#(ada)","pinnedAt":"2026-12-10T10:10:00.000Z","message":\#(wireMessage(seq: seq))}"#
}

private func pinList(_ seqs: [Int]) -> String {
    #"{"pins":[\#(seqs.map { wirePin(seq: $0) }.joined(separator: ","))]}"#
}

private typealias Counter = CallCounter

/// What the server's newest page is now; a test changes it to "post" or "edit" meanwhile.
private actor Latest {
    var page: String
    init(_ page: String) { self.page = page }
    func set(_ page: String) { self.page = page }
}

/// The workspace "team" with no projects or conversations, and a channel whose newest page is
/// [latest] (1...10 unless given); `afterSeq` answers what was "posted" since.
private func server(
    latest: Latest = Latest(page(1...10, hasMore: false)),
    pins: Latest = Latest(pinList([])),
    after: @escaping @Sendable (String) -> (Int, String) = { _ in (200, #"{"messages":[],"hasMore":false}"#) }
) -> ScriptedTransport {
    ScriptedTransport { path, _, _ in
        if path.hasPrefix(messagesPath + "?afterSeq=") { return after(path) }
        switch path {
        case messagesPath: return (200, await latest.page)
        case pinsPath: return (200, await pins.page)
        case "/api/workspaces/team/projects", "/api/workspaces/team/direct-messages", "/api/workspaces/team/group-conversations":
            return (200, "[]")
        default: return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
    }
}

@MainActor
private func openChannel(_ transport: ScriptedTransport) async -> (RealtimeStore, ChannelDirectory, MessageFeed) {
    let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
    let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
    await directory.load(workspace: "team")
    let feed = directory.feed(for: channel, authorID: ada)!
    await feed.loadLatest()
    let store = RealtimeStore(
        apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
        token: { "a1" }, refreshToken: {})
    return (store, directory, feed)
}

private func event(_ name: String, _ argument: String) -> SocketEvent {
    SocketEvent(payload: #"["\#(name)",\#(argument)]"#)!
}

private func withAttachments(_ message: String, _ attachments: String) -> String {
    var copy = message
    copy.removeLast()
    return copy + #", "attachments": ["# + attachments + "]}"
}

private func pendingImage(fileId: String, name: String = "photo.png") -> String {
    #"{"fileId":"\#(fileId)","name":"\#(name)","mime":"image/png","size":1200,"status":"PENDING","width":null,"height":null}"#
}

/// The same server, but with [channel] listed and unread up to 9 of 10.
private func serverWithUnreadChannel() -> ScriptedTransport {
    let base = server()
    return ScriptedTransport { path, authorization, body in
        switch path {
        case "/api/workspaces/team/projects":
            return (200, #"[{"id":"0190f5c4-0000-7000-8000-0000000000a1","name":"Backend","key":"BE","description":"","canCreateChannel":true}]"#)
        case "/api/workspaces/team/projects/BE/channels":
            return (200, #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"9","unreadCount":1,"mentionCount":0}]"#)
        case "/api/workspaces/team/direct-messages", "/api/workspaces/team/group-conversations":
            return (200, "[]")
        default:
            return await base.answer(path, authorization, body)
        }
    }
}

/// A viewer check that lasts until the test lets it go, and is not answered then.
@MainActor
private final class SlowViewer: TestAccount {
    private let (asked, release, cancelled): (Counter, Flag, Flag)

    init(checks: Counter, release: Flag, cancelled: Flag) {
        (asked, self.release, self.cancelled) = (checks, release, cancelled)
    }

    override func checkViewer() async -> Bool {
        _ = asked.next()
        await release.untilRaised()
        if Task.isCancelled { await cancelled.raise() }
        return false
    }
}

@MainActor
struct RealtimeStoreTests {

    @Test func aReconnectResumesFailedAttachments() async {
        let transport = server()
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let account = TestAccount()
        let retries = account.retries
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            account: account,
            token: { "a1" }, refreshToken: {})

        await store.connect()

        #expect(retries.value == 1)
    }
    @Test func aNewMessageJoinsTheOpenFeed() async {
        let (store, _, feed) = await openChannel(server())
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 11, body: "live"))}"#))
        #expect(feed.messages.last?.seq == 11)
        #expect(feed.messages.last?.body == "live")
        // The same event again (the sender's other socket, a retry): no duplicate.
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 11, body: "live"))}"#))
        #expect(feed.messages.count == 11)
    }

    @Test func eventsTheAppDoesNotShowYetAreIgnored() async {
        let (store, _, feed) = await openChannel(server())
        // Server events that are not handled here (typing: `arrived`), and an
        // argument of an unexpected shape: the feed stays as it was.
        await store.handle(event("typing", #"{"channelId":"\#(channel)","userId":"\#(grace)"}"#))
        await store.handle(event("pin:added", #"{"channelId":"\#(channel)","messageId":"x"}"#))
        await store.handle(event("presence:changed", #"[1,2,3]"#))
        await store.handle(event("thread:reply:new", "null"))
        await store.handle(event("message:new", #""not a message""#))
        #expect(feed.messages.count == 10)
        #expect(feed.messages.last?.seq == 10)
    }


    @Test func pinEventsPatchTheLoadedListAndRefetchIt() async {
        let pinsDocument = Latest(pinList([]))
        let transport = server(pins: pinsDocument)
        let (store, _, feed) = await openChannel(transport)
        await feed.pins.load()
        #expect(await transport.count(pinsPath) == 1)

        await pinsDocument.set(pinList([5]))
        await store.handle(event("pin:added", #"{"pin":\#(wirePin(seq: 5))}"#))
        #expect(feed.pins.pins?.map(\.messageID) == [pinMessageID(5)])
        #expect(await eventually { await transport.count(pinsPath) == 2 })

        await pinsDocument.set(pinList([]))
        await store.handle(event("pin:removed", #"{"channelId":"\#(channel)","messageId":"\#(pinMessageID(5))"}"#))
        #expect(feed.pins.pins == [])
        #expect(await eventually { await transport.count(pinsPath) == 3 })
    }

    @Test func messageEventsPatchAndRemovePinnedCopies() async {
        let pinsDocument = Latest(pinList([5]))
        let transport = server(pins: pinsDocument)
        let (store, _, feed) = await openChannel(transport)
        await feed.pins.load()
        let reads = await transport.count(pinsPath)
        let edited = wireMessage(seq: 5, body: "fixed", edited: true).replacingOccurrences(of: #""version":1"#, with: #""version":2"#)

        await store.handle(event("message:updated", #"{"message":\#(edited)}"#))
        #expect(feed.pins.pins?.first?.message.body == "fixed")
        #expect(await transport.count(pinsPath) == reads)

        await pinsDocument.set(pinList([]))
        let deleted = wireMessage(seq: 5, body: "", deleted: true).replacingOccurrences(of: #""version":1"#, with: #""version":2"#)
        await store.handle(event("message:deleted", #"{"message":\#(deleted)}"#))
        #expect(feed.pins.pins == [])
        #expect(await eventually { await transport.count(pinsPath) == reads + 1 })
    }

    @Test func pinEventsForOtherChannelsAreIgnored() async {
        let transport = server()
        let (store, _, feed) = await openChannel(transport)
        await feed.pins.load()
        let reads = await transport.count(pinsPath)
        let other = "0190f5c4-0000-7000-8000-0000000000c2"
        let foreign = wirePin(seq: 5).replacingOccurrences(of: channel, with: other)

        await store.handle(event("pin:added", #"{"pin":\#(foreign)}"#))
        await store.handle(event("pin:removed", #"{"channelId":"\#(other)","messageId":"\#(pinMessageID(5))"}"#))

        #expect(feed.pins.pins == [])
        #expect(await transport.count(pinsPath) == reads)
    }

    @Test func everyConnectRefetchesTheOpenChannelsPins() async {
        let pinsDocument = Latest(pinList([]))
        let transport = server(pins: pinsDocument)
        let (store, _, feed) = await openChannel(transport)
        await feed.pins.load()
        #expect(await transport.count(pinsPath) == 1)

        await pinsDocument.set(pinList([5]))
        await store.connect()

        #expect(await eventually { await transport.count(pinsPath) == 2 })
        #expect(await eventually { await feed.pins.pins?.map(\.messageID) == [pinMessageID(5)] })
    }

    @Test func editsAndDeletionsReplaceInPlace() async {
        let (store, _, feed) = await openChannel(server())
        await store.handle(event("message:updated", #"{"message":\#(wireMessage(seq: 5, body: "fixed", edited: true))}"#))
        #expect(feed.messages[4].body == "fixed")
        #expect(feed.messages[4].editedAt != nil)
        await store.handle(event("message:deleted", #"{"message":\#(wireMessage(seq: 6, body: "", deleted: true))}"#))
        #expect(feed.messages[5].deletedAt != nil)
        #expect(feed.messages.count == 10)
        // An edit of a message not loaded is left to its page.
        await store.handle(event("message:updated", #"{"message":\#(wireMessage(seq: 99, body: "x"))}"#))
        #expect(feed.messages.count == 10)
    }


    @Test func aMentionRaisesTheBadgeAndTheReloadedServerCountWins() async {
        let raised = Flag()
        let base = serverWithUnreadChannel()
        let transport = ScriptedTransport { path, authorization, body in
            if path == "/api/workspaces/team/projects/BE/channels", await raised.raised > 0 {
                return (200, #"[{"id":"\#(channel)","name":"general","description":"","type":"PUBLIC","archivedAt":null,"lastReadSeq":"9","unreadCount":1,"mentionCount":1}]"#)
            }
            return await base.answer(path, authorization, body)
        }
        let (store, directory, _) = await openChannel(transport)
        await raised.raise()
        await store.handle(event("mention:new", #"{"channelId":"\#(channel)","messageId":"m1","seq":"10","authorId":"\#(grace)","kind":"user"}"#))
        #expect(directory.unread(for: channel)?.mentionCount == 1)
        #expect(directory.projects[0].channels[0].mentionCount == 1)
        #expect(await transport.count("/api/workspaces/team/projects/BE/channels") == 2)
    }

    @Test func editsAndDeletionsReloadTheListsSoARemovedMentionDropsOff() async {
        let transport = serverWithUnreadChannel()
        let (store, _, _) = await openChannel(transport)
        #expect(await transport.count("/api/workspaces/team/projects/BE/channels") == 1)
        await store.handle(event("message:updated", #"{"message":\#(wireMessage(seq: 5, body: "fixed", edited: true))}"#))
        #expect(await transport.count("/api/workspaces/team/projects/BE/channels") == 2)
        await store.handle(event("message:deleted", #"{"message":\#(wireMessage(seq: 6, body: "", deleted: true))}"#))
        #expect(await transport.count("/api/workspaces/team/projects/BE/channels") == 3)
    }

    @Test func aMessagePastAGapFetchesWhatWasMissed() async {
        let transport = server { path in
            path.hasSuffix("afterSeq=10") ? (200, page(11...14, hasMore: false)) : (200, #"{"messages":[],"hasMore":false}"#)
        }
        let (store, _, feed) = await openChannel(transport)
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 14))}"#))
        #expect(feed.messages.compactMap(\.seq) == Array(1...14).map { Int64($0) })
    }

    @Test func everyConnectCatchesUpTheOpenFeeds() async {
        let transport = server { _ in (200, page(11...12, hasMore: false)) }
        let (store, _, feed) = await openChannel(transport)
        await store.connect()
        #expect(feed.messages.last?.seq == 12)
        #expect(store.state == .connected)
        #expect(await transport.count("/api/workspaces/team/projects") == 2)
    }

    @Test func tooFarBehindLoadsTheNewestPage() async {
        let latest = Latest(page(1...10, hasMore: false))
        let transport = server(latest: latest) { _ in (200, page(11...60, hasMore: true)) }
        let (store, _, feed) = await openChannel(transport)
        await latest.set(page(101...150, hasMore: true))
        await store.connect()
        // `hasMore` after `afterSeq`: the newest page replaces the feed, with older ones to load.
        #expect(feed.messages.compactMap(\.seq) == Array(101...150).map { Int64($0) })
        #expect(feed.hasOlder)
        #expect(store.state == .connected)
    }

    @Test func editsAndDeletionsWhileOfflineShowAfterTheReconnect() async {
        let latest = Latest(page(1...10, hasMore: false))
        let (store, _, feed) = await openChannel(server(latest: latest))
        let edited = wireMessage(seq: 5, body: "fixed", edited: true).replacingOccurrences(of: #""version":1"#, with: #""version":2"#)
        let deleted = wireMessage(seq: 6, body: "", deleted: true).replacingOccurrences(of: #""version":1"#, with: #""version":2"#)
        let others = (1...10).filter { $0 != 5 && $0 != 6 }.map { wireMessage(seq: $0) }
        let messages = (others[..<4] + [edited, deleted] + others[4...]).joined(separator: ",")
        await latest.set(#"{"messages":[\#(messages)],"hasMore":false}"#)
        // Nothing was posted (`afterSeq` is empty), but the newest page shows the edit and the deletion.
        await store.connect()
        #expect(feed.messages[4].body == "fixed")
        #expect(feed.messages[4].version == 2)
        #expect(feed.messages[5].deletedAt != nil)
        #expect(feed.messages.count == 10)
    }

    @Test func aMessageInAnEmptyChannelPastAGapCatchesUpFromTheStart() async {
        let latest = Latest(#"{"messages":[],"hasMore":false}"#)
        let transport = server(latest: latest) { path in
            path.hasSuffix("afterSeq=0") ? (200, page(1...3, hasMore: false)) : (200, #"{"messages":[],"hasMore":false}"#)
        }
        let (store, _, feed) = await openChannel(transport)
        #expect(feed.messages.isEmpty)
        // Messages 1 and 2 came while the page was on its way: 3 must not stand alone.
        await latest.set(page(1...3, hasMore: false))
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 3))}"#))
        #expect(feed.messages.compactMap(\.seq) == [1, 2, 3])
        #expect(await transport.count(messagesPath + "?afterSeq=0") == 1)
    }

    @Test func aResetStoreIgnoresTheOldSocket() async {
        let (store, _, feed) = await openChannel(server())
        let old = store.socketHooks()
        await store.reset()
        await old.event(event("message:new", #"{"message":\#(wireMessage(seq: 11, body: "late"))}"#))
        await old.status(.reconnecting)
        #expect(feed.messages.count == 10)
        #expect(store.state == .connecting)
        // A socket made after the reset is heard.
        await store.socketHooks().status(.reconnecting)
        #expect(store.state == .reconnecting)
    }

    @Test func stopThenStartConnectsAndCatchesUpAgain() async {
        let transport = server()
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        await feed.loadLatest()
        let connector = FakeConnector([acceptingSocket(), acceptingSocket()])
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: connector,
            clock: TestSocketClock.neverSilent, token: { "a1" }, refreshToken: {})
        #expect(store.state == .connecting)
        await store.start()
        #expect(await eventually { await store.state == .connected })
        await store.stop()
        // In the background: about to connect again, not "waiting for network".
        #expect(store.state == .connecting)
        await store.start()
        #expect(await eventually { await store.state == .connected })
        #expect(await connector.connects == 2)
        #expect(await transport.count(messagesPath + "?afterSeq=10") == 2)
        await store.stop()
    }

    @Test func aStaleCopyNeverUndoesALiveEdit() async {
        let (store, _, feed) = await openChannel(server())
        let edited = wireMessage(seq: 5, body: "fixed", edited: true).replacingOccurrences(of: #""version":1"#, with: #""version":2"#)
        await store.handle(event("message:updated", #"{"message":\#(edited)}"#))
        // The newest page, taken before the edit, comes back with version 1.
        await feed.loadLatest()
        #expect(feed.messages[4].body == "fixed")
    }

    @Test func aMessageDuringTheFirstLoadIsCaughtUp() async {
        let transport = server { _ in (200, page(11...11, hasMore: false)) }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            token: { "a1" }, refreshToken: {})
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 11))}"#))
        await feed.loadLatest()
        #expect(feed.messages.last?.seq == 11)
    }

    @Test func aDeletionDuringTheFirstLoadSurvivesTheOlderPage() async {
        let transport = server()
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            token: { "a1" }, refreshToken: {})
        let deleted = wireMessage(seq: 6, body: "", deleted: true).replacingOccurrences(of: #""version":1"#, with: #""version":2"#)
        // The first page was read before the deletion and arrives after it, with version 1.
        await store.handle(event("message:deleted", #"{"message":\#(deleted)}"#))
        await feed.loadLatest()
        #expect(feed.messages[5].deletedAt != nil)
        #expect(feed.messages.count == 10)
    }

    @Test func aFailedCatchUpIsTriedAgainWhileConnected() async {
        let failures = Counter()
        let transport = server { _ in
            // The first catch-up meets a 503; the retry gets what was posted.
            (failures.next() == 0) ? (503, #"{"code":"unavailable"}"#) : (200, page(11...12, hasMore: false))
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        await feed.loadLatest()
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([acceptingSocket()]),
            clock: TestSocketClock(
                wait: { _ in try await Task.sleep(for: .milliseconds(1)) },
                silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0.5 }),
            token: { "a1" }, refreshToken: {})
        await store.start()
        #expect(await eventually { await feed.messages.last?.seq == 12 })
        #expect(await eventually { await store.state == .connected })
        #expect(failures.value >= 2)
        await store.stop()
    }

    @Test func aDroppedSocketCancelsThePendingCatchUpRetry() async {
        let attempts = Counter()
        let transport = server { _ in
            _ = attempts.next()
            return (503, #"{"code":"unavailable"}"#)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        await feed.loadLatest()
        let sleeps = Counter()
        let pauseOver = Flag()
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([acceptingSocket()]),
            clock: TestSocketClock(
                // Ends only after the drop, however late this test gets its turn.
                wait: { _ in
                    _ = sleeps.next()
                    await pauseOver.untilRaised()
                    try Task.checkCancellation()
                },
                silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0.5 }),
            token: { "a1" }, refreshToken: {})
        await store.start()
        // The catch-up failed and its retry is waiting; then the socket drops.
        #expect(await eventually { sleeps.value == 1 })
        store.apply(.reconnecting)
        await pauseOver.raise()
        await quiet()
        #expect(store.state == .reconnecting)
        #expect(attempts.value == 1)
        await store.stop()
    }

    @Test func unreadCountersFollowReadAndMessageEvents() async {
        let transport = serverWithUnreadChannel()
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            currentUserID: { ada }, token: { "a1" }, refreshToken: {})
        #expect(directory.unread(for: channel) == ChannelUnread(lastReadSeq: 9, unreadCount: 1))

        // Another device read message 10: the counter drops and an older event cannot bring it back.
        await store.handle(event("read:updated", #"{"channelId":"\#(channel)","lastReadSeq":"10","unreadCount":0,"mentionCount":0}"#))
        #expect(directory.unread(for: channel)?.lastReadSeq == 10)
        #expect(directory.unread(for: channel)?.unreadCount == 0)
        await store.handle(event("read:updated", #"{"channelId":"\#(channel)","lastReadSeq":"8","mentionCount":0}"#))
        #expect(directory.unread(for: channel)?.lastReadSeq == 10)

        // Somebody else's message adds exactly one, idempotently.
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 11))}"#))
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 11))}"#))
        #expect(directory.unread(for: channel)?.unreadCount == 1)
        #expect(directory.projects[0].channels[0].unreadCount == 1)

        // The author's own message does not clear foreign 11: it lies between the pointer and the
        // own send, so the server cannot have moved the pointer in the send transaction either.
        let own = wireMessage(seq: 12).replacingOccurrences(of: grace, with: ada)
        await store.handle(event("message:new", #"{"message":\#(own)}"#))
        #expect(directory.unread(for: channel)?.lastReadSeq == 10)
        #expect(directory.unread(for: channel)?.unreadCount == 1)
        #expect(directory.totalUnreadCount == 1)
    }

    @Test func messageEventsWaitForTheUserIdAndFlushInOrder() async {
        let transport = serverWithUnreadChannel()
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        var userID: String?
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            currentUserID: { userID }, token: { "a1" }, refreshToken: {})
        #expect(directory.unread(for: channel) == ChannelUnread(lastReadSeq: 9, unreadCount: 1))

        // The profile refresh has not named the user: whose message it is is unknown, so an own
        // message must not raise the counter by a wrong guess — it waits.
        let own = wireMessage(seq: 11).replacingOccurrences(of: grace, with: ada)
        await store.handle(event("message:new", #"{"message":\#(own)}"#))
        #expect(directory.unread(for: channel) == ChannelUnread(lastReadSeq: 9, unreadCount: 1))

        // Once the user is named, the next event flushes the buffer in order. Position 10 is not
        // known locally, so own 11 cannot prove its interval and stays conservative; foreign 12
        // still adds exactly one. The reload the uncertain own message triggers keeps the server state.
        userID = ada
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 12))}"#))
        #expect(directory.unread(for: channel)?.lastReadSeq == 9)
        #expect(directory.unread(for: channel)?.unreadCount == 2)
    }

    @Test func aRemovedChannelLosesItsFeed() async {
        let (store, directory, _) = await openChannel(server())
        await store.handle(event("channel:removed", #"{"channelIds":["\#(channel)"]}"#))
        #expect(directory.openFeed(channel) == nil)
    }

    @Test func statusesBecomeScreenStates() {
        let tokens = InMemoryTokenStore()
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!,
            directory: ChannelDirectory(client: client(ScriptedTransport { _, _, _ in (200, "[]") }, tokens), clock: ManualClock()),
            connector: FakeConnector([]), token: { nil }, refreshToken: {})
        store.apply(.connecting)
        #expect(store.state == .connecting)
        store.apply(.reconnecting)
        #expect(store.state == .reconnecting)
        store.apply(.offline)
        #expect(store.state == .offline)
        // A connect is followed by its catch-up, which ends in `.connected`.
        store.apply(.connected)
        #expect(store.state == .syncing)
        store.apply(.stopped)
        #expect(store.state == .connecting)
        store.apply(.refused)
        #expect(store.refused)
    }

    @Test func readUpdatedWhileTheChannelFeedIsOpenMovesTheOpenPointer() async {
        let (store, _, feed) = await openChannel(serverWithUnreadChannel())
        #expect(feed.lastReadSeq == 9)

        await store.handle(event("read:updated", #"{"channelId":"\#(channel)","lastReadSeq":"11","unreadCount":0,"mentionCount":0}"#))
        #expect(feed.lastReadSeq == 11)
    }

    @Test func aBufferedMessageIsAppliedWhenTheUserIdBecomesKnown() async {
        final class UserBox: @unchecked Sendable {
            var value: String?
        }
        let box = UserBox()
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(serverWithUnreadChannel(), tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            currentUserID: { box.value }, token: { "a1" }, refreshToken: {})

        await store.start()
        // The author's id is the signed-in user's, but the profile answer has not arrived yet.
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 10, author: ada))}"#))
        #expect(directory.unread(for: channel)?.lastReadSeq == 9)

        // No second socket event: the profile finishes and the buffered own/foreign decision applies.
        box.value = ada
        #expect(await eventually {
            let state = await directory.unread(for: channel)
            return state?.lastReadSeq == 10 && state?.unreadCount == 1
        })
        await store.reset()
    }


    @Test func anUncertainOwnMessageHoldsUpNeitherItselfNorTheNextEvents() async {
        let base = serverWithUnreadChannel()
        let armed = Flag()
        let asked = Flag()
        let release = Flag()
        let transport = ScriptedTransport { path, authorization, body in
            if path == "/api/workspaces/team/projects", await armed.raised > 0 {
                await asked.raise()
                // Longer than the test waits for the next event below, and still bounded.
                for _ in 0..<3 where await release.raised == 0 { _ = await eventually { await release.raised > 0 } }
            }
            return await base.answer(path, authorization, body)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        await feed.loadLatest()
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            currentUserID: { ada }, token: { "a1" }, refreshToken: {})
        await armed.raise()

        // Foreign 10 came with the page, not as an event, so own 11 needs the server's word.
        let own = event("message:new", #"{"message":\#(wireMessage(seq: 11, author: ada))}"#)
        let next = event("message:new", #"{"message":\#(wireMessage(seq: 12))}"#)
        let handling = Task {
            await store.handle(own)
            await store.handle(next)
        }
        #expect(await eventually { await asked.raised > 0 })
        #expect(await eventually { await MainActor.run { feed.messages.last?.seq == 12 } })
        #expect(feed.messages.contains { $0.seq == 11 })
        #expect(await release.raised == 0)
        await release.raise()
        await handling.value
    }

    @Test func aBufferedUncertainOwnMessageReloadsTheServerState() async {
        final class UserBox: @unchecked Sendable {
            var value: String?
        }
        let box = UserBox()
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let transport = serverWithUnreadChannel()
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let channelsPath = "/api/workspaces/team/projects/BE/channels"
        let reads = await transport.count(channelsPath)
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            currentUserID: { box.value }, token: { "a1" }, refreshToken: {})
        await store.start()

        // Positions 10 and 11 are unknown while the profile is still loading, so buffered own 12
        // cannot prove its interval. Once the user is named, the server state is reloaded.
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 12, author: ada))}"#))
        box.value = ada
        #expect(await eventually { await transport.count(channelsPath) > reads })
        await store.reset()
    }

    @Test func aRemovedChannelDropsItsBufferedEvents() async {
        final class UserBox: @unchecked Sendable {
            var value: String?
        }
        let box = UserBox()
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(serverWithUnreadChannel(), tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            currentUserID: { box.value }, token: { "a1" }, refreshToken: {})
        await store.start()

        // The profile has not named the user yet, so this foreign message waits in the buffer.
        // Seq 11 is past what the list's unread state already counts, so applying it would show.
        await store.handle(event("message:new", #"{"message":\#(wireMessage(seq: 11))}"#))
        // The channel goes away before the answer; the list reload brings its state back fresh.
        await store.handle(event("channel:removed", #"{"channelIds":["\#(channel)"]}"#))
        #expect(directory.unread(for: channel) == ChannelUnread(lastReadSeq: 9, unreadCount: 1))

        // The user is named now. The removed channel's event was dropped rather than applied to
        // its reloaded state; the first flush passes twice before the assertion.
        box.value = ada
        try? await Task.sleep(for: .milliseconds(400))
        #expect(directory.unread(for: channel) == ChannelUnread(lastReadSeq: 9, unreadCount: 1))
        await store.reset()
    }


    @Test func malformedAttachmentsDoNotDropTheirMessage() async {
        let (store, _, feed) = await openChannel(server())
        let file = "00000000-0000-4000-8000-000000000204"
        let valid = #"{"fileId":"\#(file)","name":"doc.pdf","mime":"application/pdf","size":12,"status":"READY","width":null,"height":null}"#
        let malformed = #"{"fileId":123,"name":"bad.pdf","mime":"application/pdf","size":-1,"status":"READY"}"#
        let message = withAttachments(wireMessage(seq: 11), [valid, malformed, "42"].joined(separator: ","))

        await store.handle(event("message:new", #"{"message":\#(message)}"#))

        #expect(feed.messages.last?.seq == 11)
        #expect(feed.messages.last?.attachments.map(\.fileId) == [file])
    }

    @Test func attachmentsThatAreNoListDoNotDropTheirMessage() async {
        let (store, _, feed) = await openChannel(server())
        func odd(_ message: String) -> String { message.dropLast() + #", "attachments": {}}"# }

        await store.handle(event("message:new", #"{"message":\#(odd(wireMessage(seq: 11, body: "live")))}"#))
        #expect(feed.messages.last?.body == "live")
        await store.handle(event("message:updated", #"{"message":\#(odd(wireMessage(seq: 5, body: "fixed", edited: true)))}"#))
        #expect(feed.messages.first { $0.seq == 5 }?.body == "fixed")
        await store.handle(event("message:deleted", #"{"message":\#(odd(wireMessage(seq: 6, body: "", deleted: true)))}"#))
        #expect(feed.messages.first { $0.seq == 6 }?.deletedAt != nil)
    }

    /// Message 99 is not in the feed: the newest page replaced its row after a long disconnect.
    @Test func aLiveDeletionClosesTheViewerOfAMessageThatIsNotLoaded() async {
        let api: SessionClient = client(server(), InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
        let directory = ChannelDirectory(client: api, clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        await feed.loadLatest()
        let attachments = AttachmentStore(client: api.current, accountID: ada)
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            messageDeleted: { attachments.messageDeleted($1, in: $0) },
            token: { "a1" }, refreshToken: {})
        func open(in channelID: String) {
            attachments.viewer = AttachmentLightboxSelection(
                channelID: channelID, messageID: pinMessageID(99), seq: 99, images: [], initialFileID: "")
        }
        func deleted(_ seq: Int) -> SocketEvent {
            event("message:deleted", #"{"message":\#(wireMessage(seq: seq, body: "", deleted: true))}"#)
        }
        #expect(!feed.messages.contains { $0.seq == 99 })

        open(in: channel)
        await store.handle(deleted(98))
        #expect(attachments.viewer != nil)
        await store.handle(event("message:updated", #"{"message":\#(wireMessage(seq: 99, body: "fixed", edited: true))}"#))
        #expect(attachments.viewer != nil)
        await store.handle(deleted(99))
        #expect(attachments.viewer == nil)

        open(in: "0190f5c4-0000-7000-8000-0000000000c2")
        await store.handle(deleted(99))
        #expect(attachments.viewer != nil)
    }

    /// Live events wait for `connected()`, so a slow check must not be a part of it.
    @Test func aSlowViewerCheckHoldsUpNothingAndEndsWithTheSignIn() async {
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(server(), tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let checks = Counter()
        let release = Flag()
        let caughtUp = Flag()
        let cancelled = Flag()
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory, connector: FakeConnector([]),
            account: SlowViewer(checks: checks, release: release, cancelled: cancelled),
            token: { "a1" }, refreshToken: {})

        let connected = Task {
            await store.connect()
            await caughtUp.raise()
        }
        #expect(await eventually { await caughtUp.raised == 1 })
        #expect(await eventually { checks.value == 1 })

        await store.reset()
        await release.raise()
        #expect(await eventually { await cancelled.raised == 1 })
        await connected.value
        await quiet(rounds: 5)
        #expect(checks.value == 1)
    }

    @Test func anUnansweredViewerCheckGivesUpAfterAFewTries() async {
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let account = TestAccount(unansweredChecks: .max)
        let checks = account.checks
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!,
            directory: ChannelDirectory(client: client(server(), tokens), clock: ManualClock()), connector: FakeConnector([]),
            clock: TestSocketClock(
                wait: { _ in }, silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0.5 }),
            account: account,
            token: { "a1" }, refreshToken: {})

        await store.connect()

        #expect(await eventually { checks.value == 5 })
        await quiet(rounds: 5)
        #expect(checks.value == 5)
    }

    /// Unanswered, the check is asked again.
    @Test func theOpenViewerIsCheckedAfterEveryReconnectUntilAnswered() async {
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(server(), tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let account = TestAccount(unansweredChecks: 1)
        let checks = account.checks
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([acceptingSocket()]),
            clock: TestSocketClock(
                wait: { _ in }, silence: { _ in try await Task.sleep(for: .seconds(3600)) }, jitter: { 0.5 }),
            account: account,
            token: { "a1" }, refreshToken: {})

        await store.start()

        #expect(await eventually { await store.state == .connected })
        #expect(await eventually { checks.value == 2 })
        await store.stop()
    }

    /// Nothing here waits for real time: the tries go on only as the clock is moved.
    @Test func theStoresRetriesFollowTheGivenClock() async {
        let failures = Counter()
        let transport = server { _ in
            failures.next() < 1
                ? (503, #"{"code":"unavailable"}"#)
                : (200, #"{"messages":[\#(wireMessage(seq: 11)),\#(wireMessage(seq: 12, body: "missed"))],"hasMore":false}"#)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let directory = ChannelDirectory(client: client(transport, tokens), clock: ManualClock())
        await directory.load(workspace: "team")
        let feed = directory.feed(for: channel, authorID: ada)!
        await feed.loadLatest()
        let time = ManualClock()
        let account = TestAccount(unansweredChecks: 1)
        let store = RealtimeStore(
            apiBaseURL: URL(string: "http://localhost:3001")!, directory: directory,
            connector: FakeConnector([acceptingSocket()]), clock: HandMovedSocketClock(time: time), account: account,
            token: { "a1" }, refreshToken: {})
        await store.start()
        // The silence of the socket, the next viewer check and the next catch-up.
        #expect(await eventually { time.waiting == 3 })
        await quiet(rounds: 10)
        #expect(store.state == .syncing)
        #expect(account.checks.value == 1 && failures.value == 1)
        // The first pause is half a second with this jitter.
        time.advance(by: .milliseconds(499))
        // What is due leaves the clock at once.
        #expect(time.waiting == 3)
        await quiet(rounds: 10)
        #expect(account.checks.value == 1 && failures.value == 1)
        time.advance(by: .milliseconds(1))
        #expect(await eventually { await store.state == .connected })
        #expect(await eventually { account.checks.value == 2 })
        #expect(feed.messages.last?.seq == 12)
        await store.stop()
        #expect(await eventually { time.waiting == 0 })
    }

    @Test func malformedFileReadyPayloadsAreIgnored() async {
        let (store, _, feed) = await openChannel(server())
        let file = "00000000-0000-4000-8000-000000000205"
        let message = withAttachments(wireMessage(seq: 11), pendingImage(fileId: file))
        await store.handle(event("message:new", #"{"message":\#(message)}"#))

        await store.handle(event("file:ready", #"{"channelId":"\#(channel)","messageId":"\#(pinMessageID(11))","fileId":"\#(file)","status":"READY","width":0,"height":480}"#))
        #expect(feed.messages.last?.attachments.first?.status == .pending)
        await store.handle(event("file:ready", #"{"channelId":"\#(channel)","messageId":"\#(pinMessageID(11))","fileId":"\#(file)","status":"REJECTED","width":640,"height":480}"#))
        #expect(feed.messages.last?.attachments.first?.status == .pending)
    }

    @Test func fileReadySettlesAPendingImageInTheOpenFeed() async {
        let (store, _, feed) = await openChannel(server())
        let file = "00000000-0000-4000-8000-000000000201"
        let message = withAttachments(wireMessage(seq: 11), pendingImage(fileId: file))
        await store.handle(event("message:new", #"{"message":\#(message)}"#))
        #expect(feed.messages.last?.attachments.first?.status == .pending)
        #expect(feed.messages.last?.attachments.first?.width == nil)

        await store.handle(event("file:ready", #"{"channelId":"\#(channel)","messageId":"\#(pinMessageID(11))","fileId":"\#(file)","status":"READY","width":640,"height":480}"#))

        let attachment = feed.messages.last?.attachments.first
        #expect(attachment?.status == .ready)
        #expect(attachment?.width == 640)
        #expect(attachment?.height == 480)
    }

    @Test func fileReadyBeforeItsMessageIsNotLost() async {
        let (store, _, feed) = await openChannel(server())
        let file = "00000000-0000-4000-8000-000000000202"

        await store.handle(event("file:ready", #"{"channelId":"\#(channel)","messageId":"\#(pinMessageID(11))","fileId":"\#(file)","status":"READY","width":640,"height":480}"#))
        let message = withAttachments(wireMessage(seq: 11), pendingImage(fileId: file))
        await store.handle(event("message:new", #"{"message":\#(message)}"#))

        let attachment = feed.messages.last?.attachments.first
        #expect(attachment?.status == .ready)
        #expect(attachment?.width == 640)
        #expect(attachment?.height == 480)
    }

    @Test func fileReadyRejectionMarksTheImageUnavailable() async {
        let (store, _, feed) = await openChannel(server())
        let file = "00000000-0000-4000-8000-000000000203"
        let message = withAttachments(wireMessage(seq: 11), pendingImage(fileId: file))
        await store.handle(event("message:new", #"{"message":\#(message)}"#))

        await store.handle(event("file:ready", #"{"channelId":"\#(channel)","messageId":"\#(pinMessageID(11))","fileId":"\#(file)","status":"REJECTED"}"#))

        #expect(feed.messages.last?.attachments.first?.status == .rejected)
    }

}
