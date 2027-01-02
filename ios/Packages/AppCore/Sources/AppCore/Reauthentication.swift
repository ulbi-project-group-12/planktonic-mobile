import APIClient
import Foundation
import Observation

/// "Confirm it's you" (UL-589, UL-716), for any request the api may refuse with `auth.reauth_required`:
/// `confirmed` asks the person and repeats the request once. The screen of that request shows `state`
/// with `reauthenticationSheet`.
///
/// Each owner makes one of its own with the client of its sign-in, and passes on the end of its screen
/// (`cancel`) and of the sign-in (`retire`).
@MainActor
@Observable
public final class Reauthentication {
    /// How the account proves its owner (packages/contracts/src/auth/reauth.ts).
    public enum Method: String, Equatable, Sendable {
        case password
        /// For an account without a password.
        case emailCode = "email_code"
    }

    /// What is known of the letter with the code.
    public enum Letter: Equatable, Sendable {
        case sent
        /// The answer was lost, or one was sent a moment ago.
        case maybeSent
    }

    public enum Failure: Equatable, Sendable {
        /// The password or the code.
        case wrong
        /// The account proves itself the other way by now; its field is up.
        case otherMethod
        case tooManyAttempts
        case tooManyLetters
        case mailUnavailable
        case offline
        case general
    }

    /// The open question. What the person types is the sheet's own and never here.
    public struct State: Equatable, Sendable {
        /// Nil until read.
        public var method: Method?
        public var loading = true
        public var letter: Letter?
        /// A proof or the wish for a letter is out.
        public var busy = false
        public var failure: Failure?
        /// No proof, or no wish for a letter, before this moment.
        var retryAt: ContinuousClock.Instant?
        var resendAt: ContinuousClock.Instant?
    }

    /// Nil while nothing is asked.
    public private(set) var state: State?
    /// Set when the sign-in ends: nothing is asked, sent or repeated any more.
    @ObservationIgnored public private(set) var retired = false

    private let client: Client
    private let clock: any PauseClock
    @ObservationIgnored private var asked: Question?
    /// For the next time it is asked: the waits, and a letter whose code is still good.
    @ObservationIgnored private var kept = State()
    @ObservationIgnored private var letterGoodUntil: ContinuousClock.Instant?
    /// Counts the letters that may have been sent: a proof puts away only the one it was sent for.
    @ObservationIgnored private var letters = 0

    /// `REAUTH_CODE_TTL_MINUTES`.
    private static let codeLifetime: Duration = .seconds(10 * 60)

    public init(client: Client, clock: any PauseClock = SystemPauseClock()) {
        self.client = client
        self.clock = clock
    }

    /// Seconds until the next proof, or the next letter, may be sent; 0 for now.
    public var retryIn: Int { clock.secondsLeft(until: state?.retryAt) }
    public var resendIn: Int { clock.secondsLeft(until: state?.resendAt) }

    /// [action], and once more after the person confirmed. Nil when they did not, or the sign-in is over. A
    /// second refusal is thrown like any other: it is never asked twice for one action. [wanted] is false
    /// when the person has left the action meanwhile: then nothing is asked or repeated.
    public func confirmed<Value>(
        wanted: @MainActor () -> Bool = { true }, _ action: @MainActor () async throws -> Value
    ) async throws -> Value? {
        guard !retired else { return nil }
        do {
            return try await action()
        } catch {
            guard error.needsReauthentication else { throw error }
        }
        guard !retired, wanted(), await ask() else { return nil }
        // The sign-in can have ended between the proof and this moment. Nothing waits from here to the
        // action, so it takes its client under the sign-in that was asked.
        guard !retired, wanted() else { return nil }
        return try await action()
    }

    /// Reads the method again after a failure.
    public func reload() async {
        guard let asked, state?.loading == false else { return }
        state?.loading = true
        state?.failure = nil
        await readMethod(for: asked)
    }

    public func confirm(password: String) async {
        await prove(.init(password: .value(password)))
    }

    public func confirm(code: String) async {
        await prove(.init(code: .value(code.filter { !$0.isWhitespace })))
    }

    /// Asks for the letter with the code.
    public func sendCode() async {
        guard let question = begin(after: state?.resendAt) else { return }
        let failure: (any Error)?
        do {
            let answer = try await client.authReauthSendCode().ok.body.json
            guard !retired else { return }
            letters += 1
            note(.sent, wait: .seconds(answer.resendAfterSeconds))
            failure = nil
        } catch {
            guard !retired else { return }
            if error.apiError?.status == 429 {
                note(kept.letter ?? .maybeSent, wait: error.limitedWait)
            } else if error.mayHaveWorked, error.apiError?.code != Self.mailUnavailable {
                letters += 1
                note(.maybeSent, wait: nil)
            }
            failure = error
        }
        // The letter and the wait are the account's: a sheet opened since shows them too. The rest is this
        // question's.
        state?.letter = goodLetter
        state?.resendAt = kept.resendAt
        guard asked === question else { return }
        state?.busy = false
        state?.failure = failure.map(Self.failure)
        if failure?.apiError?.code == Self.otherMethod { await readMethod(for: question) }
    }

    /// The person closed the sheet, or left the screen it belongs to.
    public func cancel() {
        close()?.answer(false)
    }

    /// Ends it with its sign-in: an open question is answered with no, and late answers change nothing.
    public func retire() {
        retired = true
        kept = State()
        letterGoodUntil = nil
        cancel()
    }

    private func ask() async -> Bool {
        let question = Question()
        asked?.answer(false)
        asked = question
        state = kept
        state?.letter = goodLetter
        Task { await readMethod(for: question) }
        return await withTaskCancellationHandler {
            await question.answered()
        } onCancel: {
            // The caller gave up, and its sheet goes along.
            Task { @MainActor in
                if self.asked === question { self.close() }
                question.answer(false)
            }
        }
    }

    @discardableResult
    private func close() -> Question? {
        defer { asked = nil }
        state = nil
        return asked
    }

    /// Takes the turn; nil while another request is out or [wait] is not over.
    private func begin(after wait: ContinuousClock.Instant?) -> Question? {
        guard !retired, let asked, let state, !state.busy, state.method != nil, clock.secondsLeft(until: wait) == 0
        else { return nil }
        self.state?.busy = true
        self.state?.failure = nil
        return asked
    }

    private func prove(_ proof: Operations.AuthReauth.Input.Body.JsonPayload) async {
        guard let question = begin(after: state?.retryAt) else { return }
        let sentFor = letters
        var failure: (any Error)?
        do {
            _ = try await client.authReauth(body: .json(proof)).ok
        } catch {
            failure = error
            // A code works once: after a lost answer the server is asked whether it has worked.
            if !retired, error.mayHaveWorked,
                let status = try? await client.authReauthStatus().ok.body.json, status.expiresAt != nil
            {
                failure = nil
            }
        }
        guard !retired else { return }
        if failure == nil, letters == sentFor { kept.letter = nil }
        if let failure, failure.apiError?.status == 429 {
            kept.retryAt = later(kept.retryAt, clock.now + failure.limitedWait)
        }
        // As in `sendCode`.
        state?.letter = goodLetter
        state?.retryAt = kept.retryAt
        guard asked === question else { return }
        guard let failure else {
            close()?.answer(true)
            return
        }
        state?.busy = false
        state?.failure = Self.failure(failure)
        if failure.apiError?.code == Self.otherMethod { await readMethod(for: question) }
    }

    private func readMethod(for question: Question) async {
        guard !retired else { return }
        var (method, failure): (Method?, Failure?) = (nil, nil)
        do {
            method = Method(rawValue: try await client.authReauthStatus().ok.body.json.method)
            if method == nil { failure = .general }
        } catch {
            failure = Self.failure(error)
        }
        guard !retired, asked === question else { return }
        state?.method = method
        state?.loading = false
        if let failure { state?.failure = failure }
    }

    private var goodLetter: Letter? {
        guard let letterGoodUntil, clock.now < letterGoodUntil else { return nil }
        return kept.letter
    }

    private func note(_ letter: Letter, wait: Duration?) {
        kept.letter = letter
        if let wait { kept.resendAt = later(kept.resendAt, clock.now + wait) }
        letterGoodUntil = clock.now + Self.codeLifetime
    }

    /// A late answer never shortens a wait that a newer one has named.
    private func later(_ kept: ContinuousClock.Instant?, _ named: ContinuousClock.Instant) -> ContinuousClock.Instant {
        max(kept ?? named, named)
    }

    private static let otherMethod = "auth.reauth_method_unavailable"
    private static let mailUnavailable = "auth.reauth_code_unavailable"

    /// By code: three different 403s can meet here (packages/contracts/src/auth/reauth.ts).
    private static func failure(_ error: any Error) -> Failure {
        guard let api = error.apiError else { return error.isOffline ? .offline : .general }
        switch (api.status, api.code) {
        // A code of another shape is refused with a 400 before it is looked at.
        case (_, "auth.reauth_invalid"?), (400, _): return .wrong
        case (_, otherMethod?): return .otherMethod
        case (_, mailUnavailable?): return .mailUnavailable
        case (_, "auth.too_many_reauth_codes"?): return .tooManyLetters
        case (429, _): return .tooManyAttempts
        default: return .general
        }
    }

    /// One question to the person, answered once.
    @MainActor
    private final class Question {
        private var result: Bool?
        private var waiting: CheckedContinuation<Bool, Never>?

        func answered() async -> Bool {
            if let result { return result }
            return await withCheckedContinuation { waiting = $0 }
        }

        func answer(_ yes: Bool) {
            guard result == nil else { return }
            result = yes
            waiting?.resume(returning: yes)
            waiting = nil
        }
    }
}

extension Error {
    /// The api wants to know first that it is the account's owner (UL-484).
    var needsReauthentication: Bool {
        apiError.map { $0.status == 403 && $0.code == "auth.reauth_required" } ?? false
    }

    /// The server's whole wait after a 429 about the account's proofs, and a minute when it named none.
    var limitedWait: Duration { .seconds(min(apiError?.retryAfter ?? 60, 1e9)) }
}

extension PauseClock {
    /// Whole seconds until [deadline], 0 once it is over or without one.
    func secondsLeft(until deadline: ContinuousClock.Instant?) -> Int {
        guard let deadline else { return 0 }
        return max(0, Int((now.duration(to: deadline) / .seconds(1)).rounded(.up)))
    }
}
