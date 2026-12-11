import CryptoKit
import Foundation

/// Sign-in with GitHub from the app (UL-502) over the api's native PKCE flow (UL-495,
/// packages/contracts/src/auth/github.ts):
///
/// 1. The app makes a PKCE pair and calls `native/start` with the S256 challenge; the api answers
///    with the GitHub authorization address, the `state` it stored and the redirect address.
/// 2. The address opens in `ASWebAuthenticationSession`, which waits for the redirect address and
///    hands back `…?code=…&state=…` (or `error=access_denied` when the user declines).
/// 3. `native/complete` with the code, the state and the verifier gives a session. The code is
///    never exchanged here: that needs the OAuth app's secret, which only the api has.
public enum PKCE {
    /// 64 random bytes as unpadded base64url: 86 characters, within RFC 7636's 43–128.
    public static func verifier() -> String {
        var generator = SystemRandomNumberGenerator()
        let bytes = (0..<64).map { _ in UInt8.random(in: .min ... .max, using: &generator) }
        return base64URL(Data(bytes))
    }

    /// The S256 challenge: base64url(sha256(verifier)) without padding, always 43 characters.
    public static func challenge(for verifier: String) -> String {
        base64URL(Data(SHA256.hash(data: Data(verifier.utf8))))
    }

    static func base64URL(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }
}

/// A started flow: what to open, what to wait for, and what `native/complete` needs afterwards.
public struct GitHubAuthorization: Equatable, Sendable {
    public let authorizeURL: URL
    public let redirectURI: String
    public let state: String
    public let verifier: String

    /// How the authentication session recognises the redirect.
    public enum Callback: Equatable, Sendable {
        /// The app's own scheme, e.g. `app.example:/oauth/github`.
        case customScheme(String)
        /// A Universal Link: host and path (iOS 17.4+ `ASWebAuthenticationSession.Callback.https`).
        case https(host: String, path: String)
    }

    /// Nil for a redirect the app cannot wait for. An `https` redirect needs a `webcredentials:`
    /// associated domain for its host, which the app does not have yet: until it does, only the
    /// app's own scheme works (the screen then says GitHub sign-in is unavailable).
    public var callback: Callback? {
        callback(webCredentialHosts: [])
    }

    func callback(webCredentialHosts: Set<String>) -> Callback? {
        guard let components = URLComponents(string: redirectURI), let scheme = components.scheme?.lowercased()
        else { return nil }
        switch scheme {
        case "https":
            guard let host = components.host?.lowercased(), webCredentialHosts.contains(host) else { return nil }
            return .https(host: host, path: components.path.isEmpty ? "/" : components.path)
        case "http", "javascript", "data", "file":
            return nil
        default:
            return .customScheme(scheme)
        }
    }
}

/// What came back to the redirect address.
public enum GitHubRedirect: Equatable, Sendable {
    case code(String, state: String)
    /// GitHub's `error=…`: `access_denied` when the user declined.
    case error(String, state: String?)

    /// Parses [url] when it is [redirectURI] with a query (scheme compared case-insensitively,
    /// host and path exactly); anything else is not this flow's redirect.
    public init?(_ url: URL, redirectURI: String) {
        guard let incoming = URLComponents(url: url, resolvingAgainstBaseURL: false),
            let expected = URLComponents(string: redirectURI),
            incoming.scheme?.lowercased() == expected.scheme?.lowercased(),
            (incoming.host ?? "").lowercased() == (expected.host ?? "").lowercased(),
            Self.path(incoming) == Self.path(expected)
        else { return nil }
        let items = incoming.queryItems ?? []
        func value(_ name: String) -> String? {
            items.first { $0.name == name }?.value.flatMap { $0.isEmpty ? nil : $0 }
        }
        let state = value("state")
        if let error = value("error") {
            self = .error(error, state: state)
            return
        }
        guard let code = value("code"), let state else { return nil }
        self = .code(code, state: state)
    }

    /// An `https` address without a path comes back with `/`.
    private static func path(_ components: URLComponents) -> String {
        components.path.isEmpty && components.host != nil ? "/" : components.path
    }
}
