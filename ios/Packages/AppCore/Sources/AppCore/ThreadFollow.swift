/// Whether a list stays at its end, and for an open thread how many new replies wait below a reader who
/// is not there (UL-599).
public struct ThreadFollow: Equatable, Sendable {
    /// The reader is at the end: a new reply scrolls into view.
    public private(set) var following = false
    /// The newest reply that was on screen, or that the thread had when it opened: no news.
    private var seen: Int?

    public init() {}

    /// The list was scrolled, or its content became taller by [growth]. Growing takes nobody away from the
    /// end, and shrinking brings nobody there. While a page is [loading] nothing does: a reader who asked
    /// for it keeps their place.
    public mutating func moved(atEnd: Bool, growth: Double, loading: Bool = false) {
        guard growth >= 0 else { return }
        if atEnd {
            if !loading { following = true }
        } else if growth == 0 {
            following = false
        }
    }

    /// The reader asked for the next page: they read on from where they are.
    public mutating func stay() { following = false }

    /// The reader asked for the newest reply.
    public mutating func goToEnd() { following = true }

    /// The thread is on screen as it is now.
    public mutating func shown(loadedThrough: Int, newestKnown: Int) {
        guard let seen else { return self.seen = newestKnown }
        if following { self.seen = max(seen, loadedThrough) }
    }

    /// New replies the reader has not come to. Own ones, written elsewhere, are none; whose a reply is
    /// that is not loaded is not known.
    public func newCount(in replies: [ThreadReply], newestKnown: Int, readerID: String) -> Int {
        guard let seen, newestKnown > seen else { return 0 }
        let own = replies.reversed().prefix { $0.threadSeq > seen }.count { $0.message.authorId == readerID }
        return newestKnown - seen - own
    }
}

/// What stands under the messages of a feed, their thread lines and reactions: how many, and between
/// which rows.
public struct FeedRowLines: Equatable, Sendable {
    public let last: String?
    private let first: String?
    private let threads: Int
    /// Each may begin another row of them.
    private let reactions: Int

    public init(_ rows: [FeedMessage], reactions: (FeedMessage) -> [Reaction]) {
        first = rows.first?.id
        last = rows.last?.id
        threads = rows.count { ($0.thread?.replyCount ?? 0) > 0 }
        self.reactions = rows.reduce(0) { $0 + reactions($1).count }
    }

    /// One came under a row that was there: not with a page of older rows or a new message.
    public func grew(since old: FeedRowLines) -> Bool {
        first == old.first && last == old.last && (threads > old.threads || reactions > old.reactions)
    }
}
