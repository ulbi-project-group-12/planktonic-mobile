import APIClient
import Foundation
import Observation
import OpenAPIRuntime
import OSLog

/// The signed-in user as the screens see it.
public struct CurrentUser: Equatable, Sendable {
    public let id: String
    public let email: String
    public let name: String
    public let emailVerified: Bool
    /// IANA time zone id (`Europe/Berlin`); dates and reminder times use the server's value.
    public let tz: String
    /// The interface, letter and push language (`en` or `ru`); nil only on old accounts.
    public let locale: String?

    public init(
        id: String, email: String, name: String, emailVerified: Bool, tz: String = "UTC", locale: String? = nil
    ) {
        self.id = id
        self.email = email
        self.name = name
        self.emailVerified = emailVerified
        self.tz = tz
        self.locale = locale
    }
}

/// The two languages the product speaks, and the bridge to the app's own language setting.
public enum ProfileLanguage: String, CaseIterable, Sendable {
    case en
    case ru

    /// The language this app is using now, narrowed to what the api knows.
    public static var current: ProfileLanguage {
        // The app's own localization, not the user's language list: with preferred languages
        // `[fr, ru, en]` the en/ru app runs Russian, and the backfill must match what is shown.
        Bundle.main.preferredLocalizations.first == "ru" ? .ru : .en
    }

    /// iOS reads `AppleLanguages` for this app's localizations. Saving the profile language here
    /// keeps the interface, letters and pushes on the same language; already visible screens can
    /// need one more redraw or launch before every string follows it.
    public static func apply(_ language: ProfileLanguage, defaults: UserDefaults = .standard) {
        defaults.set([language.rawValue], forKey: "AppleLanguages")
    }
}

public enum SessionState: Equatable, Sendable {
    case signedOut
    /// [user] is nil until `GET /api/auth/me` has answered once (offline right after launch).
    case signedIn(CurrentUser?)
}

/// Why an auth action failed, in the terms the screens explain.
public enum AuthFailure: Error, Equatable, Sendable {
    case invalidCredentials
    /// The password was right and the account has two-factor authentication: [ticket] continues
    /// the sign-in with a second factor (UL-500).
    case twoFactorRequired(ticket: String)
    /// The second factor was wrong; the ticket is still good for another try.
    case twoFactorInvalid
    /// The ticket is used, expired or unknown: the sign-in starts again from the first factor.
    case twoFactorExpired
    /// The account cannot be recovered by a letter (409): its address is not confirmed, it is a
    /// platform admin's, or two-factor authentication is off already.
    case recoveryUnavailable
    /// The server sends no recovery letters now (503).
    case recoveryMailUnavailable
    /// No clear answer to the request for the recovery letter: the server sends it before it answers, so
    /// it may be out.
    case recoveryUnconfirmed
    /// The server refused to send the recovery letter, for any other reason.
    case recoveryFailed
    case rateLimited(retryAfterSeconds: Int?)
    case emailTaken
    /// The server rejected a field: [code] is its error code, e.g. `auth.password_too_short`.
    case invalid(code: String?)
    /// A confirmation link already used (409), or expired, superseded or unknown (410).
    case linkUsed
    case linkExpired
    /// The sign-in letter's link or code is wrong, used, expired or replaced by a newer letter.
    case emailLinkInvalid
    /// The server sends no password reset letters now (503).
    case passwordResetUnavailable
    case offline
    case unavailable
    /// GitHub (UL-502): the flow's state is unknown, spent or expired, or the redirect did not
    /// carry it; the sign-in starts again.
    case githubStateInvalid
    /// GitHub proved the account, but it cannot sign in here: [code] is one of the contract's
    /// `GITHUB_NATIVE_REFUSAL_CODES`, e.g. `auth.github_account_taken`.
    case githubRefused(code: String)
    /// GitHub refused the code or did not answer (502).
    case githubUpstream
    /// Sign-in with GitHub is switched off on this server (503).
    case githubUnavailable
    /// The user declined on GitHub's page.
    case githubDeclined
    /// The account is blocked (403 `auth.account_blocked`), or the one behind the GitHub identity is
    /// deactivated (401 of `native/complete`).
    case accountDeactivated

    /// Maps an error of the client to a failure, by status and `code` (packages/contracts/src/auth).
    public init(_ error: any Error) {
        guard let api = error.apiError else {
            self = error.isOffline ? .offline : .unavailable
            return
        }
        switch (api.status, api.code) {
        case (401, "auth.two_factor_required"?):
            self = api.twoFactorTicket.map { .twoFactorRequired(ticket: $0) } ?? .unavailable
        case (401, "auth.two_factor_challenge_invalid"?): self = .twoFactorExpired
        case (401, "auth.two_factor_invalid"?), (403, "auth.two_factor_invalid"?): self = .twoFactorInvalid
        case (401, _): self = .invalidCredentials
        case (429, _): self = .rateLimited(retryAfterSeconds: api.retryAfterSeconds)
        case (409, "auth.email_taken"?): self = .emailTaken
        case (409, _): self = .linkUsed
        case (410, _): self = .linkExpired
        case (400, "auth.email_link_invalid"?): self = .emailLinkInvalid
        case (400, "auth.github_state_invalid"?): self = .githubStateInvalid
        case (403, "auth.account_blocked"?): self = .accountDeactivated
        case (403, let code?) where code.hasPrefix("auth.github_"): self = .githubRefused(code: code)
        case (502, "auth.github_upstream"?): self = .githubUpstream
        case (400, _): self = .invalid(code: api.issueCode ?? api.code)
        default: self = .unavailable
        }
    }
}

/// Sign-in, registration, email confirmation and sign-out (UL-499). The pair lives in a
/// `TokenStore` (the Keychain in the app); `state` is what the screens show. Every action returns
/// nil on success or the failure to explain.
@MainActor
@Observable
public final class SessionStore {
    public private(set) var state: SessionState
    /// The signed-in account's devices (UL-714); nil until its profile has loaded once, and retired
    /// before another account can use this client.
    public private(set) var deviceSessions: DeviceSessions?
    /// The signed-in account's linked external accounts (UL-720), with the same lifetime as its
    /// devices: one store per sign-in, retired before another account can use this client.
    public private(set) var linkedAccounts: LinkedAccounts?
    /// The signed-in account's "do not disturb" period and working hours (UL-674), with the same lifetime.
    public private(set) var quietTime: QuietTimeStore?
    /// The signed-in account's two-factor settings (UL-716), with the same lifetime.
    public private(set) var twoFactorSettings: TwoFactorSettings?
    /// The signed-in account's unsent messages (UL-809), with the same lifetime. Made together with the
    /// first `user` of a sign-in, so there is never a user without it.
    public private(set) var outbox: Outbox?
    /// The signed-in account's attachment links, images and downloads (UL-616), with the same lifetime.
    public private(set) var attachments: AttachmentStore?
    /// Where the last sign-in asked to go (`next` of a letter's sign-in); the screens take it once.
    public private(set) var destination: AppDestination?
    /// The token of a sign-in link that opened the app while signed out, until the sign-in
    /// screen takes it.
    public private(set) var incomingLinkToken: String?
    /// The new-password screen a reset link opened (UL-812), signed in or not; it stays over a
    /// sign-out, until `closePasswordReset`.
    public private(set) var passwordReset: PasswordReset?
    /// The confirmation link or token pasted in the profile. In memory only, since it is a secret, and here
    /// because a reset link replaces the screen for a while; it goes with the sign-in.
    public var confirmationLink = ""
    /// Counts the finished password resets: each ends the unfinished sign-ins of its account.
    private var finishedResets = 0
    /// Counts the reset links opened, the same one again included.
    private var resetLinksOpened = 0
    /// The ticket of a sign-in that waits for its second factor, in memory only. Here and not in the
    /// sign-in screen, which a reset link replaces.
    public var twoFactorTicket: String? { twoFactorRecovery?.ticket }
    /// Recovering access without the second factor, for the sign-in of [twoFactorTicket]: they come and
    /// go together, so clearing this ends the code step.
    public private(set) var twoFactorRecovery: TwoFactorRecovery?

    private let sessionClient: SessionClient
    /// Of the sign-in at the moment of the call.
    private var client: Client { sessionClient.current }
    private let tokens: any TokenStore
    /// nil: unsent messages stay in memory (tests, previews).
    private let outboxStorage: (any OutboxStorage)?
    /// The same for the drafts (UL-611).
    private let draftStorage: (any DraftStorage)?
    /// `StoredSession.key` of the current sign-in, or of the last one once it is over.
    private var signInKey: String?
    /// The user its token names, kept beside the token: a rejected refresh removes that first.
    private var signInUser: String?
    /// "Sign out" was pressed: however the sign-in ends now, the person ended it (UL-875).
    private var signingOut = false
    /// Lost texts of ended sign-ins that the device could not store (UL-1105), by person: given back to them, never shown to
    /// another.
    private var lostTexts: [String: [LostText]] = [:]
    /// Of them and of those on the device, what the server turned out to have after the end of its sign-in, by person.
    private(set) var heardLost: [String: Set<String>] = [:]
    /// The same of what it turned out not to have.
    private var refusedLost: [String: Set<String>] = [:]
    /// What was sent while the lost texts could not be read, and by which sign-in last.
    private var askedLost: [String: [String: String]] = [:]
    /// Where attachment downloads go; wiped with every sign-in and sign-out.
    private let attachmentsRoot: URL
    /// The files being uploaded from the composers (UL-614); wiped at the same moments and at every start.
    private let uploadsRoot: URL
    /// Keeps the app's language (`ProfileLanguage.apply`).
    private let defaults: UserDefaults
    private let clock: any PauseClock
    /// Bumped by sign-in, sign-out and session end: a profile save that answers into another
    /// session is discarded instead of replacing that session's user.
    private var sessionGeneration = 0
    /// Bumped by every explicit profile save: only the newest save's answer is applied.
    private var profileWriteGeneration = 0
    /// Explicit saves in flight right now; the automatic language backfill yields to them.
    private var explicitWritesInFlight = 0

    /// With every profile answer, once the unsent messages are there.
    @ObservationIgnored public var onProfile: (@MainActor () -> Void)?
    /// With every new sign-in, before any screen shows it: another screen can stand in the way until it is over.
    @ObservationIgnored public var onSignIn: (@MainActor () -> Void)?

    public init(
        client: SessionClient, tokens: any TokenStore, outboxStorage: (any OutboxStorage)? = nil,
        draftStorage: (any DraftStorage)? = nil, attachmentsRoot: URL = AttachmentStore.defaultCacheRoot,
        uploadsRoot: URL = UploadFiles.defaultRoot, defaults: UserDefaults = .standard,
        clock: any PauseClock = SystemPauseClock()
    ) {
        sessionClient = client
        self.tokens = tokens
        self.outboxStorage = outboxStorage
        self.draftStorage = draftStorage
        self.attachmentsRoot = attachmentsRoot
        self.uploadsRoot = uploadsRoot
        self.defaults = defaults
        self.clock = clock
        state = tokens.tokens == nil ? .signedOut : .signedIn(nil)
        noteSignIn()
        // A session that cannot be read now may still stand: nothing of it is touched.
        if !tokens.isUnreadable {
            // The app may have ended before it had dealt with the last end of a session.
            outboxStorage?.settle(signIn: signInKey)
            draftStorage?.settle(signIn: signInKey)
            // A sign-out that could not remove its downloads, or ended with the app, is made good here.
            if tokens.tokens == nil { AttachmentStore.removeFiles(at: attachmentsRoot) }
        }
        // No list of attached files outlives the app, so whatever an earlier run left is of no use.
        AttachmentStore.removeFiles(at: uploadsRoot)
    }

    private func noteSignIn() {
        (signInKey, signInUser) = (tokens.session?.key, tokens.tokens?.userID)
    }

    public var user: CurrentUser? {
        if case .signedIn(let user) = state { return user }
        return nil
    }

    public func signIn(email: String, password: String) async -> AuthFailure? {
        await signIn(email: email, password: password, askedIn: sessionGeneration)
    }

    private func signIn(email: String, password: String, askedIn asked: Int) async -> AuthFailure? {
        await perform {
            let answer = try await self.client.authLogin(
                body: .json(.init(email: Self.trimmed(email), password: password))
            ).ok.body.json
            try await self.startSession(
                askedIn: asked, accessToken: answer.accessToken, refreshToken: answer.refreshToken)
        }
    }

    /// A sign-in answered `.twoFactorRequired`: its code step opens. Not once another sign-in has
    /// succeeded: the step would come up after the next sign-out.
    public func waitForTwoFactor(ticket: String) {
        guard tokens.tokens == nil, twoFactorTicket != ticket else { return }
        twoFactorRecovery = TwoFactorRecovery(ticket: ticket, session: self, clock: clock)
    }

    /// Leaves the code step of [ticket]; false when a newer sign-in has taken its place, which stays.
    public func leaveTwoFactor(ticket: String) -> Bool {
        guard twoFactorTicket == ticket else { return false }
        twoFactorRecovery = nil
        return true
    }

    /// The second step of a sign-in that answered `.twoFactorRequired` (UL-500): [code] is a
    /// 6-digit authenticator code or a recovery code (`TwoFactorCode`). The ticket is single-use:
    /// after `.twoFactorExpired` the sign-in starts again from the password.
    public func completeTwoFactor(ticket: String, code: String) async -> AuthFailure? {
        let asked = sessionGeneration
        let failure = await perform {
            let answer = try await self.client.authTwoFactorLogin(
                body: .json(.init(code: TwoFactorCode.normalized(code) ?? code, ticket: ticket))
            ).ok.body.json
            try await self.startSession(
                askedIn: asked, accessToken: answer.accessToken, refreshToken: answer.refreshToken,
                next: answer.next)
        }
        switch failure {
        // Any other 401 (the account is gone) or a 409 (2FA switched off meanwhile): this ticket
        // can never succeed, so the sign-in starts again from the password.
        case .invalidCredentials?, .linkUsed?: return .twoFactorExpired
        default: return failure
        }
    }

    /// Asks for the recovery letter of a sign-in that waits for its second factor (UL-722). The value is
    /// when two-factor authentication goes off, nil when the server's time cannot be read. The ticket
    /// is not spent. After 20 seconds in all there is no answer any more: the transport's own limit starts
    /// again with every byte.
    func requestTwoFactorRecovery(ticket: String) async -> Result<Date?, AuthFailure> {
        let (client, clock) = (client, clock)
        let deadline = clock.now + Self.recoveryTimeout
        return await withTaskGroup(of: Result<Date?, AuthFailure>.self) { group in
            group.addTask { await Self.recoveryAnswer(client, ticket: ticket) }
            group.addTask {
                await clock.pause(until: deadline)
                return .failure(.recoveryUnconfirmed)
            }
            let first = await group.next() ?? .failure(.recoveryUnconfirmed)
            group.cancelAll()
            return first
        }
    }

    private static let recoveryTimeout: Duration = .seconds(20)

    private nonisolated static func recoveryAnswer(_ client: Client, ticket: String) async -> Result<Date?, AuthFailure> {
        do {
            let answer = try await client.authTwoFactorRecoveryRequest(body: .json(.init(ticket: ticket)))
                .ok.body.json
            return .success(answer.executeAt)
        } catch {
            // The server said yes and only its time is unreadable: the letter is out.
            if let error = error as? ClientError, error.response?.status.code == 200,
                case .dataCorrupted(let context)? = error.underlyingError as? DecodingError,
                context.underlyingError is ServerDateTranscoder.UnreadableDate
            {
                return .success(nil)
            }
            // By status: on this route the general mapping would name a wrong password or a used link.
            switch error.apiError?.status {
            case 401?: return .failure(.twoFactorExpired)
            case 409?: return .failure(.recoveryUnavailable)
            case 429?:
                // The server's whole wait, not only one short enough to be shown (`retryAfterSeconds`). The
                // cap of about 30 years only keeps the number in range.
                let wait = error.apiError?.retryAfter.map { Int(min($0.rounded(.up), 1e9)) }
                return .failure(.rateLimited(retryAfterSeconds: wait))
            case 503?: return .failure(.recoveryMailUnavailable)
            case let status? where status < 500: return .failure(.recoveryFailed)
            default: return .failure(error.neverLeft ? .offline : .recoveryUnconfirmed)
            }
        }
    }

    /// Starts a GitHub sign-in (UL-502): a fresh PKCE pair, then `native/start`. The result says
    /// what to open in the authentication session.
    public func startGitHubSignIn() async -> Result<GitHubAuthorization, AuthFailure> {
        let verifier = PKCE.verifier()
        do {
            let answer = try await client.authStartGithubNative(
                body: .json(.init(codeChallenge: PKCE.challenge(for: verifier), codeChallengeMethod: .s256))
            ).ok.body.json
            // Only GitHub's own authorization page is opened in the sign-in sheet (and a non-web
            // address would make the sheet throw an Objective-C exception).
            guard let url = URL(string: answer.authorizeUrl), url.scheme == "https", url.host() == "github.com",
                url.path() == "/login/oauth/authorize"
            else { return .failure(.githubUnavailable) }
            return .success(
                GitHubAuthorization(
                    authorizeURL: url, redirectURI: answer.redirectUri, state: answer.state, verifier: verifier))
        } catch {
            return .failure(Self.githubFailure(error))
        }
    }

    /// Finishes a GitHub sign-in with the address the authentication session came back to.
    public func completeGitHubSignIn(_ authorization: GitHubAuthorization, callback: URL) async -> AuthFailure? {
        let asked = sessionGeneration
        let resets = finishedResets
        switch GitHubRedirect(callback, redirectURI: authorization.redirectURI) {
        case .error(let error, _)?:
            return error == "access_denied" ? .githubDeclined : .githubUpstream
        case .code(let code, let state)? where state == authorization.state:
            do {
                let answer = try await client.authCompleteGithubNative(
                    body: .json(.init(code: code, codeVerifier: authorization.verifier, state: state))
                ).ok.body.json
                try await startSession(
                    askedIn: asked, accessToken: answer.accessToken, refreshToken: answer.refreshToken)
                return nil
            } catch {
                return unlessReset(since: resets, Self.githubFailure(error))
            }
        default:
            // Not this flow's redirect, or another flow's state: never sent to the api.
            return .githubStateInvalid
        }
    }

    private static func githubFailure(_ error: any Error) -> AuthFailure {
        // An account with two-factor authentication gets the password sign-in's challenge
        // (UL-495): `AuthFailure(error)` turns it into `.twoFactorRequired`; any other 401 here
        // is the deactivated account.
        if error.apiError?.code == "auth.two_factor_required" { return AuthFailure(error) }
        switch error.apiError?.status {
        case 401?: return .accountDeactivated
        case 503?: return .githubUnavailable
        default: return AuthFailure(error)
        }
    }

    /// A Universal Link opened the app. A password reset link to [host] opens its screen. A sign-in
    /// link is kept for the sign-in screen while signed out; returns false for any other URL, or
    /// when someone is already signed in (the letter's link must not replace the current session).
    @discardableResult
    public func open(_ url: URL, host: String) -> Bool {
        if EmailLink.isLink(url, to: PasswordReset.path, expectedHost: host) {
            let token = EmailLink.token(in: url)
            resetLinksOpened += 1
            // The same link tapped again keeps what was typed; another one replaces it.
            if let token, passwordReset?.holds(token) == true { return true }
            closePasswordReset()
            let link = token.flatMap { URL(string: "https://\(host)\(PasswordReset.path)#\($0)") } ?? url
            passwordReset = PasswordReset(token: token, link: link, session: self)
            return true
        }
        guard let token = EmailLink.token(from: url, expectedHost: host), tokens.tokens == nil else {
            return false
        }
        // The last link tapped wins: the sign-in screen takes this one.
        closePasswordReset()
        incomingLinkToken = token
        return true
    }

    /// The pending link's token, once.
    public func takeIncomingLinkToken() -> String? {
        defer { incomingLinkToken = nil }
        return incomingLinkToken
    }

    public func consumeDestination() -> AppDestination? {
        defer { destination = nil }
        return destination
    }

    /// Closes the new-password screen and forgets its token.
    public func closePasswordReset() {
        passwordReset?.forgetToken()
        passwordReset = nil
    }

    /// Not nil while a reset link is open that the browser could take, another value each time a link is
    /// tapped. A password on its way comes first: its answer says whether the link is spent.
    public var resetLinkForBrowser: Int? {
        guard let passwordReset, !passwordReset.busy, passwordReset.link != nil else { return nil }
        return resetLinksOpened
    }

    /// This version must be updated first: the open reset link goes to the browser. [open] says whether
    /// that worked; the link is kept if it did not.
    public func leaveResetLinkToBrowser(_ open: (URL) async -> Bool) async {
        guard resetLinkForBrowser != nil, let reset = passwordReset, let link = reset.link, !reset.isLeaving
        else { return }
        reset.isLeaving = true
        let opened = await open(link)
        reset.isLeaving = false
        // A newer link may have come meanwhile: it stays.
        if opened, passwordReset === reset { closePasswordReset() }
    }

    /// Asks for a password reset letter. The api answers the same whether or not the address has an
    /// account; the value is how many minutes a link works.
    public func requestPasswordReset(email: String) async -> Result<Int, AuthFailure> {
        do {
            let answer = try await client.authRequestPasswordReset(
                body: .json(.init(email: Self.trimmed(email)))
            ).accepted.body.json
            return .success(Int(answer.expiresInMinutes))
        } catch {
            return .failure(error.apiError?.status == 503 ? .passwordResetUnavailable : AuthFailure(error))
        }
    }

    /// Spends the reset link's token. The api ends every session of the link's account and starts none.
    func confirmPasswordReset(token: String, password: String, confirmation: String) async -> AuthFailure? {
        await perform {
            _ = try await self.client.authConfirmPasswordReset(
                body: .json(.init(confirmPassword: confirmation, password: password, token: token))
            ).ok
            // The server has ended the account's unfinished sign-ins. Whose the link was is not known.
            self.finishedResets += 1
            self.twoFactorRecovery = nil
        }
    }

    /// Asks the server whether this app's session still stands: its account's address if so. An ended
    /// one is rejected with its refresh token, which signs the app out (`sessionEnded`).
    func liveSessionEmail() async -> String? {
        guard tokens.tokens != nil else { return nil }
        let session = sessionGeneration
        guard let me = try? await client.authMe().ok.body.json, sessionGeneration == session else { return nil }
        return me.email
    }

    /// Asks for the sign-in letter (link and code). The api answers 202 whether or not the
    /// address has an account.
    public func requestEmailLink(email: String) async -> AuthFailure? {
        await perform {
            _ = try await self.client.authRequestEmailLink(
                body: .json(.init(email: Self.trimmed(email)))
            ).accepted
        }
    }

    /// Signs in with the token of the letter's link. With 2FA on, this answers
    /// `.twoFactorRequired` like the password does.
    public func signInWithEmailLink(token: String) async -> AuthFailure? {
        await verifyEmailLink(.init(value1: .init(token: token)))
    }

    /// Signs in with the address and the letter's 6-digit code.
    public func signInWithEmailCode(email: String, code: String) async -> AuthFailure? {
        await verifyEmailLink(
            .init(value2: .init(code: EmailLink.code(code) ?? code, email: Self.trimmed(email))))
    }

    private func verifyEmailLink(
        _ body: Operations.AuthVerifyEmailLink.Input.Body.JsonPayload
    ) async -> AuthFailure? {
        let asked = sessionGeneration
        return await perform {
            let answer = try await self.client.authVerifyEmailLink(body: .json(body)).ok.body.json
            try await self.startSession(
                askedIn: asked, accessToken: answer.accessToken, refreshToken: answer.refreshToken,
                next: answer.next)
        }
    }

    /// Registers, then signs in with the same credentials; the server sends the confirmation letter.
    /// [language] (`ru` or `en`) picks the letter's language.
    public func register(
        name: String, email: String, password: String, confirmPassword: String, language: String
    ) async -> AuthFailure? {
        let asked = sessionGeneration
        let registered = await perform {
            _ = try await self.client.authRegister(
                headers: .init(acceptLanguage: language),
                body: .json(
                    .init(
                        confirmPassword: confirmPassword,
                        email: Self.trimmed(email),
                        name: name.trimmingCharacters(in: .whitespacesAndNewlines),
                        password: password))
            ).created
        }
        if let registered { return registered }
        return await signIn(email: email, password: password, askedIn: asked)
    }

    /// Confirms the address with the token from the letter, or the whole link pasted from it.
    public func confirmEmail(_ tokenOrLink: String) async -> AuthFailure? {
        let session = sessionGeneration
        return await perform {
            _ = try await self.client.authConfirmEmailVerification(
                body: .json(.init(token: Self.verificationToken(tokenOrLink)))
            ).ok
            // Another one may have been pasted meanwhile.
            if self.sessionGeneration == session, self.confirmationLink == tokenOrLink { self.confirmationLink = "" }
            if self.tokens.tokens != nil { await self.refreshProfile() }
        }
    }

    public func resendConfirmation() async -> AuthFailure? {
        await perform {
            _ = try await self.client.authResendEmailVerification().accepted
        }
    }

    /// Reloads the profile; offline or failing, the one shown stays.
    public func refreshProfile() async {
        guard tokens.tokens != nil else { return }
        let session = sessionGeneration
        guard let me = try? await client.authMe().ok.body.json else { return }
        // Signed out or replaced while the request was out: do not bring that account back.
        guard tokens.tokens != nil, sessionGeneration == session else { return }
        show(
            CurrentUser(
                id: me.id, email: me.email, name: me.name, emailVerified: me.emailVerified,
                tz: me.tz, locale: me.locale))
        if deviceSessions?.accountID != me.id {
            deviceSessions?.retire()
            deviceSessions = DeviceSessions(client: client, accountID: me.id)
        }
        if linkedAccounts?.accountID != me.id {
            linkedAccounts?.retire()
            linkedAccounts = LinkedAccounts(client: client, accountID: me.id)
        }
        if quietTime?.accountID != me.id {
            quietTime?.retire()
            quietTime = QuietTimeStore(client: client, accountID: me.id, clock: clock)
        }
        if twoFactorSettings?.accountID != me.id {
            twoFactorSettings?.retire()
            twoFactorSettings = TwoFactorSettings(client: client, accountID: me.id, devices: deviceSessions, clock: clock)
        }
        if let locale = me.locale {
            // A language this version does not know stays as it is, here and on the server: the
            // user chose it in a newer app or on the web.
            if let language = ProfileLanguage(rawValue: locale) { ProfileLanguage.apply(language, defaults: defaults) }
        } else {
            // Accounts from before UL-451 have no saved language. Use the app's language once so
            // letters and pushes follow what the user is reading.
            await backfillProfileLocale(ProfileLanguage.current)
        }
    }

    /// The account's unsent messages come with its name, and what an earlier run left goes out: the
    /// profile has just been answered, so there is a connection.
    private func show(_ user: CurrentUser) {
        if outbox?.accountID != user.id {
            outbox?.retire()
            outbox = Outbox(
                client: client, accountID: user.id, signIn: tokens.session?.key ?? "", storage: outboxStorage,
                draftStorage: draftStorage, lost: lostTexts.removeValue(forKey: user.id.lowercased()) ?? [],
                heardLost: heardLost[user.id.lowercased()] ?? [], refusedLost: refusedLost[user.id.lowercased()] ?? [],
                askedLost: Set((askedLost[user.id.lowercased()] ?? [:]).keys), clock: clock)
            outbox?.lost.onHeardLate = { [weak self, id = user.id.lowercased()] keys in
                self?.heardLost[id, default: []].formUnion(keys)
                self?.currentLost(of: id)?.hear(keys)
            }
            outbox?.lost.onRefusedLate = { [weak self, id = user.id.lowercased(), signIn = outbox?.signIn] key in
                // A later sign-in sent it again: this answer is not about that.
                guard let self, askedLost[id]?[key].map({ $0 == signIn }) ?? true else { return false }
                refusedLost[id, default: []].insert(key)
                currentLost(of: id)?.refuse(key)
                return true
            }
            outbox?.lost.onAsked = { [weak self, id = user.id.lowercased(), signIn = outbox?.signIn] key, isRefused in
                guard !isRefused else {
                    self?.refusedLost[id, default: []].insert(key)
                    return
                }
                self?.refusedLost[id]?.remove(key)
                self?.askedLost[id, default: [:]][key] = signIn
            }
            outbox?.onStoredLate = { [weak self] in self?.outbox?.confirmLate($0, in: $1) }
            // "Sign out" was pressed before the profile came: nothing is sent or shown any more.
            if signingOut { forgetUnsent() } else { outbox?.resume() }
        }
        outbox?.findStored()
        onProfile?()
        if attachments?.accountID != user.id {
            attachments?.retire()
            attachments = AttachmentStore(
                client: client, accountID: user.id, cacheRoot: attachmentsRoot,
                clearAtStart: true)
        }
        state = .signedIn(user)
    }

    /// Nil for another person. During a sign-out the ended outbox is still the current one: it would only say the same again.
    private func currentLost(of accountID: String) -> LostTexts? {
        outbox.flatMap { $0.accountID.lowercased() == accountID && !$0.lost.retired ? $0.lost : nil }
    }

    /// Nothing unsent is shown or sent after its sign-in. A sign-out by the person deletes their messages,
    /// even if no profile was ever loaded. If the server ended the session, they wait for the same person
    /// (UL-875). Another person's stay either way. The drafts do the same: the last words are written first, as of
    /// the sign-in that ends here.
    private func endOutbox() {
        if signingOut { forgetUnsent() } else { outbox?.saveDrafts() }
        let (accountID, notStored) = (outbox?.accountID, outbox?.retire(awaitingAnswers: !signingOut) ?? [])
        if let accountID, !notStored.isEmpty { lostTexts[accountID.lowercased(), default: []] += notStored }
        outbox = nil
        signingOut = false
        outboxStorage?.settle(signIn: nil)
        draftStorage?.settle(signIn: nil)
    }

    /// The person who signs out loses their unsent messages and drafts, and writes no new ones.
    private func forgetUnsent() {
        guard let signInKey else { return }
        let accountID = outbox?.accountID ?? signInUser
        let (known, drafts) = (outbox?.clientMsgIds ?? [], outbox?.drafts.ids ?? [])
        outbox?.retire()
        if let accountID { lostTexts[accountID.lowercased()] = nil }
        outboxStorage?.forget(signIn: signInKey, accountID: accountID, known: known, isOver: tokens.isOver)
        draftStorage?.forget(signIn: signInKey, accountID: accountID, known: drafts, isOver: tokens.isOver)
    }

    /// Nothing downloaded or decoded for one account may be there for the next. The files go even if
    /// no profile was ever loaded: an earlier run may have left them.
    private func endAttachments() {
        attachments?.retire()
        attachments = nil
        AttachmentStore.removeFiles(at: attachmentsRoot)
        AttachmentStore.removeFiles(at: uploadsRoot)
    }

    /// The one automatic profile write: backfills a missing locale with the app's language. Unlike
    /// an explicit save it does not advance `profileWriteGeneration`, so it can neither overwrite
    /// nor suppress a save the user typed; if one is in flight or starts meanwhile, the backfill's
    /// answer is simply dropped.
    private func backfillProfileLocale(_ language: ProfileLanguage) async {
        let write = profileWriteGeneration
        let session = sessionGeneration
        guard let locale = Operations.UsersUpdateMe.Input.Body.JsonPayload.LocalePayload(rawValue: language.rawValue),
            let answer = try? await client.usersUpdateMe(body: .json(.init(locale: locale))).ok.body.json,
            tokens.tokens != nil, sessionGeneration == session,
            profileWriteGeneration == write, explicitWritesInFlight == 0
        else { return }
        show(
            CurrentUser(
                id: answer.id, email: answer.email, name: answer.name, emailVerified: answer.emailVerified,
                tz: answer.tz, locale: answer.locale))
        ProfileLanguage.apply(language, defaults: defaults)
    }

    /// Saves the editable profile fields (UL-712). Every argument left nil keeps its server value;
    /// a saved language also becomes this app's language.
    @discardableResult
    public func updateProfile(name: String? = nil, tz: String? = nil, locale: String? = nil) async -> AuthFailure? {
        profileWriteGeneration += 1
        explicitWritesInFlight += 1
        defer { explicitWritesInFlight -= 1 }
        let write = profileWriteGeneration
        let session = sessionGeneration
        return await perform {
            let language = locale.flatMap(Operations.UsersUpdateMe.Input.Body.JsonPayload.LocalePayload.init(rawValue:))
            let answer = try await self.client.usersUpdateMe(
                body: .json(.init(locale: language, name: name, tz: tz))
            ).ok.body.json
            // Signed out, signed back in, or a newer save started while this one was out: this
            // answer is stale and must neither change the shown user nor the app's language.
            guard tokens.tokens != nil, sessionGeneration == session, profileWriteGeneration == write else { return }
            show(
                CurrentUser(
                    id: answer.id, email: answer.email, name: answer.name, emailVerified: answer.emailVerified,
                    tz: answer.tz, locale: answer.locale))
            if let saved = answer.locale, let language = ProfileLanguage(rawValue: saved) {
                ProfileLanguage.apply(language, defaults: defaults)
            }
        }
    }

    /// Ends the session on the server (`POST /api/auth/logout` with this device's refresh token),
    /// then locally. Offline or without an answer for 10 seconds, the local session still ends; the
    /// server one expires with its token.
    public func signOut() async {
        let session = sessionGeneration
        // Before the request: its 401, or the end of the app, looks like a session the server ended.
        signingOut = true
        forgetUnsent()
        // A key or recovery codes do not wait for the server's answer.
        twoFactorSettings?.retire()
        if let refreshToken = tokens.tokens?.refreshToken {
            await endOnServer(refreshToken)
        }
        // The session ended while the logout was out, and maybe a new one started: that one stays.
        guard sessionGeneration == session else { return }
        // Once more while the session is still stored: without it, what is left would look kept.
        forgetUnsent()
        sessionGeneration += 1
        confirmationLink = ""
        deviceSessions?.retire()
        deviceSessions = nil
        linkedAccounts?.retire()
        linkedAccounts = nil
        quietTime?.retire()
        quietTime = nil
        twoFactorSettings?.retire()
        twoFactorSettings = nil
        twoFactorRecovery = nil
        tokens.save(nil)
        endOutbox()
        endAttachments()
        state = .signedOut
    }

    private static let logoutTimeout: Duration = .seconds(10)

    private func endOnServer(_ refreshToken: String) async {
        let (client, clock) = (client, clock)
        let deadline = clock.now + Self.logoutTimeout
        await withTaskGroup(of: Void.self) { group in
            group.addTask {
                do {
                    _ = try await client.authLogout(body: .json(.init(refreshToken: refreshToken)))
                } catch {
                    #if DEBUG
                        // A logout that can never work must not stay unseen.
                        if let problem = Self.logoutProblem(error) {
                            Logger(subsystem: Bundle.main.bundleIdentifier ?? "app", category: "session")
                                .warning("logout: \(problem, privacy: .public)")
                        }
                    #endif
                }
            }
            group.addTask { await clock.pause(until: deadline) }
            await group.next()
            group.cancelAll()
        }
    }

    /// [error] for the log, nil when merely offline. Never its own description: that one holds the
    /// request, refresh token included.
    nonisolated static func logoutProblem(_ error: any Error) -> String? {
        if let api = error.apiError { return "\(api.status) \(api.code ?? "")" }
        if error.isOffline { return nil }
        return "\(type(of: (error as? ClientError)?.underlyingError ?? error))"
    }

    /// The server rejected the refresh token: the pair is already gone, the screens go to sign-in.
    public func sessionEnded() {
        // A pair in the store belongs to a sign-in newer than the one that ended.
        guard tokens.tokens == nil else { return }
        sessionGeneration += 1
        confirmationLink = ""
        deviceSessions?.retire()
        deviceSessions = nil
        linkedAccounts?.retire()
        linkedAccounts = nil
        quietTime?.retire()
        quietTime = nil
        twoFactorSettings?.retire()
        twoFactorSettings = nil
        twoFactorRecovery = nil
        endOutbox()
        endAttachments()
        state = .signedOut
    }

    /// Every way to sign in ends here. [askedIn] is `sessionGeneration` when it was asked for: of two
    /// sign-ins under way at once the first answer wins, and a sign-out drops those still under way. A
    /// live session is never replaced, so its stores and unsent messages stay with their account.
    private func startSession(
        askedIn asked: Int, accessToken: String, refreshToken: String?, next: String? = nil
    ) async throws {
        // A native client always gets the refresh token in the body (X-Client, UL-492).
        guard let refreshToken else { throw APIError(status: 502, code: "app.refresh_token_missing") }
        guard asked == sessionGeneration, tokens.tokens == nil else {
            // Nobody will use this session: it must not stay among the account's devices.
            _ = try? await client.authLogout(body: .json(.init(refreshToken: refreshToken)))
            return
        }
        sessionGeneration += 1
        confirmationLink = ""
        deviceSessions?.retire()
        deviceSessions = nil
        linkedAccounts?.retire()
        linkedAccounts = nil
        quietTime?.retire()
        quietTime = nil
        twoFactorSettings?.retire()
        twoFactorSettings = nil
        // Before the new pair: the app may have ended between the last sign-out and its wipe.
        endOutbox()
        endAttachments()
        tokens.save(SessionTokens(accessToken: accessToken, refreshToken: refreshToken))
        noteSignIn()
        onSignIn?()
        incomingLinkToken = nil
        twoFactorRecovery = nil
        destination = next.map { AppDestination(next: $0) }
        state = .signedIn(nil)
        await refreshProfile()
    }

    private func perform(_ action: @MainActor () async throws -> Void) async -> AuthFailure? {
        let resets = finishedResets
        do {
            try await action()
            return nil
        } catch {
            return unlessReset(since: resets, AuthFailure(error))
        }
    }

    /// A password reset that finished while a first factor was being checked has ended its ticket too.
    private func unlessReset(since resets: Int, _ failure: AuthFailure) -> AuthFailure {
        if case .twoFactorRequired = failure, finishedResets != resets { return .twoFactorExpired }
        return failure
    }

    private static func trimmed(_ email: String) -> String {
        email.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// The token of a pasted confirmation link (`…/verify-email#<token>`, or the older `?token=`),
    /// or the text itself when it is a bare token.
    public nonisolated static func verificationToken(_ tokenOrLink: String) -> String {
        let text = tokenOrLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let components = URLComponents(string: text), components.scheme != nil else { return text }
        if let fragment = components.fragment, !fragment.isEmpty { return fragment }
        if let token = components.queryItems?.first(where: { $0.name == "token" })?.value, !token.isEmpty {
            return token
        }
        return text
    }
}
