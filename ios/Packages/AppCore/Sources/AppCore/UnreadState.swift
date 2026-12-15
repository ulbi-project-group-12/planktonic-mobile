import Foundation

/// How far the signed-in user has read one channel (UL-593): the server's pointer and counters.
/// `unreadCount` is `lastSeq − lastReadSeq` on the server, not a count of rows.
public struct ChannelUnread: Equatable, Sendable {
    public let lastReadSeq: Int64
    public let unreadCount: Int
    public let mentionCount: Int

    public init(lastReadSeq: Int64, unreadCount: Int, mentionCount: Int = 0) {
        self.lastReadSeq = lastReadSeq
        self.unreadCount = unreadCount
        self.mentionCount = mentionCount
    }
}
