import APIClient
import Foundation
import Testing

@testable import AppCore

private let host = "app.example.com"
private let resetToken = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdE"
private let newerToken = "ZyXwVuTsRqPoNmLkJiHgFeDcBa9876543210-_ZyXwV"
private let password = "correct-horse-battery"
private let confirmed = #"{"status":"password_reset"}"#
private let gone = #"{"statusCode":410,"code":"auth.password_reset_invalid","message":"x","error":"Gone"}"#
private let unauthorized = #"{"statusCode":401,"message":"Unauthorized","error":"Unauthorized"}"#
private let first = SessionTokens(accessToken: "a1", refreshToken: "r1")
private let second = SessionTokens(accessToken: "b1", refreshToken: "s1")

private func link(_ fragment: String) -> URL { URL(string: "https://\(host)/reset-password\(fragment)")! }

/// The app around the reset screen: its session over a scripted server, as `AppModel` wires them.
@MainActor
private final class App {
    let transport: ScriptedTransport
    let tokens: InMemoryTokenStore
    let ended = Flag()
    let storage = CountingStorage()
    private(set) var session: SessionStore!

    init(_ pair: SessionTokens? = nil, _ handler: @escaping ScriptedTransport.Handler) {
        transport = ScriptedTransport(handler)
        tokens = InMemoryTokenStore(pair)
        let reference = Reference()
        let authenticated = APIFactory.authenticatedClient(
            configuration: configuration, transport: transport, tokens: tokens,
            onSessionEnded: { [ended] in
                await ended.raise()
                await reference.session?.sessionEnded()
            }, onUpdateRequired: { _ in })
        session = SessionStore(client: authenticated, tokens: tokens, outboxStorage: storage)
        reference.session = session
    }

    /// Opens [url] and gives the screen it opened.
    func open(_ url: URL) throws -> PasswordReset {
        #expect(session.open(url, host: host))
        return try #require(session.passwordReset)
    }

    @MainActor private final class Reference { weak var session: SessionStore? }
}

/// Stands in for the files of unsent messages: only their wipe matters here.
private final class CountingStorage: OutboxStorage, @unchecked Sendable {
    private(set) var wipes = 0
    func load() -> [StoredMessage] { [] }
    func save(_ message: StoredMessage) throws {}
    func delete(_ clientMsgId: String) throws {}
    func wipe() throws { wipes += 1 }
}

struct NewPasswordTests {
    @Test func followsTheContractsRules() {
        let fifteen = String(repeating: "a", count: 15)
        #expect(NewPassword.problem(String(fifteen.dropLast()), confirmation: String(fifteen.dropLast())) == .tooShort)
        #expect(NewPassword.problem(fifteen, confirmation: fifteen) == nil)
        #expect(NewPassword.problem(fifteen, confirmation: fifteen + "a") == .mismatch)
        // The minimum counts code points, the maximum UTF-16 units.
        let emoji = String(repeating: "😀", count: 14)
        #expect(NewPassword.problem(emoji, confirmation: emoji) == .tooShort)
        let long = String(repeating: "😀", count: 64)
        #expect(NewPassword.problem(long, confirmation: long) == nil)
        #expect(NewPassword.problem(long + "a", confirmation: long + "a") == .tooLong)
        // The same text to Swift, another one to the server.
        #expect(NewPassword.problem(fifteen + "\u{e9}", confirmation: fifteen + "e\u{301}") == .mismatch)
    }
}

@MainActor
struct PasswordResetRequestTests {
    @Test func theAnswerSaysOnlyHowLongALinkWorks() async {
        let app = App { _, _, _ in (202, #"{"expiresInMinutes":30}"#) }
        #expect(await app.session.requestPasswordReset(email: " ada@example.com ") == .success(30))
        let sent = await app.transport.sent
        #expect(sent.map(\.path) == ["/api/auth/password-reset/request"])
        #expect(sent.first?.body == #"{"email":"ada@example.com"}"#)
    }

    @Test(arguments: [
        (429, #"{"statusCode":429,"code":"auth.too_many_password_reset_requests","message":"x","retryAfterSeconds":840}"#, AuthFailure.rateLimited(retryAfterSeconds: 840)),
        (429, #"{"statusCode":429,"code":"request.rate_limited","message":"x","retryAfterMs":4001}"#, .rateLimited(retryAfterSeconds: 5)),
        (503, #"{"statusCode":503,"code":"auth.password_reset_unavailable","message":"x"}"#, .passwordResetUnavailable),
        (503, #"{"statusCode":503,"code":"service.unavailable","message":"x"}"#, .passwordResetUnavailable),
        (400, #"{"statusCode":400,"code":"validation.failed","issues":[{"path":"email","code":"validation.invalid_format"}]}"#, .invalid(code: "validation.invalid_format")),
        (500, "{}", .unavailable),
    ])
    func failuresAreExplained(_ status: Int, _ body: String, _ expected: AuthFailure) async {
        let app = App { _, _, _ in (status, body) }
        #expect(await app.session.requestPasswordReset(email: "ada@example.com") == .failure(expected))
    }
}

@MainActor
struct PasswordResetLinkTests {
    @Test func aLinkOpensItsScreenSignedInOrNot() throws {
        for pair in [nil, first] {
            let app = App(pair) { _, _, _ in (200, "{}") }
            #expect(try app.open(link("#\(resetToken)")).step == .form)
            #expect(app.session.incomingLinkToken == nil)
        }
    }

    @Test func aLinkWithoutATokenIsInvalidAndSendsNothing() async throws {
        for fragment in ["", "#", "#short", "#\(resetToken)A", "?token=\(resetToken)"] {
            let app = App { _, _, _ in (200, confirmed) }
            let reset = try app.open(link(fragment))
            #expect(reset.step == .invalidLink, "\(fragment)")
            await reset.submit(password: password, confirmation: password)
            #expect(await app.transport.sent.isEmpty)
            reset.requestNewLink()
            #expect(reset.step == .request)
        }
    }

    @Test func anotherHostOrPathIsNotAResetLink() {
        let app = App { _, _, _ in (200, "{}") }
        for text in [
            "https://evil.example.com/reset-password#\(resetToken)", "http://\(host)/reset-password#\(resetToken)",
            "https://\(host):8443/reset-password#\(resetToken)", "https://\(host)/reset-passwords#\(resetToken)",
        ] {
            #expect(!app.session.open(URL(string: text)!, host: host), "\(text)")
        }
        #expect(app.session.passwordReset == nil)
    }

    @Test func theSameLinkKeepsTheScreenAndANewerOneReplacesIt() throws {
        let app = App { _, _, _ in (200, confirmed) }
        let reset = try app.open(link("#\(resetToken)"))
        #expect(try app.open(link("#\(resetToken)")) === reset)
        let newer = try app.open(link("#\(newerToken)"))
        #expect(newer !== reset)
        #expect(!reset.holds(resetToken))
        #expect(newer.holds(newerToken))
    }

    @Test func aSignInLinkTakesThePlaceOfTheResetScreen() throws {
        let app = App { _, _, _ in (200, confirmed) }
        let reset = try app.open(link("#\(resetToken)"))
        #expect(app.session.open(URL(string: "https://\(host)/login/link#\(newerToken)")!, host: host))
        #expect(app.session.passwordReset == nil)
        #expect(!reset.holds(resetToken))
        #expect(app.session.incomingLinkToken == newerToken)
    }

    /// The late refusal of the first link says nothing about the second.
    @Test func aLateAnswerLeavesTheNewerLinkAlone() async throws {
        let asked = Flag()
        let answered = Flag()
        let app = App { _, _, body in
            guard body.contains(resetToken) else { return (200, confirmed) }
            await asked.raise()
            await answered.untilRaised()
            return (410, gone)
        }
        let old = try app.open(link("#\(resetToken)"))
        let late = Task { await old.submit(password: password, confirmation: password) }
        await asked.untilRaised()
        let newer = try app.open(link("#\(newerToken)"))
        await answered.raise()
        await late.value

        #expect(app.session.passwordReset === newer)
        #expect(newer.step == .form)
        #expect(!newer.busy)
        await newer.submit(password: password, confirmation: password)
        #expect(await app.transport.sent.last?.body.contains(newerToken) == true)
        #expect(newer.step == .done(signedInAs: nil))
    }
}

@MainActor
struct PasswordResetConfirmTests {
    @Test func theNewPasswordIsSentOnceAndSignsNobodyIn() async throws {
        let app = App { _, _, _ in (200, confirmed) }
        let reset = try app.open(link("#\(resetToken)"))
        async let one: Void = reset.submit(password: password, confirmation: password)
        async let two: Void = reset.submit(password: password, confirmation: password)
        _ = await (one, two)

        let sent = await app.transport.sent
        #expect(sent.map(\.path) == ["/api/auth/password-reset/confirm"])
        let body = try #require(sent.first?.body)
        #expect(body.contains(#""token":"\#(resetToken)""#))
        #expect(body.contains(#""password":"\#(password)""#))
        #expect(body.contains(#""confirmPassword":"\#(password)""#))
        #expect(reset.step == .done(signedInAs: nil))
        #expect(!reset.busy)
        #expect(app.session.state == .signedOut)
        #expect(app.tokens.tokens == nil)
    }

    @Test func aPasswordTheFormRefusesIsNotSent() async throws {
        let app = App { _, _, _ in (200, confirmed) }
        let reset = try app.open(link("#\(resetToken)"))
        await reset.submit(password: "short", confirmation: "short")
        await reset.submit(password: password, confirmation: password + "x")
        #expect(await app.transport.sent.isEmpty)
        #expect(reset.step == .form)
    }

    @Test(arguments: [
        (400, #"{"statusCode":400,"code":"validation.failed","issues":[{"path":"password","code":"auth.password_compromised"}]}"#, AuthFailure.invalid(code: "auth.password_compromised")),
        (429, #"{"statusCode":429,"code":"auth.too_many_password_reset_attempts","message":"x","retryAfterSeconds":60}"#, .rateLimited(retryAfterSeconds: 60)),
        (503, #"{"statusCode":503,"code":"service.unavailable","message":"x"}"#, .unavailable),
    ])
    func aRefusalKeepsTheFormAndTheLink(_ status: Int, _ body: String, _ expected: AuthFailure) async throws {
        let refused = Flag()
        let app = App { _, _, _ in await refused.raise() == 1 ? (status, body) : (200, confirmed) }
        let reset = try app.open(link("#\(resetToken)"))
        await reset.submit(password: password, confirmation: password)
        #expect(reset.step == .form)
        #expect(reset.failure == expected)
        #expect(!reset.busy)

        await reset.submit(password: password, confirmation: password)
        #expect(reset.failure == nil)
        #expect(reset.step == .done(signedInAs: nil))
    }

    @Test func aSpentLinkOffersANewOne() async throws {
        let app = App { _, _, _ in (410, gone) }
        let reset = try app.open(link("#\(resetToken)"))
        await reset.submit(password: password, confirmation: password)
        #expect(reset.step == .invalidLink)
        #expect(reset.failure == nil)
        #expect(!reset.holds(resetToken))
    }
}

@MainActor
struct PasswordResetSignedInTests {
    /// The link's account is this app's: the server has ended the session, and the app follows, once.
    @Test func theSameAccountIsSignedOutOnce() async throws {
        let reset = Flag()
        let app = App(first) { path, _, _ in
            if path == "/api/auth/password-reset/confirm" {
                await reset.raise()
                return (200, confirmed)
            }
            return await reset.raised == 0 ? (200, meBody) : (401, unauthorized)
        }
        await app.session.refreshProfile()
        #expect(app.session.outbox != nil)
        let screen = try app.open(link("#\(resetToken)"))
        await screen.submit(password: password, confirmation: password)

        #expect(app.session.state == .signedOut)
        #expect(app.tokens.tokens == nil)
        #expect(await app.ended.raised == 1)
        #expect(app.session.outbox == nil)
        #expect(app.storage.wipes == 1)
        // The result stays on screen over the sign-out.
        #expect(app.session.passwordReset === screen)
        #expect(screen.step == .done(signedInAs: nil))
        #expect(screen.failure == nil)
    }

    @Test func anotherAccountStaysSignedIn() async throws {
        let app = App(first) { path, _, _ in path.hasSuffix("/confirm") ? (200, confirmed) : (200, meBody) }
        await app.session.refreshProfile()
        let outbox = app.session.outbox
        let screen = try app.open(link("#\(resetToken)"))
        await screen.submit(password: password, confirmation: password)

        #expect(screen.step == .done(signedInAs: "ada@example.com"))
        #expect(app.tokens.tokens == first)
        #expect(app.session.user?.email == "ada@example.com")
        #expect(app.session.outbox === outbox)
        #expect(app.storage.wipes == 0)
        #expect(await !app.transport.sent.contains { $0.path == "/api/auth/logout" })
    }

    /// The password is changed whatever the question about this app's session answers, and when.
    @Test func theResultDoesNotWaitForTheSessionsAnswer() async throws {
        let asked = Flag()
        let answered = Flag()
        let app = App(first) { path, _, _ in
            if path.hasSuffix("/confirm") { return (200, confirmed) }
            await asked.raise()
            await answered.untilRaised()
            return (503, "{}")
        }
        let screen = try app.open(link("#\(resetToken)"))
        let submit = Task { await screen.submit(password: password, confirmation: password) }
        await asked.untilRaised()
        #expect(screen.step == .done(signedInAs: nil))
        #expect(!screen.busy)
        await answered.raise()
        await submit.value
        // No answer is neither a sign-out nor a claim about whose account it is.
        #expect(screen.step == .done(signedInAs: nil))
        #expect(app.tokens.tokens == first)
    }

    /// Both operations are public: no token, and a sign-in that changes meanwhile does not stop them.
    @Test func theRequestsCarryNoTokenAndOutliveTheSignIn() async throws {
        let asked = Flag()
        let answered = Flag()
        let app = App(first) { path, _, _ in
            guard path.hasPrefix("/api/auth/password-reset") else { return (200, meBody) }
            await asked.raise()
            await answered.untilRaised()
            return path.hasSuffix("/confirm") ? (200, confirmed) : (202, #"{"expiresInMinutes":30}"#)
        }
        let screen = try app.open(link("#\(resetToken)"))
        let confirm = Task { await screen.submit(password: password, confirmation: password) }
        let request = Task { await app.session.requestPasswordReset(email: "ada@example.com") }
        await asked.untilRaised()
        app.tokens.save(second)
        await answered.raise()
        await confirm.value

        #expect(await request.value == .success(30))
        guard case .done = screen.step else { Issue.record("\(screen.step)"); return }
        let sent = await app.transport.sent.filter { $0.path.hasPrefix("/api/auth/password-reset") }
        #expect(sent.count == 2)
        #expect(sent.allSatisfy { $0.authorization == nil })
    }
}

@MainActor
struct PasswordResetSecrecyTests {
    @Test func theTokenIsForgottenAfterSuccessAndDismissal() async throws {
        let app = App { _, _, _ in (200, confirmed) }
        let done = try app.open(link("#\(resetToken)"))
        await done.submit(password: password, confirmation: password)
        #expect(!done.holds(resetToken))

        let dismissed = try app.open(link("#\(newerToken)"))
        app.session.closePasswordReset()
        #expect(app.session.passwordReset == nil)
        #expect(!dismissed.holds(newerToken))
    }

    /// The screens keep only the address across launches. Read from the source: a saved state cannot
    /// be looked at without a device.
    @Test func theScreensSaveNeitherTokenNorPassword() throws {
        let ios = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let screens = try String(contentsOf: ios.appending(path: "App/Screens/PasswordResetViews.swift"), encoding: .utf8)
        let store = try String(
            contentsOf: ios.appending(path: "Packages/AppCore/Sources/AppCore/PasswordReset.swift"), encoding: .utf8)
        let saved = screens.split(separator: "\n").filter { $0.contains("SceneStorage") }
        #expect(saved.map { $0.trimmingCharacters(in: .whitespaces) } == [#"@SceneStorage("auth.email") private var email = """#])
        for word in ["AppStorage", "UserDefaults", "UIPasteboard", "print(", "Logger", "NSUserActivity", "userActivity"] {
            #expect(!screens.contains(word) && !store.contains(word), "\(word)")
        }
        // Both fields, so that a password manager offers a new password and saves it.
        #expect(screens.components(separatedBy: ".textContentType(.newPassword)").count == 3)
    }
}
