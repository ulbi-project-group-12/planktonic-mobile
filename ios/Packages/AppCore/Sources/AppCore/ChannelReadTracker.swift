import Foundation

/// One channel visit's contiguous reading state (UL-769). A foreign row counts after a full pause
/// on screen in the active app; the reader's own rows never need that pause and never block. The
/// frontier moves only from the stored pointer through positions proven foreign-read or own, so
/// rows seen after a jump are remembered for the visit but are not sent before the stretch reaches
/// them.
@MainActor
public final class ChannelReadTracker {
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
    /// Positions the feed has proven to be the reader's own messages.
    private var knownOwn: Set<Int64> = []
    private var active: Bool
    /// The newest value the server is known to have accepted (or already had).
    private var confirmed: Int64
    /// The newest value a request was started for; a failure rolls it back to `confirmed`.
    private var attempted: Int64
    /// A failed value is not sent again by the cooldown alone: that would be a tight loop. A new
    /// contiguous advance, a return to the app, a reconnect or leaving the channel retries it.
    private var failedThrough: Int64?
    /// Asked for by one of those. It outlives a mark still under way: if that one fails, the retry
    /// follows, once.
    private var retryRequested = false
    private var coolingDown = false
    private var disposed = false

    private let dwellPause: Duration
    private let sendPause: Duration
    private let clock: any PauseClock
    private let send: @MainActor (Int64) async throws -> Void
    private let onReadThrough: @MainActor (Int64) -> Void

    public init(
        active: Bool,
        readThroughSeq: Int64?,
        dwellPause: Duration,
        sendPause: Duration,
        clock: any PauseClock,
        send: @escaping @MainActor (Int64) async throws -> Void,
        onReadThrough: @escaping @MainActor (Int64) -> Void = { _ in }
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

    /// The app's foreground state. Time in the background does not count toward the pause.
    public func setActive(_ next: Bool) {
        guard !disposed, active != next else { return }
        // What was read before leaving goes out now: iOS may freeze or kill the app before the
        // cooldown ends, and the messages would come back as unread.
        if !next, readThrough > attempted, failedThrough != readThrough { sendFrontier() }
        active = next
        if next {
            for seq in Array(rows.keys) { startDwell(seq) }
        } else {
            stopPauses()
        }
        if next { retryFailed() }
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
        // The server has this position, even when this visit had already read that far: a mark that
        // failed on this device needs no second try.
        confirmed = max(confirmed, seq)
        attempted = max(attempted, seq)
        if failedThrough.map({ $0 <= seq }) == true { failedThrough = nil }
        guard seq > readThrough else { return }
        readThrough = seq
        seenForeign = seenForeign.filter { $0 > seq }
        knownOwn = knownOwn.filter { $0 > seq }
        rows = rows.filter { $0.key > seq }
        // Rows read ahead in this visit count as soon as the stored stretch reaches them; an
        // explicit mark from another device is one way the stretch can move without a row here.
        advance()
    }

    /// Sends a failed frontier again now. This is deliberately event-driven (returning to the app,
    /// a reconnect, leaving the channel), never a timer loop.
    public func retryFailed() {
        guard !disposed, active else { return }
        retryRequested = true
        flush()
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

    /// Stops the tracker. What was read and not sent yet goes out now, unless [sending] is false:
    /// after a sign-out the shared client would sign the mark as whoever signs in next.
    public func dispose(sending: Bool = true) {
        guard !disposed else { return }
        stopPauses()
        disposed = true
        if sending, readThrough > attempted {
            let value = readThrough
            attempted = value
            Task { @MainActor [send] in try? await send(value) }
        }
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
            // Behind the frontier a row has nothing left to prove.
            rows[next] = nil
            moved = true
        }
        if moved {
            retryRequested = false
            onReadThrough(readThrough)
            flush()
        }
    }

    private func flush() {
        guard !disposed, ready, active, !coolingDown, readThrough > attempted else { return }
        if failedThrough == readThrough, !retryRequested { return }
        retryRequested = false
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
        let value = readThrough
        attempted = value
        Task { [weak self] in
            guard let self else { return }
            do {
                try await self.send(value)
                self.confirmed = max(self.confirmed, value)
                if self.failedThrough == value { self.failedThrough = nil }
            } catch {
                if self.attempted == value {
                    self.attempted = self.confirmed
                    self.failedThrough = value
                    if self.retryRequested { self.flush() }
                }
            }
        }
    }
}
