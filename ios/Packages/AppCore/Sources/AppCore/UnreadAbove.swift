import Foundation

/// The two facts of a message position the unread rules need: its gapless seq and its author.
public struct SeqAuthorship: Equatable, Sendable {
    public let seq: Int64
    public let authorId: String

    public init(seq: Int64, authorId: String) {
        self.seq = seq
        self.authorId = authorId
    }
}

/// The part of the feed a person can actually see: the scroll view without the strip a floating
/// bar covers. A lazy stack lays rows out before they reach the screen, so a row's appearance
/// says nothing about whether it was shown (UL-769).
public struct FeedViewport: Equatable, Sendable {
    /// At least this share of a row, or of the viewport for a row taller than it, must be visible
    /// (the web's `VISIBLE_SHARE`). The bar hides rows; it does not make less of a row enough. Only
    /// a row that fills everything the bar leaves free always counts, or a long message could
    /// never be read beside a tall bar.
    public static let visibleShare = 0.5

    public let top: Double
    public let bottom: Double
    /// With the covered strip.
    private let fullHeight: Double

    public init(top: Double, bottom: Double, coveredTop: Double = 0) {
        self.top = top + coveredTop
        self.bottom = bottom
        fullHeight = bottom - top
    }

    public func shows(rowTop: Double, rowBottom: Double) -> Bool {
        let height = bottom - top
        let rowHeight = rowBottom - rowTop
        guard height > 0, rowHeight > 0 else { return false }
        let shown = min(rowBottom, bottom) - max(rowTop, top)
        return shown >= min(min(rowHeight, fullHeight) * Self.visibleShare, height)
    }
}

/// One row per position, in order. Live and paged copies can both contain a position; if they
/// disagree, treating it as foreign is the safe direction.
public func uniqueBySeq(_ messages: [SeqAuthorship], currentUserID: String) -> [SeqAuthorship] {
    let me = currentUserID.lowercased()
    var byPosition: [Int64: SeqAuthorship] = [:]
    for message in messages {
        if byPosition[message.seq] != nil, message.authorId.lowercased() == me { continue }
        byPosition[message.seq] = message
    }
    return byPosition.values.sorted { $0.seq < $1.seq }
}

/// The first foreign unread position when `messages` prove it. They must cover every seq position
/// from the first loaded one through that position: seq is gapless and an unloaded position may be
/// foreign. nil means the loaded rows do not prove where the first unread is.
public func firstUnreadInLoaded(
    _ messages: [SeqAuthorship], lastReadSeq: Int64, currentUserID: String?
) -> Int64? {
    guard let currentUserID, !messages.isEmpty else { return nil }
    let boundary = lastReadSeq + 1
    let me = currentUserID.lowercased()
    let rows = uniqueBySeq(messages, currentUserID: currentUserID)
    guard let first = rows.first?.seq, first <= boundary else { return nil }
    var expected = first
    for message in rows {
        let seq = message.seq
        if seq < expected { continue }
        if seq != expected { return nil }
        if seq >= boundary, message.authorId.lowercased() != me { return seq }
        expected = seq + 1
    }
    return nil
}

/// Where the unread window opens, if anywhere. The unread count is deliberately not a distance:
/// the live page may stay open only when its loaded rows prove that they contain the first foreign
/// message above the pointer. Otherwise the window opens at the earliest possible position.
public func firstUnreadTarget(
    unread: ChannelUnread?, liveMessages: [SeqAuthorship]?, currentUserID: String?
) -> Int64? {
    guard let unread, unread.unreadCount > 0 else { return nil }
    if let liveMessages, firstUnreadInLoaded(liveMessages, lastReadSeq: unread.lastReadSeq, currentUserID: currentUserID) != nil {
        return nil
    }
    return unread.lastReadSeq + 1
}

/// Where "go to the first unread" jumps. Contiguous loaded rows may prove a later foreign position
/// when own rows follow the pointer; otherwise `lastReadSeq + 1` is the earliest possible one.
public func firstUnreadPosition(
    unread: ChannelUnread?, messages: [SeqAuthorship], currentUserID: String?
) -> Int64? {
    guard let unread, unread.unreadCount > 0 else { return nil }
    return firstUnreadInLoaded(messages, lastReadSeq: unread.lastReadSeq, currentUserID: currentUserID)
        ?? unread.lastReadSeq + 1
}

/// Counts unread positions above the first visible row. The server's total is exact but only
/// aggregate. When every position from the first unread one to the viewport is loaded, the rows
/// themselves are the exact answer, as they are when they reach the live end; across a hole the count stays at the channel total and never below the
/// foreign rows already known above the viewport.
public struct UnreadAboveCounter: Sendable {
    private let unread: ChannelUnread?
    private let firstUnread: Int64?
    private let loadedForeign: [Int64]
    private let loadedSeqs: [Int64]
    private let foreignFromEnd: [Int64: Int]

    public init(
        unread: ChannelUnread?, messages: [SeqAuthorship], currentUserID: String?, liveReachesEnd: Bool
    ) {
        self.unread = unread
        firstUnread = firstUnreadPosition(unread: unread, messages: messages, currentUserID: currentUserID)
        guard let unread, let currentUserID else {
            loadedForeign = []
            loadedSeqs = []
            foreignFromEnd = [:]
            return
        }
        let me = currentUserID.lowercased()
        let loaded = uniqueBySeq(messages, currentUserID: currentUserID)
        loadedSeqs = loaded.map(\.seq)
        loadedForeign = loaded
            .filter { $0.authorId.lowercased() != me && $0.seq > unread.lastReadSeq }
            .map(\.seq)
        var counts: [Int64: Int] = [:]
        if liveReachesEnd, let newest = loaded.last?.seq {
            var foreign = 0
            var offset: Int64 = 0
            for message in loaded.reversed() {
                guard newest - message.seq == offset else { break }
                if message.authorId.lowercased() != me { foreign += 1 }
                counts[message.seq] = foreign
                offset += 1
            }
            foreignFromEnd = counts
        } else {
            foreignFromEnd = [:]
        }
    }

    /// How many of the ascending [seqs] lie before [seq].
    private static func count(_ seqs: [Int64], before seq: Int64) -> Int {
        var low = 0
        var high = seqs.count
        while low < high {
            let middle = (low + high) / 2
            if seqs[middle] < seq { low = middle + 1 } else { high = middle }
        }
        return low
    }

    /// [readHere]: messages of other people up to [readThroughSeq] that the total still counts.
    public func count(firstVisibleSeq: Int64?, readThroughSeq: Int64?, readHere: Int = 0) -> Int {
        guard let unread, let firstUnread, let firstVisibleSeq else { return 0 }
        let pointer = unread.lastReadSeq
        let next = max(readThroughSeq ?? 0, pointer) + 1
        // Nothing unread lies above the first unread position, whatever is loaded after it.
        if firstVisibleSeq <= next || firstVisibleSeq <= firstUnread { return 0 }
        let provenAbove = Self.count(loadedForeign, before: firstVisibleSeq) - Self.count(loadedForeign, before: next)
        // seq is gapless: as many rows as positions means there is no hole.
        let loadedAbove = Self.count(loadedSeqs, before: firstVisibleSeq) - Self.count(loadedSeqs, before: next)
        if Int64(loadedAbove) == firstVisibleSeq - next { return provenAbove }
        // The rows read may be gone from the page; the total has them until the server's answer.
        let total = max(0, unread.unreadCount - readHere)
        guard let below = foreignFromEnd[firstVisibleSeq] else { return max(provenAbove, total) }
        let totalThroughNext = foreignFromEnd[next] ?? total
        return max(provenAbove, totalThroughNext - below)
    }
}

/// Looks for the last message that a server count of unread messages has.
struct CountedEnd {
    /// Everything up to here was there at the count.
    private(set) var end: Int64
    /// Messages of other people still to be found.
    private(set) var left: Int
    private let me: String

    init(_ proven: ProvenUnread, currentUserID: String) {
        end = proven.pointer
        left = proven.count
        me = currentUserID.lowercased()
    }

    /// Goes on over the ascending [rows] after `end`. A position without a row may be anybody's: it
    /// ends the walk or, with [holes], counts as somebody else's, so that `end` is never too far.
    mutating func pass(_ rows: some Sequence<SeqAuthorship>, holes: Bool) {
        for row in rows where left > 0 && row.seq > end {
            let missing = row.seq - end - 1
            if missing > 0 {
                guard holes else { return }
                guard missing < left else {
                    end += Int64(left)
                    left = 0
                    return
                }
                left -= Int(missing)
            }
            end = row.seq
            if row.authorId.lowercased() != me { left -= 1 }
        }
    }
}

/// What the unread bar says.
public enum UnreadBar: Equatable, Sendable {
    /// So many were skipped above the screen.
    case above(Int)
    /// So many are left after "Mark all read".
    case left(Int)
    /// Something is left after it, and no count has it yet.
    case uncounted
}

/// The seq above which the frozen «New» divider stands. Own rows immediately after the pointer
/// were never unread, so the divider advances over them only while contiguous loaded rows prove
/// authorship; a gap stops that proof at the conservative first position.
public func newDividerSeq(
    messages: [SeqAuthorship], firstUnreadSeq: Int64?, hasOlder: Bool, currentUserID: String?
) -> Int64? {
    guard let firstUnreadSeq, let currentUserID else { return nil }
    let rows = uniqueBySeq(messages, currentUserID: currentUserID)
    guard let firstIndex = rows.firstIndex(where: { $0.seq >= firstUnreadSeq }) else { return nil }
    let first = rows[firstIndex]
    guard firstIndex > 0 || !hasOlder else { return nil }

    var target = first
    guard first.seq == firstUnreadSeq else { return target.seq }
    let me = currentUserID.lowercased()
    var expected = firstUnreadSeq
    var index = firstIndex
    while index < rows.count, rows[index].seq == expected {
        if rows[index].authorId.lowercased() != me {
            target = rows[index]
            break
        }
        expected += 1
        index += 1
    }
    return target.seq
}
