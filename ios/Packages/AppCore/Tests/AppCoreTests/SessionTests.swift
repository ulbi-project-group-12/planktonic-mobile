import APIClient
import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

/// As the api's own filter (UL-452): each of its errors has a code, the general one of the status if no other. A body that is
/// not JSON is of somebody else, a proxy, and stays.
func asOfApi(_ status: Int, _ body: String) -> String {
    let general = [403: "access.forbidden", 404: "resource.not_found"]
    guard let code = general[status],
        var json = (try? JSONSerialization.jsonObject(with: Data(body.utf8))) as? [String: Any], json["code"] == nil
    else { return body }
    json["code"] = code
    return (try? JSONSerialization.data(withJSONObject: json)).map { String(decoding: $0, as: UTF8.self) } ?? body
}

/// A server stand-in: answers each request from a handler and records what was sent.
actor ScriptedTransport: ClientTransport {
    struct Sent: Sendable {
        let path: String
        let authorization: String?
        let body: String
        /// The body as it went out, for a test whose text has spaces.
        let raw: String
    }

    typealias Handler = @Sendable (_ path: String, _ authorization: String?, _ body: String) async -> (Int, String)

    private(set) var sent: [Sent] = []
    private let handler: Handler

    init(_ handler: @escaping Handler) {
        self.handler = handler
    }

    func count(_ path: String) -> Int { sent.filter { $0.path == path }.count }

    /// This server's answer, without recording a request: lets another transport delegate to it.
    func answer(_ path: String, _ authorization: String?, _ body: String) async -> (Int, String) {
        let (status, answer) = await handler(path, authorization, body)
        return (status, asOfApi(status, answer))
    }

    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        var text = ""
        if let body { text = String(decoding: try await Data(collecting: body, upTo: 1 << 20), as: UTF8.self) }
        let path = request.path ?? ""
        let authorization = request.headerFields[.authorization]
        // The client pretty-prints JSON (the runtime's default): compare bodies without whitespace.
        let raw = text
        text = text.filter { !$0.isWhitespace }
        sent.append(Sent(path: path, authorization: authorization, body: text, raw: raw))
        let (status, answer) = await handler(path, authorization, text)
        var response = HTTPResponse(status: .init(code: status))
        response.headerFields[.contentType] = "application/json"
        return (response, HTTPBody(Data(asOfApi(status, answer).utf8)))
    }
}

/// Fails every request as if the network were down.
struct OfflineTransport: ClientTransport {
    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        throw URLError(.notConnectedToInternet)
    }
}

/// Never answers and never gives up by itself, only when the request is cancelled, as URLSession does.
private struct SilentTransport: ClientTransport {
    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        try await Task.sleep(for: .seconds(86_400))
        throw URLError(.timedOut)
    }
}

/// Fails in a way nobody planned for.
private struct BrokenTransport: ClientTransport {
    struct Failure: Error {}
    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) {
        throw Failure()
    }
}

actor Flag {
    private(set) var raised = 0
    /// The new count, so that two callers at once never read the same one.
    @discardableResult func raise() -> Int {
        raised += 1
        return raised
    }
    /// Holds an answer until the test lets it go, however slow the machine is. The limit only keeps a
    /// broken test from hanging.
    func untilRaised() async {
        for _ in 0..<12_000 where raised == 0 { try? await Task.sleep(for: .milliseconds(5)) }
    }
}

/// Holds one server answer until the test has put another session in its place.
private actor AnswerGate {
    private var held: CheckedContinuation<Void, Never>?
    var isHolding: Bool { held != nil }

    func wait() async {
        await withCheckedContinuation { held = $0 }
    }

    func release() {
        held?.resume()
        held = nil
    }
}

private func profileBody(idSuffix: String, email: String, name: String) -> String {
    #"{"id":"00000000-0000-4000-8000-\#(idSuffix)","email":"\#(email)","name":"\#(name)","emailVerified":false,"locale":"en","tz":"UTC"}"#
}

let configuration = AppConfiguration(
    environment: .dev,
    apiBaseURL: URL(string: "http://localhost:3001")!,
    appVersion: AppVersion(major: 1, minor: 0, patch: 0))

let meBody = #"{"id":"00000000-0000-4000-8000-000000000001","email":"ada@example.com","name":"Ada","emailVerified":false,"locale":"en","tz":"UTC"}"#
private let unauthorized = #"{"statusCode":401,"message":"Unauthorized","error":"Unauthorized"}"#

func client(_ transport: any ClientTransport, _ tokens: any TokenStore, ended: Flag = Flag()) -> SessionClient {
    APIFactory.authenticatedClient(
        configuration: configuration, transport: transport, tokens: tokens,
        onSessionEnded: { await ended.raise() }, onUpdateRequired: { _ in })
}

/// The same for a store of one sign-in, or a request made directly: of the sign-in in [tokens] now.
func client(_ transport: any ClientTransport, _ tokens: any TokenStore, ended: Flag = Flag()) -> Client {
    let session: SessionClient = client(transport, tokens, ended: ended)
    return session.current
}

struct AuthMiddlewareTests {
    @Test func signedRequestsCarryTheAccessTokenAndSignInDoesNot() async throws {
        let transport = ScriptedTransport { path, _, _ in
            path == "/api/auth/me" ? (200, meBody) : (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let api: Client = client(transport, tokens)

        _ = try await api.authMe().ok
        _ = try await api.authLogin(body: .json(.init(email: "ada@example.com", password: "pw"))).ok

        let sent = await transport.sent
        #expect(sent[0].authorization == "Bearer a1")
        #expect(sent[1].path == "/api/auth/login")
        #expect(sent[1].authorization == nil)
    }

    @Test func a401RefreshesOnceAndRetriesWithTheRotatedPair() async throws {
        let transport = ScriptedTransport { path, authorization, body in
            switch path {
            case "/api/auth/refresh":
                #expect(body.contains(#""refreshToken":"r1""#))
                return (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            default:
                return authorization == "Bearer a2" ? (200, meBody) : (401, unauthorized)
            }
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))

        let me = try await client(transport, tokens).authMe().ok.body.json

        #expect(me.email == "ada@example.com")
        #expect(tokens.tokens == SessionTokens(accessToken: "a2", refreshToken: "r2"))
        #expect(await transport.count("/api/auth/refresh") == 1)
        let refreshRequest = try #require(await transport.sent.first { $0.path == "/api/auth/refresh" })
        #expect(refreshRequest.authorization == nil)
    }

    @Test func parallel401sShareOneRefresh() async throws {
        let transport = ScriptedTransport { path, authorization, _ in
            if path == "/api/auth/refresh" {
                // Slow enough that every request has failed before it answers.
                try? await Task.sleep(for: .milliseconds(200))
                return (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            }
            return authorization == "Bearer a2" ? (200, meBody) : (401, unauthorized)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let api: Client = client(transport, tokens)

        try await withThrowingTaskGroup(of: String.self) { group in
            for _ in 0..<5 {
                group.addTask { try await api.authMe().ok.body.json.email }
            }
            for try await email in group { #expect(email == "ada@example.com") }
        }

        #expect(await transport.count("/api/auth/refresh") == 1)
        #expect(tokens.history == [SessionTokens(accessToken: "a2", refreshToken: "r2")])
    }

    /// Given up while the refresh was out: not sent again. The refresh goes on, for the others.
    @Test func aRequestGivenUpDuringTheRefreshIsNotSentAgain() async throws {
        let gate = AnswerGate()
        let transport = ScriptedTransport { path, authorization, _ in
            if path == "/api/auth/refresh" {
                await gate.wait()
                return (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            }
            guard authorization == "Bearer a2" else { return (401, unauthorized) }
            return (200, path == "/api/auth/me" ? meBody : #"{"revokedCount":3}"#)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let api: Client = client(transport, tokens)

        let givenUp = Task { try await api.authRevokeOtherSessions().ok }
        while !(await gate.isHolding) { await Task.yield() }
        let other = Task { try await api.authMe().ok.body.json.email }
        while await transport.count("/api/auth/me") == 0 { await Task.yield() }
        givenUp.cancel()
        await gate.release()

        await #expect(throws: (any Error).self) { try await givenUp.value }
        #expect(try await other.value == "ada@example.com")
        #expect(await transport.sent.filter { !$0.path.hasPrefix("/api/auth/me") && $0.path != "/api/auth/refresh" }.count == 1)
        #expect(await transport.count("/api/auth/refresh") == 1)
        #expect(tokens.tokens == SessionTokens(accessToken: "a2", refreshToken: "r2"))
    }

    @Test func aRejectedRefreshTokenEndsTheSession() async throws {
        let transport = ScriptedTransport { _, _, _ in (401, unauthorized) }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let ended = Flag()

        await #expect(throws: (any Error).self) { try await client(transport, tokens, ended: ended).authMe().ok }

        #expect(tokens.tokens == nil)
        #expect(await ended.raised == 1)
        #expect(await transport.count("/api/auth/refresh") == 1)
    }

    @Test func aFailedRefreshOfflineKeepsTheSession() async throws {
        let transport = ScriptedTransport { path, _, _ in
            path == "/api/auth/refresh" ? (503, #"{"statusCode":503}"#) : (401, unauthorized)
        }
        let pair = SessionTokens(accessToken: "a1", refreshToken: "r1")
        let tokens = InMemoryTokenStore(pair)
        let ended = Flag()

        await #expect(throws: (any Error).self) { try await client(transport, tokens, ended: ended).authMe().ok }

        #expect(tokens.tokens == pair)
        #expect(await ended.raised == 0)
    }

    @Test func signedOutRequestsAreSentWithoutAToken() async throws {
        let transport = ScriptedTransport { _, _, _ in (401, unauthorized) }
        let tokens = InMemoryTokenStore()

        await #expect(throws: (any Error).self) { try await client(transport, tokens).authMe().ok }

        #expect(await transport.sent.map(\.authorization) == [nil])
        #expect(await transport.count("/api/auth/refresh") == 0)
    }

    /// The worst case of a retry under another account: it would end that account's sessions.
    @Test func aLate401IsNotRetriedUnderAnotherSignIn() async throws {
        let gate = AnswerGate()
        let transport = ScriptedTransport { _, authorization, _ in
            guard authorization == "Bearer a1" else { return (200, #"{"revokedCount":3}"#) }
            await gate.wait()
            return (401, unauthorized)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let api: Client = client(transport, tokens)

        let ending = Task { try await api.authRevokeOtherSessions().ok }
        while !(await gate.isHolding) { await Task.yield() }
        let second = SessionTokens(accessToken: "b1", refreshToken: "s1")
        tokens.save(nil)
        tokens.save(second)
        await gate.release()

        await #expect(throws: (any Error).self) { try await ending.value }
        #expect(await transport.sent.map(\.authorization) == ["Bearer a1"])
        #expect(tokens.tokens == second)
    }

    @Test func aRejectedRefreshOfAnOldSignInKeepsTheNewOne() async throws {
        let gate = AnswerGate()
        let transport = ScriptedTransport { path, authorization, body in
            if path == "/api/auth/refresh" {
                if body.contains("r1") {
                    await gate.wait()
                    return (401, unauthorized)
                }
                return (200, #"{"accessToken":"b2","refreshToken":"s2"}"#)
            }
            return authorization == "Bearer b2" ? (200, meBody) : (401, unauthorized)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let ended = Flag()
        let api: SessionClient = client(transport, tokens, ended: ended)

        let old = Task { try await api.current.authMe().ok }
        while !(await gate.isHolding) { await Task.yield() }
        tokens.save(nil)
        tokens.save(SessionTokens(accessToken: "b1", refreshToken: "s1"))
        // The new sign-in refreshes on its own while the old refresh is still out.
        _ = try await api.current.authMe().ok
        await gate.release()

        await #expect(throws: (any Error).self) { try await old.value }
        #expect(tokens.tokens == SessionTokens(accessToken: "b2", refreshToken: "s2"))
        #expect(await ended.raised == 0)
    }
}

struct APIErrorTests {
    @Test func readsTheFieldsTheAppActsOn() {
        let body = Data(
            #"{"statusCode":401,"code":"auth.two_factor_required","twoFactorTicket":"t1","retryAfterSeconds":30,"issues":[{"code":"auth.password_too_short","path":"password"}]}"#
                .utf8)
        #expect(
            APIError(status: 401, body: body)
                == APIError(
                    status: 401, code: "auth.two_factor_required", issueCode: "auth.password_too_short",
                    retryAfterSeconds: 30, twoFactorTicket: "t1", issuePaths: ["password"]))
        #expect(APIError(status: 502, body: Data("<html>".utf8)) == APIError(status: 502))
    }

    @Test(arguments: [
        (#""retryAfterSeconds":1"#, 1), (#""retryAfterSeconds":86400"#, 86400), (#""retryAfterMs":1"#, 1),
        (#""retryAfterSeconds":0"#, nil), (#""retryAfterSeconds":-5"#, nil), (#""retryAfterMs":-5000"#, nil),
        (#""retryAfterSeconds":86401"#, nil), (#""retryAfterSeconds":9223372036854775807"#, nil),
        (#""retryAfterMs":9223372036854775807"#, nil), (#""retryAfterSeconds":1e300"#, nil),
    ] as [(String, Int?)])
    func aWaitNobodyCouldMeanIsLeftOut(_ field: String, _ expected: Int?) {
        #expect(APIError(status: 429, body: Data("{\(field)}".utf8)).retryAfterSeconds == expected)
    }

    @Test func mapsToFailures() {
        #expect(AuthFailure(APIError(status: 401, code: "auth.two_factor_required", twoFactorTicket: "t")) == .twoFactorRequired(ticket: "t"))
        #expect(AuthFailure(APIError(status: 401)) == .invalidCredentials)
        #expect(AuthFailure(APIError(status: 401, code: "auth.two_factor_invalid")) == .twoFactorInvalid)
        #expect(AuthFailure(APIError(status: 401, code: "auth.two_factor_challenge_invalid")) == .twoFactorExpired)
        #expect(AuthFailure(APIError(status: 429, retryAfterSeconds: 12)) == .rateLimited(retryAfterSeconds: 12))
        #expect(AuthFailure(APIError(status: 409, code: "auth.email_taken")) == .emailTaken)
        #expect(AuthFailure(APIError(status: 409, code: "auth.email_verification_used")) == .linkUsed)
        #expect(AuthFailure(APIError(status: 410)) == .linkExpired)
        #expect(AuthFailure(APIError(status: 400, code: "validation.failed", issueCode: "auth.password_too_short")) == .invalid(code: "auth.password_too_short"))
        #expect(AuthFailure(APIError(status: 500)) == .unavailable)
        #expect(AuthFailure(URLError(.notConnectedToInternet)) == .offline)
    }
}

@Suite(.serialized)
@MainActor
struct SessionStoreTests {
    @Test func signInStoresThePairAndLoadsTheProfile() async {
        let transport = ScriptedTransport { path, _, body in
            if path == "/api/auth/login" {
                #expect(body.contains(#""email":"ada@example.com""#))
                return (200, #"{"accessToken":"a1","refreshToken":"r1"}"#)
            }
            return (200, meBody)
        }
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        #expect(store.state == .signedOut)

        #expect(await store.signIn(email: " ada@example.com ", password: "correct horse") == nil)

        #expect(tokens.tokens == SessionTokens(accessToken: "a1", refreshToken: "r1"))
        #expect(
            store.user
                == CurrentUser(
                    id: "00000000-0000-4000-8000-000000000001", email: "ada@example.com", name: "Ada",
                    emailVerified: false, tz: "UTC", locale: "en"))
    }

    @Test func signInFailuresAreExplainedNotThrown() async {
        let answers: [(Int, String, AuthFailure)] = [
            (401, #"{"statusCode":401,"message":"Invalid email or password","error":"Unauthorized"}"#, .invalidCredentials),
            (401, #"{"statusCode":401,"code":"auth.two_factor_required","message":"Two-factor authentication required","error":"Unauthorized","twoFactorTicket":"tk"}"#, .twoFactorRequired(ticket: "tk")),
            (429, #"{"statusCode":429,"code":"auth.too_many_login_attempts","retryAfterSeconds":9}"#, .rateLimited(retryAfterSeconds: 9)),
            (403, #"{"statusCode":403,"code":"auth.account_blocked","message":"x"}"#, .accountDeactivated),
            // Another 403, or one without a code, is shown as before.
            (403, #"{"statusCode":403,"code":"auth.other","message":"x"}"#, .unavailable),
            (403, #"{"statusCode":403,"message":"x"}"#, .unavailable),
        ]
        for (status, body, expected) in answers {
            let transport = ScriptedTransport { _, _, _ in (status, body) }
            let tokens = InMemoryTokenStore()
            let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
            #expect(await store.signIn(email: "ada@example.com", password: "pw") == expected)
            #expect(tokens.tokens == nil)
            #expect(store.state == .signedOut)
        }
        let tokens = InMemoryTokenStore()
        let offline = SessionStore(client: client(OfflineTransport(), tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        #expect(await offline.signIn(email: "ada@example.com", password: "pw") == .offline)
    }

    @Test func registerThenSignsIn() async {
        let transport = ScriptedTransport { path, _, _ in
            switch path {
            case "/api/auth/register":
                return (201, #"{"id":"00000000-0000-4000-8000-000000000001","email":"ada@example.com","name":"Ada"}"#)
            case "/api/auth/login": return (200, #"{"accessToken":"a1","refreshToken":"r1"}"#)
            default: return (200, meBody)
            }
        }
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        #expect(
            await store.register(
                name: " Ada ", email: "ada@example.com", password: "correct horse battery",
                confirmPassword: "correct horse battery", language: "ru") == nil)
        #expect(tokens.tokens?.refreshToken == "r1")
    }

    @Test func aTakenAddressStopsRegistration() async {
        let transport = ScriptedTransport { _, _, _ in (409, #"{"statusCode":409,"code":"auth.email_taken"}"#) }
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        #expect(
            await store.register(
                name: "Ada", email: "ada@example.com", password: "p", confirmPassword: "p", language: "en")
                == .emailTaken)
        #expect(await transport.count("/api/auth/login") == 0)
    }

    @Test func profileUpdateSavesTheNameZoneAndLanguage() async {
        let updated = #"{"id":"00000000-0000-4000-8000-000000000001","email":"ada@example.com","name":"Grace","emailVerified":false,"locale":"ru","tz":"Europe/Berlin"}"#
        let transport = ScriptedTransport { path, _, body in
            if path == "/api/users/me" {
                #expect(body.contains(#""name":"Grace""#))
                #expect(body.contains(#""tz":"Europe\/Berlin""#) || body.contains(#""tz":"Europe/Berlin""#))
                #expect(body.contains(#""locale":"ru""#))
                return (200, updated)
            }
            return (200, meBody)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let defaults = InMemoryDefaults()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: defaults, clock: ManualClock())

        #expect(await store.updateProfile(name: "Grace", tz: "Europe/Berlin", locale: "ru") == nil)

        #expect(store.user?.name == "Grace")
        #expect(store.user?.tz == "Europe/Berlin")
        #expect(store.user?.locale == "ru")
        #expect(defaults.stringArray(forKey: "AppleLanguages") == ["ru"])
    }

    @Test func theSavedLanguageOfTheProfileBecomesTheApps() async {
        let russian = meBody.replacingOccurrences(of: #""locale":"en""#, with: #""locale":"ru""#)
        let transport = ScriptedTransport { _, _, _ in (200, russian) }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let defaults = InMemoryDefaults()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: defaults, clock: ManualClock())

        await store.refreshProfile()

        #expect(defaults.stringArray(forKey: "AppleLanguages") == ["ru"])
    }

    @Test func aProfileWithoutALanguageTakesTheAppsLanguageOnce() async {
        let appLanguage = ProfileLanguage.current
        let withoutLanguage = meBody.replacingOccurrences(of: #""locale":"en""#, with: #""locale":null"#)
        let saved = meBody.replacingOccurrences(
            of: #""locale":"en""#, with: "\"locale\":\"\(appLanguage.rawValue)\"")
        let transport = ScriptedTransport { path, _, body in
            if path == "/api/users/me" {
                #expect(body.contains("\"locale\":\"\(appLanguage.rawValue)\""))
                return (200, saved)
            }
            return (200, withoutLanguage)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let defaults = InMemoryDefaults()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: defaults, clock: ManualClock())

        await store.refreshProfile()

        #expect(await transport.count("/api/users/me") == 1)
        #expect(store.user?.locale == appLanguage.rawValue)
        #expect(defaults.stringArray(forKey: "AppleLanguages") == [appLanguage.rawValue])
    }


    /// UL-778: a language added after this version is the user's choice, not a missing one.
    @Test func aLanguageThisVersionDoesNotKnowIsKept() async {
        let german = meBody.replacingOccurrences(of: #""locale":"en""#, with: #""locale":"de""#)
        let transport = ScriptedTransport { path, _, body in
            if path == "/api/users/me" { #expect(!body.contains("locale")) }
            return (200, german)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        await store.refreshProfile()

        #expect(await transport.count("/api/users/me") == 0)
        #expect(store.user?.locale == "de")

        // Saving another field sends no language either.
        #expect(await store.updateProfile(name: "Ada", tz: "UTC", locale: "de") == nil)
        #expect(await transport.count("/api/users/me") == 1)
        #expect(store.user?.locale == "de")
    }

    @Test func aFailedLanguageBackfillDoesNotBlockSaving() async {
        let withoutLanguage = meBody.replacingOccurrences(of: #""locale":"en""#, with: #""locale":null"#)
        let transport = ScriptedTransport { path, _, body in
            if path == "/api/users/me" && body.contains(#""name""#) {
                return (200, meBody)
            }
            if path == "/api/users/me" { return (500, "{}") }
            return (200, withoutLanguage)
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        await store.refreshProfile()
        #expect(store.user?.locale == nil)

        #expect(await store.updateProfile(name: "Ada", tz: "UTC", locale: "en") == nil)

        #expect(store.user?.locale == "en")
    }

    @Test func profileLanguageWritesTheAppsLanguageList() throws {
        let defaults = InMemoryDefaults()

        ProfileLanguage.apply(.ru, defaults: defaults)

        #expect(defaults.stringArray(forKey: "AppleLanguages") == ["ru"])
    }

    @Test func deviceSessionsFollowTheSignedInAccountAndRetireOnSignOut() async throws {
        let firstID = "000000000001"
        let secondID = "000000000002"
        let transport = ScriptedTransport { path, authorization, _ in
            switch path {
            case "/api/auth/login":
                return (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            case "/api/auth/me":
                return authorization == "Bearer a2"
                    ? (200, profileBody(idSuffix: secondID, email: "grace@example.com", name: "Grace"))
                    : (200, profileBody(idSuffix: firstID, email: "ada@example.com", name: "Ada"))
            default:
                return (200, "{}")
            }
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        await store.refreshProfile()
        let first = try #require(store.deviceSessions)
        #expect(first.accountID == "00000000-0000-4000-8000-\(firstID)")
        let firstLinked = try #require(store.linkedAccounts)
        #expect(firstLinked.accountID == "00000000-0000-4000-8000-\(firstID)")
        let firstAttachments = try #require(store.attachments)
        #expect(firstAttachments.accountID == "00000000-0000-4000-8000-\(firstID)")

        await store.signOut()

        #expect(first.retired)
        #expect(firstLinked.retired)
        #expect(store.deviceSessions == nil)
        #expect(store.linkedAccounts == nil)
        #expect(store.attachments == nil)

        #expect(await store.signIn(email: "grace@example.com", password: "correct horse") == nil)

        let second = try #require(store.deviceSessions)
        #expect(second.accountID == "00000000-0000-4000-8000-\(secondID)")
        #expect(second !== first)
        #expect(!second.retired)
        let secondLinked = try #require(store.linkedAccounts)
        #expect(secondLinked.accountID == "00000000-0000-4000-8000-\(secondID)")
        #expect(secondLinked !== firstLinked)
        #expect(!secondLinked.retired)
        let secondAttachments = try #require(store.attachments)
        #expect(secondAttachments.accountID == "00000000-0000-4000-8000-\(secondID)")
        #expect(secondAttachments !== firstAttachments)
    }

    @Test func quietTimeFollowsTheSignedInAccountAndRetires() async throws {
        let firstID = "000000000001"
        let secondID = "000000000002"
        let transport = ScriptedTransport { path, authorization, _ in
            switch path {
            case "/api/auth/login":
                return (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            case "/api/auth/me":
                return authorization == "Bearer a2"
                    ? (200, profileBody(idSuffix: secondID, email: "grace@example.com", name: "Grace"))
                    : (200, profileBody(idSuffix: firstID, email: "ada@example.com", name: "Ada"))
            default:
                return (200, "{}")
            }
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        await store.refreshProfile()
        let first = try #require(store.quietTime)
        #expect(first.accountID == "00000000-0000-4000-8000-\(firstID)")

        await store.signOut()

        #expect(first.retired)
        #expect(store.quietTime == nil)

        #expect(await store.signIn(email: "grace@example.com", password: "correct horse") == nil)

        let second = try #require(store.quietTime)
        #expect(second.accountID == "00000000-0000-4000-8000-\(secondID)")
        #expect(second !== first)
        #expect(!second.retired)
    }

    @Test func quietTimeRetiresWhenTheServerEndsTheSession() async throws {
        let transport = ScriptedTransport { path, _, _ in
            switch path {
            case "/api/auth/me": return (200, profileBody(idSuffix: "000000000001", email: "ada@example.com", name: "Ada"))
            default: return (200, "{}")
            }
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        await store.refreshProfile()
        let first = try #require(store.quietTime)

        tokens.save(nil)
        store.sessionEnded()

        #expect(first.retired)
        #expect(store.quietTime == nil)
    }

    /// The same account signs in again: the profile load alone would keep the store of the old sign-in,
    /// because its account id still matches.
    @Test func quietTimeRetiresWhenTheSameAccountSignsInAfterTokensWereLost() async throws {
        let transport = ScriptedTransport { path, _, _ in
            switch path {
            case "/api/auth/login": return (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            case "/api/auth/me":
                return (200, profileBody(idSuffix: "000000000001", email: "ada@example.com", name: "Ada"))
            default: return (200, "{}")
            }
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        await store.refreshProfile()
        let first = try #require(store.quietTime)

        // Losing the pair locally does not itself retire the store; starting the next sign-in must.
        tokens.save(nil)
        #expect(await store.signIn(email: "ada@example.com", password: "correct horse") == nil)

        #expect(first.retired)
        let second = try #require(store.quietTime)
        #expect(second !== first)
        #expect(second.accountID == first.accountID)
    }

    @Test func quietTimeAnswerOfPreviousAccountCannotEnterNewStore() async throws {
        let firstID = "000000000001"
        let secondID = "000000000002"
        let dndPath = "/api/users/me/dnd"
        let gate = AnswerGate()
        let transport = ScriptedTransport { path, authorization, body in
            switch path {
            case dndPath:
                if !body.isEmpty { await gate.wait() }
                return (200, #"{"until":"2027-01-15T10:30:00.000Z"}"#)
            case "/api/auth/login":
                return (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            case "/api/auth/me":
                return authorization == "Bearer a2"
                    ? (200, profileBody(idSuffix: secondID, email: "grace@example.com", name: "Grace"))
                    : (200, profileBody(idSuffix: firstID, email: "ada@example.com", name: "Ada"))
            default:
                return (200, "{}")
            }
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        await store.refreshProfile()
        let first = try #require(store.quietTime)

        let writing = Task { await first.setDnd(.hour) }
        while !(await gate.isHolding) { await Task.yield() }
        await store.signOut()
        #expect(await store.signIn(email: "grace@example.com", password: "correct horse") == nil)
        let second = try #require(store.quietTime)

        await gate.release()
        _ = await writing.value

        #expect(first.retired)
        #expect(!first.dndLoaded)
        #expect(first.activeUntil == nil)
        #expect(first.dndFailure == nil)
        #expect(second !== first)
        #expect(!second.dndLoaded)
        #expect(second.activeUntil == nil)
        #expect(await transport.count(dndPath) == 1)
    }

    /// Downloads an earlier run left: signed out offline before any profile was loaded, and at a
    /// start without a session (that sign-out failed to remove them, or the app ended first).
    @Test func downloadsOfAnEarlierRunAreRemovedWithoutAProfile() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("downloads-\(UUID().uuidString)")
        func leaveFile() throws {
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            try Data("secret".utf8).write(to: root.appendingPathComponent("a.pdf"))
        }
        try leaveFile()
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(OfflineTransport(), tokens), tokens: tokens, attachmentsRoot: root, defaults: InMemoryDefaults(), clock: ManualClock())
        #expect(store.attachments == nil)
        #expect(FileManager.default.fileExists(atPath: root.path))

        await store.signOut()
        #expect(!FileManager.default.fileExists(atPath: root.path))

        try leaveFile()
        _ = SessionStore(client: client(OfflineTransport(), tokens), tokens: tokens, attachmentsRoot: root, defaults: InMemoryDefaults(), clock: ManualClock())
        #expect(!FileManager.default.fileExists(atPath: root.path))
    }

    @Test func aProfileAnswerFromAReplacedSessionIsDropped() async throws {
        let firstID = "000000000001"
        let secondID = "000000000002"
        let gate = AnswerGate()
        let transport = ScriptedTransport { path, authorization, _ in
            switch path {
            case "/api/auth/login":
                return (200, #"{"accessToken":"a2","refreshToken":"r2"}"#)
            case "/api/auth/me":
                if authorization == "Bearer a1" {
                    await gate.wait()
                    return (200, profileBody(idSuffix: firstID, email: "ada@example.com", name: "Ada"))
                }
                return (200, profileBody(idSuffix: secondID, email: "grace@example.com", name: "Grace"))
            default:
                return (200, "{}")
            }
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        let stale = Task { await store.refreshProfile() }
        while !(await gate.isHolding) { await Task.yield() }
        await store.signOut()
        #expect(await store.signIn(email: "grace@example.com", password: "correct horse") == nil)
        #expect(store.user?.id == "00000000-0000-4000-8000-\(secondID)")
        #expect(store.deviceSessions?.accountID == "00000000-0000-4000-8000-\(secondID)")

        await gate.release()
        await stale.value

        #expect(store.user?.id == "00000000-0000-4000-8000-\(secondID)")
        #expect(store.deviceSessions?.accountID == "00000000-0000-4000-8000-\(secondID)")
    }

    @Test func signOutRevokesTheSessionAndForgetsThePair() async {
        let transport = ScriptedTransport { _, _, _ in (200, "{}") }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        #expect(store.state == .signedIn(nil))

        await store.signOut()

        let logout = await transport.sent.first { $0.path == "/api/auth/logout" }
        #expect(logout?.body.contains(#""refreshToken":"r1""#) == true)
        #expect(tokens.tokens == nil)
        #expect(store.state == .signedOut)
    }

    @Test func aSlowSignOutDoesNotEndTheNextSession() async throws {
        let gate = AnswerGate()
        let transport = ScriptedTransport { path, _, _ in
            switch path {
            case "/api/auth/logout":
                await gate.wait()
                return (200, "{}")
            case "/api/auth/login": return (200, #"{"accessToken":"b1","refreshToken":"s1"}"#)
            default: return (200, meBody)
            }
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        await store.refreshProfile()
        let first = try #require(store.deviceSessions)

        let signingOut = Task { await store.signOut() }
        while !(await gate.isHolding) { await Task.yield() }
        // The server ends the session before the logout answers, and the user signs in again.
        tokens.save(nil)
        store.sessionEnded()
        #expect(first.retired)
        #expect(await store.signIn(email: "ada@example.com", password: "correct horse") == nil)
        await gate.release()
        await signingOut.value

        #expect(tokens.tokens == SessionTokens(accessToken: "b1", refreshToken: "s1"))
        #expect(store.user?.email == "ada@example.com")
        #expect(store.deviceSessions?.retired == false)
        // A late "session ended" of the old session changes nothing either.
        store.sessionEnded()
        #expect(store.user?.email == "ada@example.com")
    }

    @Test func signOutOfflineStillEndsTheLocalSession() async {
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(OfflineTransport(), tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        await store.signOut()

        #expect(tokens.tokens == nil)
        #expect(store.state == .signedOut)
    }

    @Test func signOutWaitsTenSecondsForTheServer() async {
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let clock = ManualClock()
        let store = SessionStore(client: client(SilentTransport(), tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: clock)

        let signingOut = Task { await store.signOut() }
        for _ in 0..<2_000 where clock.waiting == 0 { try? await Task.sleep(for: .milliseconds(5)) }
        #expect(clock.waiting == 1)
        clock.advance(by: .milliseconds(9_999))
        #expect(clock.waiting == 1)
        #expect(store.state == .signedIn(nil))
        clock.advance(by: .milliseconds(1))
        // Not `signingOut.value`: a sign-out that still waits must fail here, not hang.
        for _ in 0..<1_000 where store.state != .signedOut { try? await Task.sleep(for: .milliseconds(5)) }
        #expect(tokens.tokens == nil)
        #expect(store.state == .signedOut)
        signingOut.cancel()
        await signingOut.value
    }

    /// The generated client's error describes the whole request, refresh token included.
    @Test func aFailedLogoutIsNamedWithoutItsRequest() async throws {
        func problem(_ transport: any ClientTransport) async -> String? {
            let api: Client = client(transport, InMemoryTokenStore(nil))
            do {
                _ = try await api.authLogout(body: .json(.init(refreshToken: "secret-r1")))
                return "no error"
            } catch {
                return SessionStore.logoutProblem(error)
            }
        }
        let refused = ScriptedTransport { _, _, _ in (500, #"{"statusCode":500,"code":"server.internal"}"#) }
        #expect(await problem(refused) == "500 server.internal")
        #expect(await problem(OfflineTransport()) == nil)
        #expect(await problem(BrokenTransport()) == "Failure")
    }

    @Test func confirmationAcceptsATokenOrThePastedLink() {
        #expect(SessionStore.verificationToken(" abc ") == "abc")
        #expect(SessionStore.verificationToken("https://app.example.com/verify-email#abc") == "abc")
        #expect(SessionStore.verificationToken("https://app.example.com/verify-email?token=abc") == "abc")
    }

    @Test func confirmingTheAddressReloadsTheProfile() async {
        let transport = ScriptedTransport { path, _, body in
            if path == "/api/auth/verify-email" {
                #expect(body.contains(#""token":"abc""#))
                return (200, #"{"status":"confirmed"}"#)
            }
            return (200, meBody.replacingOccurrences(of: #""emailVerified":false"#, with: #""emailVerified":true"#))
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        #expect(await store.confirmEmail("https://app.example.com/verify-email#abc") == nil)
        #expect(store.user?.emailVerified == true)
    }
}

struct TwoFactorCodeTests {
    @Test func acceptsAuthenticatorAndRecoveryCodes() {
        #expect(TwoFactorCode.normalized("123456") == "123456")
        #expect(TwoFactorCode.normalized(" 123 456 ") == "123456")
        #expect(TwoFactorCode.normalized("ABCD-2345") == "ABCD-2345")
        #expect(TwoFactorCode.normalized("abcd-2345") == "ABCD-2345")
        #expect(TwoFactorCode.normalized("abcd2345") == "ABCD-2345")
    }

    @Test func rejectsWhatIsNotAWholeCode() {
        for text in ["", "12345", "1234567", "12345a", "ABCD-234", "ABC-D2345", "ABCD--2345", "ABCD-0123", "OIOI-2345", "١٢٣٤٥٦"] {
            #expect(TwoFactorCode.normalized(text) == nil, "\(text)")
        }
    }
}

private let twoFactorRequired = #"{"statusCode":401,"code":"auth.two_factor_required","message":"Two-factor authentication required","error":"Unauthorized","twoFactorTicket":"ticket-0123456789abcdef0123456789abcdef"}"#

@MainActor
struct TwoFactorSignInTests {
    @Test func theTicketAndCodeFinishTheSignIn() async {
        let transport = ScriptedTransport { path, authorization, body in
            switch path {
            case "/api/auth/login":
                return (401, twoFactorRequired)
            case "/api/auth/login/two-factor":
                #expect(authorization == nil)
                #expect(body.contains(#""ticket":"ticket-0123456789abcdef0123456789abcdef""#))
                #expect(body.contains(#""code":"ABCD-2345""#))
                return (200, #"{"accessToken":"a1","refreshToken":"r1"}"#)
            default:
                return (200, meBody)
            }
        }
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        let first = await store.signIn(email: "ada@example.com", password: "correct horse")
        #expect(first == .twoFactorRequired(ticket: "ticket-0123456789abcdef0123456789abcdef"))
        #expect(tokens.tokens == nil)

        #expect(await store.completeTwoFactor(ticket: "ticket-0123456789abcdef0123456789abcdef", code: "abcd2345") == nil)
        #expect(tokens.tokens == SessionTokens(accessToken: "a1", refreshToken: "r1"))
        #expect(store.user?.email == "ada@example.com")
        // A wrong 401 on the public step must not turn into a refresh.
        #expect(await transport.count("/api/auth/refresh") == 0)
    }

    @Test func failuresOfTheSecondStepAreExplained() async {
        let answers: [(Int, String, AuthFailure)] = [
            (401, #"{"statusCode":401,"code":"auth.two_factor_invalid","message":"Invalid authentication code","error":"Unauthorized"}"#, .twoFactorInvalid),
            (401, #"{"statusCode":401,"code":"auth.two_factor_challenge_invalid","message":"This sign-in attempt is invalid or has expired","error":"Unauthorized"}"#, .twoFactorExpired),
            (429, #"{"statusCode":429,"code":"auth.too_many_login_attempts","message":"Too many login attempts","retryAfterSeconds":42}"#, .rateLimited(retryAfterSeconds: 42)),
            (401, #"{"statusCode":401,"code":"auth.unauthorized","message":"Unauthorized","error":"Unauthorized"}"#, .twoFactorExpired),
            (409, #"{"statusCode":409,"code":"auth.two_factor_not_enabled","message":"Two-factor authentication is not enabled","error":"Conflict"}"#, .twoFactorExpired),
        ]
        for (status, body, expected) in answers {
            let transport = ScriptedTransport { _, _, _ in (status, body) }
            let tokens = InMemoryTokenStore()
            let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
            #expect(await store.completeTwoFactor(ticket: "ticket-0123456789abcdef0123456789abcdef", code: "123456") == expected)
            #expect(tokens.tokens == nil)
            #expect(store.state == .signedOut)
            #expect(await transport.count("/api/auth/login/two-factor") == 1)
        }
    }
}

private let linkToken = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdE"

@MainActor
struct EmailLinkSignInTests {
    @Test func aLinkThatOpensTheAppSignsInAndKeepsTheDestination() async {
        let transport = ScriptedTransport { path, authorization, body in
            switch path {
            case "/api/auth/email-link/verify":
                #expect(authorization == nil)
                #expect(body == #"{"token":"\#(linkToken)"}"#)
                return (200, #"{"accessToken":"a1","refreshToken":"r1","next":"/invite/abc"}"#)
            default:
                return (200, meBody)
            }
        }
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())

        #expect(store.open(URL(string: "https://app.example.com/login/link#\(linkToken)")!, host: "app.example.com"))
        #expect(store.incomingLinkToken == linkToken)
        let taken = store.takeIncomingLinkToken()
        #expect(taken == linkToken)
        #expect(store.takeIncomingLinkToken() == nil)

        #expect(await store.signInWithEmailLink(token: linkToken) == nil)
        #expect(tokens.tokens == SessionTokens(accessToken: "a1", refreshToken: "r1"))
        #expect(store.consumeDestination() == .invite(token: "abc"))
        #expect(store.consumeDestination() == nil)
    }

    @Test func aLinkWhileSignedInOrToAnotherHostIsIgnored() {
        let tokens = InMemoryTokenStore()
        let signedOut = SessionStore(client: client(OfflineTransport(), tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        #expect(!signedOut.open(URL(string: "https://evil.example.com/login/link#\(linkToken)")!, host: "app.example.com"))
        #expect(signedOut.incomingLinkToken == nil)

        let held = InMemoryTokenStore()
        held.save(SessionTokens(accessToken: "a0", refreshToken: "r0"))
        let signedIn = SessionStore(client: client(OfflineTransport(), held), tokens: held, defaults: InMemoryDefaults(), clock: ManualClock())
        #expect(!signedIn.open(URL(string: "https://app.example.com/login/link#\(linkToken)")!, host: "app.example.com"))
        #expect(signedIn.incomingLinkToken == nil)
        #expect(held.tokens == SessionTokens(accessToken: "a0", refreshToken: "r0"))
    }

    @Test func theLettersCodeSignsInWithTheAddress() async {
        let transport = ScriptedTransport { path, _, body in
            switch path {
            case "/api/auth/email-link":
                #expect(body.contains(#""email":"ada@example.com""#))
                return (202, #"{"expiresInMinutes":15}"#)
            case "/api/auth/email-link/verify":
                #expect(body.contains(#""email":"ada@example.com""#))
                #expect(body.contains(#""code":"042917""#))
                return (200, #"{"accessToken":"a1","refreshToken":"r1"}"#)
            default:
                return (200, meBody)
            }
        }
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        #expect(await store.requestEmailLink(email: " ada@example.com ") == nil)
        #expect(await store.signInWithEmailCode(email: "ada@example.com", code: "042 917") == nil)
        #expect(tokens.tokens == SessionTokens(accessToken: "a1", refreshToken: "r1"))
        #expect(store.destination == nil)
    }

    @Test func failuresOfTheLetterAreExplained() async {
        let answers: [(Int, String, AuthFailure)] = [
            (400, #"{"statusCode":400,"code":"auth.email_link_invalid","message":"Invalid link","error":"Bad Request"}"#, .emailLinkInvalid),
            (401, #"{"statusCode":401,"code":"auth.two_factor_required","message":"Two-factor authentication required","error":"Unauthorized","twoFactorTicket":"tk"}"#, .twoFactorRequired(ticket: "tk")),
            (429, #"{"statusCode":429,"code":"auth.too_many_email_link_attempts","message":"Too many sign-in attempts","retryAfterSeconds":30}"#, .rateLimited(retryAfterSeconds: 30)),
        ]
        for (status, body, expected) in answers {
            let transport = ScriptedTransport { _, _, _ in (status, body) }
            let tokens = InMemoryTokenStore()
            let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
            #expect(await store.signInWithEmailLink(token: linkToken) == expected)
            #expect(tokens.tokens == nil)
            #expect(store.state == .signedOut)
            #expect(await transport.count("/api/auth/refresh") == 0)
        }
    }

    @Test func theSecondFactorAfterALinkKeepsTheDestination() async {
        let transport = ScriptedTransport { path, _, _ in
            path == "/api/auth/login/two-factor"
                ? (200, #"{"accessToken":"a1","refreshToken":"r1","next":"/workspaces/team"}"#)
                : (200, meBody)
        }
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        #expect(await store.completeTwoFactor(ticket: "ticket-0123456789abcdef0123456789abcdef", code: "123456") == nil)
        #expect(store.destination == .workspace(slug: "team"))
    }
}
