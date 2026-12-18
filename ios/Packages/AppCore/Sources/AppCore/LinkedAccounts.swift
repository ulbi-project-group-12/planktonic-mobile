import APIClient
import Foundation
import Observation
import OpenAPIRuntime

/// One external account the user can sign in with, as the Linked accounts screen shows it.
public struct LinkedAccount: Equatable, Identifiable, Sendable {
    public enum Provider: String, Equatable, Sendable {
        case github
    }

    public let provider: Provider
    public let login: String
    /// The primary verified address the account was linked with; nil when unknown.
    public let email: String?
    public let linkedAt: Date

    /// One account per provider today: the provider is the row's stable identity.
    public var id: String { provider.rawValue }

    public init(provider: Provider, login: String, email: String?, linkedAt: Date) {
        self.provider = provider
        self.login = login
        self.email = email
        self.linkedAt = linkedAt
    }
}

/// Why loading or changing the linked accounts failed, in the terms the screen explains.
public enum LinkedAccountFailure: Error, Equatable, Sendable {
    /// The flow's state is unknown, spent or expired, or the redirect did not carry it: start again.
    case githubStateInvalid
    /// GitHub proved no verified primary address, so the account cannot be linked here.
    case githubNoVerifiedEmail
    /// This GitHub account belongs to another user here.
    case githubAccountTaken
    /// GitHub is the last way in on a server without email sign-in: set a password first.
    case githubUnlinkLockedOut
    case rateLimited(retryAfterSeconds: Int?)
    /// GitHub refused the code or did not answer as expected (502).
    case githubUpstream
    /// Linking with GitHub is switched off or unavailable on this server (503).
    case githubUnavailable
    case offline
    /// Anything the screen has no more specific explanation for, including an unknown error code.
    case general

    /// Maps an error of the client by status and `code` (packages/contracts/src/auth/github.ts).
    public init(_ error: any Error) {
        guard let api = error.apiError else {
            self = error.isOffline ? .offline : .general
            return
        }
        switch (api.status, api.code) {
        case (400, "auth.github_state_invalid"?): self = .githubStateInvalid
        case (403, "auth.github_no_verified_email"?): self = .githubNoVerifiedEmail
        case (409, "auth.github_account_taken"?): self = .githubAccountTaken
        case (409, "auth.github_unlink_locked_out"?): self = .githubUnlinkLockedOut
        case (429, _): self = .rateLimited(retryAfterSeconds: api.retryAfterSeconds)
        // By code, not status alone: a plain 502 or 503 is the server's trouble, not GitHub's.
        case (502, "auth.github_upstream"?): self = .githubUpstream
        case (503, "auth.github_unavailable"?): self = .githubUnavailable
        default: self = .general
        }
    }
}

/// What a tap on "Link account" decided after the list was reloaded first.
public enum GitHubLinkStart: Equatable, Sendable {
    /// GitHub is still not linked: open this authorization.
    case open(GitHubAuthorization)
    /// GitHub is linked now, so replacing it needs the warning first.
    case confirmReplacement
}

/// The signed-in account's linked external accounts (UL-720). One store belongs to one sign-in,
/// exactly like `DeviceSessions`: a new account gets an empty new store, and this one is retired
/// before another account can use the shared client.
@MainActor
@Observable
public final class LinkedAccounts {
    /// Loaded accounts in the server's order; nil until the first successful load.
    public private(set) var accounts: [LinkedAccount]?
    public private(set) var loading = false
    public private(set) var loadFailure: LinkedAccountFailure?
    /// The last start, completion or unlink failure. The reloaded list stays whatever it is.
    public private(set) var actionFailure: LinkedAccountFailure?
    /// A link check or start, a completion, or the reload after a completion is running.
    public private(set) var linking = false
    /// An unlink (or the reload after it) is running.
    public private(set) var unlinking = false
    /// The flow whose browser is open or whose redirect may still arrive. It is part of the
    /// store, not of one window: every window showing this store disables and shows the same.
    public private(set) var pendingLink: GitHubAuthorization?

    /// The account this store belongs to. A new sign-in gets a new store, so one account's linked
    /// accounts can never be shown or changed as another's.
    public let accountID: String
    private let client: Client
    /// An answer read before a newer load started never replaces what the newer one fetched.
    private var loadGeneration = 0
    /// Set when the session that owns this store ends. The client signs each request with the
    /// tokens current when it goes out, so a retired store must send nothing at all.
    @ObservationIgnored public private(set) var retired = false

    public init(client: Client, accountID: String) {
        self.client = client
        self.accountID = accountID
    }

    /// Writes are locked while a request or its reload runs, and while a started flow waits in
    /// the browser.
    public var writeInFlight: Bool {
        linking || unlinking || pendingLink != nil
    }

    /// Loads or reloads the list. A failed reload keeps the list already shown. True means this
    /// load's fresh answer is what the store shows now.
    @discardableResult
    public func load() async -> Bool {
        guard !retired else { return false }
        loadGeneration += 1
        let started = loadGeneration
        loading = true
        defer {
            if started == loadGeneration, !retired { loading = false }
        }
        do {
            let answer = try await client.authListLinkedAccounts().ok.body.json
            guard started == loadGeneration, !retired else { return false }
            accounts = answer.compactMap { account in
                LinkedAccount.Provider(rawValue: account.provider.rawValue).map {
                    LinkedAccount(provider: $0, login: account.login, email: account.email, linkedAt: account.linkedAt)
                }
            }
            loadFailure = nil
            return true
        } catch {
            guard started == loadGeneration, !retired, !Self.isCancellation(error) else { return false }
            loadFailure = LinkedAccountFailure(error)
            return false
        }
    }

    /// Starts linking GitHub: a fresh PKCE pair, then `native/link/start`. The result is what the
    /// screen opens in the authentication session. Nil means no flow was started; a real failure
    /// is in `actionFailure`, while a tap during another write or flow, or on a retired store,
    /// is a no-op.
    public func startLink() async -> GitHubAuthorization? {
        guard !retired, !writeInFlight else { return nil }
        linking = true
        actionFailure = nil
        return await performStartLink()
    }

    /// Starts from a row that showed GitHub as not linked. That row can be stale (another window
    /// or device can link meanwhile), so the list is reloaded first: a linked GitHub needs the
    /// replacement warning instead of opening GitHub. A failed reload is shown as the list's load
    /// failure and starts nothing.
    public func startLinkWhenUnlinked() async -> GitHubLinkStart? {
        guard !retired, !writeInFlight else { return nil }
        linking = true
        actionFailure = nil
        let reloaded = await load()
        guard reloaded, !retired else {
            if !retired { linking = false }
            return nil
        }
        if accounts?.contains(where: { $0.provider == .github }) == true {
            linking = false
            return .confirmReplacement
        }
        guard let authorization = await performStartLink() else { return nil }
        return .open(authorization)
    }

    /// The start request itself. The caller owns `linking`, which also covers a reload before it.
    private func performStartLink() async -> GitHubAuthorization? {
        defer {
            if !retired { linking = false }
        }
        let verifier = PKCE.verifier()
        do {
            let answer = try await client.authStartGithubNativeLink(
                body: .json(.init(codeChallenge: PKCE.challenge(for: verifier), codeChallengeMethod: .s256))
            ).ok.body.json
            // Only GitHub's own authorization page is opened in the system sheet.
            guard let url = URL(string: answer.authorizeUrl), url.scheme == "https", url.host() == "github.com",
                url.path() == "/login/oauth/authorize"
            else {
                if !retired { actionFailure = .githubUnavailable }
                return nil
            }
            guard !retired else { return nil }
            let authorization = GitHubAuthorization(
                authorizeURL: url, redirectURI: answer.redirectUri, state: answer.state, verifier: verifier)
            pendingLink = authorization
            return authorization
        } catch {
            guard !retired, !Self.isCancellation(error) else { return nil }
            actionFailure = LinkedAccountFailure(error)
            return nil
        }
    }

    /// Finishes the flow with the address the authentication session came back to. True means no
    /// failure has to be shown: linked, cancelled, or ignored because there is no such pending
    /// flow. A foreign state never reaches the api; the first completion consumes the flow, so
    /// completing it twice sends nothing the second time.
    @discardableResult
    public func completeLink(_ authorization: GitHubAuthorization, callback: URL) async -> Bool {
        guard !retired, pendingLink == authorization else { return true }
        guard let redirect = GitHubRedirect(callback, redirectURI: authorization.redirectURI) else {
            return rejectPendingLink()
        }
        let returnedState: String?
        switch redirect {
        case .code(_, state: let state): returnedState = state
        case .error(_, state: let state): returnedState = state
        }
        guard returnedState == authorization.state else { return rejectPendingLink() }

        // Every outcome of this redirect settles the flow: its state must not be spent twice.
        pendingLink = nil
        switch redirect {
        case .error(let error, _):
            // Closing GitHub or declining there is a cancellation, never an error to show.
            guard error != "access_denied" else { return true }
            actionFailure = .githubUpstream
            return false
        case .code(let code, let state):
            linking = true
            actionFailure = nil
            let failure: LinkedAccountFailure?
            do {
                _ = try await client.authCompleteGithubNativeLink(
                    body: .json(.init(code: code, codeVerifier: authorization.verifier, state: state))
                ).ok
                failure = nil
            } catch {
                failure = Self.isCancellation(error) ? nil : LinkedAccountFailure(error)
            }
            return await finishWrite(failure, write: .link)
        }
    }

    /// The authentication sheet ended without a redirect. This is normally a cancellation and shows
    /// nothing; a sheet that could not open this redirect at all passes `.githubUnavailable`.
    public func cancelLink(_ authorization: GitHubAuthorization, failure: LinkedAccountFailure? = nil) {
        guard !retired, pendingLink == authorization else { return }
        pendingLink = nil
        if let failure { actionFailure = failure }
    }

    /// Removes the GitHub link. Only the api's `auth.account_not_linked` 404 means it is already
    /// gone, which is what the user asked for; any other 404 is a plain failure.
    /// True means no failure has to be shown.
    @discardableResult
    public func unlinkGitHub() async -> Bool {
        guard !retired, !writeInFlight else { return false }
        unlinking = true
        actionFailure = nil
        let failure: LinkedAccountFailure?
        do {
            _ = try await client.authUnlinkGithub().ok
            failure = nil
        } catch {
            if error.apiError?.status == 404, error.apiError?.code == "auth.account_not_linked" {
                failure = nil
            } else {
                failure = Self.isCancellation(error) ? nil : LinkedAccountFailure(error)
            }
        }
        return await finishWrite(failure, write: .unlink)
    }

    /// The user left the screen: the next visit does not open with an old failure.
    public func dismissActionFailure() {
        actionFailure = nil
    }

    /// Ends the store with its sign-in: requests not sent yet are never sent, answers already on
    /// their way change nothing, and nothing of the old account remains visible through this store.
    public func retire() {
        retired = true
        loadGeneration += 1
        accounts = nil
        loading = false
        loadFailure = nil
        actionFailure = nil
        linking = false
        unlinking = false
        pendingLink = nil
    }

    private enum Write {
        case link, unlink
    }

    private func rejectPendingLink() -> Bool {
        pendingLink = nil
        actionFailure = .githubStateInvalid
        return false
    }

    /// The reload belongs to the write: actions stay locked while it runs, on success and on
    /// failure alike, because a lost answer can still have changed the link on the server.
    private func finishWrite(_ failure: LinkedAccountFailure?, write: Write) async -> Bool {
        if !retired { await load() }
        guard !retired else { return failure == nil }
        switch write {
        case .link: linking = false
        case .unlink: unlinking = false
        }
        actionFailure = failure
        return failure == nil
    }

    private nonisolated static func isCancellation(_ error: any Error) -> Bool {
        if error is CancellationError { return true }
        if let error = error as? ClientError { return isCancellation(error.underlyingError) }
        return (error as? URLError)?.code == .cancelled
    }
}
