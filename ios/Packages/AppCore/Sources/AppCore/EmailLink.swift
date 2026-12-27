import Foundation

/// The sign-in letter (UL-501): `https://<host>/login/link#<token>` opens the app as a Universal
/// Link, and the letter's 6-digit code can be typed instead (packages/contracts/src/auth/email-link.ts).
public enum EmailLink {
    public static let path = "/login/link"

    /// The token of a sign-in link to [expectedHost], or nil for anything else: another scheme,
    /// host, port or path, or a fragment that is not a token. The token travels in the fragment so
    /// that it never reaches a server log.
    public static func token(from url: URL, expectedHost: String) -> String? {
        isLink(url, to: path, expectedHost: expectedHost) ? token(in: url) : nil
    }

    /// Whether [url] is a letter's link to [path] of [expectedHost], whatever its fragment holds.
    public static func isLink(_ url: URL, to path: String, expectedHost: String) -> Bool {
        guard
            let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
            components.scheme?.lowercased() == "https",
            let host = components.host, host.caseInsensitiveCompare(expectedHost) == .orderedSame,
            components.port == nil || components.port == 443,
            components.user == nil, components.password == nil
        else { return false }
        return components.path == path
    }

    /// The fragment of [url] when it is a token, percent-encoded or not.
    static func token(in url: URL) -> String? {
        url.fragment(percentEncoded: false).flatMap { isToken($0) ? $0 : nil }
    }

    /// 32 random bytes as unpadded base64url (EMAIL_LINK_TOKEN_PATTERN, PASSWORD_RESET_TOKEN_PATTERN).
    public static func isToken(_ text: String) -> Bool {
        text.utf8.count == 43 && text.unicodeScalars.allSatisfy { scalar in
            scalar.isASCII
                && (CharacterSet.alphanumerics.contains(scalar) || scalar == "-" || scalar == "_")
        }
    }

    /// The letter's code: exactly 6 ASCII digits (EMAIL_LINK_CODE_PATTERN), spaces dropped.
    public static func code(_ text: String) -> String? {
        let compact = text.filter { !$0.isWhitespace }
        guard compact.count == 6, compact.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
        return compact
    }
}

/// Where to go after signing in: the `next` the api returns with a letter's sign-in, as a screen
/// of the app. The screens for invites and workspaces arrive with UL-503 and later.
public enum AppDestination: Equatable, Sendable {
    case home
    case invite(token: String)
    case channelInvite(workspaceSlug: String, channelId: String, inviteId: String)
    /// Meant as one to a channel, but it names none: cut short on the way, for example.
    case damagedChannelInvite
    case workspace(slug: String)

    /// A Universal Link of the app's own site (`https://<host>/invite/abc`) as a destination;
    /// `.home` for any other URL.
    public init(url: URL, host: String) {
        guard
            let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
            components.scheme?.lowercased() == "https",
            components.host?.caseInsensitiveCompare(host) == .orderedSame,
            components.port == nil || components.port == 443,
            components.user == nil, components.password == nil
        else {
            self = .home
            return
        }
        self.init(next: components.percentEncodedPath)
    }

    /// [next] as a destination. Only a same-site path counts (`/…`, never `//host`, `/\host` or a
    /// URL, as EMAIL_LINK_NEXT_PATTERN); each segment is percent-decoded once, as apps/web encodes it.
    public init(next: String?) {
        self = Self.place(next)
        if self == .home, let next, next == "/channel-invite" || next.hasPrefix("/channel-invite/") {
            self = .damagedChannelInvite
        }
    }

    private static func place(_ next: String?) -> Self {
        guard let next, next.hasPrefix("/"), !next.hasPrefix("//"), !next.hasPrefix("/\\"),
            !next.contains(where: \.isWhitespace)
        else {
            return .home
        }
        let pathPart = next.prefix { $0 != "?" && $0 != "#" }
        var raws = pathPart.split(separator: "/", omittingEmptySubsequences: false).dropFirst()
        // One trailing slash is the same page (`/invite/abc/`).
        if raws.count > 1, raws.last?.isEmpty == true { raws = raws.dropLast() }
        var segments: [String] = []
        for raw in raws {
            guard let segment = String(raw).removingPercentEncoding,
                !segment.isEmpty, segment != ".", segment != ".."
            else {
                return .home
            }
            segments.append(segment)
        }
        switch (segments.first, segments.count) {
        case ("invite"?, 2): return .invite(token: segments[1])
        case ("channel-invite"?, 4):
            return .channelInvite(workspaceSlug: segments[1], channelId: segments[2], inviteId: segments[3])
        // `/workspaces/create` is the web's new-workspace page, not a workspace.
        case ("workspaces"?, 2...) where segments[1] != "create": return .workspace(slug: segments[1])
        default: return .home
        }
    }
}
