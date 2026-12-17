import Foundation
import Testing

@testable import AppCore

private let unreadChannel = "0190f5c4-0000-7000-8000-0000000000c1"
private let unreadAda = "00000000-0000-4000-8000-000000000001"
private let unreadGrace = "00000000-0000-4000-8000-000000000002"
private let unreadMessagesPath = "/api/channels/\(unreadChannel)/messages"
private let readPath = "/api/channels/\(unreadChannel)/read"

private func unreadMessage(seq: Int, author: String = unreadGrace) -> String {
    #"{"id":"0190f5c4-0000-7000-9000-\#(String(format: "%012d", seq))","seq":"\#(seq)","channelId":"\#(unreadChannel)","authorId":"\#(author)","clientMsgId":"0190f5c4-0000-7000-8000-\#(String(format: "%012d", seq))","body":"hello","createdAt":"2026-12-10T10:00:00.000Z","version":1,"editedAt":null,"deletedAt":null,"deletedByModerator":false}"#
}

private func unreadPage(_ seqs: ClosedRange<Int>, hasMore: Bool, hasMoreAfter: Bool? = nil) -> String {
    let after = hasMoreAfter.map { #","hasMoreAfter":\#($0)"# } ?? ""
    return #"{"messages":[\#(seqs.map { unreadMessage(seq: $0) }.joined(separator: ","))],"hasMore":\#(hasMore)\#(after)}"#
}

private func readAnswer(_ seq: Int, unread: Int = 0) -> String {
    #"{"channelId":"\#(unreadChannel)","lastReadSeq":"\#(seq)","unreadCount":\#(unread),"mentionCount":0}"#
}

@MainActor
private func unreadFeed(
    _ transport: ScriptedTransport,
    unread: ChannelUnread? = nil,
    readPause: Duration = .milliseconds(20),
    sleep: @escaping @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
    onRead: @escaping @MainActor (ChannelUnread) -> Void = { _ in }
) -> MessageFeed {
    MessageFeed(
        client: client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
        workspaceSlug: "team", channelID: unreadChannel, authorID: unreadAda,
        unread: unread, readPause: readPause, sleep: sleep, onRead: onRead)
}

/// Pauses the feed's marking timers until the test releases them, so their order of completion
/// is exact rather than a wall-clock race. `open` latches: waiters after it return at once.
private actor SleepGate {
    private var continuations: [CheckedContinuation<Void, Never>] = []
    private var opened = false
    var pending: Int { continuations.count }

    func wait() async {
        if opened { return }
        await withCheckedContinuation { continuations.append($0) }
    }

    func releaseFirst() {
        guard !continuations.isEmpty else { return }
        continuations.removeFirst().resume()
    }

    func open() {
        opened = true
        let all = continuations
        continuations = []
        for continuation in all { continuation.resume() }
    }
}

/// Starts closed: requests pass until the test arms it, then they wait on the gate.
private actor Switch {
    private var on = false
    var isOn: Bool { on }
    func turnOn() { on = true }
}

private func unreadServer() -> ScriptedTransport {
    ScriptedTransport { path, _, _ in
        switch path {
        case readPath: return (200, readAnswer(12))
        case unreadMessagesPath: return (200, #"{"messages":[],"hasMore":false}"#)
        case "/api/workspaces/team/channels/\(unreadChannel)/members":
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        default: return (404, #"{"statusCode":404,"message":"Not found"}"#)
        }
    }
}

@MainActor
struct UnreadFeedTests {
    @Test func aVisibleMessageIsMarkedReadOnlyAfterThePause() async {
        let transport = unreadServer()
        let marked = Flag()
        // No #expect in here: the callback fires from the feed's own task, possibly after the
        // test body has finished — recording an issue from there is not safe. The body asserts.
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5),
            onRead: { state in if state.lastReadSeq == 12 { Task { await marked.raise() } } })

        feed.noteVisible(seq: 12)
        #expect(await transport.count(readPath) == 0)
        #expect(await eventually { await transport.count(readPath) == 1 })
        #expect(await eventually { await marked.raised == 1 })
        #expect(feed.lastReadSeq == 12)
        let request = await transport.sent.first { $0.path == readPath }
        #expect(request?.body.contains(#""seq":"12""#) == true)
    }

    @Test func scrollingAwayBeforeThePauseDoesNotMarkItRead() async {
        let transport = unreadServer()
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5))
        feed.noteVisible(seq: 12)
        feed.noteHidden(seq: 12)
        try? await Task.sleep(for: .milliseconds(50))
        #expect(await transport.count(readPath) == 0)
    }

    @Test func theHighestRowLeavingHandsTheMarkingToTheNextOne() async {
        let transport = unreadServer()
        let gate = SleepGate()
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5),
            sleep: { _ in await gate.wait() })
        feed.noteVisible(seq: 11)
        feed.noteVisible(seq: 12)
        #expect(await eventually { await gate.pending == 2 })

        // 11's pause ends while 12 is the highest visible row, so 11's own timer posts nothing.
        // Completing it through the feed itself is exact: no wall-clock scheduling race.
        await feed.completeMarkWait(11)
        #expect(await transport.count(readPath) == 0)

        // 12 leaves before its own pause ends. The duty must pass to the new highest visible
        // row rather than leaving 11 unread forever; the replacement pause is a third sleeper.
        feed.noteHidden(seq: 12)
        #expect(await eventually { await gate.pending == 3 })
        await feed.completeMarkWait(11)
        #expect(await eventually { await transport.count(readPath) == 1 })
        let request = await transport.sent.first { $0.path == readPath }
        #expect(request?.body.contains(#""seq":"11""#) == true)
        await gate.open()
    }

    @Test func timeInTheBackgroundDoesNotCountTowardThePause() async {
        let transport = unreadServer()
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5))
        feed.noteVisible(seq: 12)
        feed.setReadingActive(false)
        try? await Task.sleep(for: .milliseconds(50))
        #expect(await transport.count(readPath) == 0)

        // The row is still on screen when the app returns: its second starts again.
        feed.setReadingActive(true)
        #expect(await eventually { await transport.count(readPath) == 1 })
    }


    @Test func aJumpedWindowDropsTheOlderPageFailureOfTheWindowItReplaced() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("beforeSeq") {
                return (503, #"{"statusCode":503,"message":"Unavailable"}"#)
            }
            if path.hasPrefix(unreadMessagesPath + "?"), path.contains("aroundSeq=41") {
                return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true))
            }
            if path == "/api/workspaces/team/channels/\(unreadChannel)/members" {
                return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
            }
            return (200, unreadPage(151...200, hasMore: true))
        }
        let feed = unreadFeed(transport)
        _ = await feed.loadLatest()
        await feed.loadOlder()
        #expect(feed.olderFailed)

        #expect(await feed.jumpTo(seq: 41))
        #expect(feed.messages.first?.seq == 17)
        #expect(feed.hasOlder)
        #expect(!feed.olderFailed)
    }

    @Test func firstUnreadOpensInAWindowAroundItsSeq() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.hasPrefix(unreadMessagesPath + "?"), path.contains("aroundSeq=41") {
                return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true))
            }
            if path.hasPrefix(unreadMessagesPath + "?afterSeq=66") {
                return (200, unreadPage(67...116, hasMore: false))
            }
            if path == "/api/workspaces/team/channels/\(unreadChannel)/members" {
                return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
            }
            return (200, unreadPage(151...200, hasMore: true))
        }
        let unread = ChannelUnread(lastReadSeq: 40, unreadCount: 100)
        let feed = unreadFeed(transport, unread: unread)

        #expect(MessageFeed.firstUnreadTarget(unread) == 41)
        await feed.beginVisit(unread: unread)
        #expect(feed.firstUnreadSeq == 41)
        #expect(feed.messages.first?.seq == 17)
        #expect(feed.messages.last?.seq == 66)
        #expect(feed.hasOlder)
        #expect(feed.hasNewer)
        let windowRequest = await transport.sent.first { $0.path.contains("aroundSeq=41") }
        #expect(windowRequest?.path.contains("limit=50") == true)

        await feed.loadNewer()
        #expect(feed.messages.last?.seq == 116)
        #expect(!feed.hasNewer)
    }

    @Test func unreadThatFitsTheNewestPageOpensAtTheLatest() async {
        let transport = ScriptedTransport { path, _, _ in
            path == unreadMessagesPath
                ? (200, unreadPage(101...150, hasMore: true))
                : (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let unread = ChannelUnread(lastReadSeq: 100, unreadCount: MessageFeed.livePageSize)
        let feed = unreadFeed(transport, unread: unread)
        #expect(MessageFeed.firstUnreadTarget(unread) == nil)
        await feed.beginVisit(unread: unread)
        #expect(feed.messages.last?.seq == 150)
        #expect(await transport.sent.allSatisfy { !$0.path.contains("aroundSeq=") })
    }

    @Test func liveMessagesWaitBelowAHistoryWindowAndDoNotCountTwice() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=41") { return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let unread = ChannelUnread(lastReadSeq: 40, unreadCount: 100)
        let feed = unreadFeed(transport, unread: unread)
        await feed.beginVisit(unread: unread)

        func arrival(_ seq: Int64) -> FeedMessage {
            FeedMessage(
                id: "id-\(seq)", clientMsgId: "key-\(seq)", seq: seq, authorId: unreadGrace, body: "live",
                createdAt: .now, version: 1)
        }
        #expect(await feed.receive(arrival(70)))
        #expect(feed.newBelowCount == 4) // 67, 68, 69 and 70 wait below the window.
        #expect(await feed.receive(arrival(69)))
        #expect(feed.newBelowCount == 4)
        #expect(feed.messages.last?.seq == 66)
    }

    @Test func jumpToSeqUsesTheSameWindowMechanism() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=25") { return (200, unreadPage(1...50, hasMore: false, hasMoreAfter: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport)
        let token = feed.jumpToken
        #expect(await feed.jumpTo(seq: 25))
        #expect(feed.jumpSeq == 25)
        #expect(feed.jumpToken == token + 1)
        #expect(feed.messages.contains { $0.seq == 25 })
    }

    @Test func anOwnSendFromAWindowReturnsToTheLiveEnd() async throws {
        let transport = ScriptedTransport { path, _, body in
            if path == unreadMessagesPath, !body.isEmpty {
                return (201, unreadMessage(seq: 120, author: unreadAda))
            }
            if path.contains("aroundSeq=41") { return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true)) }
            if path == unreadMessagesPath { return (200, unreadPage(71...120, hasMore: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 40, unreadCount: 100))
        await feed.beginVisit(unread: ChannelUnread(lastReadSeq: 40, unreadCount: 100))
        #expect(feed.hasNewer)

        let key = try #require(feed.enqueue("back live"))
        await feed.deliver(key)
        #expect(!feed.hasNewer)
        #expect(feed.newBelowCount == 0)
        #expect(feed.messages.last?.seq == 120)
        #expect(feed.outbox.isEmpty)
    }

    @Test func visibleRowsRetryAFailedReadAsAfterReconnect() async {
        let attempts = Flag()
        let transport = ScriptedTransport { path, _, _ in
            if path == readPath {
                await attempts.raise()
                return await attempts.raised == 1
                    ? (503, #"{"statusCode":503,"message":"Unavailable"}"#)
                    : (200, readAnswer(12))
            }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5), readPause: .milliseconds(5))
        feed.noteVisible(seq: 12)
        #expect(await eventually { await transport.count(readPath) == 1 })
        #expect(feed.lastReadSeq == 10)

        // The reconnect catch-up calls this for rows that stayed visible.
        feed.retryVisibleReads()
        #expect(await eventually { await transport.count(readPath) == 2 })
        #expect(await eventually { await MainActor.run { feed.lastReadSeq == 12 } })
    }


    /// A window-window race: the stale answer of the first jump must not switch off the second
    /// jump's arrival capture while that request is still on its way (UL-763).
    @Test func aStaleWindowAnswerKeepsTheNewerWindowLoadCapturing() async {
        let gateA = SleepGate()
        let gateB = SleepGate()
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=30") {
                await gateA.wait()
                return (200, unreadPage(6...55, hasMore: true, hasMoreAfter: true))
            }
            if path.contains("aroundSeq=40") {
                await gateB.wait()
                return (200, unreadPage(16...65, hasMore: true, hasMoreAfter: true))
            }
            if path == unreadMessagesPath { return (200, unreadPage(151...200, hasMore: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport)
        await feed.beginVisit(unread: nil)
        #expect(feed.messages.last?.seq == 200)

        let first = Task { await feed.jumpTo(seq: 30) }
        #expect(await eventually { await transport.sent.contains { $0.path.contains("aroundSeq=30") } })
        let second = Task { await feed.jumpTo(seq: 40) }
        #expect(await eventually { await transport.sent.contains { $0.path.contains("aroundSeq=40") } })

        // The first jump's answer arrives second-hand late: it is stale and loses, but the
        // window load still in flight must keep counting what arrives now.
        await gateA.open()
        #expect(await first.value == false)
        _ = await feed.receive(
            FeedMessage(
                id: "id-201", clientMsgId: "key-201", seq: 201, authorId: unreadGrace, body: "live",
                createdAt: .now, version: 1))

        await gateB.open()
        #expect(await second.value == true)
        #expect(feed.messages.last?.seq == 65)
        #expect(feed.hasNewer)
        #expect(feed.newBelowCount == 201 - 65)
    }

    /// A return to the live end whose reconciliation is still in flight when a jump wins the
    /// navigation must not clear the jump's target and forward controls (UL-763).
    @Test func aSupersededReturnToLatestKeepsTheWindowItLostTo() async {
        let gateLatest = SleepGate()
        let gateNewer = SleepGate()
        let arm = Switch()
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=41") { return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true)) }
            if path.contains("aroundSeq=30") { return (200, unreadPage(6...55, hasMore: true, hasMoreAfter: true)) }
            if path.hasPrefix(unreadMessagesPath + "?afterSeq=200") {
                await gateNewer.wait()
                return (200, unreadPage(201...201, hasMore: false))
            }
            if path == unreadMessagesPath {
                // The first page opens the feed; once armed, the return journey's page is held.
                if await arm.isOn { await gateLatest.wait() }
                return (200, unreadPage(151...200, hasMore: true))
            }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport)
        await feed.beginVisit(unread: nil)
        #expect(feed.messages.last?.seq == 200)
        #expect(await feed.jumpTo(seq: 41))
        #expect(feed.hasNewer)

        // The return journey starts; while its page is held, a live message arrives below.
        await arm.turnOn()
        let returning = Task { await feed.jumpToLatest() }
        #expect(await eventually { await transport.count(unreadMessagesPath) >= 2 })
        _ = await feed.receive(
            FeedMessage(
                id: "id-201", clientMsgId: "key-201", seq: 201, authorId: unreadGrace, body: "live",
                createdAt: .now, version: 1))
        await gateLatest.open()
        // The page commits without 201, so the return fetches it; that fetch is held back too.
        #expect(await eventually { await transport.sent.contains { $0.path.contains("afterSeq=200") } })

        // A jump to another window wins the navigation before the reconciliation answers.
        #expect(await feed.jumpTo(seq: 30))
        #expect(feed.jumpSeq == 30)
        await gateNewer.open()
        #expect(await returning.value == false)
        #expect(feed.jumpSeq == 30)
        #expect(feed.messages.last?.seq == 55)
        #expect(feed.hasNewer)
    }

    /// A pin jump that "Back to latest" overtakes reports `superseded`, not `failed`, so the pins
    /// sheet does not offer the old pin over the latest page; a real failure still says `failed`
    /// (UL-603).
    @Test func aJumpOvertakenByBackToLatestIsSupersededNotFailed() async {
        let gate = SleepGate()
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=41") {
                await gate.wait()
                return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true))
            }
            if path.contains("aroundSeq=30") { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
            if path == unreadMessagesPath { return (200, unreadPage(151...200, hasMore: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport)
        await feed.beginVisit(unread: nil)

        let pinJump = Task { await feed.jump(to: 41) }
        #expect(await eventually { await transport.sent.contains { $0.path.contains("aroundSeq=41") } })
        #expect(await feed.jumpToLatest())
        await gate.open()
        #expect(await pinJump.value == .superseded)
        #expect(feed.messages.last?.seq == 200)
        #expect(feed.jumpSeq == nil)

        #expect(await feed.jump(to: 30) == .failed)
    }

}
