import Foundation

/// How far the signed-in user has read one channel (UL-762): the server's pointer and counters.
/// `unreadCount` is an exact server count: own messages are excluded and tombstones included, so
/// it is never a distance in seq.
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

/// Foreign and own message positions this process has learned from live events. The aggregate
/// server counts cannot say whether an own send's interval is foreign-free; these facts can.
/// They are per user and per workspace because what is own for one user is foreign for another.
struct LiveUnreadPositions: Equatable, Sendable {
    private(set) var foreign: Set<Int64> = []
    private(set) var own: Set<Int64> = []
    private(set) var mentions: Set<Int64> = []

    /// Records a foreign position; true only the first time this process saw it.
    mutating func noteForeign(_ seq: Int64) -> Bool {
        foreign.insert(seq).inserted
    }

    mutating func noteOwn(_ seq: Int64) {
        own.insert(seq)
    }

    mutating func noteMention(_ seq: Int64) -> Bool {
        mentions.insert(seq).inserted
    }

    mutating func forgetMention(_ seq: Int64) {
        mentions.remove(seq)
    }

    func foreignAbove(_ seq: Int64) -> [Int64] { foreign.filter { $0 > seq } }
    func mentionsAbove(_ seq: Int64) -> [Int64] { mentions.filter { $0 > seq } }

    func foreignBetween(from: Int64, to: Int64) -> Bool {
        foreign.contains { $0 > from && $0 < to }
    }

    func foreignReadBetween(from: Int64, through: Int64) -> Int {
        foreign.filter { $0 > from && $0 <= through }.count
    }

    func mentionsReadBetween(from: Int64, through: Int64) -> Int {
        mentions.filter { $0 > from && $0 <= through }.count
    }

    /// The furthest position reachable from `from` through consecutive known own rows. Because
    /// seq is gapless, every position in `(from, result]` is proven to be the reader's own.
    func provenOwnThrough(from: Int64) -> Int64 {
        var furthest = from
        while own.contains(furthest + 1) { furthest += 1 }
        return furthest
    }

    mutating func pruneThrough(_ seq: Int64) {
        foreign = foreign.filter { $0 > seq }
        own = own.filter { $0 > seq }
        mentions = mentions.filter { $0 > seq }
    }
}
