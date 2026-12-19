import Foundation
import Testing

@testable import AppCore

/// TEMPORARY (UL-769). Each test runs alone, in a process of its own.
@MainActor
struct AbortProbeTests {
    private func appFeed(_ pause: Duration) -> MessageFeed {
        // No `sleep:` here: this is the closure the app ships.
        MessageFeed(
            client: client(
                ScriptedTransport { _, _, _ in (200, "{}") },
                InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            workspaceSlug: "team", channelID: "0190f5c4-0000-7000-8000-0000000000c1",
            authorID: "00000000-0000-4000-8000-000000000001",
            unread: ChannelUnread(lastReadSeq: 10, unreadCount: 200), readPause: pause)
    }

    private func testFeed(_ sleep: @escaping @Sendable (Duration) async throws -> Void) -> MessageFeed {
        MessageFeed(
            client: client(
                ScriptedTransport { _, _, _ in (200, "{}") },
                InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))),
            workspaceSlug: "team", channelID: "0190f5c4-0000-7000-8000-0000000000c1",
            authorID: "00000000-0000-4000-8000-000000000001",
            unread: ChannelUnread(lastReadSeq: 10, unreadCount: 200), sleep: sleep)
    }

    /// Rows appear, their pauses start, then they leave the screen: every pause is cancelled.
    private func showAndHide(_ feed: MessageFeed) async {
        for seq in Int64(11)...110 { feed.noteVisible(seq: seq) }
        try? await Task.sleep(nanoseconds: 50_000_000)
        for seq in Int64(11)...110 { feed.noteHidden(seq: seq) }
        try? await Task.sleep(nanoseconds: 200_000_000)
    }

    @Test func probeAppCancel() async { await showAndHide(appFeed(.seconds(60))) }
    @Test func probeAppFinish() async { await showAndHide(appFeed(.milliseconds(5))) }
    @Test func probeLiteralCancel() async {
        await showAndHide(testFeed { _ in try await Task.sleep(for: .seconds(3600)) })
    }
    @Test func probeArgumentCancel() async {
        await showAndHide(testFeed { try await Task.sleep(for: $0 + .seconds(3600)) })
    }
    @Test func probeNanosecondsCancel() async {
        await showAndHide(testFeed { _ in try await Task.sleep(nanoseconds: 3_600_000_000_000) })
    }
}
