import Foundation
import Testing

@testable import AppCore

private let state = "c3RhdGUtc3RhdGUtc3RhdGUtc3RhdGUtc3RhdGUtc3Q"
private let redirect = "app.example:/oauth/github"
private let startBody = #"{"authorizeUrl":"https://github.com/login/oauth/authorize?client_id=x&state=\#(state)","state":"\#(state)","redirectUri":"\#(redirect)"}"#

struct PKCETests {
    @Test func theVerifierIsLongRandomAndUnreserved() {
        let verifier = PKCE.verifier()
        #expect(verifier.count == 86)
        #expect(verifier.wholeMatch(of: /[A-Za-z0-9._~-]{43,128}/) != nil)
        #expect(PKCE.verifier() != verifier)
    }

    @Test func theChallengeIsS256AsTheRFCExampleShows() {
        // RFC 7636 Appendix B.
        #expect(
            PKCE.challenge(for: "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
                == "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
    }
}

struct GitHubRedirectTests {
    @Test func readsTheCodeAndStateOfThisFlowOnly() throws {
        #expect(
            GitHubRedirect(URL(string: "app.example:/oauth/github?code=abc&state=\(state)")!, redirectURI: redirect)
                == .code("abc", state: state))
        // The scheme is compared case-insensitively, the path exactly.
        #expect(
            GitHubRedirect(URL(string: "APP.EXAMPLE:/oauth/github?code=abc&state=\(state)")!, redirectURI: redirect)
                == .code("abc", state: state))
        #expect(GitHubRedirect(URL(string: "app.example:/oauth/other?code=abc&state=s")!, redirectURI: redirect) == nil)
        #expect(GitHubRedirect(URL(string: "other:/oauth/github?code=abc&state=s")!, redirectURI: redirect) == nil)
        // A code without a state is nobody's.
        #expect(GitHubRedirect(URL(string: "app.example:/oauth/github?code=abc")!, redirectURI: redirect) == nil)
    }

    @Test func readsTheProvidersError() {
        #expect(
            GitHubRedirect(URL(string: "app.example:/oauth/github?error=access_denied&state=s")!, redirectURI: redirect)
                == .error("access_denied", state: "s"))
    }

    @Test func theCallbackFollowsTheRedirectAddress() throws {
        let url = try #require(URL(string: "https://github.com/login/oauth/authorize"))
        func callback(_ redirectURI: String) -> GitHubAuthorization.Callback? {
            GitHubAuthorization(authorizeURL: url, redirectURI: redirectURI, state: state, verifier: "v").callback
        }
        #expect(callback(redirect) == .customScheme("app.example"))
        // No webcredentials domain yet: an https redirect cannot be waited for.
        #expect(callback("https://app.example.com/oauth/github") == nil)
        let https = GitHubAuthorization(
            authorizeURL: url, redirectURI: "https://App.Example.com/oauth/github", state: state, verifier: "v")
        #expect(
            https.callback(webCredentialHosts: ["app.example.com"])
                == .https(host: "app.example.com", path: "/oauth/github"))
        #expect(callback("http://app.example.com/oauth/github") == nil)
        #expect(callback("no scheme") == nil)
    }

    @Test func aRootPathRedirectMatches() {
        #expect(
            GitHubRedirect(URL(string: "https://app.example.com/?code=c&state=s")!, redirectURI: "https://app.example.com")
                == .code("c", state: "s"))
    }

    @Test func onlyGitHubsAuthorizationPageIsOpened() async {
        for address in ["https://evil.example/login/oauth/authorize", "javascript:alert(1)", "http://github.com/login/oauth/authorize"] {
            let body = #"{"authorizeUrl":"\#(address)","state":"\#(state)","redirectUri":"\#(redirect)"}"#
            let transport = ScriptedTransport { _, _, _ in (200, body) }
            let tokens = InMemoryTokenStore()
            let store = await SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
            guard case .failure(let failure) = await store.startGitHubSignIn() else {
                Issue.record("\(address) should be refused")
                continue
            }
            #expect(failure == .githubUnavailable)
        }
    }
}

@MainActor
struct GitHubSignInTests {
    @Test func aFullSignInSendsTheVerifierOfTheChallenge() async throws {
        let transport = ScriptedTransport { path, authorization, body in
            switch path {
            case "/api/auth/github/native/start":
                #expect(authorization == nil)
                #expect(body.contains(#""codeChallengeMethod":"S256""#))
                return (200, startBody)
            case "/api/auth/github/native/complete":
                #expect(authorization == nil)
                return (200, #"{"accessToken":"a1","refreshToken":"r1"}"#)
            default:
                return (200, meBody)
            }
        }
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        guard case .success(let flow) = await store.startGitHubSignIn() else {
            Issue.record("start failed")
            return
        }
        #expect(flow.state == state)
        #expect(flow.redirectURI == redirect)

        let callback = try #require(URL(string: "\(redirect)?code=the-code&state=\(state)"))
        #expect(await store.completeGitHubSignIn(flow, callback: callback) == nil)
        #expect(tokens.tokens == SessionTokens(accessToken: "a1", refreshToken: "r1"))
        #expect(store.user?.email == "ada@example.com")

        let sent = await transport.sent
        let start = try #require(sent.first { $0.path == "/api/auth/github/native/start" })
        let complete = try #require(sent.first { $0.path == "/api/auth/github/native/complete" })
        // The challenge sent first is the S256 of the verifier sent last.
        #expect(start.body.contains(#""codeChallenge":"\#(PKCE.challenge(for: flow.verifier))""#))
        #expect(complete.body.contains(#""codeVerifier":"\#(flow.verifier)""#))
        #expect(complete.body.contains(#""code":"the-code""#))
    }

    @Test func aForeignStateOrADeclineNeverReachesTheApi() async throws {
        let transport = ScriptedTransport { path, _, _ in
            path.hasSuffix("/start") ? (200, startBody) : (500, "{}")
        }
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        guard case .success(let flow) = await store.startGitHubSignIn() else {
            Issue.record("start failed")
            return
        }
        let foreign = try #require(URL(string: "\(redirect)?code=c&state=someone-else"))
        #expect(await store.completeGitHubSignIn(flow, callback: foreign) == .githubStateInvalid)
        let declined = try #require(URL(string: "\(redirect)?error=access_denied&state=\(state)"))
        #expect(await store.completeGitHubSignIn(flow, callback: declined) == .githubDeclined)
        #expect(await transport.count("/api/auth/github/native/complete") == 0)
        #expect(tokens.tokens == nil)
    }

    @Test func theApisRefusalsAreExplained() async throws {
        let answers: [(Int, String, AuthFailure)] = [
            (400, #"{"statusCode":400,"code":"auth.github_state_invalid","message":"x"}"#, .githubStateInvalid),
            (403, #"{"statusCode":403,"code":"auth.github_account_taken","message":"x"}"#, .githubRefused(code: "auth.github_account_taken")),
            (401, #"{"statusCode":401,"message":"x"}"#, .accountDeactivated),
            (403, #"{"statusCode":403,"code":"auth.account_blocked","message":"x"}"#, .accountDeactivated),
            // An account with two-factor authentication (UL-495): the password sign-in's challenge.
            (401, #"{"statusCode":401,"code":"auth.two_factor_required","message":"x","twoFactorTicket":"ticket-1"}"#, .twoFactorRequired(ticket: "ticket-1")),
            (502, #"{"statusCode":502,"code":"auth.github_upstream","message":"x"}"#, .githubUpstream),
            (503, #"{"statusCode":503,"message":"x"}"#, .githubUnavailable),
            (429, #"{"statusCode":429,"code":"auth.too_many_github_requests","message":"x","retryAfterSeconds":30}"#, .rateLimited(retryAfterSeconds: 30)),
        ]
        for (status, body, expected) in answers {
            let transport = ScriptedTransport { path, _, _ in
                path.hasSuffix("/start") ? (200, startBody) : (status, body)
            }
            let tokens = InMemoryTokenStore()
            let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
            guard case .success(let flow) = await store.startGitHubSignIn() else {
                Issue.record("start failed")
                continue
            }
            let callback = try #require(URL(string: "\(redirect)?code=c&state=\(state)"))
            #expect(await store.completeGitHubSignIn(flow, callback: callback) == expected)
            #expect(tokens.tokens == nil)
        }
    }

    @Test func aSwitchedOffProviderIsSaidAtStart() async {
        let transport = ScriptedTransport { _, _, _ in (503, #"{"statusCode":503,"message":"x"}"#) }
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        guard case .failure(let failure) = await store.startGitHubSignIn() else {
            Issue.record("start should fail")
            return
        }
        #expect(failure == .githubUnavailable)
    }
}
