import Foundation
import Observation

/// Getting back in without the authenticator and the recovery codes (UL-722), for one sign-in that
/// waits for its second factor. It asks the server for the recovery letter; two-factor authentication
/// is switched off later, on the server, unless the letter's link cancels that. The request does not
/// spend the ticket, so the code step goes on working.
///
/// Every ticket gets its own object: a late answer about an older sign-in cannot touch a newer one.
@MainActor
@Observable
public final class TwoFactorRecovery {
    public enum Request: Equatable, Sendable {
        case notSent
        /// The letter is out. [executeAt] is when two-factor authentication goes off; nil when the
        /// server's time could not be read.
        case sent(executeAt: Date?)
    }

    /// The longest wait shown as a running countdown, as in the code form. The daily limit can last hours.
    public nonisolated static let maxCountdownSeconds = 60

    /// Shown in place of the code entry.
    public private(set) var isOpen = false
    public private(set) var request = Request.notSent
    public private(set) var busy = false
    /// Why the last request was refused; it goes with the screen.
    public private(set) var failure: AuthFailure?
    /// A letter may be out although no request was accepted: `.recoveryUnconfirmed`, or
    /// `.recoveryMailUnavailable`, which the server also answers after sending one. It stays for the ticket,
    /// beside a later refusal, until a letter is known to be sent.
    public private(set) var warning: AuthFailure?
    /// The server's Retry-After is running: nothing is sent until it is over.
    public var isWaiting: Bool { waitUntil != nil }

    let ticket: String
    private var waitUntil: ContinuousClock.Instant?
    private var showsCountdown = false
    private let session: SessionStore
    private let clock: any PauseClock

    init(ticket: String, session: SessionStore, clock: any PauseClock) {
        self.ticket = ticket
        self.session = session
        self.clock = clock
    }

    public func open() { isOpen = true }

    /// Back to the code entry, also while a request is out: a stalled one must not hold the user here.
    /// A refusal goes with the screen; the server's wait and the warning stay.
    public func close() {
        isOpen = false
        if !isWaiting { failure = nil }
    }

    /// Seconds left of a wait short enough to count down; nil without one.
    public var countdown: Int? {
        guard let waitUntil, showsCountdown else { return nil }
        return max(1, Int((clock.now.duration(to: waitUntil) / .seconds(1)).rounded(.up)))
    }

    /// Asks for the letter. True when the ticket turned out to be spent or expired and its code step
    /// was left: the sign-in starts again from the first factor. An answer that comes after `close` never
    /// disturbs the code entry; a letter that went out shows when the recovery is opened again.
    public func send() async -> Bool {
        // `busy` is set before the first suspension: a second tap sends nothing.
        guard !busy, !isWaiting, request == .notSent, session.twoFactorTicket == ticket else { return false }
        busy = true
        failure = nil
        let result = await session.requestTwoFactorRecovery(ticket: ticket)
        busy = false
        switch result {
        case .success(let executeAt):
            request = .sent(executeAt: executeAt)
            warning = nil
        case .failure(.twoFactorExpired):
            // Back at the code entry, a code on its way may be what spent the ticket: that sign-in goes on,
            // and an expired ticket shows with the next code or request.
            guard isOpen else { return false }
            // False when a newer sign-in has taken the step meanwhile: that one stays.
            return session.leaveTwoFactor(ticket: ticket)
        case .failure(.rateLimited(let seconds)):
            wait(seconds)
        case .failure(let possiblySent) where [.recoveryUnconfirmed, .recoveryMailUnavailable].contains(possiblySent):
            warning = possiblySent
        case .failure(let other):
            // Nobody is there to read it once the recovery is closed.
            failure = isOpen ? other : nil
        }
        return false
    }

    private func wait(_ seconds: Int?) {
        showsCountdown = seconds.map { $0 <= Self.maxCountdownSeconds } ?? false
        failure = showsCountdown || (seconds == nil && !isOpen) ? nil : .rateLimited(retryAfterSeconds: nil)
        // Without a time there is nothing to wait for: the user decides when.
        guard let seconds else { return }
        let deadline = clock.now + .seconds(seconds)
        waitUntil = deadline
        Task { [weak self, clock] in
            await clock.pause(until: deadline)
            self?.waitUntil = nil
            self?.failure = nil
        }
    }
}
