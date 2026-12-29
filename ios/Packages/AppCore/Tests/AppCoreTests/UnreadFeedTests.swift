import APIClient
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

/// The time stands still unless the test moves its clock: with the real one a slow machine runs a jump
/// into its 15 seconds (`MessageFeed.jumpDeadline`).
@MainActor
private func unreadFeed(
    _ transport: ScriptedTransport,
    unread: ChannelUnread? = nil,
    readPause: Duration = .milliseconds(20),
    clock: any PauseClock = ManualClock(),
    onRead: @escaping @MainActor (ChannelUnread) -> Void = { _ in }
) -> MessageFeed {
    let api: Client = client(transport, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
    return MessageFeed(
        client: api, workspaceSlug: "team", channelID: unreadChannel, authorID: unreadAda,
        unread: unread, outbox: Outbox(client: api, accountID: unreadAda, clock: clock), readPause: readPause, clock: clock, onRead: { state, _ in onRead(state) })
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
        // Pins, saved marks, the right to moderate: a 404 would be the channel's.
        default: return (503, "")
        }
    }
}

/// A read endpoint that answers with the seq it was given, so a test can tell 11 apart from 12.
private func readEchoServer(messages: String = #"{"messages":[],"hasMore":false}"#) -> ScriptedTransport {
    ScriptedTransport { path, _, body in
        switch path {
        case readPath:
            let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
            return (200, readAnswer(Int(seq) ?? 0))
        case unreadMessagesPath: return (200, messages)
        case "/api/workspaces/team/channels/\(unreadChannel)/members":
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        // Pins, saved marks, the right to moderate: a 404 would be the channel's.
        default: return (503, "")
        }
    }
}


@MainActor
struct UnreadFeedTests {
    @Test func contiguousRowsAreMarkedOnceTheirPausesFinish() async {
        let transport = readEchoServer()
        let marked = Flag()
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 2),
            clock: ManualClock(),
            onRead: { state in if state.lastReadSeq == 12 { Task { await marked.raise() } } })

        feed.noteVisible(seq: 11)
        feed.noteVisible(seq: 12)
        #expect(await transport.count(readPath) == 0)

        // Even when the lower row's pause finishes second, the stretch reaches both positions and
        // one mark covers them. `completeMarkWait` keeps the ordering exact rather than racing two
        // wall-clock timers.
        await feed.completeMarkWait(12)
        #expect(await transport.count(readPath) == 0)
        await feed.completeMarkWait(11)
        #expect(await eventually { await transport.count(readPath) == 1 })
        #expect(await eventually { await marked.raised == 1 })
        #expect(feed.lastReadSeq == 12)
        #expect(feed.readThroughSeq == 12)
        let request = await transport.sent.first { $0.path == readPath }
        #expect(request?.body.contains(#""seq":"12""#) == true)
    }

    @Test func aVisibleMessageBeyondAGapIsNeverMarkedRead() async {
        let transport = readEchoServer()
        let clock = ManualClock()
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 2), clock: clock)
        feed.noteVisible(seq: 12)
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .milliseconds(60))
        await quiet()
        #expect(await transport.count(readPath) == 0)
        #expect(feed.readThroughSeq == 10)
    }

    @Test func rowsSeenBeyondAGapCountOnceTheStretchReachesThem() async {
        let transport = readEchoServer()
        let clock = ManualClock()
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 6), readPause: .milliseconds(5),
            clock: clock)

        // A jump puts 15 on screen. Its pause completes, but 11...14 are unproven, so nothing goes out.
        feed.noteVisible(seq: 15)
        await feed.completeMarkWait(15)
        clock.advance(by: .milliseconds(20))
        await quiet()
        #expect(await transport.count(readPath) == 0)

        // Scrolling back up closes the stretch. The already-seen 15 is not shown again and is not
        // sent early; it is included as soon as 11...14 have been read.
        for seq in 11...14 {
            feed.noteVisible(seq: Int64(seq))
            await feed.completeMarkWait(Int64(seq))
        }
        #expect(await eventually { await transport.count(readPath) >= 1 })
        #expect(await eventually {
            clock.advance(by: .milliseconds(5))
            return await transport.sent.contains { $0.path == readPath && $0.body.contains(#""seq":"15""#) }
        })
        #expect(feed.readThroughSeq == 15)
    }

    @Test func anOwnMessageDoesNotBlockOrCountAsUnread() async {
        let ownThenForeign = #"{"messages":[\#(unreadMessage(seq: 11, author: unreadAda)),\#(unreadMessage(seq: 12))],"hasMore":false}"#
        let transport = readEchoServer(messages: ownThenForeign)
        let clock = ManualClock()
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 1), readPause: .milliseconds(5),
            clock: clock)
        #expect(await feed.loadLatest())

        feed.noteVisible(seq: 12)
        #expect(await eventually {
            clock.advance(by: .milliseconds(5))
            return await transport.sent.contains { $0.path == readPath && $0.body.contains(#""seq":"12""#) }
        })
        // The stretch goes over own 11 without a pause and reaches foreign 12 only after its pause.
        #expect(feed.readThroughSeq == 12)
    }

    @Test func ownRowsLoadedBeforeThePointerStillProveTheStretchWhenItArrives() async {
        let ownRows = #"{"messages":[\#(unreadMessage(seq: 1, author: unreadAda)),\#(unreadMessage(seq: 2, author: unreadAda))],"hasMore":false}"#
        let transport = readEchoServer(messages: ownRows)
        let feed = unreadFeed(transport, unread: nil, readPause: .milliseconds(5))
        #expect(await feed.loadLatest())

        // No stored pointer was known when the own rows loaded, so they must not have moved a
        // guessed frontier. Once the list says the channel starts unread at zero, those facts are
        // still there and the contiguous own chain moves it without visibility.
        #expect(feed.readThroughSeq == 0)
        feed.updateReadState(ChannelUnread(lastReadSeq: 0, unreadCount: 0))
        #expect(await eventually {
            await transport.sent.contains { $0.path == readPath && $0.body.contains(#""seq":"2""#) }
        })
        #expect(feed.readThroughSeq == 2)
    }

    @Test func scrollingAwayBeforeThePauseDoesNotMarkItRead() async {
        let transport = readEchoServer()
        let clock = ManualClock()
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 2), clock: clock)
        feed.noteVisible(seq: 11)
        feed.noteHidden(seq: 11)
        clock.advance(by: .milliseconds(50))
        await quiet()
        #expect(await transport.count(readPath) == 0)
    }

    @Test func timeInTheBackgroundDoesNotCountTowardThePause() async {
        let transport = readEchoServer()
        let clock = ManualClock()
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 2), clock: clock)
        feed.noteVisible(seq: 11)
        feed.setReadingActive(false)
        clock.advance(by: .milliseconds(50))
        await quiet()
        #expect(await transport.count(readPath) == 0)

        // The row is still on screen when the app returns: its second starts again.
        feed.setReadingActive(true)
        #expect(await eventually { clock.waiting == 1 })
        #expect(await transport.count(readPath) == 0)
        clock.advance(by: .milliseconds(20))
        #expect(await eventually { await transport.count(readPath) == 1 })
    }

    @Test func rowsThatAppearWhileInactiveCountOnlyActiveTimeTowardThePause() async {
        let transport = readEchoServer()
        let pauses = ManualClock()
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 1),
            clock: pauses)
        // The feed finishes loading while the app is inactive; its rows register now, but their
        // pause must not even start: time away would count toward it.
        feed.setReadingActive(false)
        feed.noteVisible(seq: 11)
        try? await Task.sleep(for: .milliseconds(40))
        #expect(pauses.waiting == 0)

        feed.setReadingActive(true)
        #expect(await eventually { pauses.waiting == 1 })
        #expect(await transport.count(readPath) == 0)
        pauses.advance(by: .milliseconds(20))
        #expect(await eventually { await transport.count(readPath) == 1 })
    }

    /// One timer serves every row, but each row still needs its own full pause.
    @Test func eachRowNeedsItsOwnFullPauseOnScreen() async {
        let clock = ManualClock()
        let feed = unreadFeed(
            readEchoServer(), unread: ChannelUnread(lastReadSeq: 10, unreadCount: 3),
            readPause: .seconds(1), clock: clock)
        feed.noteVisible(seq: 11)
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .milliseconds(600))
        feed.noteVisible(seq: 12)
        feed.noteVisible(seq: 13)
        clock.advance(by: .milliseconds(399))
        // 13 leaves and returns: its second starts again.
        feed.noteHidden(seq: 13)
        feed.noteVisible(seq: 13)
        try? await Task.sleep(for: .milliseconds(20))
        #expect(feed.readThroughSeq == 10)

        clock.advance(by: .milliseconds(1))
        #expect(await eventually { await MainActor.run { feed.readThroughSeq == 11 } })
        clock.advance(by: .milliseconds(599))
        try? await Task.sleep(for: .milliseconds(20))
        #expect(feed.readThroughSeq == 11)
        clock.advance(by: .milliseconds(1))
        #expect(await eventually { await MainActor.run { feed.readThroughSeq == 12 } })
        clock.advance(by: .milliseconds(398))
        try? await Task.sleep(for: .milliseconds(20))
        #expect(feed.readThroughSeq == 12)
        clock.advance(by: .milliseconds(1))
        #expect(await eventually { await MainActor.run { feed.readThroughSeq == 13 } })
    }

    @Test func timeAwayFromTheAppStartsThePauseAgain() async {
        let clock = ManualClock()
        let feed = unreadFeed(
            readEchoServer(), unread: ChannelUnread(lastReadSeq: 10, unreadCount: 1),
            readPause: .seconds(1), clock: clock)
        feed.noteVisible(seq: 11)
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .milliseconds(900))
        feed.setReadingActive(false)
        #expect(await eventually { clock.waiting == 0 })
        clock.advance(by: .seconds(5))
        feed.setReadingActive(true)
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .milliseconds(999))
        try? await Task.sleep(for: .milliseconds(20))
        #expect(feed.readThroughSeq == 10)
        clock.advance(by: .milliseconds(1))
        #expect(await eventually { await MainActor.run { feed.readThroughSeq == 11 } })
    }

    @Test func aPauseThatWinsAnInactiveRaceStillDoesNotCount() async {
        let transport = readEchoServer()
        let clock = ManualClock()
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 1), clock: clock)
        feed.noteVisible(seq: 11)
        // Models the completion task already being past cancellation when the app goes inactive:
        // completion itself still checks the active state.
        feed.setReadingActive(false)
        await feed.completeMarkWait(11)
        #expect(feed.readThroughSeq == 10)
        clock.advance(by: .milliseconds(20))
        await quiet()
        #expect(await transport.count(readPath) == 0)
        feed.setReadingActive(true)
    }

    @Test func aJumpForwardLeavesSkippedMessagesUnreadUntilTheGapIsScrolled() async {
        let transport = ScriptedTransport { path, _, body in
            if path == readPath {
                let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
                return (200, readAnswer(Int(seq) ?? 0))
            }
            if path.contains("aroundSeq=41") { return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let clock = ManualClock()
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 20, unreadCount: 40), readPause: .milliseconds(5),
            clock: clock)
        #expect(await feed.jumpTo(seq: 41))

        // The row after the jump can complete its second; the foreign rows above it were skipped,
        // so the mark and the local stretch stay at 20.
        feed.noteVisible(seq: 41)
        await feed.completeMarkWait(41)
        await quiet()
        #expect(await transport.count(readPath) == 0)
        #expect(feed.readThroughSeq == 20)

        // A live arrival while the skipped rows remain only waits below the window; it does not
        // move the mark either.
        _ = await feed.receive(
            FeedMessage(
                id: "id-70", clientMsgId: "key-70", seq: 70, authorId: unreadGrace, body: "live",
                createdAt: .now, version: 1))
        clock.advance(by: .milliseconds(20))
        await quiet()
        #expect(await transport.count(readPath) == 0)

        // Scrolling back through 21...40 closes the gap. The remembered 41 joins the stretch
        // without being shown a second time.
        for seq in 21...40 {
            feed.noteVisible(seq: Int64(seq))
            await feed.completeMarkWait(Int64(seq))
        }
        #expect(await eventually {
            clock.advance(by: .milliseconds(5))
            return await transport.sent.contains { $0.path == readPath && $0.body.contains(#""seq":"41""#) }
        })
        #expect(feed.readThroughSeq == 41)
    }

    @Test func aReturnToANewEndDoesNotMarkMessagesThatWereNeverShown() async {
        let latest = unreadPage(211...260, hasMore: true)
        let transport = readEchoServer(messages: latest)
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 200, unreadCount: 60), readPause: .milliseconds(5),
            clock: ManualClock())
        #expect(await feed.loadLatest())

        // The feed may follow the live end after a long absence. Even if the newest rows finish
        // their pause, 201...210 were never on screen and block the contiguous stretch.
        feed.noteVisible(seq: 245)
        feed.noteVisible(seq: 260)
        await feed.completeMarkWait(245)
        await feed.completeMarkWait(260)
        await quiet()
        #expect(await transport.count(readPath) == 0)
        #expect(feed.readThroughSeq == 200)
    }


    @Test func aServerReadReachesRowsSeenAheadAndALateOlderOneIsIgnored() async {
        let transport = readEchoServer()
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 6), readPause: .milliseconds(5),
            clock: ManualClock())
        feed.noteVisible(seq: 15)
        await feed.completeMarkWait(15)
        #expect(await transport.count(readPath) == 0)

        // Another device read through 14. The row this visit already saw at 15 now joins the
        // contiguous stretch without being shown again.
        feed.updateReadState(ChannelUnread(lastReadSeq: 14, unreadCount: 1, mentionCount: 0))
        #expect(await eventually {
            await transport.sent.contains { $0.path == readPath && $0.body.contains(#""seq":"15""#) }
        })
        #expect(feed.readThroughSeq == 15)

        // A delayed older event from another device never re-opens the stretch.
        #expect(await eventually { await MainActor.run { feed.lastReadSeq == 15 } })
        feed.updateReadState(ChannelUnread(lastReadSeq: 12, unreadCount: 3, mentionCount: 0))
        #expect(feed.lastReadSeq == 15)
        #expect(feed.unreadCount == 0)
        #expect(feed.readThroughSeq == 15)
    }

    @Test func aRowReplacedByAJumpCannotFinishItsPauseOffScreen() async {
        let transport = ScriptedTransport { path, _, _ in
            if path == readPath { return (200, readAnswer(200)) }
            if path.contains("aroundSeq=41") { return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true)) }
            if path == unreadMessagesPath { return (200, unreadPage(151...200, hasMore: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 199, unreadCount: 1),
            clock: ManualClock())
        #expect(await feed.loadLatest())
        feed.noteVisible(seq: 200)

        #expect(await feed.jumpTo(seq: 41))
        // Even if SwiftUI does not deliver the old row's disappearance after the wholesale
        // replacement, the feed itself knows it is no longer loaded and cancels the dwell.
        #expect(!feed.visibleSeqs.contains(200))
        await feed.completeMarkWait(200)
        await quiet()
        #expect(await transport.count(readPath) == 0)
    }

    @Test func markAllReadFetchesTheNewestSeqAndFailureLeavesThePointer() async {
        let attempts = Flag()
        let latest = unreadPage(260...260, hasMore: true)
        let transport = ScriptedTransport { path, _, body in
            if path == readPath {
                await attempts.raise()
                guard await attempts.raised > 1 else { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
                let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
                return (200, readAnswer(Int(seq) ?? 0))
            }
            if path.hasPrefix(unreadMessagesPath + "?limit=1") { return (200, latest) }
            if path == unreadMessagesPath { return (200, unreadPage(211...260, hasMore: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 200, unreadCount: 60))
        #expect(await feed.markAllRead().value == .failed)
        #expect(feed.lastReadSeq == 200)

        #expect(await feed.markAllRead().value == .all)
        let request = await transport.sent.last { $0.path == readPath }
        #expect(request?.body.contains(#""seq":"260""#) == true)
        #expect(feed.lastReadSeq == 260)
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

    @Test func theDividerBoundaryFreezesWhenTheUnreadStateArrivesDuringTheVisit() async {
        let transport = readEchoServer()
        let feed = unreadFeed(transport, unread: nil)
        #expect(feed.firstUnreadSeq == nil)
        feed.updateReadState(ChannelUnread(lastReadSeq: 10, unreadCount: 2))
        #expect(feed.firstUnreadSeq == 11)
        feed.updateReadState(ChannelUnread(lastReadSeq: 12, unreadCount: 1))
        #expect(feed.firstUnreadSeq == 11)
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

        #expect(firstUnreadTarget(unread: unread, liveMessages: (151...200).map { SeqAuthorship(seq: Int64($0), authorId: unreadGrace) }, currentUserID: unreadAda) == 41)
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
        let unread = ChannelUnread(lastReadSeq: 100, unreadCount: 20)
        let feed = unreadFeed(transport, unread: unread)
        #expect(firstUnreadTarget(unread: unread, liveMessages: (101...150).map { SeqAuthorship(seq: Int64($0), authorId: unreadGrace) }, currentUserID: unreadAda) == nil)
        await feed.beginVisit(unread: unread)
        #expect(feed.messages.last?.seq == 150)
        #expect(await transport.sent.allSatisfy { !$0.path.contains("aroundSeq=") })
    }

    @Test func liveMessagesWaitBelowAHistoryWindowAndDoNotCountTwice() async {
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=41") { return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true)) }
            if path == unreadMessagesPath { return (200, unreadPage(151...200, hasMore: true)) }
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
                    : (200, readAnswer(11))
            }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let clock = ManualClock()
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5), readPause: .milliseconds(5),
            clock: clock)
        feed.noteVisible(seq: 11)
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .milliseconds(5))
        #expect(await eventually { await transport.count(readPath) == 1 })
        #expect(feed.lastReadSeq == 10)

        // The cooldown alone must not become a tight retry loop. The reconnect catch-up is the
        // event that tries the same contiguous frontier again.
        clock.advance(by: .milliseconds(50))
        await quiet()
        #expect(await transport.count(readPath) == 1)
        feed.retryVisibleReads()
        #expect(await eventually { await transport.count(readPath) == 2 })
        #expect(await eventually { await MainActor.run { feed.lastReadSeq == 11 } })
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

    // MARK: review of UL-769

    private func arrival(_ seq: Int64) -> FeedMessage {
        FeedMessage(
            id: "id-\(seq)", clientMsgId: "key-\(seq)", seq: seq, authorId: unreadGrace, body: "live",
            createdAt: .now, version: 1)
    }

    private func marks(_ transport: ScriptedTransport) async -> [String] {
        await transport.sent.filter { $0.path == readPath }.map(\.body)
    }

    @Test func leavingTheAppSendsWhatTheCooldownStillHolds() async {
        let transport = readEchoServer()
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 2),
            clock: ManualClock())
        feed.noteVisible(seq: 11)
        feed.noteVisible(seq: 12)
        await feed.completeMarkWait(11)
        #expect(await eventually { await transport.count(readPath) == 1 })
        // 12 is read too, but the pause between two marks holds it back.
        await feed.completeMarkWait(12)
        feed.setReadingActive(false)
        #expect(await eventually { await transport.count(readPath) == 2 })
        #expect(await marks(transport).last?.contains(#""seq":"12""#) == true)
    }

    @Test func leavingTheChannelRetriesAFailedMarkOnce() async {
        let failing = Flag()
        let transport = ScriptedTransport { path, _, _ in
            guard path == readPath else { return (200, #"{"messages":[],"hasMore":false}"#) }
            await failing.raise()
            return await failing.raised == 1
                ? (503, #"{"statusCode":503,"message":"Unavailable"}"#) : (200, readAnswer(11))
        }
        let clock = ManualClock()
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 1), readPause: .milliseconds(5),
            clock: clock)
        feed.noteVisible(seq: 11)
        #expect(await eventually { clock.waiting == 1 })
        clock.advance(by: .milliseconds(5))
        #expect(await eventually { await transport.count(readPath) == 1 })
        clock.advance(by: .milliseconds(40))
        await quiet()
        #expect(await transport.count(readPath) == 1)

        feed.endVisit()
        #expect(await eventually { await MainActor.run { feed.lastReadSeq == 11 } })
        #expect(await transport.count(readPath) == 2)
    }

    @Test func aMarkAnswerAtAKnownPointerDoesNotEraseAMessageCountedSince() async {
        let gate = SleepGate()
        let transport = ScriptedTransport { path, _, _ in
            guard path == readPath else { return (200, #"{"messages":[],"hasMore":false}"#) }
            await gate.wait()
            return (200, readAnswer(12))
        }
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 11, unreadCount: 1),
            clock: ManualClock())
        feed.noteVisible(seq: 12)
        await feed.completeMarkWait(12)
        #expect(await eventually { await transport.count(readPath) == 1 })

        // The mark's own `read:updated` wins the race, then message 13 arrives; the answer to the
        // mark was computed before 13.
        feed.updateReadState(ChannelUnread(lastReadSeq: 12, unreadCount: 0))
        feed.updateReadState(ChannelUnread(lastReadSeq: 12, unreadCount: 1))
        await gate.open()
        try? await Task.sleep(for: .milliseconds(60))
        #expect(feed.unreadState == ChannelUnread(lastReadSeq: 12, unreadCount: 1))
    }

    @Test func markAllReadOnTheLiveFeedStopsAtWhatWasThereWhenAsked() async {
        // 151 reached the server, but this device has not heard of it (the socket is behind).
        let transport = ScriptedTransport { path, _, body in
            if path == readPath {
                let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
                return (200, readAnswer(Int(seq) ?? 0))
            }
            if path.contains("limit=1") { return (200, unreadPage(151...151, hasMore: true)) }
            if path == unreadMessagesPath { return (200, unreadPage(101...150, hasMore: true)) }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 100, unreadCount: 50))
        #expect(await feed.loadLatest())
        #expect(await feed.markAllRead().value == .all)
        #expect(feed.lastReadSeq == 150)
    }

    @Test func markAllReadFromAWindowLeavesAMessageThatArrivesDuringTheLookupUnread() async {
        let gate = SleepGate()
        let transport = ScriptedTransport { path, _, body in
            if path == readPath {
                let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
                return (200, readAnswer(Int(seq) ?? 0))
            }
            if path.contains("aroundSeq=41") { return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true)) }
            if path.contains("limit=1") {
                await gate.wait()
                return (200, unreadPage(201...201, hasMore: true))
            }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 20, unreadCount: 180))
        #expect(await feed.jumpTo(seq: 41))
        let marking = feed.markAllRead()
        #expect(await eventually { await transport.sent.contains { $0.path.hasSuffix("?limit=1") } })
        _ = await feed.receive(arrival(201))
        await gate.open()
        #expect(await marking.value == .all)
        #expect(feed.lastReadSeq == 200)
    }

    @Test func goingToTheFirstUnreadNeverSettlesForALaterLoadedRow() async {
        let transport = readEchoServer(messages: unreadPage(211...260, hasMore: true))
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 200, unreadCount: 60))
        #expect(await feed.loadLatest())
        // 201...210 are not loaded: the bar must open a window there, not scroll to 211.
        #expect(feed.firstUnreadDestination?.seq == 201)
        #expect(feed.firstUnreadDestination?.loaded == false)

        feed.updateReadState(ChannelUnread(lastReadSeq: 220, unreadCount: 40))
        #expect(feed.firstUnreadDestination?.seq == 221)
        #expect(feed.firstUnreadDestination?.loaded == true)

        feed.updateReadState(ChannelUnread(lastReadSeq: 260, unreadCount: 0))
        #expect(feed.firstUnreadDestination == nil)
    }

    @Test func rowsSeenBeyondAGapAreForgottenWithTheVisit() async {
        let transport = readEchoServer(messages: unreadPage(1...15, hasMore: false))
        let feed = unreadFeed(
            transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5),
            clock: ManualClock())
        feed.noteVisible(seq: 15)
        await feed.completeMarkWait(15)
        feed.noteHidden(seq: 15)

        await feed.beginVisit(unread: ChannelUnread(lastReadSeq: 10, unreadCount: 5))
        for seq in 11...14 {
            feed.noteVisible(seq: Int64(seq))
            await feed.completeMarkWait(Int64(seq))
        }
        #expect(feed.readThroughSeq == 14)
    }

    @Test func aVisitKeepsTheFeedsNewerCountOverTheScreensOlderCopy() async {
        let transport = readEchoServer(messages: unreadPage(1...11, hasMore: false))
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 1))
        await feed.beginVisit(unread: ChannelUnread(lastReadSeq: 10, unreadCount: 0))
        #expect(feed.unreadState == ChannelUnread(lastReadSeq: 10, unreadCount: 1))
        #expect(feed.firstUnreadSeq == 11)
    }

    /// The channel opens before the lists said how far it is read: at the end, as before UL-769.
    @Test func aColdOpenAtTheEndLeavesTheSkippedMessagesUnreadWithAWayToThem() async {
        let transport = readEchoServer(messages: unreadPage(211...260, hasMore: true))
        let feed = unreadFeed(transport, clock: ManualClock())
        await feed.beginVisit(unread: nil)
        for seq in 250...260 { feed.noteVisible(seq: Int64(seq)) }

        feed.updateReadState(ChannelUnread(lastReadSeq: 200, unreadCount: 60))
        for seq in 250...260 { await feed.completeMarkWait(Int64(seq)) }
        await quiet()
        #expect(await transport.count(readPath) == 0)
        #expect(feed.lastReadSeq == 200)
        #expect(feed.firstUnreadDestination?.seq == 201)
        let above = UnreadAboveCounter(
            unread: feed.unreadState, messages: feed.seqAuthorships, currentUserID: unreadAda, liveReachesEnd: true)
        #expect(above.count(firstVisibleSeq: feed.firstVisibleSeq, readThroughSeq: feed.readThroughSeq) == 49)
    }

    /// A history window 17...66 far from the channel's end; `limit=1` answers [end] once released.
    private func windowServer(end: Int, gate: SleepGate) -> ScriptedTransport {
        ScriptedTransport { path, _, body in
            if path == readPath {
                let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
                return (200, readAnswer(Int(seq) ?? 0))
            }
            if path.contains("aroundSeq=41") { return (200, unreadPage(17...66, hasMore: true, hasMoreAfter: true)) }
            if path.contains("limit=1") {
                await gate.wait()
                return (200, unreadPage(end...end, hasMore: true))
            }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
    }

    @Test func aLateEventForAKnownMessageDoesNotCutMarkAllReadShort() async {
        let gate = SleepGate()
        let transport = windowServer(end: 200, gate: gate)
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 64, unreadCount: 136))
        #expect(await feed.jumpTo(seq: 41))
        let marking = feed.markAllRead()
        #expect(await eventually { await transport.sent.contains { $0.path.hasSuffix("?limit=1") } })
        // 65 is loaded: it was in the channel before the press.
        _ = await feed.receive(arrival(65))
        await gate.open()
        #expect(await marking.value == .all)
        #expect(feed.lastReadSeq == 200)
    }

    @Test func markAllReadGoesNoFurtherThanTheNewestMessageKnownAtThePress() async {
        let gate = SleepGate()
        await gate.open()
        // 206 was posted after the press; its event is late and the lookup already sees it.
        let feed = unreadFeed(windowServer(end: 206, gate: gate), unread: ChannelUnread(lastReadSeq: 20, unreadCount: 185))
        #expect(await feed.jumpTo(seq: 41))
        _ = await feed.receive(arrival(205))
        #expect(await feed.markAllRead().value == .all)
        #expect(feed.lastReadSeq == 205)

        // Pressed again, it covers what is known by then.
        _ = await feed.receive(arrival(206))
        #expect(await feed.markAllRead().value == .all)
        #expect(feed.lastReadSeq == 206)
    }

    @Test func markAllReadIgnoresAKnownEndThatIsReadAlready() async {
        let gate = SleepGate()
        await gate.open()
        let feed = unreadFeed(windowServer(end: 300, gate: gate), unread: ChannelUnread(lastReadSeq: 20, unreadCount: 280))
        #expect(await feed.jumpTo(seq: 41))
        _ = await feed.receive(arrival(205))
        feed.updateReadState(ChannelUnread(lastReadSeq: 210, unreadCount: 90))
        // Old knowledge is not the end: the server's answer counts.
        #expect(await feed.markAllRead().value == .all)
        #expect(feed.lastReadSeq == 300)
    }

    @Test func aColdOpenStaysAtTheEndWhenTheListAnswersDuringTheLoad() async {
        let gate = SleepGate()
        let transport = ScriptedTransport { path, _, _ in
            if path.contains("aroundSeq=") { return (200, unreadPage(176...225, hasMore: true, hasMoreAfter: true)) }
            if path == unreadMessagesPath {
                await gate.wait()
                return (200, unreadPage(211...260, hasMore: true))
            }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport, clock: ManualClock())
        let opening = Task { await feed.beginVisit(unread: nil) }
        #expect(await eventually { await transport.count(unreadMessagesPath) == 1 })
        feed.updateReadState(ChannelUnread(lastReadSeq: 200, unreadCount: 60))
        await gate.open()
        await opening.value
        #expect(feed.jumpSeq == nil)
        #expect(feed.messages.last?.seq == 260)
        #expect(feed.firstUnreadDestination?.seq == 201)
    }

    /// 201...[ownThrough] are the reader's own; windows hold 50 rows around the asked position.
    private func ownRunServer(ownThrough: Int) -> ScriptedTransport {
        ScriptedTransport { path, _, body in
            if path == readPath {
                let seq = body.firstMatch(of: /"seq":"(\d+)"/).map { String($0.output.1) } ?? "0"
                return (200, readAnswer(Int(seq) ?? 0, unread: 5))
            }
            if let asked = path.firstMatch(of: /aroundSeq=(\d+)/).flatMap({ Int($0.output.1) }) {
                let rows = (asked - 25...asked + 24).map {
                    unreadMessage(seq: $0, author: (201...ownThrough).contains($0) ? unreadAda : unreadGrace)
                }
                return (200, #"{"messages":[\#(rows.joined(separator: ","))],"hasMore":true,"hasMoreAfter":true}"#)
            }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
    }

    @Test(arguments: [203, 240]) func goingToTheFirstUnreadPassesTheReadersOwnMessages(ownThrough: Int) async {
        let feed = unreadFeed(
            ownRunServer(ownThrough: ownThrough), unread: ChannelUnread(lastReadSeq: 200, unreadCount: 5),
            clock: ManualClock())
        guard case .opened(let landing?) = await feed.goToFirstUnread() else {
            Issue.record("no row was reached")
            return
        }
        #expect(landing.seq == Int64(ownThrough + 1))
        #expect(feed.jumpSeq == landing.seq)
        #expect(feed.messages.first { $0.id == landing.id }?.authorId == unreadGrace)
    }

    @Test func aLandingIsWorthNothingAfterAnotherJump() async {
        let feed = unreadFeed(
            ownRunServer(ownThrough: 201), unread: ChannelUnread(lastReadSeq: 200, unreadCount: 5),
            clock: ManualClock())
        guard case .opened(let landing?) = await feed.goToFirstUnread() else {
            Issue.record("no row was reached")
            return
        }
        #expect(feed.isCurrent(landing))
        // The other window shows the same row, but the reader asked for something else.
        #expect(await feed.jumpTo(seq: 210))
        #expect(feed.messages.contains { $0.id == landing.id })
        #expect(!feed.isCurrent(landing))
    }

    @Test func aMarkTheServerHasAlreadyIsNotSentAgain() async {
        let transport = ScriptedTransport { path, _, _ in
            path == readPath
                ? (503, #"{"statusCode":503,"message":"Unavailable"}"#) : (200, #"{"messages":[],"hasMore":false}"#)
        }
        let clock = ManualClock()
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 1), clock: clock)
        feed.noteVisible(seq: 11)
        await feed.completeMarkWait(11)
        #expect(await eventually { await transport.count(readPath) == 1 })
        await quiet()
        // The answer was lost, or another device got there: the server is at 11.
        feed.updateReadState(ChannelUnread(lastReadSeq: 11, unreadCount: 0))
        feed.endVisit()
        await feed.beginVisit(unread: nil)
        // Past every pause that could hold it back.
        clock.advance(by: .seconds(60))
        await quiet()
        #expect(await transport.count(readPath) == 1)
    }

    @Test func rowsBehindTheFrontierAreForgotten() async {
        let tracker = ChannelReadTracker(
            active: true, readThroughSeq: 10, dwellPause: .seconds(1), sendPause: .seconds(1), clock: ManualClock(),
            send: { _ in })
        for seq in Int64(11)...14 { tracker.update(seq: seq, onScreen: true) }
        tracker.completeDwell(14)
        tracker.completeDwell(11)
        // 14 waits beyond the gap; 11 is behind the frontier.
        #expect(tracker.trackedRows == [12, 13, 14])
        tracker.update(seq: 14, onScreen: false)
        #expect(tracker.trackedRows == [12, 13, 14])
        tracker.completeDwell(12)
        tracker.completeDwell(13)
        #expect(tracker.readThrough == 14)
        #expect(tracker.trackedRows.isEmpty)
        tracker.update(seq: 16, onScreen: true)
        tracker.completeDwell(16)
        tracker.setReadThrough(16)
        #expect(tracker.trackedRows.isEmpty)
    }

    /// The end was 200 at the press and nobody told this device about 201, posted since.
    @Test(arguments: [false, true]) func markAllReadLeavesWhatWasPostedAfterThePress(loadedEndFirst: Bool) async {
        let server = ChannelServer(own: [], newest: 200, pointer: 20)
        // The list says less than the loaded page, so only the remembered page gives 200.
        let feed = unreadFeed(
            server.transport, unread: ChannelUnread(lastReadSeq: 20, unreadCount: loadedEndFirst ? 100 : 180),
            clock: ManualClock())
        if loadedEndFirst { #expect(await feed.loadLatest()) }
        #expect(await feed.jumpTo(seq: 41))
        await server.postAtNextLookup()
        #expect(await feed.markAllRead().value == .partly)
        #expect(feed.lastReadSeq == 200)
        #expect(feed.unreadState?.unreadCount == 1)
        // The lookup is remembered: pressed again, it covers 201.
        #expect(await feed.markAllRead().value == .all)
        #expect(feed.lastReadSeq == 201)
    }

    @Test func markAllReadCoversWhatCameLiveBelowTheWindow() async {
        let server = ChannelServer(own: [], newest: 200, pointer: 20)
        let feed = unreadFeed(
            server.transport, unread: ChannelUnread(lastReadSeq: 20, unreadCount: 100), clock: ManualClock())
        #expect(await feed.jumpTo(seq: 41))
        _ = await feed.receive(arrival(Int64(await server.post())))
        #expect(await feed.markAllRead().value == .all)
        #expect(feed.lastReadSeq == 201)
    }

    /// Opened straight at a message, the feed knows the end only through the count: 50 of the 180
    /// positions are the reader's own, so the first mark stops short, and the same press finds the rest.
    @Test func withNoKnownEndOnePressFinishesWithASecondMark() async {
        let server = ChannelServer(own: Set(100..<150), newest: 200, pointer: 20)
        let feed = unreadFeed(
            server.transport, unread: ChannelUnread(lastReadSeq: 20, unreadCount: 130), clock: ManualClock())
        #expect(await feed.jumpTo(seq: 41))
        #expect(await feed.markAllRead().value == .all)
        #expect(feed.lastReadSeq == 200)
        #expect(await server.marks == [150, 200])
    }

    /// No event and no list told of 11...13, only the answer to the mark of 10.
    @Test func theMarkAnswerProvesTheEnd() async throws {
        let server = ChannelServer(own: [], newest: 10, pointer: 9)
        let feed = unreadFeed(
            server.transport, unread: ChannelUnread(lastReadSeq: 9, unreadCount: 1), clock: ManualClock())
        #expect(await feed.loadLatest())
        for _ in 0..<3 { _ = await server.post() }
        try await feed.postReadMark(10)
        #expect(feed.unreadCount == 3)
        #expect(await feed.markAllRead().value == .all)
        #expect(await server.marks == [10, 13])
        // The answer alone says how far: no rows are read for it.
        #expect(await server.lookups == 0)
    }

    /// 11...13 are read here, 12 is the reader's own, and their mark has not come through; a jump then takes their rows away.
    @Test func theBarDoesNotCountWhatWasReadHere() async {
        let transport = ScriptedTransport { path, _, _ in
            if path == readPath { return (503, #"{"statusCode":503,"message":"Unavailable"}"#) }
            if path.contains("aroundSeq") { return (200, unreadPage(51...100, hasMore: true, hasMoreAfter: true)) }
            if path == unreadMessagesPath {
                let rows = (1...50).map { unreadMessage(seq: $0, author: $0 == 12 ? unreadAda : unreadGrace) }
                return (200, #"{"messages":[\#(rows.joined(separator: ","))],"hasMore":false}"#)
            }
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        let feed = unreadFeed(transport, unread: ChannelUnread(lastReadSeq: 10, unreadCount: 189), clock: ManualClock())
        #expect(await feed.loadLatest())
        for seq in [Int64(11), 13] {
            feed.noteVisible(seq: seq)
            await feed.completeMarkWait(seq)
        }
        #expect(feed.readThroughSeq == 13)
        #expect(await feed.jumpTo(seq: 76))
        feed.noteVisible(seq: 70)
        #expect(feed.unreadBar == .above(187))
        // The server has 12 from another device: 13 alone is still in its count.
        feed.updateReadState(ChannelUnread(lastReadSeq: 12, unreadCount: 188))
        #expect(feed.unreadBar == .above(187))
        feed.updateReadState(ChannelUnread(lastReadSeq: 13, unreadCount: 187))
        #expect(feed.unreadBar == .above(187))
    }

    /// Random visits: windows, live events that come or never do, and messages posted between the
    /// press and the answer. A press never marks one of those.
    @Test func noPressMarksAMessagePostedAfterIt() async {
        var late = 0
        for seed in UInt64(1)...150 {
            var random = SeededGenerator(state: seed)
            let own = Set((21...80).filter { _ in Int.random(in: 0..<4, using: &random) == 0 })
            let server = ChannelServer(own: own, newest: 80, pointer: 20)
            let feed = unreadFeed(
                server.transport, unread: ChannelUnread(lastReadSeq: 20, unreadCount: 60 - own.count),
                clock: ManualClock())
            if Bool.random(using: &random) { _ = await feed.loadLatest() }
            for _ in 0..<8 {
                switch Int.random(in: 0..<5, using: &random) {
                case 0: _ = await feed.jumpTo(seq: Int64.random(in: 1...80, using: &random))
                case 1: _ = await feed.loadLatest()
                case 2:
                    let seq = await server.post()
                    if Bool.random(using: &random) { _ = await feed.receive(arrival(Int64(seq))) }
                case 3: if feed.hasNewer { await feed.loadNewer() }
                default:
                    let atPress = await server.newest
                    if Bool.random(using: &random) { await server.postAtNextLookup() }
                    let outcome = await feed.markAllRead().value
                    let (pointer, newest) = (await server.pointer, await server.newest)
                    if newest > atPress { late += 1 }
                    #expect(pointer <= atPress, "seed \(seed): marked \(pointer), pressed at \(atPress)")
                    let left = await server.unread
                    #expect(outcome != .all || left == 0 || !feed.hasNewer, "seed \(seed): said all with \(left) left")
                    if pointer > atPress { return }
                }
            }
            await server.calm()
            _ = await feed.jumpTo(seq: 41)
            _ = await feed.markAllRead().value
            #expect(await feed.markAllRead().value == .all)
            #expect(await server.unread == 0)
        }
        #expect(late > 20)
    }

    /// The reconnect's retry comes while the mark is still under way, and then that mark fails.
    @Test func aRetryAskedForDuringAMarkFollowsWhenThatMarkFails() async {
        let clock = ManualClock()
        let gate = SleepGate()
        let sent = Flag()
        let tracker = ChannelReadTracker(
            active: true, readThroughSeq: 10, dwellPause: .seconds(1), sendPause: .seconds(1), clock: clock,
            send: { _ in
                guard await sent.raise() == 1 else { return }
                await gate.wait()
                throw CancellationError()
            })
        tracker.update(seq: 11, onScreen: true)
        tracker.completeDwell(11)
        #expect(await eventually { await sent.raised == 1 })
        // The cooldown is over: nothing else would send the mark again.
        #expect(await eventually { clock.waiting == 2 })
        clock.advance(by: .seconds(5))
        await quiet(rounds: 10)
        tracker.retryFailed()
        await gate.open()
        #expect(await eventually { await sent.raised == 2 })
        clock.advance(by: .seconds(60))
        await quiet()
        #expect(await sent.raised == 2)
    }
}

/// A channel of [newest] messages as the api answers for it: pages, windows, the `limit=1` lookup
/// and marks, which count what is there when they are computed.
private actor ChannelServer {
    private(set) var newest: Int
    private(set) var pointer: Int
    private(set) var marks: [Int] = []
    /// Requests for the rows after a position.
    private(set) var lookups = 0
    private let own: Set<Int>
    private var postsAtLookup = false

    init(own: Set<Int>, newest: Int, pointer: Int) {
        self.own = own
        self.newest = newest
        self.pointer = pointer
    }

    var unread: Int { pointer < newest ? (pointer + 1...newest).filter { !own.contains($0) }.count : 0 }

    func post() -> Int {
        newest += 1
        return newest
    }
    /// The next lookup finds a message that was posted after the press.
    func postAtNextLookup() { postsAtLookup = true }
    func calm() { postsAtLookup = false }

    private func page(_ seqs: ClosedRange<Int>) -> String {
        let rows = seqs.map { unreadMessage(seq: $0, author: own.contains($0) ? unreadAda : unreadGrace) }
        return #"{"messages":[\#(rows.joined(separator: ","))],"hasMore":\#(seqs.lowerBound > 1),"hasMoreAfter":\#(seqs.upperBound < newest)}"#
    }

    private func answer(_ path: String, _ body: String) -> (Int, String) {
        if path == readPath {
            marks.append(body.firstMatch(of: /"seq":"(\d+)"/).flatMap { Int($0.output.1) } ?? 0)
            pointer = max(pointer, marks.last ?? 0)
            return (200, readAnswer(pointer, unread: unread))
        }
        guard path.hasPrefix(unreadMessagesPath) else {
            return (200, #"{"canInvite":false,"inviteCandidates":[],"members":[]}"#)
        }
        if let around = path.firstMatch(of: /aroundSeq=(\d+)/).flatMap({ Int($0.output.1) }) {
            return (200, page(max(1, around - 25)...min(newest, around + 24)))
        }
        if let after = path.firstMatch(of: /afterSeq=(\d+)/).flatMap({ Int($0.output.1) }) {
            lookups += 1
            guard after < newest else { return (200, #"{"messages":[],"hasMore":false}"#) }
            return (200, page(after + 1...newest).replacingOccurrences(of: #""hasMore":true"#, with: #""hasMore":false"#))
        }
        if path.contains("limit=1") {
            if postsAtLookup { newest += 1 }
            postsAtLookup = false
            return (200, page(newest...newest))
        }
        return (200, page(max(1, newest - 49)...newest))
    }

    nonisolated var transport: ScriptedTransport {
        ScriptedTransport { path, _, body in await self.answer(path, body) }
    }
}
