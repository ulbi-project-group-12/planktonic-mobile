import AuthenticationServices
import AppCore
import SwiftUI

/// How GitHub's authentication sheet ended before the app looks at the redirect.
enum GitHubBrowserOutcome {
    case redirect(URL)
    /// The sheet was closed: the user cancelled.
    case cancelled
    /// The redirect cannot be waited for, or the sheet itself could not run it.
    case unavailable
}

/// Opens a GitHub authorization in the system authentication sheet, the one way both sign-in and
/// account linking do it (UL-502, UL-720).
enum GitHubBrowser {
    @MainActor static func authenticate(
        _ authorization: GitHubAuthorization, session: WebAuthenticationSession
    ) async -> GitHubBrowserOutcome {
        let callback: ASWebAuthenticationSession.Callback
        switch authorization.callback {
        case .customScheme(let scheme)?: callback = .customScheme(scheme)
        case .https(let host, let path)?: callback = .https(host: host, path: path)
        case nil:
            return .unavailable
        }
        do {
            let redirect = try await session.authenticate(
                using: authorization.authorizeURL, callback: callback, preferredBrowserSession: nil,
                additionalHeaderFields: [:])
            return .redirect(redirect)
        } catch let error as ASWebAuthenticationSessionError where error.code == .canceledLogin {
            return .cancelled
        } catch {
            return .unavailable
        }
    }
}
