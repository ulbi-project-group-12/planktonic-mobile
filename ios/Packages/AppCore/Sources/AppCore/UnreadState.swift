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

/// One channel's unread counters: the server's last answer plus the live events since (UL-769).
///
/// A server count is an aggregate that does not say how far it reaches, so a message may be in the
/// count already when its own event is handled. Two facts settle most of it, because `seq` is
/// gapless and everything an answer counts lies below what it has not seen:
/// - a message whose event was handled before the request started is in the answer;
/// - the unread messages up to the newest known position are at most all positions above the
///   pointer except the reader's own known ones (`ceiling`).
/// Where they do not decide, the count stays on the high side: too low would hide a message.
/// Only an event that never came can leave it too low, and then `mayBeTooLow` says so.
struct UnreadLedger: Equatable, Sendable {
    private(set) var state: ChannelUnread?
    /// The last pointer the server named. The local one may be ahead of it, over own messages only.
    private var serverPointer: Int64 = 0
    /// The count it named there. At one pointer it only grows (a deleted message keeps its
    /// position), so a smaller one is an older snapshot.
    private var serverUnread = 0
    /// The last read came without some of its counts, so `state` holds an estimate until a server
    /// answer at that pointer names them.
    private var isEstimate = false

    /// Every message up to here was there when a server answer in `state` was computed.
    private var coveredThrough: Int64 = 0

    private struct Arrival: Equatable, Sendable {
        /// The directory's event clock when the event was handled.
        let at: Int
        /// The server's counts in `state` are known to include this message.
        var counted = false
    }

    private var foreign: [Int64: Arrival] = [:]
    /// The reader's own positions, with the event clock as above.
    private var own: [Int64: Int] = [:]
    private var mentions: Set<Int64> = []

    enum Change: Equatable, Sendable {
        case none
        case exact
        /// The count may be too high; only a fresh list answer can tell.
        case uncertain
    }

    /// Every position from the pointer to the newest known one is known.
    private var positionsAreComplete: Bool {
        guard let pointer = state?.lastReadSeq, let newest = newestKnown else { return true }
        let known = foreign.keys.count { $0 > pointer } + own.keys.count { $0 > pointer }
        return Int64(known) >= newest - pointer
    }

    /// Positions no event and no answer told about lie below a known one: their events were lost (the
    /// phone was offline), or are still to come. Only a list answer can tell, and one that is asked
    /// for now closes the hole.
    var mayBeTooLow: Bool {
        guard let pointer = state?.lastReadSeq, let newest = newestKnown else { return false }
        let covered = max(pointer, coveredThrough)
        let known = foreign.keys.count { $0 > covered } + own.keys.count { $0 > covered }
        return Int64(known) < newest - covered
    }

    /// The newest position proven to exist: handled live, or counted by a server answer. Not simply
    /// the pointer plus the count, which may be too high.
    var provenEnd: Int64 { max(state?.lastReadSeq ?? 0, coveredThrough, newestKnown ?? 0) }

    private var newestKnown: Int64? {
        [foreign.keys.max(), own.keys.max()].compactMap { $0 }.max()
    }

    /// The most unread messages there can be between [pointer] and the newest known position.
    private func ceiling(above pointer: Int64) -> Int {
        guard let newest = newestKnown, newest > pointer else { return 0 }
        return Int(newest - pointer) - own.keys.count { $0 > pointer }
    }

    /// `message:new` from somebody else, or the message behind a `mention:new`. At most one is
    /// added per position, and none when the count already covers it. `uncertain` when the server's
    /// count may have included the message: how long ago it answered proves nothing.
    mutating func message(_ seq: Int64, mentionsReader: Bool = false, at clock: Int) -> Change {
        let first = foreign[seq] == nil
        if first { foreign[seq] = Arrival(at: clock) }
        let firstMention = mentionsReader && mentions.insert(seq).inserted
        guard first || firstMention, let state, seq > state.lastReadSeq else { return .none }
        var unread = state.unreadCount
        let covered = seq <= coveredThrough
        if first, !covered, unread < ceiling(above: state.lastReadSeq) { unread += 1 }
        let added = firstMention && foreign[seq]?.counted != true
        let next = ChannelUnread(
            lastReadSeq: state.lastReadSeq, unreadCount: unread,
            mentionCount: min(state.mentionCount + (added ? 1 : 0), unread))
        guard next != state else { return .none }
        self.state = next
        // The answer that covers the position may have counted the mention too.
        if added, covered { return .uncertain }
        return unread > state.unreadCount && !positionsAreComplete ? .uncertain : .exact
    }

    /// The reader's own message: it moves the pointer only when known consecutive own positions
    /// prove that nothing foreign lies between.
    mutating func ownMessage(_ seq: Int64, at clock: Int) -> ChannelDirectory.OwnMessageEffect {
        if own[seq] == nil { own[seq] = clock }
        guard let state else { return .absent }
        let pointer = state.lastReadSeq
        guard seq > pointer else { return .blocked }
        if foreign.keys.contains(where: { $0 > pointer && $0 < seq }) {
            return pointer == 0 ? .uncertain : .blocked
        }
        var target = pointer
        while own[target + 1] != nil { target += 1 }
        guard target >= seq else { return .uncertain }
        self.state = ChannelUnread(
            lastReadSeq: target, unreadCount: state.unreadCount, mentionCount: state.mentionCount)
        prune(through: target)
        return .moved
    }

    /// A mark's answer, whose request started at [requestedAt] on the event clock, or
    /// `read:updated`, which has no request: nothing says which live messages above the pointer the
    /// server had seen then, so all of them may be missing from its count.
    /// Only a newer pointer counts, or exact counts that `settles` accepts.
    mutating func read(
        through pointer: Int64, unreadCount: Int?, mentionCount: Int?, requestedAt: Int? = nil
    ) -> Change {
        guard let state else { return .none }
        guard pointer > state.lastReadSeq else {
            guard let unreadCount, let mentionCount, settles(pointer, unreadCount) else { return .none }
            // Only own messages lie between this pointer and a local one ahead of it.
            let change = answer(
                ChannelUnread(
                    lastReadSeq: state.lastReadSeq, unreadCount: unreadCount, mentionCount: mentionCount),
                requestedAt: requestedAt)
            serverPointer = pointer
            return change
        }
        // Without a mention count the old one stands, less what is known to be read.
        let readMentions = mentions.count { $0 > state.lastReadSeq && $0 <= pointer }
        let keptMentions = max(0, state.mentionCount - readMentions)
        guard let unreadCount else {
            // An older api sends no count: subtract what is known to be read, never a distance.
            serverPointer = pointer
            serverUnread = 0
            isEstimate = true
            let read = foreign.keys.count { $0 > state.lastReadSeq && $0 <= pointer }
            let readOwn = own.keys.count { $0 > state.lastReadSeq && $0 <= pointer }
            // A position nobody told about may have been unread: the count stays high, and a list
            // answer has to settle it.
            let complete = Int64(read + readOwn) >= pointer - state.lastReadSeq
            let unread = max(0, state.unreadCount - read)
            self.state = ChannelUnread(
                lastReadSeq: pointer, unreadCount: unread,
                mentionCount: min(mentionCount ?? keptMentions, unread))
            prune(through: pointer)
            return complete || unread == 0 ? .exact : .uncertain
        }
        if let mentionCount {
            return answer(
                ChannelUnread(lastReadSeq: pointer, unreadCount: unreadCount, mentionCount: mentionCount),
                requestedAt: requestedAt)
        }
        let change = answer(
            ChannelUnread(lastReadSeq: pointer, unreadCount: unreadCount, mentionCount: min(keptMentions, unreadCount)),
            requestedAt: requestedAt)
        isEstimate = true
        // The server said nothing about mentions: one whose event is still to come is not counted.
        for seq in foreign.keys { foreign[seq]?.counted = false }
        guard let counted = self.state else { return change }
        let left = min(keptMentions, counted.unreadCount)
        self.state = ChannelUnread(
            lastReadSeq: counted.lastReadSeq, unreadCount: counted.unreadCount, mentionCount: left)
        return left > 0 ? .uncertain : change
    }

    /// Whether exact counts at [pointer], no newer than the local one, still say something new: the
    /// local ones are an estimate, or fewer were counted there. An equal or smaller count is no
    /// newer than what `state` holds.
    private func settles(_ pointer: Int64, _ unreadCount: Int) -> Bool {
        guard pointer >= serverPointer else { return false }
        return isEstimate ? unreadCount >= serverUnread : unreadCount > serverUnread
    }

    /// A list answer whose request started at [requestedAt] on the event clock.
    mutating func loaded(_ answer: ChannelUnread, requestedAt: Int) -> Change {
        guard let state else { return self.answer(answer, requestedAt: requestedAt) }
        guard state.lastReadSeq > answer.lastReadSeq else {
            if answer.lastReadSeq == state.lastReadSeq, answer.unreadCount < serverUnread { return .none }
            return self.answer(answer, requestedAt: requestedAt)
        }
        // The local pointer is newer than the snapshot, and so are its counts; unless only own
        // messages lie between the two, which change no count.
        guard answer.lastReadSeq >= serverPointer, answer.unreadCount >= serverUnread else { return .none }
        let named = answer.lastReadSeq
        let change = self.answer(
            ChannelUnread(
                lastReadSeq: state.lastReadSeq, unreadCount: answer.unreadCount, mentionCount: answer.mentionCount),
            requestedAt: requestedAt)
        serverPointer = named
        return change
    }

    /// The channel is no longer listed; its known positions stay for when it returns.
    mutating func unlist() { state = nil }

    private mutating func answer(_ server: ChannelUnread, requestedAt: Int?) -> Change {
        serverPointer = server.lastReadSeq
        serverUnread = server.unreadCount
        isEstimate = false
        prune(through: server.lastReadSeq)
        // So many unread messages need as many positions. And a message handled before the request
        // was there with everything below it.
        coveredThrough = max(coveredThrough, server.lastReadSeq + Int64(server.unreadCount))
        if let requestedAt {
            let seen = foreign.filter { $0.value.at <= requestedAt }.map(\.key)
                + own.filter { $0.value <= requestedAt }.map(\.key)
            coveredThrough = max(coveredThrough, seen.max() ?? 0)
        }
        let late = foreign.filter { requestedAt == nil || $0.value.at > requestedAt! }.keys
        let possible = min(server.unreadCount + late.count, ceiling(above: server.lastReadSeq))
        let complete = possible <= server.unreadCount
        for seq in foreign.keys where complete || !late.contains(seq) { foreign[seq]?.counted = true }
        guard !complete else {
            state = server
            return .exact
        }
        for seq in late { foreign[seq]?.counted = false }
        state = ChannelUnread(
            lastReadSeq: server.lastReadSeq, unreadCount: possible,
            mentionCount: min(server.mentionCount + mentions.count { late.contains($0) }, possible))
        return positionsAreComplete ? .exact : .uncertain
    }

    private mutating func prune(through seq: Int64) {
        foreign = foreign.filter { $0.key > seq }
        own = own.filter { $0.key > seq }
        mentions = mentions.filter { $0 > seq }
    }
}
