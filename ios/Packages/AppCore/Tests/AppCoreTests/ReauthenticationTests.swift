import APIClient
import Foundation
import Testing

@testable import AppCore

/// "Confirm it's you" (UL-589, UL-716): one action asks, and is repeated once.
@MainActor
struct ReauthenticationTests {
    private let server = SecurityServer()
    private let clock = ManualClock()
    private let reauth: Reauthentication

    init() {
        let api: Client = client(server, InMemoryTokenStore(SessionTokens(accessToken: "a1", refreshToken: "r1")))
        reauth = Reauthentication(client: api, clock: clock)
    }

    private enum Outcome: Equatable {
        case done, declined, refused(Int, String?)
    }

    @MainActor private final class Count { var value = 0 }

    /// An action of some screen that the server refuses [refusals] times first.
    private func act(
        _ actions: Count = Count(), refusals: Int = 1, wanted: @escaping @MainActor () -> Bool = { true }
    ) -> Task<Outcome, Never> {
        Task { [reauth] in
            do {
                let value = try await reauth.confirmed(wanted: wanted) {
                    actions.value += 1
                    if actions.value <= refusals { throw APIError(status: 403, code: "auth.reauth_required") }
                    return "done"
                }
                return value == nil ? .declined : .done
            } catch {
                return .refused(error.apiError?.status ?? 0, error.apiError?.code)
            }
        }
    }

    /// The sheet is open and knows the method.
    private func asked(_ location: SourceLocation = #_sourceLocation) async {
        await untilTrue(location) { reauth.state?.loading == false }
    }

    @Test func anActionThatNeedsNoProofAsksNothing() async {
        let actions = Count()
        #expect(await act(actions, refusals: 0).end() == .done)
        #expect(actions.value == 1)
        #expect(reauth.state == nil)
        #expect(await server.requests.isEmpty)
    }

    @Test func aRefusedActionAsksOnceAndIsThenRepeatedOnce() async {
        let actions = Count()
        let action = act(actions)
        await asked()
        #expect(reauth.state?.method == .password)
        #expect(actions.value == 1)
        await reauth.confirm(password: accountPassword)
        #expect(await action.end() == .done)
        #expect(actions.value == 2)
        #expect(reauth.state == nil)
    }

    @Test func aSecondRefusalRightAfterIsAFailureAndNoLoop() async {
        let actions = Count()
        let action = act(actions, refusals: 5)
        await asked()
        await reauth.confirm(password: accountPassword)
        #expect(await action.end() == .refused(403, "auth.reauth_required"))
        #expect(actions.value == 2)
        #expect(reauth.state == nil)
    }

    @Test(arguments: [(403, "auth.reauth_invalid"), (401, "auth.reauth_required"), (409, "x")])
    func anotherRefusalIsTheCallers(_ status: Int, _ code: String) async {
        do {
            _ = try await reauth.confirmed { () -> Int in throw APIError(status: status, code: code) }
            Issue.record("not thrown")
        } catch {
            #expect(error.apiError?.code == code)
        }
        #expect(reauth.state == nil)
    }

    @Test func aCancelledSheetRepeatsNothing() async {
        let actions = Count()
        let action = act(actions)
        await asked()
        reauth.cancel()
        #expect(await action.end() == .declined)
        #expect(actions.value == 1)
        #expect(reauth.state == nil)
    }

    @Test func anActionThatWasLeftMeanwhileAsksNothing() async {
        let actions = Count()
        #expect(await act(actions, wanted: { false }).end() == .declined)
        #expect(actions.value == 1)
        #expect(reauth.state == nil)
    }

    @Test func anActionThatWasLeftDuringTheProofIsNotRepeated() async {
        let (actions, left) = (Count(), Count())
        let action = act(actions, wanted: { left.value == 0 })
        await asked()
        left.value = 1
        await reauth.confirm(password: accountPassword)
        #expect(await action.end() == .declined)
        #expect(actions.value == 1)
    }

    @Test func aProofThatIsConfirmedAfterTheCancelRepeatsNothing() async {
        let (actions, gate) = (Count(), Flag())
        let action = act(actions)
        await asked()
        await server.hook(after: { if $0 == "proof" { await gate.untilRaised() } })
        let proof = Task { await reauth.confirm(password: accountPassword) }
        await untilTrue { reauth.state?.busy == true }
        await reauth.confirm(password: accountPassword)
        await untilTrue { await server.sent("proof") == 1 }
        reauth.cancel()
        await gate.raise()
        await proof.end()
        #expect(await action.end() == .declined)
        #expect(actions.value == 1)
        #expect(await server.sent("proof") == 1)
    }

    /// The proof is good, and the sign-in ends before the action gets its turn again.
    @Test func aSignOutRightAfterTheProofRepeatsNothing() async {
        let (actions, gate) = (Count(), Flag())
        let action = act(actions)
        await asked()
        await server.hook(after: { if $0 == "proof" { await gate.untilRaised() } })
        let end = Task { [reauth] in
            await reauth.confirm(password: accountPassword)
            reauth.retire()
        }
        await gate.raise()
        await end.end()
        #expect(await action.end() == .declined)
        #expect(actions.value == 1)
    }

    @Test func aSignOutClosesItAndNothingIsSentOrAskedAfter() async {
        let actions = Count()
        let action = act(actions)
        await asked()
        reauth.retire()
        #expect(reauth.state == nil)
        #expect(await action.end() == .declined)
        let sent = await server.requests.count
        #expect(await act(actions).end() == .declined)
        await reauth.confirm(password: accountPassword)
        await reauth.sendCode()
        #expect(actions.value == 1)
        #expect(await server.requests.count == sent)
    }

    /// The refusal comes when the sign-in is already over.
    @Test func aRefusalAfterTheSignOutAsksNothing() async {
        let action = Task { [reauth] in
            do {
                let value: Int? = try await reauth.confirmed {
                    reauth.retire()
                    throw APIError(status: 403, code: "auth.reauth_required")
                }
                return value == nil
            } catch { return false }
        }
        #expect(await action.end())
        #expect(reauth.state == nil)
    }

    @Test func aCancelledCallerTakesItsSheetAlong() async {
        let action = act()
        await asked()
        action.cancel()
        #expect(await action.end() == .declined)
        await untilTrue { reauth.state == nil }
    }

    @Test func anOldProofsRefusalIsNotShownInTheNextSheet() async {
        let gate = Flag()
        _ = act()
        await asked()
        await server.hook(before: { if $0 == "proof" { await gate.untilRaised() } })
        let old = Task { await reauth.confirm(password: "wrong") }
        await untilTrue { await server.sent("proof") == 1 }
        reauth.cancel()
        let action = act()
        await asked()
        await gate.raise()
        await old.end()
        #expect(reauth.state?.failure == nil)
        #expect(reauth.state?.busy == false)
        await reauth.confirm(password: accountPassword)
        #expect(await action.end() == .done)
    }

    @Test func aWrongPasswordKeepsTheSheetOpen() async {
        let action = act()
        await asked()
        await reauth.confirm(password: "wrong")
        #expect(reauth.state?.failure == .wrong)
        #expect(reauth.state?.busy == false)
        await reauth.confirm(password: accountPassword)
        #expect(await action.end() == .done)
    }

    @Test func anAccountWithoutAPasswordGetsALetter() async {
        await server.set(hasPassword: false)
        let action = act()
        await asked()
        #expect(reauth.state?.method == .emailCode)
        #expect(reauth.state?.letter == nil)
        #expect(await server.sent("letter") == 0, "only the person sends it")
        await reauth.sendCode()
        #expect(reauth.state?.letter == .sent)
        #expect(reauth.resendIn == 60)
        await reauth.sendCode()
        #expect(await server.sent("letter") == 1, "not again within a minute")
        await reauth.confirm(code: " 654 321 ")
        #expect(await action.end() == .done)
    }

    @Test func aLetterOutlivesTheSheetUntilItsCodeEnds() async {
        await server.set(hasPassword: false)
        _ = act()
        await asked()
        await reauth.sendCode()
        reauth.cancel()
        clock.advance(by: .seconds(30))
        _ = act()
        await asked()
        #expect(reauth.state?.letter == .sent)
        #expect(reauth.resendIn == 30)
        reauth.cancel()
        clock.advance(by: .seconds(570))
        _ = act()
        await asked()
        #expect(reauth.state?.letter == nil)
        #expect(reauth.resendIn == 0)
        reauth.cancel()
    }

    @Test func aUsedLetterIsNotOfferedAgain() async {
        await server.set(hasPassword: false)
        let action = act()
        await asked()
        await reauth.sendCode()
        await reauth.confirm(code: letterCode)
        #expect(await action.end() == .done)
        _ = act()
        await asked()
        #expect(reauth.state?.letter == nil)
        reauth.cancel()
    }

    /// The waits and the letter are the account's, not the sheet's.
    @Test func aLateLetterReachesTheSheetOpenNow() async {
        await server.set(hasPassword: false)
        let gate = Flag()
        await server.hook(after: { if $0 == "letter" { await gate.untilRaised() } })
        _ = act()
        await asked()
        let letter = Task { await reauth.sendCode() }
        await untilTrue { await server.sent("letter") == 1 }
        reauth.cancel()
        _ = act()
        await asked()
        #expect(reauth.state?.letter == nil)
        await gate.raise()
        await letter.end()
        #expect(reauth.state?.letter == .sent)
        #expect(reauth.resendIn == 60)
        reauth.cancel()
    }

    /// A code works for the newest letter only: a proof of the one before does not put the new one away.
    @Test func aLateProofHidesNoNewerLetter() async {
        await server.set(hasPassword: false)
        let gate = Flag()
        _ = act()
        await asked()
        await reauth.sendCode()
        await server.hook(after: { if $0 == "proof" { await gate.untilRaised() } })
        let proof = Task { await reauth.confirm(code: letterCode) }
        await untilTrue { await server.sent("proof") == 1 }
        reauth.cancel()
        clock.advance(by: .seconds(60))
        _ = act()
        await asked()
        await reauth.sendCode()
        await gate.raise()
        await proof.end()
        #expect(reauth.state?.letter == .sent)
        reauth.cancel()
    }

    @Test func aLostAnswerToTheLetterStillOffersTheField() async {
        await server.set(hasPassword: false)
        await server.lose("letter", done: true)
        let action = act()
        await asked()
        await reauth.sendCode()
        #expect(reauth.state?.letter == .maybeSent)
        #expect(reauth.state?.failure == .offline)
        #expect(await server.sent("letter") == 1, "never sent again by itself")
        await reauth.confirm(code: letterCode)
        #expect(await action.end() == .done)
    }

    @Test func aLetterRefusedForOneSentAMomentAgoOffersTheFieldAndWaits() async {
        await server.set(hasPassword: false)
        await server.hook(before: {
            if $0 == "letter" { throw Refusal(429, "auth.too_many_reauth_codes", retryAfter: 40) }
        })
        _ = act()
        await asked()
        await reauth.sendCode()
        #expect(reauth.state?.letter == .maybeSent)
        #expect(reauth.state?.failure == .tooManyLetters)
        #expect(reauth.resendIn == 40)
        reauth.cancel()
    }

    @Test func aServerWithoutMailSaysSo() async {
        await server.set(hasPassword: false)
        await server.hook(before: { if $0 == "letter" { throw Refusal(503, "auth.reauth_code_unavailable") } })
        _ = act()
        await asked()
        await reauth.sendCode()
        #expect(reauth.state?.letter == nil)
        #expect(reauth.state?.failure == .mailUnavailable)
        reauth.cancel()
    }

    @Test(arguments: [(Int?.some(600), 600), (nil, 60)])
    func tooManyAttemptsWaitAlsoOverAClosedSheet(_ named: Int?, _ wait: Int) async {
        await server.hook(before: {
            if $0 == "proof" { throw Refusal(429, "auth.too_many_reauth_attempts", retryAfter: named) }
        })
        _ = act()
        await asked()
        await reauth.confirm(password: accountPassword)
        #expect(reauth.state?.failure == .tooManyAttempts)
        #expect(reauth.retryIn == wait)
        reauth.cancel()
        await server.hook()
        let action = act()
        await asked()
        #expect(reauth.retryIn == wait)
        await reauth.confirm(password: accountPassword)
        #expect(await server.sent("proof") == 1, "nothing is sent before its end")
        clock.advance(by: .seconds(wait))
        await reauth.confirm(password: accountPassword)
        #expect(await action.end() == .done)
    }

    @Test func aLaterAnswerShortensNoLongerWait() async {
        let gate = Flag()
        await server.hook(before: {
            guard $0 == "proof" else { return }
            await gate.untilRaised()
            throw Refusal(429, "auth.too_many_reauth_attempts", retryAfter: 10)
        })
        _ = act()
        await asked()
        let old = Task { await reauth.confirm(password: accountPassword) }
        await untilTrue { await server.sent("proof") == 1 }
        reauth.cancel()
        _ = act()
        await asked()
        await server.hook(before: { _ in throw Refusal(429, "auth.too_many_reauth_attempts", retryAfter: 600) })
        await reauth.confirm(password: accountPassword)
        await gate.raise()
        await old.end()
        #expect(reauth.retryIn == 600)
        reauth.cancel()
    }

    @Test func afterALostAnswerTheServerTellsWhetherItIsConfirmed() async {
        let action = act()
        await asked()
        await server.lose("proof", done: false)
        await reauth.confirm(password: accountPassword)
        #expect(reauth.state?.failure == .offline)
        await server.lose("proof", done: true)
        await reauth.confirm(password: accountPassword)
        #expect(await action.end() == .done)
        #expect(await server.sent("proof") == 2)
    }

    @Test func anAccountThatConfirmsTheOtherWayByNowGetsTheOtherField() async {
        _ = act()
        await asked()
        await server.set(hasPassword: false)
        await reauth.confirm(password: accountPassword)
        #expect(reauth.state?.method == .emailCode)
        #expect(reauth.state?.failure == .otherMethod)
        reauth.cancel()
    }

    @Test func aMethodThatCannotBeReadCanBeReadAgain() async {
        await server.lose("method", done: false)
        let action = act()
        await asked()
        #expect(reauth.state?.method == nil)
        #expect(reauth.state?.failure == .offline)
        await reauth.confirm(password: accountPassword)
        #expect(await server.sent("proof") == 0)
        await server.hook()
        await reauth.reload()
        #expect(reauth.state?.method == .password)
        #expect(reauth.state?.failure == nil)
        await reauth.confirm(password: accountPassword)
        #expect(await action.end() == .done)
    }
}
