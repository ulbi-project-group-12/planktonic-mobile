/// What the «N new» button counts while the reader is up in the history, and when the feed scrolls to
/// a new message by itself (UL-806).
public struct FeedArrivals: Equatable, Sendable {
    /// The newest row a jump or a forward page ended at; [token] tells two of them apart.
    public struct Baseline: Equatable, Sendable {
        public let token: Int
        public let seq: Int64?

        public init(token: Int, seq: Int64?) {
            self.token = token
            self.seq = seq
        }
    }

    public private(set) var unseen = 0
    private var newest: Int64?
    private var token = 0

    public init() {}

    /// The newest stored row is [seq] now. True: scroll to it. Seqs are gapless, so the distance
    /// between two newest ones is how many messages arrived.
    public mutating func newestChanged(to seq: Int64?, baseline: Baseline, follows: Bool) -> Bool {
        guard let seq else { return false }
        guard var seen = newest else {
            newest = seq
            token = baseline.token
            return false
        }
        var follows = follows
        if baseline.token != token {
            // The history was put elsewhere: up to there it is no arrival, and the reader stays.
            token = baseline.token
            seen = baseline.seq ?? seq
            unseen = 0
            follows = false
        }
        newest = seq
        if seq < seen { unseen = 0 }
        guard seq > seen else { return false }
        if follows {
            unseen = 0
        } else {
            unseen += Int(seq - seen)
        }
        return follows
    }

    /// Arrivals that waited below a window and are loaded now.
    public mutating func add(_ count: Int) {
        unseen += count
    }

    public mutating func clear() {
        unseen = 0
    }
}
