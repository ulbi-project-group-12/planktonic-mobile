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
        #expect(await eventually { await gate.pending == 1 })
        feed.noteVisible(seq: 12)
        #expect(await eventually { await gate.pending == 2 })

        // 11's pause ends while 12 is the highest visible row, so 11's own timer posts nothing.
        // The timer task is MainActor-isolated and its post-pause path has no suspension before
        // the visibility check, so one yield of the main actor lets it finish completely.
        await gate.releaseFirst()
        try? await Task.sleep(for: .milliseconds(1))
        #expect(await transport.count(readPath) == 0)

        // 12 leaves before its own pause ends. The duty must pass to the new highest visible
        // row rather than leaving 11 unread forever.
        feed.noteHidden(seq: 12)
        await gate.open()
        #expect(await eventually { await transport.count(readPath) == 1 })
        let request = await transport.sent.first { $0.path == readPath }
        #expect(request?.body.contains(#""seq":"11""#) == true)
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

}
