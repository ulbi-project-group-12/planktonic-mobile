import Foundation
import HTTPTypes
import OpenAPIRuntime
import Testing

@testable import AppCore

private let path = "/api/auth/login/two-factor/recovery"
private let accepted = #"{"executeAt":"2026-12-24T10:00:00.000Z"}"#
private let executeAt = Date(timeIntervalSince1970: 1_798_106_400)
private let expired = #"{"statusCode":401,"code":"auth.two_factor_challenge_invalid","message":"x","error":"Unauthorized"}"#
private let session = #"{"accessToken":"b1","refreshToken":"s1"}"#

private func limited(_ seconds: Int) -> String {
    #"{"statusCode":429,"code":"auth.too_many_two_factor_recovery_requests","message":"x","retryAfterSeconds":\#(seconds)}"#
}

/// Waits for [condition], and fails instead of hanging when it never comes.
@MainActor
private func until(_ condition: () -> Bool, _ location: SourceLocation = #_sourceLocation) async {
    for _ in 0..<2_000 where !condition() { try? await Task.sleep(for: .milliseconds(5)) }
    #expect(condition(), sourceLocation: location)
}

private func screen() throws -> String {
    let ios = (0..<5).reduce(URL(fileURLWithPath: #filePath)) { url, _ in url.deletingLastPathComponent() }
    return try String(contentsOf: ios.appending(path: "App/Screens/TwoFactorRecoveryView.swift"), encoding: .utf8)
}

/// One answer after another.
private actor Answers {
    private var left: [(Int, String)]
    init(_ answers: [(Int, String)]) { left = answers }
    func next() -> (Int, String) { left.isEmpty ? (500, "{}") : left.removeFirst() }
}

private struct BrokenTransport: ClientTransport {
    let code: URLError.Code
    func send(
        _ request: HTTPRequest, body: HTTPBody?, baseURL: URL, operationID: String
    ) async throws -> (HTTPResponse, HTTPBody?) { throw URLError(code) }
}

/// Recovering access from the code step (UL-722), over a scripted server.
@MainActor
struct TwoFactorRecoveryTests {
    private final class App {
        let transport: ScriptedTransport
        let tokens: InMemoryTokenStore
        let ended = Flag()
        let clock = ManualClock()
        let store: SessionStore

        @MainActor init(_ pair: SessionTokens? = nil, _ handler: @escaping ScriptedTransport.Handler) {
            transport = ScriptedTransport(handler)
            tokens = InMemoryTokenStore(pair)
            store = SessionStore(client: client(transport, tokens, ended: ended), tokens: tokens, defaults: InMemoryDefaults(), clock: clock)
        }

        /// A sign-in that waits for its code, with the recovery open.
        @MainActor func recovery(ticket: String = "t1") throws -> TwoFactorRecovery {
            store.waitForTwoFactor(ticket: ticket)
            let recovery = try #require(store.twoFactorRecovery)
            recovery.open()
            return recovery
        }
    }

    @Test func recoveryRequestReturnsTheExecutionTime() async throws {
        let app = App { _, _, _ in (200, accepted) }
        let recovery = try app.recovery()
        #expect(await !recovery.send())
        #expect(recovery.request == .sent(executeAt: executeAt))
        #expect(!recovery.busy)
        let sent = await app.transport.sent
        #expect(sent.map(\.path) == [path])
        #expect(sent.first?.body == #"{"ticket":"t1"}"#)
    }

    @Test func anUnreadableTimeStillSaysThatTheLetterIsOut() async throws {
        let app = App { _, _, _ in (200, #"{"executeAt":"soon"}"#) }
        let recovery = try app.recovery()
        _ = await recovery.send()
        #expect(recovery.request == .sent(executeAt: nil))
        #expect(recovery.failure == nil)
    }

    @Test func recoveryRequestWithAnExpiredTicketLeavesTheTwoFactorStep() async throws {
        let app = App { _, _, _ in (401, expired) }
        let recovery = try app.recovery()
        #expect(await recovery.send())
        #expect(app.store.twoFactorTicket == nil)
        #expect(app.store.twoFactorRecovery == nil)
    }

    @Test(arguments: [(200, accepted), (401, expired), (409, "{}"), (429, limited(30)), (500, "{}")])
    func recoveryAnswerForAnOlderTicketDoesNotTouchANewerSignIn(_ status: Int, _ body: String) async throws {
        let (asked, answered) = (Flag(), Flag())
        let app = App { _, _, _ in
            await asked.raise()
            await answered.untilRaised()
            return (status, body)
        }
        let old = try app.recovery()
        let send = Task { await old.send() }
        await asked.untilRaised()
        app.store.waitForTwoFactor(ticket: "t2")
        await answered.raise()
        // No "expired" on the screen of the newer sign-in either.
        #expect(await !send.value)
        #expect(app.store.twoFactorTicket == "t2")
        let new = try #require(app.store.twoFactorRecovery)
        #expect(new !== old)
        #expect(!new.isOpen)
        #expect(new.request == .notSent)
        #expect(new.failure == nil && new.warning == nil)
        #expect(!new.isWaiting)
        // The older one asks nothing any more.
        let count = await app.transport.count(path)
        _ = await old.send()
        #expect(await app.transport.count(path) == count)
    }

    @Test func theSameTicketAgainKeepsWhatWasSent() async throws {
        let app = App { _, _, _ in (200, accepted) }
        let recovery = try app.recovery()
        _ = await recovery.send()
        app.store.waitForTwoFactor(ticket: "t1")
        #expect(app.store.twoFactorRecovery === recovery)
    }

    @Test(arguments: [
        (409, #"{"statusCode":409,"code":"auth.two_factor_recovery_unavailable","message":"x"}"#, AuthFailure.recoveryUnavailable),
        (503, #"{"statusCode":503,"code":"service.unavailable","message":"x"}"#, .recoveryMailUnavailable),
        (400, #"{"statusCode":400,"code":"validation.failed","issues":[{"path":"ticket","code":"validation.invalid_format"}]}"#, .recoveryFailed),
        (404, "{}", .recoveryFailed),
        (500, "{}", .recoveryUnconfirmed),
        (502, "<html>", .recoveryUnconfirmed),
        (504, "", .recoveryUnconfirmed),
        // Not the api's answer.
        (200, "<html>", .recoveryUnconfirmed),
        (200, "{}", .recoveryUnconfirmed),
    ])
    func recoveryUnavailableAndMailOffAreToldApart(_ status: Int, _ body: String, _ expected: AuthFailure) async throws {
        let app = App { _, _, _ in (status, body) }
        let recovery = try app.recovery()
        #expect(await !recovery.send())
        #expect((recovery.failure ?? recovery.warning) == expected)
        #expect(recovery.request == .notSent)
        #expect(app.store.twoFactorTicket == "t1")
        // It can be tried again.
        _ = await recovery.send()
        #expect(await app.transport.count(path) == 2)
    }

    @Test func recoveryRateLimitCarriesRetryAfter() async throws {
        let app = App { _, _, _ in (429, limited(42)) }
        #expect(await app.store.requestTwoFactorRecovery(ticket: "t1") == .failure(.rateLimited(retryAfterSeconds: 42)))

        let recovery = try app.recovery()
        _ = await recovery.send()
        #expect(recovery.countdown == 42)
        await until { app.clock.waiting == 1 }
        app.clock.advance(by: .seconds(40))
        #expect(recovery.countdown == 2)
        _ = await recovery.send()
        #expect(await app.transport.count(path) == 2)
        app.clock.advance(by: .seconds(2))
        await until { !recovery.isWaiting }
        #expect(recovery.countdown == nil)
        _ = await recovery.send()
        #expect(await app.transport.count(path) == 3)
    }

    /// The daily limit lasts hours: no countdown, and still no request before it is over.
    @Test func aLongWaitShowsNoCountdown() async throws {
        let app = App { _, _, _ in (429, limited(6 * 3600)) }
        let recovery = try app.recovery()
        _ = await recovery.send()
        #expect(recovery.countdown == nil)
        #expect(recovery.failure == .rateLimited(retryAfterSeconds: nil))
        #expect(recovery.isWaiting)
        _ = await recovery.send()
        #expect(await app.transport.count(path) == 1)
        await until { app.clock.waiting == 1 }
        app.clock.advance(by: .seconds(6 * 3600))
        await until { !recovery.isWaiting }
        #expect(recovery.failure == nil)
    }

    /// Longer than any time the app shows: the wait is the server's all the same.
    @Test(arguments: [24 * 3600 + 1, 10 * 24 * 3600, Int.max])
    func aWaitOfMoreThanADayIsKept(_ seconds: Int) async throws {
        let app = App { _, _, _ in (429, limited(seconds)) }
        let recovery = try app.recovery()
        _ = await recovery.send()
        #expect(recovery.countdown == nil)
        #expect(recovery.failure == .rateLimited(retryAfterSeconds: nil))
        await until { app.clock.waiting == 1 }
        app.clock.advance(by: .seconds(24 * 3600))
        for _ in 0..<100 { await Task.yield() }
        #expect(recovery.isWaiting)
        _ = await recovery.send()
        #expect(await app.transport.count(path) == 1)
    }

    @Test func aLimitWithoutATimeHoldsNothing() async throws {
        let app = App { _, _, _ in (429, "{}") }
        let recovery = try app.recovery()
        _ = await recovery.send()
        #expect(recovery.failure == .rateLimited(retryAfterSeconds: nil))
        #expect(!recovery.isWaiting)
    }

    /// "A letter may be out" stays for the ticket, whatever comes after it, until one is known to be sent.
    @Test(arguments: [(500, AuthFailure.recoveryUnconfirmed), (503, .recoveryMailUnavailable)])
    func theWarningOfALetterStaysForTheTicket(_ status: Int, _ warning: AuthFailure) async throws {
        // The screen shows it beside the refusal: the app target has no tests, so its source is read.
        #expect(try screen().contains("problem\n                        FailureText(failure: recovery.warning)"))
        let answers = Answers([(status, "{}"), (409, "{}"), (429, limited(30)), (200, accepted)])
        let app = App { _, _, _ in await answers.next() }
        let recovery = try app.recovery()
        _ = await recovery.send()
        #expect(recovery.warning == warning)
        recovery.close()
        recovery.open()
        #expect(recovery.warning == warning)

        // Beside a refusal of the next request, which goes with the screen.
        _ = await recovery.send()
        #expect(recovery.failure == .recoveryUnavailable)
        #expect(recovery.warning == warning)
        recovery.close()
        recovery.open()
        #expect(recovery.warning == warning)
        _ = await recovery.send()
        #expect(recovery.countdown == 30)
        #expect(recovery.warning == warning)
        await until { app.clock.waiting == 1 }
        app.clock.advance(by: .seconds(30))
        await until { !recovery.isWaiting }
        #expect(recovery.warning == warning)

        _ = await recovery.send()
        #expect(recovery.request == .sent(executeAt: executeAt))
        #expect(recovery.warning == nil)
    }

    @Test func aSecondTapSendsNoSecondRequest() async throws {
        let (asked, answered) = (Flag(), Flag())
        let app = App { _, _, _ in
            await asked.raise()
            await answered.untilRaised()
            return (200, accepted)
        }
        let recovery = try app.recovery()
        let first = Task { await recovery.send() }
        await asked.untilRaised()
        let second = Task { await recovery.send() }
        await answered.raise()
        _ = await (first.value, second.value)
        // Nor does one after the answer.
        _ = await recovery.send()
        #expect(await app.transport.count(path) == 1)
    }

    @Test func aClosedFailureIsNotThereWhenOpenedAgain() async throws {
        let app = App { _, _, _ in (400, "{}") }
        let recovery = try app.recovery()
        _ = await recovery.send()
        #expect(recovery.failure == .recoveryFailed)
        recovery.close()
        recovery.open()
        #expect(recovery.failure == nil)
    }

    @Test func closingKeepsTheServersWait() async throws {
        let app = App { _, _, _ in (429, limited(6 * 3600)) }
        let recovery = try app.recovery()
        _ = await recovery.send()
        recovery.close()
        recovery.open()
        #expect(recovery.isWaiting)
        #expect(recovery.failure == .rateLimited(retryAfterSeconds: nil))
        _ = await recovery.send()
        #expect(await app.transport.count(path) == 1)
    }

    /// A stalled request does not hold the user, and its answer leaves the code entry alone.
    @Test(arguments: [(200, accepted), (401, expired), (409, "{}"), (500, "{}"), (503, "{}")])
    func theCodeEntryIsBackWhileARequestIsOut(_ status: Int, _ body: String) async throws {
        let (asked, answered) = (Flag(), Flag())
        let app = App { _, _, _ in
            await asked.raise()
            await answered.untilRaised()
            return (status, body)
        }
        let recovery = try app.recovery()
        let send = Task { await recovery.send() }
        await asked.untilRaised()
        recovery.close()
        #expect(!recovery.isOpen)
        await answered.raise()
        #expect(await !send.value)
        #expect(!recovery.isOpen)
        #expect(app.store.twoFactorTicket == "t1")
        recovery.open()
        // A letter that may be out matters before another request; a plain refusal does not.
        let warnings: [Int: AuthFailure] = [500: .recoveryUnconfirmed, 503: .recoveryMailUnavailable]
        #expect(recovery.failure == nil)
        #expect(recovery.warning == warnings[status])
        #expect(recovery.request == (status == 200 ? .sent(executeAt: executeAt) : .notSent))
    }

    @Test func openedAgainItShowsTheRequestStillOut() async throws {
        let (asked, answered) = (Flag(), Flag())
        let app = App { _, _, _ in
            await asked.raise()
            await answered.untilRaised()
            return (200, accepted)
        }
        let recovery = try app.recovery()
        let send = Task { await recovery.send() }
        await asked.untilRaised()
        recovery.close()
        recovery.open()
        #expect(recovery.busy)
        await answered.raise()
        _ = await send.value
        #expect(!recovery.busy)
        #expect(recovery.request == .sent(executeAt: executeAt))
        // The app target has no tests: the sign of it is read from the screen's source.
        #expect(try screen().contains("if recovery.busy {\n                    ProgressView("))
    }

    /// 20 seconds in all, whatever the transport still waits for.
    @Test func aRequestWithoutAnAnswerEnds() async throws {
        let asked = Flag()
        let app = App { _, _, _ in
            await asked.raise()
            try? await Task.sleep(for: .seconds(30))
            return (200, accepted)
        }
        let recovery = try app.recovery()
        let send = Task { await recovery.send() }
        await asked.untilRaised()
        await until { app.clock.waiting == 1 }
        app.clock.advance(by: .seconds(19))
        #expect(recovery.busy)
        app.clock.advance(by: .seconds(1))
        await until { !recovery.busy }
        #expect(await !send.value)
        #expect(recovery.warning == .recoveryUnconfirmed)
        #expect(recovery.request == .notSent)
    }

    @Test(arguments: [
        (URLError.Code.timedOut, AuthFailure.recoveryUnconfirmed), (.networkConnectionLost, .recoveryUnconfirmed),
        (.notConnectedToInternet, .offline), (.cannotConnectToHost, .offline),
    ])
    func aLostAnswerIsNotTakenForARequestThatNeverLeft(_ code: URLError.Code, _ expected: AuthFailure) async {
        let tokens = InMemoryTokenStore()
        let store = SessionStore(client: client(BrokenTransport(code: code), tokens), tokens: tokens, defaults: InMemoryDefaults(), clock: ManualClock())
        #expect(await store.requestTwoFactorRecovery(ticket: "t1") == .failure(expected))
    }

    @Test func codeEntryStillWorksAfterARecoveryRequest() async throws {
        let app = App { path, _, _ in
            switch path {
            case "/api/auth/login/two-factor/recovery": (200, accepted)
            case "/api/auth/login/two-factor": (200, session)
            default: (200, meBody)
            }
        }
        let recovery = try app.recovery()
        _ = await recovery.send()
        recovery.close()
        #expect(!recovery.isOpen)
        #expect(app.store.twoFactorTicket == "t1")
        #expect(app.store.state == .signedOut)
        #expect(await app.store.completeTwoFactor(ticket: "t1", code: "123456") == nil)
        #expect(app.tokens.tokens == SessionTokens(accessToken: "b1", refreshToken: "s1"))
        #expect(app.store.twoFactorRecovery == nil)
    }

    /// Asked while a session is live, its 401 is about the ticket and never about that session.
    @Test func thePublicCallCarriesNoTokenAndItsRefusalEndsNoSession() async {
        let pair = SessionTokens(accessToken: "a1", refreshToken: "r1")
        let app = App(pair) { _, _, _ in (401, expired) }
        #expect(await app.store.requestTwoFactorRecovery(ticket: "t1") == .failure(.twoFactorExpired))
        let sent = await app.transport.sent
        #expect(sent.map(\.path) == [path])
        #expect(sent.first?.authorization == nil)
        #expect(app.tokens.tokens == pair)
        #expect(await app.ended.raised == 0)
        #expect(app.store.state == .signedIn(nil))
    }
}
