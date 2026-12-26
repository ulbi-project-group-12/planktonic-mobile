import Foundation
import Testing

@testable import AppCore

private let token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdE"

struct EmailLinkTests {
    @Test func takesTheTokenOfASignInLinkToTheHost() {
        #expect(token.count == 43)
        #expect(EmailLink.token(from: URL(string: "https://app.example.com/login/link#\(token)")!, expectedHost: "app.example.com") == token)
        #expect(EmailLink.token(from: URL(string: "https://APP.example.com:443/login/link#\(token)")!, expectedHost: "app.example.com") == token)
    }

    @Test func takesAPercentEncodedToken() {
        let encoded = URL(string: "https://app.example.com/login/link#%41\(token.dropFirst())")!
        #expect(EmailLink.token(from: encoded, expectedHost: "app.example.com") == token)
        // Decoded once only.
        let twice = URL(string: "https://app.example.com/login/link#%2541\(token.dropFirst())")!
        #expect(EmailLink.token(from: twice, expectedHost: "app.example.com") == nil)
    }

    @Test func ignoresEverythingElse() {
        let rejected = [
            "http://app.example.com/login/link#\(token)",
            "https://evil.example.com/login/link#\(token)",
            "https://app.example.com.evil.com/login/link#\(token)",
            "https://app.example.com:8443/login/link#\(token)",
            "https://user@app.example.com/login/link#\(token)",
            "https://app.example.com/login/link/#\(token)",
            "https://app.example.com/login/links#\(token)",
            "https://app.example.com/verify-email#\(token)",
            "https://app.example.com/login/link?token=\(token)",
            "https://app.example.com/login/link#\(token)A",
            "https://app.example.com/login/link#\(token.dropLast())",
            "https://app.example.com/login/link#\(token.dropLast())=",
            "https://app.example.com/login/link",
        ]
        for text in rejected {
            #expect(EmailLink.token(from: URL(string: text)!, expectedHost: "app.example.com") == nil, "\(text)")
        }
    }

    @Test func readsTheLettersCode() {
        #expect(EmailLink.code("042917") == "042917")
        #expect(EmailLink.code(" 042 917 ") == "042917")
        for text in ["", "04291", "0429170", "04291a", "٠٤٢٩١٧"] {
            #expect(EmailLink.code(text) == nil, "\(text)")
        }
    }
}

struct AppDestinationTests {
    @Test func mapsTheReturnPathToAScreen() {
        #expect(AppDestination(next: nil) == .home)
        #expect(AppDestination(next: "/") == .home)
        #expect(AppDestination(next: "/invite/abc") == .invite(token: "abc"))
        #expect(AppDestination(next: "/invite/a%2Bb") == .invite(token: "a+b"))
        #expect(AppDestination(next: "/channel-invite/team/c1/i1") == .channelInvite(workspaceSlug: "team", channelId: "c1", inviteId: "i1"))
        #expect(AppDestination(next: "/workspaces/team") == .workspace(slug: "team"))
        #expect(AppDestination(next: "/workspaces/team/channels/c1?x=1") == .workspace(slug: "team"))
        #expect(AppDestination(next: "/invite/abc/") == .invite(token: "abc"))
        #expect(AppDestination(next: "/workspaces/create") == .home)
    }

    @Test func aChannelInvitationCountsOnlyOnTheAppsOwnSite() throws {
        let invitation = AppDestination.channelInvite(workspaceSlug: "my-team", channelId: "c1", inviteId: "i1")
        for (link, expected) in [
            ("https://app.example.com/channel-invite/my-team/c1/i1", invitation),
            ("https://evil.example.com/channel-invite/my-team/c1/i1", .home),
            ("http://app.example.com/channel-invite/my-team/c1/i1", .home),
        ] {
            #expect(AppDestination(url: try #require(URL(string: link)), host: "app.example.com") == expected)
        }
    }

    /// Its sheet says that it does not work.
    @Test func aDamagedChannelInvitationIsOneAllTheSame() throws {
        for next in ["/channel-invite", "/channel-invite/", "/channel-invite/team/c1", "/channel-invite/team/c1/i1/x", "/channel-invite//c1/i1", "/channel-invite/team/%ZZ/i1", "/channel-invite/team/c 1/i1"] {
            #expect(AppDestination(next: next) == .damagedChannelInvite, "\(next)")
        }
        for (host, expected) in [("app", AppDestination.damagedChannelInvite), ("evil", .home)] {
            let url = try #require(URL(string: "https://\(host).example.com/channel-invite/team"))
            #expect(AppDestination(url: url, host: "app.example.com") == expected)
        }
    }

    @Test func anythingNotASameSitePathGoesHome() {
        for next in ["//evil.com/invite/abc", "/\\evil.com", "https://evil.com/invite/abc", "invite/abc", "/invite/a b", "/invite/../x", "/invite//abc", "/invite/abc//", "/invite/%ZZ", "/invite/abc/extra", "/channel-inviter/team/c1/i1"] {
            #expect(AppDestination(next: next) == .home, "\(next)")
        }
    }
}

/// The app target signs Staging and Release with the Associated Domains entitlement.
struct UniversalLinkConfigurationTests {
    private static let ios = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().deletingLastPathComponent()

    private static func read(_ path: String) throws -> String {
        try String(contentsOf: ios.appending(path: path), encoding: .utf8)
    }

    @Test func storeAndStagingBuildsClaimTheirHost() throws {
        #expect(try Self.read("App/App.entitlements").contains("<string>applinks:$(APP_LINK_HOST)</string>"))
        let prod = try Self.read("Config/Prod.xcconfig")
        #expect(prod.contains("APP_LINK_HOST = app.$(APP_DOMAIN)"))
        #expect(prod.contains("CODE_SIGN_ENTITLEMENTS = App/App.entitlements"))
        let staging = try Self.read("Config/Staging.xcconfig")
        #expect(staging.contains("APP_LINK_HOST = staging.$(APP_DOMAIN)"))
        #expect(staging.contains("CODE_SIGN_ENTITLEMENTS = App/App.entitlements"))
        #expect(!(try Self.read("Config/Dev.xcconfig")).contains("CODE_SIGN_ENTITLEMENTS"))
    }
}
