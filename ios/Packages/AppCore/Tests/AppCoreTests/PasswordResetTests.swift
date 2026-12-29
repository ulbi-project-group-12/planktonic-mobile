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
    /// The minimum version the api answers with; this app is 1.0.0.
    let gate = UpdateGate(appVersion: configuration.appVersion) { MobilePlatformRule(minVersion: "2.0.0", storeURL: nil) }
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
            }, onUpdateRequired: { [gate] in await gate.require($0) })
        session = SessionStore(client: authenticated, tokens: tokens, outboxStorage: storage, defaults: InMemoryDefaults(), clock: ManualClock())
        reference.session = session
    }

    /// Opens [url] and gives the screen it opened.
    func open(_ url: URL) throws -> PasswordReset {
        #expect(session.open(url, host: host))
        return try #require(session.passwordReset)
    }

    @MainActor private final class Reference { weak var session: SessionStore? }
}

/// Stands in for the files of unsent messages: only the clean-up after a session matters here.
private final class CountingStorage: OutboxStorage, @unchecked Sendable {
    private(set) var cleanups = 0
    func scan() -> (records: [StoredMessage], complete: Bool) { ([], true) }
    func save(_ message: StoredMessage) throws {}
    func delete(_ clientMsgId: String) throws {}
    func loadRevoked() throws -> RevokedMessages? { nil }
    func saveRevoked(_ revoked: RevokedMessages) throws {}
    func tidy() throws { cleanups += 1 }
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

    /// The refusal was about the last password; a limit or an outage is not about any.
    @Test(arguments: [
        (400, #"{"statusCode":400,"code":"validation.failed","issues":[{"path":"password","code":"auth.password_compromised"}]}"#, true),
        (429, #"{"statusCode":429,"code":"auth.too_many_password_reset_attempts","message":"x","retryAfterSeconds":60}"#, false),
        (503, #"{"statusCode":503,"code":"service.unavailable","message":"x"}"#, false),
    ])
    func typingAnotherPasswordClearsItsRefusal(_ status: Int, _ body: String, _ clears: Bool) async throws {
        let app = App { _, _, _ in (status, body) }
        let reset = try app.open(link("#\(resetToken)"))
        await reset.submit(password: password, confirmation: password)
        #expect(reset.failure != nil)
        reset.passwordEdited()
        #expect((reset.failure == nil) == clears)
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
        #expect(app.storage.cleanups == 1)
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
        #expect(app.storage.cleanups == 0)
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

    /// The answer names the account of a sign-in that is over: not the one that stands now.
    @Test func anAnswerAboutAnEarlierSignInNamesNobody() async throws {
        let asked = Flag()
        let answered = Flag()
        let app = App(first) { path, authorization, _ in
            switch path {
            case "/api/auth/password-reset/confirm": return (200, confirmed)
            case "/api/auth/login": return (200, #"{"accessToken":"b1","refreshToken":"s1"}"#)
            case "/api/auth/me" where authorization == "Bearer a1":
                await asked.raise()
                await answered.untilRaised()
                return (200, meBody)
            case "/api/auth/me": return (200, meBody.replacingOccurrences(of: "ada@", with: "grace@"))
            default: return (200, "{}")
            }
        }
        let screen = try app.open(link("#\(resetToken)"))
        let submit = Task { await screen.submit(password: password, confirmation: password) }
        await asked.untilRaised()
        await app.session.signOut()
        #expect(await app.session.signIn(email: "grace@example.com", password: password) == nil)
        await answered.raise()
        await submit.value

        #expect(app.session.user?.email == "grace@example.com")
        #expect(screen.step == .done(signedInAs: nil))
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

/// A version that must be updated first leaves the link to the browser (UL-820).
@MainActor
struct PasswordResetUpdateTests {
    private nonisolated static let tooOld = #"{"statusCode":426,"code":"app.update_required","message":"x","error":"Upgrade Required","platform":"ios","minVersion":"2.0.0","storeUrl":null}"#

    /// The browser: it keeps what it was given.
    @MainActor private final class Browser {
        var opens = true
        private(set) var links: [URL] = []
        func open(_ url: URL) async -> Bool {
            links.append(url)
            return opens
        }
    }

    @Test func aCheckThatAnswersAfterTheLinkSendsItToTheBrowser() async throws {
        let app = App { _, _, _ in (200, "{}") }
        let browser = Browser()
        let reset = try app.open(link("#\(resetToken)"))
        await app.gate.check()
        #expect(app.gate.isUpdateRequired)
        #expect(app.session.resetLinkForBrowser != nil)
        await app.session.leaveResetLinkToBrowser(browser.open)

        #expect(browser.links == [link("#\(resetToken)")])
        #expect(app.session.passwordReset == nil)
        #expect(!reset.holds(resetToken))
        // Once: nothing is left to open again.
        #expect(app.session.resetLinkForBrowser == nil)
        await app.session.leaveResetLinkToBrowser(browser.open)
        #expect(browser.links.count == 1)
    }

    @Test func aRefusedPasswordLeavesTheLinkToTheBrowser() async throws {
        let app = App { _, _, _ in (426, Self.tooOld) }
        let browser = Browser()
        let reset = try app.open(link("#\(resetToken)"))
        #expect(!app.gate.isUpdateRequired)
        await reset.submit(password: password, confirmation: password)
        #expect(app.gate.isUpdateRequired)
        await app.session.leaveResetLinkToBrowser(browser.open)
        #expect(browser.links == [link("#\(resetToken)")])
    }

    @Test func theSameLinkTappedAgainOpensAgain() async throws {
        let app = App { _, _, _ in (200, "{}") }
        let browser = Browser()
        _ = try app.open(link("#\(resetToken)"))
        let first = try #require(app.session.resetLinkForBrowser)
        await app.session.leaveResetLinkToBrowser(browser.open)
        _ = try app.open(link("#\(resetToken)"))
        #expect(try #require(app.session.resetLinkForBrowser) != first)
        await app.session.leaveResetLinkToBrowser(browser.open)
        #expect(browser.links.count == 2)
    }

    @Test func aLinkTheBrowserDidNotTakeStays() async throws {
        let app = App { _, _, _ in (200, "{}") }
        let browser = Browser()
        browser.opens = false
        let reset = try app.open(link("#\(resetToken)"))
        let first = app.session.resetLinkForBrowser
        await app.session.leaveResetLinkToBrowser(browser.open)
        #expect(app.session.passwordReset === reset)
        #expect(reset.holds(resetToken))
        // The screen sees a tap on the same link, too.
        _ = try app.open(link("#\(resetToken)"))
        #expect(app.session.resetLinkForBrowser != first)
        browser.opens = true
        await app.session.leaveResetLinkToBrowser(browser.open)
        #expect(browser.links.count == 2)
        #expect(app.session.passwordReset == nil)
    }

    /// Two windows show the update screen at once.
    @Test func twoScreensOpenTheBrowserOnce() async throws {
        let app = App { _, _, _ in (200, "{}") }
        let browser = Browser()
        _ = try app.open(link("#\(resetToken)"))
        await app.session.leaveResetLinkToBrowser { url in
            await app.session.leaveResetLinkToBrowser(browser.open)
            return await browser.open(url)
        }
        #expect(browser.links.count == 1)
    }

    @Test func aNewerLinkOutlivesTheHandover() async throws {
        let app = App { _, _, _ in (200, "{}") }
        _ = try app.open(link("#\(resetToken)"))
        await app.session.leaveResetLinkToBrowser { _ in app.session.open(link("#\(newerToken)"), host: host) }
        #expect(app.session.passwordReset?.holds(newerToken) == true)
        #expect(app.session.resetLinkForBrowser != nil)
    }

    /// A link that has just been spent would only look broken in the browser.
    @Test func aPasswordOnItsWayIsAnsweredFirst() async throws {
        let asked = Flag()
        let answered = Flag()
        let app = App { _, _, _ in
            await asked.raise()
            await answered.untilRaised()
            return (200, confirmed)
        }
        let browser = Browser()
        let reset = try app.open(link("#\(resetToken)"))
        let submit = Task { await reset.submit(password: password, confirmation: password) }
        await asked.untilRaised()
        #expect(app.session.resetLinkForBrowser == nil)
        await app.session.leaveResetLinkToBrowser(browser.open)
        await answered.raise()
        await submit.value
        #expect(app.session.resetLinkForBrowser == nil)
        await app.session.leaveResetLinkToBrowser(browser.open)
        #expect(browser.links.isEmpty)
        #expect(reset.step == .done(signedInAs: nil))
    }

    /// The browser page reads the token as it is written; a link without one explains itself there.
    @Test func theBrowserGetsTheLinkTheAppUnderstood() async throws {
        for (opened, expected) in [("#%41\(resetToken.dropFirst())", "#\(resetToken)"), ("#short", "#short")] {
            let app = App { _, _, _ in (200, "{}") }
            let browser = Browser()
            _ = try app.open(link(opened))
            await app.session.leaveResetLinkToBrowser(browser.open)
            #expect(browser.links == [link(expected)])
        }
    }
}

/// A reset link interrupts a sign-in that waits for its 2FA code (UL-820).
@MainActor
struct PasswordResetTwoFactorTests {
    @Test func aCancelledResetKeepsTheSignIn() throws {
        let app = App { _, _, _ in (200, confirmed) }
        app.session.waitForTwoFactor(ticket: "t1")
        _ = try app.open(link("#\(resetToken)"))
        app.session.closePasswordReset()
        #expect(app.session.twoFactorTicket == "t1")
    }

    /// The server has dropped the ticket, and the result asks for a sign-in with the new password.
    @Test func aFinishedResetEndsTheSignIn() async throws {
        let app = App { _, _, _ in (200, confirmed) }
        app.session.waitForTwoFactor(ticket: "t1")
        try await app.open(link("#\(resetToken)")).submit(password: password, confirmation: password)
        #expect(app.session.twoFactorTicket == nil)
    }

    @Test func aRefusedResetKeepsTheSignIn() async throws {
        let app = App { _, _, _ in (410, gone) }
        app.session.waitForTwoFactor(ticket: "t1")
        try await app.open(link("#\(resetToken)")).submit(password: password, confirmation: password)
        #expect(app.session.twoFactorTicket == "t1")
    }

    /// The reset finishes while another request of the sign-in is out: its late answer opens nothing.
    @Test(arguments: ["/api/auth/login", "/api/auth/login/two-factor", "/api/auth/github/native/complete"])
    func aFinishedResetEndsTheSignInUnderWay(_ slow: String) async throws {
        let (asked, answered) = (Flag(), Flag())
        let app = App { path, _, _ in
            if path == "/api/auth/github/native/start" {
                return (200, #"{"authorizeUrl":"https://github.com/login/oauth/authorize?state=st","redirectUri":"app:/oauth/github","state":"st"}"#)
            }
            guard path == slow else { return (200, confirmed) }
            await asked.raise()
            await answered.untilRaised()
            return path == "/api/auth/login/two-factor"
                ? (401, #"{"statusCode":401,"code":"auth.two_factor_invalid","message":"x"}"#)
                : (401, #"{"statusCode":401,"code":"auth.two_factor_required","message":"x","twoFactorTicket":"t2"}"#)
        }
        let session = app.session!
        let checksCode = slow == "/api/auth/login/two-factor"
        if checksCode { session.waitForTwoFactor(ticket: "t1") }
        let gitHub = try await session.startGitHubSignIn().get()
        let late = Task {
            switch slow {
            case "/api/auth/login": return await session.signIn(email: "ada@example.com", password: "old")
            case "/api/auth/login/two-factor": return await session.completeTwoFactor(ticket: "t1", code: "123456")
            default:
                return await session.completeGitHubSignIn(
                    gitHub, callback: URL(string: "app:/oauth/github?code=c&state=st")!)
            }
        }
        await asked.untilRaised()
        try await app.open(link("#\(resetToken)")).submit(password: password, confirmation: password)
        #expect(session.twoFactorTicket == nil)
        await answered.raise()
        #expect(await late.value == (checksCode ? .twoFactorInvalid : .twoFactorExpired))
        #expect(session.twoFactorTicket == nil)
    }

    @Test func aSignInSpendsTheTicket() async {
        let app = App { path, _, _ in
            path == "/api/auth/me" ? (200, meBody) : (200, #"{"accessToken":"b1","refreshToken":"s1"}"#)
        }
        app.session.waitForTwoFactor(ticket: "t1")
        #expect(await app.session.completeTwoFactor(ticket: "t1", code: "123456") == nil)
        #expect(app.session.twoFactorTicket == nil)
    }
}

/// The confirmation link pasted in the profile, which a reset link replaces for a while.
@MainActor
struct ConfirmationLinkTests {
    @Test func itOutlivesAResetLink() throws {
        let app = App(first) { _, _, _ in (200, "{}") }
        app.session.confirmationLink = "pasted"
        _ = try app.open(link("#\(resetToken)"))
        app.session.closePasswordReset()
        #expect(app.session.confirmationLink == "pasted")
        // In the session, not in the screen, and never saved.
        let ios = (0..<5).reduce(URL(fileURLWithPath: #filePath)) { url, _ in url.deletingLastPathComponent() }
        let profile = try String(contentsOf: ios.appending(path: "App/Screens/ProfileView.swift"), encoding: .utf8)
        #expect(profile.contains(#"TextField("Link from the letter", text: $session.confirmationLink)"#))
    }

    @Test func itGoesOnceUsedAndWithTheSignIn() async {
        let app = App(first) { path, _, _ in path == "/api/auth/me" ? (200, meBody) : (200, #"{"status":"verified"}"#) }
        app.session.confirmationLink = "pasted"
        _ = await app.session.confirmEmail("pasted")
        #expect(app.session.confirmationLink == "")

        app.session.confirmationLink = "pasted"
        await app.session.signOut()
        #expect(app.session.confirmationLink == "")

        app.session.confirmationLink = "pasted"
        app.session.sessionEnded()
        #expect(app.session.confirmationLink == "")
    }

    /// A success is about what was sent, in the sign-in that sent it.
    @Test(arguments: [false, true])
    func aLateSuccessLeavesWhatWasPastedMeanwhile(byAnotherSignIn: Bool) async {
        let (asked, answered) = (Flag(), Flag())
        let app = App(first) { path, _, _ in
            switch path {
            case "/api/auth/me": return (200, meBody)
            case "/api/auth/login": return (200, #"{"accessToken":"b1","refreshToken":"s1"}"#)
            default:
                await asked.raise()
                await answered.untilRaised()
                return (200, #"{"status":"verified"}"#)
            }
        }
        let session = app.session!
        session.confirmationLink = "pasted"
        let confirm = Task { await session.confirmEmail("pasted") }
        await asked.untilRaised()
        if byAnotherSignIn {
            app.tokens.save(nil)
            session.sessionEnded()
            #expect(await session.signIn(email: "grace@example.com", password: "pw") == nil)
            session.confirmationLink = "pasted"
        } else {
            session.confirmationLink = "another"
        }
        await answered.raise()
        #expect(await confirm.value == nil)
        #expect(session.confirmationLink == (byAnotherSignIn ? "pasted" : "another"))
    }

    @Test func aRefusedOneStaysToBeCorrected() async {
        let app = App(first) { _, _, _ in (410, gone) }
        app.session.confirmationLink = "pasted"
        _ = await app.session.confirmEmail("pasted")
        #expect(app.session.confirmationLink == "pasted")
    }
}

/// The code step belongs to one sign-in, and only while nobody is signed in (UL-820).
@MainActor
struct TwoFactorTicketTests {
    @Test func aLateAnswerOpensNoCodeStepWhileSignedIn() {
        let app = App(first) { _, _, _ in (200, "{}") }
        app.session.waitForTwoFactor(ticket: "t1")
        #expect(app.session.twoFactorTicket == nil)
    }

    /// The pair can be gone a moment before the session is over here.
    @Test func everyEndOfASessionDropsTheTicket() async {
        let ended = App(first) { _, _, _ in (200, "{}") }
        ended.tokens.save(nil)
        ended.session.waitForTwoFactor(ticket: "t1")
        ended.session.sessionEnded()
        #expect(ended.session.twoFactorTicket == nil)

        let signedOut = App(first) { _, _, _ in (200, "{}") }
        signedOut.tokens.save(nil)
        signedOut.session.waitForTwoFactor(ticket: "t1")
        await signedOut.session.signOut()
        #expect(signedOut.session.twoFactorTicket == nil)
    }

    @Test func anOldFormLeavesTheNewerTicketAlone() {
        let app = App { _, _, _ in (200, "{}") }
        app.session.waitForTwoFactor(ticket: "t1")
        app.session.waitForTwoFactor(ticket: "t2")
        #expect(!app.session.leaveTwoFactor(ticket: "t1"))
        #expect(app.session.twoFactorTicket == "t2")
        #expect(app.session.leaveTwoFactor(ticket: "t2"))
        #expect(app.session.twoFactorTicket == nil)
    }
}

/// What only the screens do, read from their source: the app target has no tests.
struct PasswordResetScreenTests {
    private static func source(_ name: String) throws -> String {
        let ios = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        return try String(contentsOf: ios.appending(path: "App/Screens/\(name).swift"), encoding: .utf8)
    }

    @Test func theUpdateScreenLeavesTheLinkToTheBrowser() throws {
        let root = try Self.source("RootView")
        let start = try #require(root.range(of: "UpdateRequiredView(requirement: requirement)"))
        let end = try #require(root.range(of: "case .reset(let reset):"))
        let update = root[start.upperBound..<end.lowerBound]
        #expect(update.contains("scenePhase == .active ? session.resetLinkForBrowser : nil, initial: true"))
        #expect(update.contains("session.leaveResetLinkToBrowser"))
    }

    @Test func theSignInScreenKeepsNoTicketOfItsOwn() throws {
        #expect(try !Self.source("AuthFlowView").contains("var twoFactorTicket"))
    }

    /// An answer is about what was sent: the fields wait for it.
    @Test func theFieldsWaitForTheAnswer() throws {
        let screens = try Self.source("PasswordResetViews")
        for (field, rule) in [
            ("TextField(\"Email\"", ".disabled(busy)"), ("SecureField(\"New password\"", ".disabled(reset.busy)"),
            ("SecureField(\"Repeat the new password\"", ".disabled(reset.busy)"),
        ] {
            let start = try #require(screens.range(of: field))
            let modifiers = screens[start.upperBound...].split(separator: "\n").dropFirst()
                .map { $0.trimmingCharacters(in: .whitespaces) }.prefix { $0.hasPrefix(".") || $0.hasPrefix("//") }
            #expect(modifiers.contains(rule), "\(field)")
            if rule.contains("reset") { #expect(modifiers.contains { $0.contains("reset.passwordEdited()") }, "\(field)") }
        }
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
