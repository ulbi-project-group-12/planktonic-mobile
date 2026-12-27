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

/// What stands under each message of a feed: its thread line, its reactions and its tasks.
public struct FeedRowLines: Equatable, Sendable {
    private struct Lines: Equatable {
        var threads = 0
        /// Each may begin another row of them.
        var reactions = 0
        var tasks = 0
    }

    public let last: String?
    private let first: String?
    private var lines: [String: Lines] = [:]

    public init(_ rows: [FeedMessage], reactions: (FeedMessage) -> [Reaction], tasks: (FeedMessage) -> [MessageTask] = { _ in [] }) {
        first = rows.first?.id
        last = rows.last?.id
        for row in rows {
            let under = Lines(
                threads: (row.thread?.replyCount ?? 0) > 0 ? 1 : 0, reactions: reactions(row).count, tasks: tasks(row).count)
            if under != Lines() { lines[row.id] = under }
        }
    }

    /// One came under a row, whatever went from another: not with a page of older rows or a new message.
    public func grew(since old: FeedRowLines) -> Bool {
        guard first == old.first, last == old.last else { return false }
        return lines.contains { id, now in
            let before = old.lines[id] ?? Lines()
            return now.threads > before.threads || now.reactions > before.reactions || now.tasks > before.tasks
        }
    }
}
