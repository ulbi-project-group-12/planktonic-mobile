import Foundation

/// Asks the server about the channels the reader may have lost without the app hearing of it (UL-945): a
/// noted one (`LeaveNotes`), one that the lists no longer have, and one that an earlier run left unsent
/// messages in. A list is only the reason to ask: what is on the device goes when the server says so of the
/// channel itself.
///
/// | The server says | Then |
/// |---|---|
/// | `channel.not_found`, and nothing changed since the question | as `channel:removed` |
/// | the same, of a channel removed before and not seen since | nothing goes, it only closes (UL-1084) |
/// | the same, but something changed | nothing goes, asked again |
/// | the channel can be read | nothing goes, and its note is over; a newer note is asked about again |
/// | anything else, or nothing | nothing goes, asked again |
///
/// Asked after every load of the lists and on every connect, one channel at a time. After an unclear answer
/// a channel waits 10 s, doubled up to 10 minutes; a connect ends that wait, but not the server's own after a
/// 429. A readable one that the lists lack (of another workspace), or one whose removal was known, is asked about
/// again after 10 minutes at the earliest. A channel that has just gone from the lists is asked about at once.
@MainActor
final class LostChannels {
    enum Answer {
        case settled, readable, unclear
        /// Lost, as was known: what is there was written since.
        case known
        /// A 429: no channel asks before `Outbox.questionsHeldUntil`.
        case limited
        /// No connection, for the other channels neither, or the sign-in is over.
        case none
    }

    private struct Pause {
        let until: ContinuousClock.Instant
        let length: Duration
        /// Nobody has to ask for the next question.
        let retries: Bool
    }

    static let firstPause: Duration = .seconds(10)
    static let longestPause: Duration = .seconds(600)

    private weak var directory: ChannelDirectory?
    private let clock: any PauseClock
    private var pauses: [String: Pause] = [:]
    private var pass: Task<Void, Never>?
    /// Something asked while a pass was under way.
    private var again = false
    private var timer: Task<Void, Never>?
    private var connected = true

    init(directory: ChannelDirectory, clock: any PauseClock) {
        (self.directory, self.clock) = (directory, clock)
    }

    /// For tests.
    var isAsking: Bool { pass != nil }

    func ask() {
        directory?.retryNotes()
        askNow()
    }

    /// At the start, leaves the notes alone: ones that could not be read a moment ago get more time.
    func askNow() {
        guard pass == nil else { return again = true }
        guard !due.isEmpty else { return schedule() }
        pass = Task { [weak self] in await self?.run() }
    }

    func noteConnected() {
        connected = true
        pauses = pauses.filter { !$0.value.retries }
        ask()
    }

    /// The next connect asks.
    func noteDisconnected() {
        connected = false
        timer?.cancel()
        timer = nil
    }

    /// The lists have just lost these, which is news: an answer from before says nothing, and nobody waits.
    func noteMissing(_ ids: [String]) {
        for id in ids { pauses[id] = nil }
    }

    /// The server has just said what there was to ask: that the channel can be read, or once more that it is lost, also
    /// to a leave.
    func noteKnown(_ id: String) {
        pauses[id] = Pause(until: clock.now + Self.longestPause, length: .zero, retries: false)
    }

    /// A leave has just ended without a clear answer.
    func askLater(about id: String) {
        postpone(id)
        schedule()
    }

    /// Signed out.
    func reset() {
        for task in [pass, timer] { task?.cancel() }
        (pass, timer, again, pauses) = (nil, nil, false, [:])
    }

    /// Nil once it is over.
    private var limitedUntil: ContinuousClock.Instant? {
        directory?.questionsHeldUntil.flatMap { $0 > clock.now ? $0 : nil }
    }

    private var due: [String] {
        guard limitedUntil == nil else { return [] }
        return (directory?.possiblyLost ?? []).filter { id in pauses[id].map { $0.until <= clock.now } ?? true }.sorted()
    }

    private func run() async {
        var goesOn = true
        repeat {
            again = false
            for id in due {
                let answer = await directory?.askWhetherLost(id) ?? .none
                guard !Task.isCancelled else { return }
                switch answer {
                case .settled: pauses[id] = nil
                case .readable, .known: noteKnown(id)
                case .unclear: postpone(id)
                case .none, .limited:
                    postpone(id)
                    goesOn = false
                }
                if !goesOn { break }
            }
        } while again && goesOn
        pass = nil
        schedule()
    }

    private func postpone(_ id: String) {
        let length = pauses[id].flatMap { $0.retries ? min($0.length * 2, Self.longestPause) : nil } ?? Self.firstPause
        pauses[id] = Pause(until: clock.now + length, length: length, retries: true)
    }

    private func schedule() {
        timer?.cancel()
        timer = nil
        let waiting = directory?.possiblyLost ?? []
        var times = pauses.filter { $0.value.retries && waiting.contains($0.key) }.values.map(\.until)
        if let limitedUntil, !waiting.isEmpty {
            // Also for those the pass did not come to.
            times = [limitedUntil]
        }
        guard connected, let next = times.min() else { return }
        timer = Task { [weak self, clock] in
            await clock.pause(until: next)
            guard !Task.isCancelled else { return }
            self?.timer = nil
            self?.ask()
        }
    }
}
