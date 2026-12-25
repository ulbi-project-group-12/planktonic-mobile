import Foundation

/// A channel's contiguous reading state (UL-769). A foreign row counts after a full pause
/// on screen in the active app; the reader's own rows never need that pause and never block. The
/// frontier moves only from the stored pointer through positions proven foreign-read or own, so
/// rows seen after a jump are remembered for the visit but are not sent before the stretch reaches
/// them.
///
/// After a mark fails nothing is sent for a pause that each further failure doubles, from `markRetry`
/// to `longestMarkRetry` (UL-838); then the furthest position read by that time goes out.
/// `retryFailed` ends the pause. A position refused for good (not `canRetry`) is not sent again by the
/// pause alone, only by `retryFailed` or as part of a further one.
@MainActor
public final class ChannelReadTracker {
    /// The pause after a first failure, and the longest one: the web's numbers.
    static let markRetry: Duration = .seconds(2)
    static let longestMarkRetry: Duration = .seconds(30)

    public private(set) var readThrough: Int64
    /// Whether the stored pointer is known at all. Until then a row may be watched, but its pause
    /// does not start: guessing a pointer could mark skipped history read.
    public private(set) var ready: Bool

    private struct Row {
        /// When the pause on screen is over. Nil while it is not running.
        var due: ContinuousClock.Instant?
        var read = false
    }

    private var rows: [Int64: Row] = [:]
    /// For tests: what is still remembered.
    var trackedRows: [Int64] { rows.keys.sorted() }
    /// One timer for all rows: it wakes for the next due one. A row that left does not stop it; the
    /// wake-up then finds nothing due and waits for the next.
    private var timer: Task<Void, Never>?
    /// Foreign rows whose full pause is done, including ones beyond a gap.
    private var seenForeign: Set<Int64> = []
    /// Foreign rows behind the frontier that the stored pointer has not reached: a server count above
    /// that pointer still has them.
    private var unconfirmedForeign: Set<Int64> = []
    var unconfirmedReads: Int { unconfirmedForeign.count }
    /// Positions the feed has proven to be the reader's own messages.
    private var knownOwn: Set<Int64> = []
    private var active: Bool
    /// The newest value the server is known to have accepted (or already had).
    private var confirmed: Int64
    /// The newest value a request was started for; a failure rolls it back to `confirmed`.
    private var attempted: Int64
    /// Running after a failed mark; nothing is sent meanwhile.
    private var retry: Task<Void, Never>?
    private var nextRetryPause = ChannelReadTracker.markRetry
    /// The position of the last mark that started a pause.
    private var failed: Int64 = 0
    /// The position of a mark that is not repeated by itself.
    private var refused: Int64?
    /// Grows with `retryFailed`: a mark sent before one says nothing about the time after it, so when
    /// it fails, the retry follows at once.
    private var round = 0
    /// What was read before the reader left the app still has its one attempt, when the pause ends.
    private var lastTry = false
    /// The reader left the channel: a mark gets one attempt, not a loop nobody watches.
    private var left = false
    private var coolingDown = false
    private var disposed = false

    private let dwellPause: Duration
    private let sendPause: Duration
    private let clock: any PauseClock
    private let send: @MainActor (Int64) async throws -> Void
    private let onReadThrough: @MainActor (Int64) -> Void
    /// Whether the same mark can get through later, after it failed with this.
    private let canRetry: @MainActor (any Error) -> Bool

    public init(
        active: Bool,
        readThroughSeq: Int64?,
        dwellPause: Duration,
        sendPause: Duration,
        clock: any PauseClock,
        send: @escaping @MainActor (Int64) async throws -> Void,
        onReadThrough: @escaping @MainActor (Int64) -> Void = { _ in },
        canRetry: @escaping @MainActor (any Error) -> Bool = { _ in true }
    ) {
        self.active = active
        readThrough = readThroughSeq ?? 0
        ready = readThroughSeq != nil
        confirmed = readThroughSeq ?? 0
        attempted = readThroughSeq ?? 0
        self.dwellPause = dwellPause
        self.sendPause = sendPause
        self.clock = clock
        self.send = send
        self.onReadThrough = onReadThrough
        self.canRetry = canRetry
    }

    /// A row entered or left the screen. Rows are keyed by seq: a channel has exactly one message
    /// at a position, tombstones included.
    public func update(seq: Int64, onScreen: Bool) {
        guard !disposed else { return }
        if !onScreen {
            if var row = rows[seq] {
                row.due = nil
                rows[seq] = row.read ? row : nil
            }
            return
        }
        guard seq > readThrough else { return }
        if rows[seq] == nil { rows[seq] = Row() }
        startDwell(seq)
    }

    /// A loaded message is the reader's own, whether or not its row is ever visible.
    public func noteOwn(seq: Int64) {
        guard !disposed, seq > readThrough else { return }
        rows[seq] = nil
        knownOwn.insert(seq)
        // Without the stored pointer there is no contiguous start yet. Keep the authorship fact:
        // when the pointer arrives it may use this row, but until then nothing moves on a guess.
        if ready { advance() }
    }

    /// A visit starts: rows seen beyond a gap are forgotten. What was read and not marked yet is still
    /// owed, and a rotation does not cut the pause after a failure short. The return to a channel that
    /// was left does.
    public func beginVisit() {
        guard !disposed else { return }
        stopPauses()
        rows = [:]
        seenForeign = []
        guard left else { return }
        left = false
        retryFailed()
    }

    /// The reader left the channel: a mark that failed gets one more try, since nothing on screen
    /// will ask for it again.
    public func leave() {
        guard !disposed, !left else { return }
        left = true
        retryFailed()
    }

    /// Whether the reader sees the feed: the app is in front and nothing covers it. Time away does not
    /// count toward the pause on screen.
    public func setActive(_ next: Bool) {
        guard !disposed, active != next else { return }
        active = next
        lastTry = false
        if next {
            for seq in Array(rows.keys) { startDwell(seq) }
            flush()
            return
        }
        stopPauses()
        guard isOwed else { return }
        // What was read before leaving goes out now: iOS may freeze or kill the app before the
        // cooldown ends, and the messages would come back as unread. Only the pause after a failure
        // holds it back.
        if retry == nil { sendFrontier() } else { lastTry = true }
    }

    /// The stored read pointer moved forward (a mark reply, or `read:updated` from another
    /// device). Never backwards: the tracker keeps the furthest contiguous position it knows.
    public func setReadThrough(_ seq: Int64) {
        guard !disposed else { return }
        if !ready {
            ready = true
            readThrough = seq
            confirmed = max(confirmed, seq)
            attempted = max(attempted, seq)
            seenForeign = seenForeign.filter { $0 > seq }
            knownOwn = knownOwn.filter { $0 > seq }
            for row in Array(rows.keys) { startDwell(row) }
            advance()
            return
        }
        unconfirmedForeign = unconfirmedForeign.filter { $0 > seq }
        // The server has this position, even when this visit had already read that far: a mark that
        // failed on this device needs no second try.
        confirmed = max(confirmed, seq)
        attempted = max(attempted, seq)
        if seq >= failed { endPause() }
        // The last attempt was for what the reader had read: with nothing left of it, a message that
        // comes while they are away gets none.
        defer { if !isOwed { lastTry = false } }
        guard seq > readThrough else {
            // Something further may have waited for the end of that pause.
            flush()
            return
        }
        readThrough = seq
        seenForeign = seenForeign.filter { $0 > seq }
        knownOwn = knownOwn.filter { $0 > seq }
        rows = rows.filter { $0.key > seq }
        // Rows read ahead in this visit count as soon as the stored stretch reaches them; an
        // explicit mark from another device is one way the stretch can move without a row here.
        advance()
    }

    /// The connection or the reader is back: a failed frontier goes out now, and pauses start short
    /// again.
    public func retryFailed() {
        guard !disposed else { return }
        round += 1
        refused = nil
        endPause()
        flush()
    }

    /// The app is back in front. As `retryFailed`, but a feed that is still covered or not shown sends
    /// nothing before the reader sees it.
    public func noteAppReturned() {
        guard !left else { return }
        lastTry = false
        retryFailed()
    }

    /// The pause of [seq] finished. Internal rather than private so a test can decide the exact
    /// order of simultaneous pauses.
    func completeDwell(_ seq: Int64) {
        guard active, var row = rows[seq], !row.read else { return }
        row.due = nil
        row.read = true
        rows[seq] = row
        seenForeign.insert(seq)
        advance()
    }

    /// Stops the tracker and gives what was read and the server is not known to have. A mark still
    /// under way is no proof: it may not have left yet.
    @discardableResult
    public func dispose() -> Int64? {
        guard !disposed else { return nil }
        stopPauses()
        endPause()
        disposed = true
        return readThrough > confirmed ? readThrough : nil
    }

    private func startDwell(_ seq: Int64) {
        guard active, ready, !disposed, seq > readThrough, rows[seq]?.read == false,
            rows[seq]?.due == nil
        else { return }
        rows[seq]?.due = clock.now + dwellPause
        waitForNextRow()
    }

    /// Every pause has the same length, so a running timer already waits for the earliest row.
    private func waitForNextRow() {
        guard timer == nil, let next = rows.values.compactMap(\.due).min() else { return }
        timer = Task { [weak self, clock] in
            await clock.pause(until: next)
            guard !Task.isCancelled else { return }
            self?.completeDueRows()
        }
    }

    private func completeDueRows() {
        timer = nil
        let now = clock.now
        let due = rows.filter { $0.value.due.map { $0 <= now } == true }.keys.sorted()
        for seq in due { completeDwell(seq) }
        waitForNextRow()
    }

    private func stopPauses() {
        timer?.cancel()
        timer = nil
        for seq in Array(rows.keys) { rows[seq]?.due = nil }
    }

    /// Moves the contiguous frontier over positions proven foreign-read or own.
    private func advance() {
        var moved = false
        while true {
            let next = readThrough + 1
            let foreignRead = seenForeign.remove(next) != nil
            let own = knownOwn.remove(next) != nil
            guard foreignRead || own else { break }
            readThrough = next
            if !own { unconfirmedForeign.insert(next) }
            // Behind the frontier a row has nothing left to prove.
            rows[next] = nil
            moved = true
        }
        if moved {
            onReadThrough(readThrough)
            flush()
        }
    }

    /// Something was read that the server does not have, is not being told and has not refused.
    private var isOwed: Bool { readThrough > attempted && refused.map { readThrough > $0 } ?? true }

    /// Sends the owed frontier, at most once per cooldown and never during the pause after a failure.
    private func flush() {
        guard !disposed, active || left || lastTry, !coolingDown, retry == nil, isOwed else { return }
        lastTry = false
        coolingDown = true
        sendFrontier()
        let next = clock.now + sendPause
        Task { [weak self, clock] in
            await clock.pause(until: next)
            guard let self else { return }
            self.coolingDown = false
            self.flush()
        }
    }

    private func sendFrontier() {
        let (value, sentIn) = (readThrough, round)
        attempted = value
        Task { [weak self, send] in
            do {
                try await send(value)
                self?.noteSent(value)
            } catch {
                self?.noteFailed(value, error, sentIn: sentIn)
            }
        }
    }

    private func noteSent(_ value: Int64) {
        confirmed = max(confirmed, value)
        // A late answer to an older mark does not say that the failed one gets through now.
        if value >= failed { nextRetryPause = Self.markRetry }
    }

    private func noteFailed(_ value: Int64, _ error: any Error, sentIn: Int) {
        guard !disposed, attempted == value else { return }
        attempted = confirmed
        // The server has it after all (another device made the mark, or only the answer was lost), or
        // a reconnect or a return while this one was out asked for the retry.
        guard value > confirmed, sentIn == round else { return flush() }
        failed = value
        if left || !canRetry(error) { refused = value }
        pauseThenRetry()
    }

    private func pauseThenRetry() {
        let end = clock.now + nextRetryPause
        nextRetryPause = min(Self.longestMarkRetry, nextRetryPause * 2)
        retry?.cancel()
        retry = Task { [weak self, clock] in
            await clock.pause(until: end)
            // Cancelled: a newer pause may be in its place.
            guard !Task.isCancelled, let self else { return }
            self.retry = nil
            self.flush()
        }
    }

    private func endPause() {
        retry?.cancel()
        retry = nil
        nextRetryPause = Self.markRetry
    }
}
