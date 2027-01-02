import APIClient
import CoreImage
import Foundation
import Testing

@testable import AppCore

/// Two-factor authentication (UL-716): the setup, turning it off, new codes, and what a lost answer leaves
/// behind.
@MainActor
struct TwoFactorSettingsTests {
    private typealias State = TwoFactorSettings.State
    private typealias Status = TwoFactorSettings.Status

    private let server: SecurityServer
    private let clock = ManualClock()
    private let two: TwoFactorSettings
    private let visit = TwoFactorVisit()
    private var state: State { two.state }

    init() { self.init(SecurityServer()) }

    private init(_ server: SecurityServer) {
        self.server = server
        let api: Client = client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
        two = TwoFactorSettings(client: api, accountID: "1", clock: clock)
    }

    private func enter() async {
        visit.begin(two)
        await two.load()
    }

    /// At the first code, in an open window of re-authentication.
    private func toCode(_ location: SourceLocation = #_sourceLocation) async {
        await server.set(recent: true)
        await enter()
        two.openSetup()
        await two.start()
        two.connected()
        #expect(state.step == .verify, sourceLocation: location)
    }

    private func on() async {
        await server.turnOn()
        await enter()
    }

    private func answer(
        _ question: TwoFactorSettings.Question, password: String = accountPassword, code: String = appCode
    ) async {
        two.ask(question)
        await two.answer(question, password: password, code: code)
    }

    private func proofAsked(_ location: SourceLocation = #_sourceLocation) async {
        await untilTrue(location) { two.reauthentication.state?.loading == false }
    }

    /// Holds [request] until the flag is raised.
    private func hold(_ request: String, afterEffect: Bool = false, then error: Refusal? = nil) async -> Flag {
        let gate = Flag()
        let hook: SecurityServer.Hook = {
            guard $0 == request else { return }
            await gate.untilRaised()
            if let error { throw error }
        }
        if afterEffect { await server.hook(after: hook) } else { await server.hook(before: hook) }
        return gate
    }

    private func sent(_ request: String, _ count: Int, _ location: SourceLocation = #_sourceLocation) async {
        await untilTrue(location) { await server.sent(request) == count }
    }

    // MARK: - The status and the setup

    @Test func theStatusShowsWhetherItIsOnAndHowManyCodesAreLeft() async {
        await on()
        #expect(state.status == Status(enabled: true, codesLeft: 10))
        await server.set(enabled: false)
        await two.load()
        #expect(state.status == Status(enabled: false, codesLeft: 0))
    }

    @Test func theSetupAsksForAProofOnceAndEndsWithTheCodes() async throws {
        await enter()
        two.openSetup()
        let start = Task { await two.start() }
        await proofAsked()
        #expect(state.key == nil)
        await two.reauthentication.confirm(password: accountPassword)
        await start.end()
        #expect(state.step == .connect)
        #expect(state.key?.secret == (await server.pending))
        #expect(await server.sent("setup") == 2)

        two.connected()
        await two.confirm(code: appCode)
        #expect(state.codes?.codes == (await server.codes))
        #expect(state.codes?.turnedOn == true)
        #expect(state.key == nil, "the key goes with the setup")
        #expect(state.step == nil)
        #expect(state.status == Status(enabled: true, codesLeft: 10))
        two.closeCodes()
        #expect(state == State(status: Status(enabled: true, codesLeft: 10)))
    }

    @Test func aWindowThatEndedMeanwhileIsAskedForAgainAtTheCode() async {
        await toCode()
        await server.set(recent: false)
        let confirm = Task { await two.confirm(code: appCode) }
        await proofAsked()
        await two.reauthentication.confirm(password: accountPassword)
        await confirm.end()
        #expect(state.codes?.codes == (await server.codes))
        #expect(await server.sent("confirm") == 2)
    }

    @Test func aRefusalRightAfterTheProofIsAFailure() async {
        await enter()
        two.openSetup()
        await server.hook(before: { if $0 == "setup" { throw Refusal.reauthentication } })
        let start = Task { await two.start() }
        await proofAsked()
        await two.reauthentication.confirm(password: accountPassword)
        await start.end()
        #expect(state.failure == .notConfirmed)
        #expect(await server.sent("setup") == 2)
        #expect(state.work == nil)
    }

    @Test func aDeclinedProofLeavesTheStepAsItWas() async {
        await toCode()
        await server.set(recent: false)
        let confirm = Task { await two.confirm(code: appCode) }
        await proofAsked()
        two.reauthentication.cancel()
        await confirm.end()
        #expect(state.step == .verify)
        #expect(state.key != nil)
        #expect(state.failure == nil)
        #expect(state.work == nil)
        #expect(await server.sent("confirm") == 1)
    }

    @Test func aWrongCodeKeepsTheKeyAndAllowsAnotherOne() async {
        await toCode()
        let key = state.key
        await two.confirm(code: "000000")
        #expect(state.failure == .wrongCode)
        #expect(state.step == .verify)
        #expect(state.key == key)
        await two.confirm(code: appCode)
        #expect(state.codes != nil)
    }

    @Test(arguments: ["auth.two_factor_setup_expired", "auth.two_factor_setup_not_started"])
    func anExpiredSetupStartsAgainWithANewKey(_ code: String) async {
        await toCode()
        let old = state.key?.secret
        await server.hook(before: { if $0 == "confirm" { throw Refusal(409, code) } })
        await two.confirm(code: appCode)
        #expect(state.failure == .setupExpired)
        #expect(state.step == .intro)
        #expect(state.key == nil)
        await two.start()
        #expect(state.key != nil && state.key?.secret != old)
    }

    @Test func anAccountWithoutAPasswordIsToldAndNotAskedForAProof() async {
        await server.set(hasPassword: false)
        await enter()
        two.openSetup()
        await two.start()
        #expect(state.failure == .passwordRequired)
        #expect(two.reauthentication.state == nil)
    }

    @Test func aWayBackAndForthAsksForNoOtherKey() async {
        await toCode()
        two.back()
        two.back()
        #expect(state.step == .intro)
        await two.start()
        #expect(state.step == .connect)
        #expect(await server.sent("setup") == 1)
        two.back()
        two.back()
        #expect(state == State(status: Status(enabled: false, codesLeft: 0)), "the key goes with the setup")
    }

    @Test(arguments: [(Int?.some(30), 30), (nil, 60)])
    func theSetupsRateLimitIsWaitedOut(_ named: Int?, _ wait: Int) async {
        await toCode()
        await server.hook(before: {
            if $0 == "confirm" { throw Refusal(429, "auth.too_many_two_factor_attempts", retryAfter: named) }
        })
        await two.confirm(code: appCode)
        #expect(state.failure == .rateLimited)
        #expect(two.setupRetryIn == wait)
        #expect(two.manageRetryIn == 0)
        await server.hook()
        await two.confirm(code: appCode)
        #expect(await server.sent("confirm") == 1)
        clock.advance(by: .seconds(wait))
        await two.confirm(code: appCode)
        #expect(state.codes != nil)
    }

    @Test func aSetupsWaitIsKeptWhenItWasClosed() async {
        await enter()
        two.openSetup()
        let gate = await hold("setup", then: Refusal(429, "auth.too_many_two_factor_attempts", retryAfter: 600))
        let start = Task { await two.start() }
        await sent("setup", 1)
        two.back()
        #expect(state.step == nil)
        await gate.raise()
        await start.end()
        #expect(state.failure == nil, "no error of a closed step")
        two.openSetup()
        #expect(two.setupRetryIn == 600)
        await two.start()
        #expect(await server.sent("setup") == 1)
    }

    // MARK: - Lost answers

    @Test func aLostAnswerToTheCodeLeadsToNewCodes() async {
        await toCode()
        await server.lose("confirm", done: true)
        await two.confirm(code: appCode)
        #expect(state.missing == .turnedOn)
        #expect(state.status == Status(enabled: true, codesLeft: 10))
        #expect(state.step == nil && state.key == nil && state.failure == nil)
        #expect(await server.sent("confirm") == 1)
        visit.end()
        await enter()
        #expect(state.missing == .turnedOn, "until it is settled")
        await answer(.newCodes)
        #expect(state.missing == nil)
        #expect(state.codes?.codes == (await server.codes))
    }

    @Test func aCodeThatNeverArrivedCanBeSentAgain() async {
        await toCode()
        await server.lose("confirm", done: false)
        await two.confirm(code: appCode)
        #expect(state.failure == .offline)
        #expect(state.step == .verify)
        await server.hook()
        await two.confirm(code: appCode)
        #expect(state.codes != nil)
        #expect(state.missing == nil)
    }

    private static let allLost: SecurityServer.Hook = { _ in throw URLError(.networkConnectionLost) }

    @Test func withoutAnAnswerAndAStatusItIsNotClearUntilAReadTells() async {
        await toCode()
        await server.hook(after: Self.allLost)
        await two.confirm(code: appCode)
        #expect(state.failure == .unconfirmed)
        #expect(state.step == .verify)
        #expect(state.missing == nil)
        await server.hook()
        await two.load()
        #expect(state.missing == .turnedOn)
        #expect(state.step == nil)
    }

    /// The status under the setup would say "off".
    @Test func closingTheSetupAfterALostAnswerReadsTheStatus() async {
        await toCode()
        await server.hook(after: Self.allLost)
        await two.confirm(code: appCode)
        await server.hook()
        two.back()
        two.back()
        two.back()
        #expect(state.step == nil && state.key == nil)
        await untilTrue { state.missing == .turnedOn }
        #expect(state.status?.enabled == true)
    }

    @Test func aLostAnswerIsRememberedWhenTheScreenIsLeft() async {
        await toCode()
        await server.hook(after: Self.allLost)
        await two.confirm(code: appCode)
        visit.end()
        #expect(state.key == nil)
        await server.hook()
        await enter()
        #expect(state.missing == .turnedOn)
    }

    @Test func aCodeSentAgainAfterALostAnswerThatHadWorkedLeadsToNewCodes() async {
        await toCode()
        await server.hook(after: Self.allLost)
        await two.confirm(code: appCode)
        await server.lose("status", done: false)
        await two.confirm(code: appCode)
        #expect(state.missing == .turnedOn, "the server says already on")
        #expect(state.status?.enabled == true)
        #expect(state.step == nil)
        await server.hook()
        await two.load()
        #expect(state.status?.codesLeft == 10)
    }

    /// The lost request may still be on its way: a second one that never left settles nothing.
    @Test func aLostAnswerStaysRememberedOverAnotherTryThatNeverLeft() async {
        await toCode()
        await server.lose("confirm", done: false)
        await two.confirm(code: appCode)
        await server.hook(before: { if $0 == "confirm" { throw URLError(.notConnectedToInternet) } })
        await two.confirm(code: appCode)
        visit.end()
        await server.hook()
        await server.turnOn()
        await enter()
        #expect(state.missing == .turnedOn)
    }

    @Test func aLostAnswerStaysRememberedOverADeclinedProof() async {
        await toCode()
        await server.hook(after: Self.allLost)
        await two.confirm(code: appCode)
        await server.hook()
        await server.set(recent: false)
        let confirm = Task { await two.confirm(code: appCode) }
        await proofAsked()
        visit.end()
        await confirm.end()
        #expect(two.reauthentication.state == nil)
        await enter()
        #expect(state.missing == .turnedOn)
    }

    @Test(arguments: [true, false])
    func aLostAnswerToNewCodesIsToldAndNotSentAgain(_ done: Bool) async {
        await on()
        await server.lose("codes", done: done)
        await answer(.newCodes)
        #expect(state.missing == .maybeReplaced)
        #expect(state.question == nil && state.codes == nil && state.work == nil)
        #expect(await server.sent("codes") == 1)
        await server.hook()
        await two.load()
        #expect(state.missing == .maybeReplaced, "no read can tell")
        #expect(await server.sent("codes") == 1)
        await two.answer(.newCodes, password: accountPassword, code: appCode)
        #expect(await server.sent("codes") == 1, "only after the question is asked again")
        await answer(.newCodes)
        #expect(state.missing == nil)
        #expect(state.codes?.codes == (await server.codes))
    }

    @Test func aRequestForNewCodesThatNeverLeftChangedNothing() async {
        await on()
        await server.hook(before: { _ in throw URLError(.notConnectedToInternet) })
        await answer(.newCodes)
        #expect(state.missing == nil)
        #expect(state.failure == .offline)
        #expect(state.question == .newCodes)
    }

    @Test func afterALostAnswerToTurningOffTheStatusTells() async {
        await on()
        await server.lose("disable", done: false)
        await answer(.turnOff)
        #expect(state.failure == .offline)
        #expect(state.status?.enabled == true)
        #expect(!state.turnedOff)
        await server.lose("disable", done: true)
        await two.answer(.turnOff, password: accountPassword, code: appCode)
        #expect(state.turnedOff)
        #expect(state.question == nil && state.failure == nil)
        #expect(state.status?.enabled == false)
    }

    @Test func turningOffWithoutAnAnswerAndAStatusIsNotClear() async {
        await on()
        await server.hook(after: Self.allLost)
        await answer(.turnOff)
        #expect(state.failure == .unconfirmed)
        #expect(!state.turnedOff)
        await server.hook()
        // The status under the question would say "on".
        two.dismissQuestion()
        await untilTrue { state.status?.enabled == false }
        #expect(state.question == nil && state.failure == nil)
    }

    // MARK: - Turning it off, and new codes

    @Test func turningItOffTakesThePasswordAndACode() async {
        await on()
        await answer(.turnOff, password: "wrong")
        #expect(state.failure == .wrongPassword)
        #expect(state.question == .turnOff)
        await two.answer(.turnOff, password: accountPassword, code: "000000")
        #expect(state.failure == .wrongCode)
        #expect(state.status?.enabled == true)
        await two.answer(.turnOff, password: accountPassword, code: appCode)
        #expect(state.turnedOff)
        #expect(state.status == Status(enabled: false, codesLeft: 0))
        #expect(state.question == nil && state.failure == nil)
    }

    @Test func newCodesReplaceTheOldOnes() async {
        await on()
        let old = await server.codes
        await answer(.newCodes, code: old[3])
        #expect(state.codes?.codes == (await server.codes))
        #expect(state.codes?.codes != old)
        #expect(state.codes?.turnedOn == false)
        two.ask(.turnOff)
        two.openSetup()
        #expect(state.question == nil && state.step == nil, "the codes are closed first")
    }

    @Test func anAdministratorCannotTurnItOff() async {
        await server.set(isAdmin: true)
        await on()
        await answer(.turnOff)
        #expect(state.failure == .locked)
        #expect(state.question == nil)
        #expect(state.status?.enabled == true)
    }

    @Test(arguments: TwoFactorSettings.Question.allCases)
    func whatIsOffAlready(_ question: TwoFactorSettings.Question) async {
        await on()
        two.ask(question)
        await server.set(enabled: false)
        await two.answer(question, password: accountPassword, code: appCode)
        #expect(state.turnedOff == (question == .turnOff))
        #expect(state.status?.enabled == false)
        #expect(state.question == nil && state.failure == nil)
    }

    @Test func aRateLimitIsWaitedOutAlsoOverAClosedSheetAndAVisit() async {
        await on()
        await server.hook(before: {
            if $0 == "disable" { throw Refusal(429, "auth.too_many_two_factor_attempts", retryAfter: 600) }
        })
        await answer(.turnOff)
        #expect(state.failure == .rateLimited)
        two.dismissQuestion()
        visit.end()
        await server.hook()
        await enter()
        #expect(two.manageRetryIn == 600)
        #expect(two.setupRetryIn == 0)
        await answer(.newCodes)
        #expect(await server.sent("codes") == 0)
        clock.advance(by: .seconds(600))
        await two.answer(.newCodes, password: accountPassword, code: appCode)
        #expect(state.codes != nil)
    }

    @Test func oneChangeAtATimeAndEachOnlyAfterItsQuestion() async {
        await on()
        await two.answer(.turnOff, password: accountPassword, code: appCode)
        await two.confirm(code: appCode)
        await two.start()
        #expect(await server.requests == ["status"])
        let gate = await hold("disable")
        two.ask(.turnOff)
        let off = Task { await two.answer(.turnOff, password: accountPassword, code: appCode) }
        await sent("disable", 1)
        two.dismissQuestion()
        #expect(state.question == .turnOff)
        #expect(!state.sheetCanBeSwiped)
        await answer(.newCodes)
        // The same button twice.
        await two.answer(.turnOff, password: accountPassword, code: appCode)
        await two.load()
        await gate.raise()
        await off.end()
        #expect(await server.requests == ["status", "disable"])
    }

    // MARK: - Reads

    @Test func turnedOnElsewhereTheOpenSetupEnds() async {
        await toCode()
        await server.turnOn()
        await two.load()
        #expect(state.step == nil && state.key == nil)
        #expect(state.missing == .turnedOn)
    }

    @Test func turnedOnElsewhereTheCountOfCodesIsReadAfterTheRefusal() async {
        await toCode()
        await server.turnOn()
        await two.confirm(code: appCode)
        #expect(state.status == Status(enabled: true, codesLeft: 10))
        #expect(state.missing == .turnedOn)
    }

    /// The server has turned it on, the codes are still under way: a read of that time must not end the setup.
    @Test func aReadDuringTheConfirmationDoesNotTakeTheCodes() async {
        await toCode()
        let (read, code) = (Flag(), Flag())
        await server.hook(
            before: { if $0 == "status" { await read.untilRaised() } },
            after: { if $0 == "confirm" { await code.untilRaised() } })
        let load = Task { await two.load() }
        await sent("status", 2)
        let confirm = Task { await two.confirm(code: appCode) }
        await untilTrue { await server.enabled }
        await read.raise()
        await load.end()
        #expect(state.step == .verify)
        #expect(state.status?.enabled == true)
        two.back()
        two.closeSetup()
        #expect(state.step == .verify, "not closed either")
        await code.raise()
        await confirm.end()
        #expect(state.codes?.codes == (await server.codes))
        #expect(state.missing == nil)
    }

    @Test func aReadThatWasOutCountsOnceTheProofIsDeclined() async {
        await toCode()
        await server.set(recent: false)
        let read = await hold("status")
        let load = Task { await two.load() }
        await sent("status", 2)
        let confirm = Task { await two.confirm(code: appCode) }
        await proofAsked()
        await server.turnOn()
        await read.raise()
        await load.end()
        #expect(state.step == .verify, "the codes may still come")
        two.reauthentication.cancel()
        await confirm.end()
        #expect(state.missing == .turnedOn)
        #expect(state.step == nil)
    }

    @Test func aReadAskedBeforeAChangeDoesNotBringTheOldStatusBack() async {
        await on()
        let old = await hold("status", afterEffect: true)
        let load = Task { await two.load() }
        await sent("status", 2)
        await server.hook()
        await answer(.turnOff)
        await old.raise()
        await load.end()
        #expect(state.status == Status(enabled: false, codesLeft: 0))
        #expect(!state.loading)
    }

    @Test(arguments: [403, 404])
    func aRefusedStatusIsNotShown(_ status: Int) async {
        await on()
        two.ask(.turnOff)
        await server.hook(before: { _ in throw Refusal(status, "access.forbidden") })
        await two.load()
        #expect(state.status == nil && state.question == nil)
        #expect(state.loadFailure == .general)
        await server.hook()
        await two.load()
        #expect(state.status?.enabled == true && state.loadFailure == nil)
    }

    @Test func aReadThatFailsKeepsTheStatus() async {
        await on()
        await server.hook(before: { _ in throw URLError(.notConnectedToInternet) })
        await two.load()
        #expect(state.loadFailure == .offline)
        #expect(state.status?.enabled == true)
        // Given up, as when the app leaves the front.
        await server.hook()
        await two.load()
        await server.hook(before: { _ in throw CancellationError() })
        await two.load()
        #expect(state.loadFailure == nil && !state.loading)
    }

    // MARK: - The screen goes

    /// The key of a setup that was closed meanwhile.
    @Test func aKeyThatComesAfterTheSetupWasClosedIsDropped() async {
        await server.set(recent: true)
        await enter()
        two.openSetup()
        let gate = await hold("setup", afterEffect: true)
        let start = Task { await two.start() }
        await sent("setup", 1)
        two.closeSetup()
        await gate.raise()
        await start.end()
        #expect(state == State(status: Status(enabled: false, codesLeft: 0)))
    }

    @Test func codesNotSavedYetOutliveTheScreenAndTheKeyDoesNot() async {
        await toCode()
        visit.end()
        #expect(state == State())
        #expect(await server.sent("confirm") == 0)

        await toCode()
        let gate = await hold("confirm", afterEffect: true)
        let confirm = Task { await two.confirm(code: appCode) }
        await sent("confirm", 1)
        visit.end()
        #expect(state.key != nil, "the answer may still bring the codes")
        await gate.raise()
        await confirm.end()
        #expect(state.codes?.codes == (await server.codes))
        #expect(state.key == nil)
        await server.hook()
        await enter()
        #expect(state.codes != nil)
        two.closeCodes()
        visit.end()
        #expect(state == State())
    }

    @Test func aRefusalAfterTheScreenWasLeftDoesNotKeepTheKey() async {
        await toCode()
        let gate = await hold("confirm")
        let confirm = Task { await two.confirm(code: "000000") }
        await sent("confirm", 1)
        visit.end()
        await gate.raise()
        await confirm.end()
        #expect(state == State())
    }

    @Test func leavingClosesTheQuestionOfWhoItIsAndSendsNothing() async {
        await enter()
        two.openSetup()
        let start = Task { await two.start() }
        await proofAsked()
        visit.end()
        await start.end()
        #expect(two.reauthentication.state == nil)
        #expect(state == State())
        #expect(await server.sent("setup") == 1)
    }

    @Test(arguments: [true, false])
    func aRefusedSetupThatWasLeftAsksNothing(_ leaves: Bool) async {
        await enter()
        two.openSetup()
        let gate = await hold("setup")
        let start = Task { await two.start() }
        await sent("setup", 1)
        if leaves { visit.end() } else { two.closeSetup() }
        await gate.raise()
        await start.end()
        #expect(two.reauthentication.state == nil)
        #expect(state.work == nil && state.step == nil && state.failure == nil)
        #expect(await server.sent("method") == 0)
    }

    /// Two windows of an iPad: the setup goes with the last of them.
    @Test func theSetupStaysWhileAnotherWindowShowsIt() async {
        await toCode()
        let other = TwoFactorVisit()
        other.begin(two)
        visit.end()
        #expect(state.key != nil)
        other.end()
        #expect(state.key == nil)
    }

    @Test func aWindowThatIsClosedWithoutAWordEndsItsVisit() async {
        await toCode()
        var other: TwoFactorVisit? = TwoFactorVisit()
        other?.begin(two)
        visit.end()
        #expect(state.key != nil)
        other = nil
        await untilTrue { state.key == nil }
        #expect(other == nil)
    }

    // MARK: - The sign-in ends

    @Test(arguments: ["setup", "confirm", "codes", "disable", "status"])
    func lateAnswersOfTheLastAccountAreDropped(_ request: String) async {
        switch request {
        case "setup":
            await server.set(recent: true)
            await enter()
            two.openSetup()
        case "confirm": await toCode()
        default: await on()
        }
        let gate = await hold(request, afterEffect: true)
        let before = await server.sent(request)
        let action = Task {
            switch request {
            case "setup": await two.start()
            case "confirm": await two.confirm(code: appCode)
            case "codes": await answer(.newCodes)
            case "disable": await answer(.turnOff)
            default: await two.load()
            }
        }
        await sent(request, before + 1)
        two.retire()
        #expect(state == State())
        let sent = await server.requests.count
        await gate.raise()
        await action.end()
        #expect(state == State())
        #expect(await server.requests.count == sent, "nothing more is sent")
    }

    @Test(arguments: ["confirm", "codes", "disable"])
    func aLostAnswerAfterTheSignOutReadsNothing(_ request: String) async {
        if request == "confirm" { await toCode() } else { await on() }
        let gate = Flag()
        await server.hook(after: {
            guard $0 == request else { return }
            await gate.untilRaised()
            throw URLError(.networkConnectionLost)
        })
        let action = Task {
            switch request {
            case "confirm": await two.confirm(code: appCode)
            case "codes": await answer(.newCodes)
            default: await answer(.turnOff)
            }
        }
        await sent(request, 1)
        two.retire()
        let sent = await server.requests.count
        await gate.raise()
        await action.end()
        #expect(state == State())
        #expect(await server.requests.count == sent)
    }

    /// Also a refusal: its wait is of the last account.
    @Test(arguments: [true, false])
    func aLateRateLimitOfTheLastAccountIsDropped(_ setup: Bool) async {
        if setup {
            await enter()
            two.openSetup()
        } else {
            await on()
        }
        let request = setup ? "setup" : "disable"
        let gate = await hold(request, then: Refusal(429, "auth.too_many_two_factor_attempts", retryAfter: 600))
        let action = Task { if setup { await two.start() } else { await answer(.turnOff) } }
        await sent(request, 1)
        two.retire()
        await gate.raise()
        await action.end()
        #expect(state == State())
        #expect(two.setupRetryIn == 0 && two.manageRetryIn == 0)
    }

    @Test func aSignOutAtEveryStepLeavesNothingAndNothingStartsAgain() async {
        await toCode()
        await two.confirm(code: appCode)
        #expect(state.codes != nil)
        two.retire()
        #expect(state == State())
        let sent = await server.requests.count
        visit.begin(two)
        await two.load()
        two.openSetup()
        two.ask(.turnOff)
        await two.start()
        #expect(state == State())
        #expect(await server.requests.count == sent)
    }

    /// The question is open when the sign-in ends: the setup is not asked for again.
    @Test func aSignOutDuringTheProofRepeatsNothing() async {
        await enter()
        two.openSetup()
        let start = Task { await two.start() }
        await proofAsked()
        two.retire()
        await start.end()
        #expect(two.reauthentication.state == nil)
        #expect(state == State())
        #expect(await server.sent("setup") == 1)
    }

    // MARK: - Secrets and the sheet

    @Test func nothingPrintsASecret() async throws {
        await toCode()
        let key = try #require(state.key)
        func printed(_ value: Any) -> String {
            var text = "\(value) \(String(reflecting: value)) "
            dump(value, to: &text)
            return text
        }
        #expect(!printed(key).contains(key.secret))
        #expect(!printed(state).contains(key.secret))
        await two.confirm(code: appCode)
        let codes = try #require(state.codes)
        #expect(!printed(state).contains(codes.codes[0]))
        #expect(!printed(codes).contains(codes.codes[0]))
    }

    @Test func aSwipeClosesNeitherCodesNorAKey() async {
        await server.set(recent: true)
        await enter()
        #expect(!state.showsSheet)
        two.openSetup()
        #expect(state.showsSheet && state.sheetCanBeSwiped && !state.showsSecret)
        await two.start()
        #expect(!state.sheetCanBeSwiped && state.showsSecret)
        two.connected()
        #expect(!state.sheetCanBeSwiped && !state.showsSecret)
        await two.confirm(code: appCode)
        #expect(state.showsSheet && !state.sheetCanBeSwiped && state.showsSecret)
        two.closeSetup()
        two.dismissQuestion()
        #expect(state.codes != nil, "only the person closes them")
        two.closeCodes()
        two.ask(.turnOff)
        #expect(state.showsSheet && state.sheetCanBeSwiped && !state.showsSecret)
    }

    @Test func theKeyIsShownInGroupsAndOnlyAnAuthenticatorsAddressIsOpened() {
        let key = SetupKey(secret: "ABCDEFGHIJ", address: "otpauth://totp/a?secret=ABCDEFGHIJ")
        #expect(key.grouped == "ABCD EFGH IJ")
        #expect(key.authenticatorURL?.scheme == "otpauth")
        #expect(SetupKey(secret: "A", address: "https://example.com/?secret=A").authenticatorURL == nil)
        #expect(RecoveryCodes.spelled("AB2D-EF3H") == "A B 2 D E F 3 H")
    }

    @Test func theQrCodeHoldsTheAddressWithAWhiteBorder() throws {
        let address = "otpauth://totp/Chat:ada%40example.com?secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP&issuer=Chat"
        let image = try #require(SetupKey(secret: "J", address: address).qrCode()).image
        let side = 8
        let large = CIImage(cgImage: image).samplingNearest()
            .transformed(by: .init(scaleX: CGFloat(side), y: CGFloat(side)))
        let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: nil)
        let found = detector?.features(in: large).compactMap { ($0 as? CIQRCodeFeature)?.messageString }
        #expect(found == [address])

        let width = image.width
        var pixels = [UInt8](repeating: 0, count: width * width)
        let context = CGContext(
            data: &pixels, width: width, height: width, bitsPerComponent: 8, bytesPerRow: width,
            space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue)
        context?.draw(image, in: CGRect(x: 0, y: 0, width: width, height: width))
        for y in 0..<width {
            for x in 0..<width where min(x, y, width - 1 - x, width - 1 - y) < 4 {
                #expect(pixels[y * width + x] > 250)
            }
        }
        #expect(QRCode(String(repeating: "x", count: 5_000)) == nil)
    }

    // MARK: - Any order

    /// Any order of taps, held, lost and refused answers, visits and sign-ins. Nothing of another account is
    /// ever shown, codes the app has made without showing them are always told of, and no request is sent
    /// that nobody has asked for.
    @Test(arguments: UInt64(0)..<60)
    func whateverTheOrderNoSecretIsAnothersAndNoCodesAreLostSilently(_ seed: UInt64) async {
        var random = Seeded(seed)
        let gates = Gates(seed)
        var account = 0
        var run = TwoFactorSettingsTests(SecurityServer("acc0"))
        var tasks: [Task<Void, Never>] = []
        var (taps, seen) = (0, [String]())
        var ended: [TwoFactorSettings] = []

        func hooks() async { await run.server.hook(before: gates.before, after: gates.after) }
        func look() async {
            let state = run.state
            let name = run.server.name.uppercased()
            if let key = state.key { #expect(key.secret.hasPrefix(name)) }
            if let codes = state.codes {
                #expect(codes.codes[0].hasPrefix(name))
                seen = codes.codes
            }
            #expect(state.step == nil || state.step == .intro || state.key != nil)
            #expect(state.codes == nil || state.step == nil)
        }
        // Half of them begin at the code: few random orders get that far.
        if seed % 2 == 0 {
            await run.toCode()
            taps += 1
        }
        await hooks()
        for _ in 0..<50 {
            let two = run.two
            switch random.next(20) {
            case 0, 1:
                run.visit.begin(two)
                tasks.append(Task { await two.load() })
            case 2: if random.next(3) == 0 { run.visit.end() }
            case 3: tasks.append(Task { await two.load() })
            case 4: two.openSetup()
            case 5, 6:
                taps += 1
                tasks.append(Task { await two.start() })
            case 7: two.connected()
            case 8, 9:
                taps += 1
                let code = random.next(4) == 0 ? "000000" : appCode
                tasks.append(Task { await two.confirm(code: code) })
            case 10: two.back()
            case 11: two.ask(random.next(2) == 0 ? .turnOff : .newCodes)
            case 12:
                if let question = two.state.question {
                    taps += 1
                    tasks.append(Task { await two.answer(question, password: accountPassword, code: appCode) })
                }
            case 13: tasks.append(Task { await two.reauthentication.confirm(password: accountPassword) })
            case 14: if random.next(3) == 0 { two.reauthentication.cancel() } else { two.closeCodes() }
            case 15:
                guard random.next(4) == 0 else { break }
                two.retire()
                #expect(two.state == State())
                ended.append(two)
                account += 1
                run = TwoFactorSettingsTests(SecurityServer("acc\(account)"))
                await hooks()
                (taps, seen) = (0, [])
            case 16: run.clock.advance(by: .seconds(30))
            case 17, 18: await run.server.set(recent: false)
            default: await gates.releaseOne()
            }
            for _ in 0..<random.next(12) { await Task.yield() }
            await look()
            let (changes, proofs) = (await run.server.changes, await run.server.sent("proof"))
            #expect(changes <= taps + proofs, "one request a tap, and one more after a proof")
        }
        await gates.open()
        // A proof nobody gives any more: every open question is declined until nothing is left.
        let end = Task { for task in tasks { await task.value } }
        let done = Flag()
        Task {
            await end.value
            await done.raise()
        }
        await untilTrue {
            run.two.reauthentication.cancel()
            return await done.raised > 0
        }
        await look()
        await run.enter()
        await look()
        let enabled = await run.server.enabled
        #expect(run.state.work == nil && !run.state.loading)
        #expect(run.state.status?.enabled == enabled)
        if enabled, await run.server.codes != seen { #expect(run.state.missing != nil, "made and never shown") }
        if !enabled { #expect(run.state.missing == nil) }
        #expect(ended.allSatisfy { $0.state == State() }, "nothing came back after a sign-out")
    }
}

private struct Seeded {
    private var state: UInt64
    init(_ seed: UInt64) { state = seed &* 0x9E37_79B9_7F4A_7C15 &+ 1 }
    mutating func next(_ bound: Int) -> Int {
        state ^= state << 13
        state ^= state >> 7
        state ^= state << 17
        return Int(state % UInt64(bound))
    }
}

/// Holds, loses and refuses answers at random.
private actor Gates {
    private var random: Seeded
    private var held: [CheckedContinuation<Void, Never>] = []
    private var isOpen = false

    init(_ seed: UInt64) { random = Seeded(seed &+ 1_000) }

    nonisolated var before: SecurityServer.Hook { { _ in try await self.pass([400, 403, 429, 500]) } }
    // What has worked is not refused; its answer can only be lost.
    nonisolated var after: SecurityServer.Hook { { _ in try await self.pass([500, 502]) } }

    private func pass(_ statuses: [Int]) async throws {
        if isOpen { return }
        if random.next(3) == 0 { await withCheckedContinuation { held.append($0) } }
        if isOpen { return }
        switch random.next(9) {
        case 0: throw URLError(.timedOut)
        case 1: throw Refusal(statuses[random.next(statuses.count)], "x")
        default: break
        }
    }

    func releaseOne() {
        if !held.isEmpty { held.remove(at: random.next(held.count)).resume() }
    }

    func open() {
        isOpen = true
        for one in held { one.resume() }
        held = []
    }
}

/// The store and the sign-in it belongs to.
@MainActor
struct TwoFactorSessionTests {
    private func signedIn(
        _ me: @escaping @Sendable () async -> (Int, String) = { (200, meBody) },
        logout: @escaping @Sendable () async -> (Int, String) = { (200, "{}") }
    ) async -> (
        SessionStore, InMemoryTokenStore, ScriptedTransport
    ) {
        let transport = ScriptedTransport { path, _, _ in
            switch path {
            case "/api/auth/me": await me()
            case "/api/auth/two-factor": (200, #"{"enabled":false,"recoveryCodesRemaining":0}"#)
            case "/api/auth/two-factor/setup": (200, #"{"secret":"KEY","otpauthUrl":"otpauth://totp/a?secret=KEY"}"#)
            case "/api/auth/two-factor/confirm": (200, #"{"recoveryCodes":["AAAA-BBBB"]}"#)
            case "/api/auth/sessions": (200, "[]")
            case "/api/auth/logout": await logout()
            default: (200, "{}")
            }
        }
        let tokens = InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1"))
        let store = SessionStore(client: client(transport, tokens), tokens: tokens, defaults: InMemoryDefaults())
        await store.refreshProfile()
        return (store, tokens, transport)
    }

    private func codes(_ store: SessionStore, _ visit: TwoFactorVisit) async throws -> TwoFactorSettings {
        let two = try #require(store.twoFactorSettings)
        visit.begin(two)
        await two.load()
        two.openSetup()
        await two.start()
        two.connected()
        await two.confirm(code: appCode)
        #expect(two.state.codes != nil)
        return two
    }

    @Test func aSignOutEndsTheStoreBeforeTheServerAnswers() async throws {
        let answer = Flag()
        let (store, _, transport) = await signedIn(logout: {
            await answer.untilRaised()
            return (200, "{}")
        })
        let visit = TwoFactorVisit()
        let two = try await codes(store, visit)
        let end = Task { await store.signOut() }
        await untilTrue { await transport.count("/api/auth/logout") == 1 }
        #expect(two.retired && two.state == .init())
        #expect(store.twoFactorSettings != nil, "the server has not answered")
        await answer.raise()
        await end.end()
        #expect(await transport.count("/api/auth/logout") == 1)
        #expect(store.twoFactorSettings == nil)
    }

    @Test func aSessionTheServerEndsClearsItToo() async throws {
        let (store, tokens, _) = await signedIn()
        let visit = TwoFactorVisit()
        let two = try await codes(store, visit)
        tokens.save(nil)
        store.sessionEnded()
        #expect(two.retired && two.state == .init())
        #expect(store.twoFactorSettings == nil)
    }

    @Test func anotherAccountGetsAStoreOfItsOwn() async throws {
        let other = Flag()
        let (store, _, _) = await signedIn {
            await other.raised == 0 ? (200, meBody) : (200, meBody.replacing("000000000001", with: "000000000002"))
        }
        let first = try #require(store.twoFactorSettings)
        await store.refreshProfile()
        #expect(store.twoFactorSettings === first)
        await other.raise()
        await store.refreshProfile()
        #expect(first.retired)
        #expect(store.twoFactorSettings !== first)
    }

    @Test func anOpenListOfDevicesIsReadAgainAfterTurningItOn() async throws {
        let (store, _, transport) = await signedIn()
        await store.deviceSessions?.load()
        let visit = TwoFactorVisit()
        _ = try await codes(store, visit)
        #expect(await transport.count("/api/auth/sessions") == 2)
    }
}
