import Foundation
import Observation

/// What a new password must be, as on the web (packages/contracts/src/auth/register.ts). The server
/// may ask for more; its answer is explained then.
public enum NewPassword {
    /// PASSWORD_MIN_LENGTH, in Unicode code points.
    public static let minLength = 15
    /// PASSWORD_MAX_LENGTH, in UTF-16 units: the contract counts the two differently.
    public static let maxLength = 128

    public enum Problem: Equatable, Sendable {
        case tooShort, tooLong, mismatch
    }

    public static func problem(_ password: String, confirmation: String) -> Problem? {
        if password.unicodeScalars.count < minLength { return .tooShort }
        if password.utf16.count > maxLength { return .tooLong }
        // Compared as the server does, by code units: Swift's `==` takes "é" and "e" + accent as equal.
        if !password.utf16.elementsEqual(confirmation.utf16) { return .mismatch }
        return nil
    }
}

/// One password reset link that opened the app (UL-812): `https://<host>/reset-password#<token>`.
/// The token lives here only, in memory, and goes as soon as it is spent, refused or not wanted. A
/// newer link gets its own object, so a late answer about this one cannot touch its screen.
@MainActor
@Observable
public final class PasswordReset {
    public nonisolated static let path = "/reset-password"

    public enum Step: Equatable, Sendable {
        case form
        /// Malformed, unknown, used, expired or replaced by a newer letter: the server does not say which.
        case invalidLink
        /// Asking for another letter, from `invalidLink`.
        case request
        /// The password is changed, and every session of the link's account is over. The link does not
        /// say whose it is: [signedInAs] is set once the server has answered that this app's session,
        /// of another account then, still stands.
        case done(signedInAs: String?)
    }

    public private(set) var step: Step
    public private(set) var busy = false
    public private(set) var failure: AuthFailure?
    @ObservationIgnored private var token: String?
    /// The link for the browser, should the app have to be updated first; it goes with the token.
    @ObservationIgnored private(set) var link: URL?
    /// The browser is being opened with [link].
    @ObservationIgnored var isLeaving = false
    private let session: SessionStore

    init(token: String?, link: URL, session: SessionStore) {
        self.token = token
        self.link = link
        self.session = session
        step = token == nil ? .invalidLink : .form
    }

    func holds(_ token: String) -> Bool { self.token == token }

    func forgetToken() {
        token = nil
        link = nil
    }

    /// Another password is being typed: the server's refusal was about the last one. A limit or an
    /// outage still stands.
    public func passwordEdited() {
        if case .invalid? = failure { failure = nil }
    }

    public func requestNewLink() {
        guard step == .invalidLink else { return }
        step = .request
    }

    public func submit(password: String, confirmation: String) async {
        guard !busy, let token, NewPassword.problem(password, confirmation: confirmation) == nil else { return }
        busy = true
        failure = nil
        let result = await session.confirmPasswordReset(token: token, password: password, confirmation: confirmation)
        busy = false
        switch result {
        case nil:
            forgetToken()
            // Shown before the question below: a slow answer must not hide that the password is changed.
            step = .done(signedInAs: nil)
            // Never a sign-out of our own: this app may be signed in to another account.
            step = .done(signedInAs: await session.liveSessionEmail())
        case .linkExpired?:
            forgetToken()
            step = .invalidLink
        case let other?:
            failure = other
        }
    }
}
