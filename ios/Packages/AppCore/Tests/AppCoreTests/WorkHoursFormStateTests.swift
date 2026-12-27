import Foundation
import Testing

@testable import AppCore

extension WorkHoursFormState {
    /// The columns of table.md.
    enum Phase: Equatable, Sendable {
        case clean, dirty, saving, savingWithNewerEdits, saved, failed
    }

    var phase: Phase {
        if let sending { return form == sending ? .saving : .savingWithNewerEdits }
        if failure != nil { return .failed }
        if saved { return .saved }
        return dirty ? .dirty : .clean
    }
}

/// The screen-independent rules of the working-hours editor: what a read may replace, what an
/// answer to our own save may change, and when the visible values count as saved.
struct WorkHoursFormStateTests {
    private func hours(_ days: Set<Int>, _ start: Int, _ end: Int) -> WorkHours {
        WorkHours(days: days, start: start, end: end)
    }

    @Test func ownNullAnswerKeepsTypedHoursBehindTheSwitch() {
        var state = WorkHoursFormState(stored: hours([1, 2], 600, 960))
        state.edit { $0.enabled = false }

        state.saveStarted(state.form)
        state.ownSaveSucceeded(answer: nil)

        #expect(state.form.enabled == false)
        #expect(state.form.days == [1, 2])
        #expect(state.form.start == 600)
        #expect(state.form.end == 960)
        #expect(!state.dirty)
        #expect(state.saved)
    }

    @Test func ownAnswerWithValuesReplacesAnUneditedSaveForm() {
        var state = WorkHoursFormState(stored: nil)
        state.edit { form in
            form.enabled = true
            form.days = [1, 2]
            form.start = 600
            form.end = 960
        }
        let answer = hours([3], 660, 900)

        state.saveStarted(state.form)
        state.ownSaveSucceeded(answer: answer)

        #expect(state.form.enabled)
        #expect(state.form.days == [3])
        #expect(state.form.start == 660)
        #expect(state.form.end == 900)
        #expect(!state.dirty)
        #expect(state.saved)
    }

    @Test func theSameServerValueAfterSavingDoesNotClearSaved() {
        var state = WorkHoursFormState(stored: nil)
        state.edit { form in
            form.enabled = true
            form.days = [1, 2]
            form.start = 600
            form.end = 960
        }
        let sent = state.form
        let answer = hours([1, 2], 600, 960)
        state.saveStarted(state.form)
        state.ownSaveSucceeded(answer: answer)
        #expect(state.saved)

        state.serverRead(answer)

        #expect(state.form == sent)
        #expect(!state.dirty)
        #expect(state.saved)
    }

    @Test func readDuringEditingDoesNotReplaceTheDirtyForm() {
        var state = WorkHoursFormState(stored: hours([1], 540, 1080))
        state.edit { $0.start = 600 }

        state.serverRead(hours([3, 4], 660, 900))

        #expect(state.form.days == [1])
        #expect(state.form.start == 600)
        #expect(state.form.end == 1080)
        #expect(state.dirty)
        #expect(!state.saved)
    }

    @Test func readDuringASaveDoesNotReplaceTheFormBeingSaved() {
        var state = WorkHoursFormState(stored: hours([1], 540, 1080))
        state.edit { $0.start = 600 }
        let sent = state.form

        state.saveStarted(state.form)
        // This answer equals the form now being saved, but it may predate the write. Treating it
        // as settled would make a later failed save look clean even though the server never answered.
        state.serverRead(hours([1], 600, 1080))

        #expect(state.form == sent)
        #expect(state.dirty)
        #expect(!state.saved)

        state.ownSaveSucceeded(answer: hours([1], 600, 1080))
        #expect(!state.dirty)
        #expect(state.saved)
    }

    @Test func anotherDevicesChangeReplacesACleanForm() {
        var state = WorkHoursFormState(stored: hours([1], 540, 1080))

        state.serverRead(hours([2, 3], 660, 900))

        #expect(state.form.days == [2, 3])
        #expect(state.form.start == 660)
        #expect(state.form.end == 900)
        #expect(!state.dirty)
        #expect(!state.saved)
    }

    @Test func anotherDevicesNullOnlyTurnsOffACleanForm() {
        var state = WorkHoursFormState(stored: hours([1, 2], 600, 960))

        state.serverRead(nil)

        #expect(state.form.enabled == false)
        #expect(state.form.days == [1, 2])
        #expect(state.form.start == 600)
        #expect(state.form.end == 960)
        #expect(!state.dirty)
        #expect(!state.saved)
    }

    @Test func failedSaveKeepsTheFormAsTyped() {
        var state = WorkHoursFormState(stored: hours([1], 540, 1080))
        state.edit { form in
            form.days = [1, 2]
            form.start = 600
        }
        let typed = state.form

        state.saveStarted(state.form)
        state.ownSaveFailed(.general, lost: true)
        state.saveChecked()

        #expect(state.form == typed)
        #expect(state.dirty)
        #expect(!state.saved)
    }

    @Test func editsMadeWhileASaveIsOutSurviveItsAnswer() {
        var state = WorkHoursFormState(stored: hours([1], 540, 1080))
        state.edit { $0.start = 600 }

        state.saveStarted(state.form)
        state.edit { form in
            form.days = [1, 2]
            form.end = 900
        }
        let edited = state.form
        state.ownSaveSucceeded(answer: hours([1], 600, 1080))

        #expect(state.form == edited)
        #expect(state.dirty)
        #expect(!state.saved)
    }

    // MARK: The whole table (UL-674, table.md)

    private static let stored = WorkHours(days: [1, 2], start: 600, end: 960)
    private static let typed = WorkHours(days: [1, 2], start: 540, end: 960)
    private static let newer = WorkHours(days: [1, 2, 3], start: 540, end: 960)
    private static let elsewhere = WorkHours(days: [6, 7], start: 660, end: 720)

    enum Event: CaseIterable {
        case edit, save, answerValues, answerNull
        case failedFoundStored, failedFoundOld, failedReadFailed
        case otherDevice, secondScreenOpened, lastScreenClosed, forbidden
    }

    struct Outcome: Equatable {
        var phase: WorkHoursFormState.Phase
        /// Nil: the switch is off.
        var hours: WorkHours?
        var elsewhere = false
        var hidden = false
    }

    private static func put(_ hours: WorkHours) -> (inout WorkHoursForm) -> Void {
        { $0 = WorkHoursForm(stored: hours) }
    }

    private static func state(in phase: WorkHoursFormState.Phase) -> WorkHoursFormState {
        var state = WorkHoursFormState(stored: stored)
        guard phase != .clean else { return state }
        state.edit(put(typed))
        guard phase != .dirty else { return state }
        state.saveStarted(state.form)
        switch phase {
        case .savingWithNewerEdits:
            state.edit(put(newer))
        case .saved:
            state.ownSaveSucceeded(answer: typed)
        case .failed:
            state.ownSaveFailed(.offline, lost: true)
            state.serverRead(stored)
            state.saveChecked()
        default:
            break
        }
        return state
    }

    private static func apply(_ event: Event, to state: inout WorkHoursFormState) {
        switch event {
        case .edit: state.edit(put(newer))
        case .save: state.saveStarted(state.form)
        case .answerValues: state.ownSaveSucceeded(answer: typed)
        case .answerNull: state.ownSaveSucceeded(answer: nil)
        case .failedFoundStored, .failedFoundOld, .failedReadFailed:
            state.ownSaveFailed(.general, lost: true)
            if event == .failedFoundStored { state.serverRead(typed) }
            if event == .failedFoundOld { state.serverRead(stored) }
            state.saveChecked()
        case .otherDevice: state.serverRead(elsewhere)
        case .secondScreenOpened: state.screenOpened()
        case .lastScreenClosed: state.lastScreenClosed()
        case .forbidden: state.hide()
        }
    }

    /// Answers and failures without a save out cannot happen, so those rows are not listed: the test
    /// asserts that they change nothing.
    private static func expected(_ phase: WorkHoursFormState.Phase, _ event: Event) -> Outcome? {
        switch (phase, event) {
        case (.saving, .edit), (.savingWithNewerEdits, .edit): Outcome(phase: .savingWithNewerEdits, hours: newer)
        case (_, .edit): Outcome(phase: .dirty, hours: newer)

        // The store refuses a second save, so `save` is not sent to a form that is saving.
        case (.saving, .save), (.savingWithNewerEdits, .save): nil
        case (.clean, .save): Outcome(phase: .saving, hours: stored)
        case (_, .save): Outcome(phase: .saving, hours: typed)

        case (.saving, .answerValues): Outcome(phase: .saved, hours: typed)
        case (.savingWithNewerEdits, .answerValues): Outcome(phase: .dirty, hours: newer)
        case (.saving, .answerNull): Outcome(phase: .saved, hours: nil)
        case (.savingWithNewerEdits, .answerNull): Outcome(phase: .dirty, hours: newer)
        case (.saving, .failedFoundStored): Outcome(phase: .saved, hours: typed)
        case (.savingWithNewerEdits, .failedFoundStored): Outcome(phase: .dirty, hours: newer)
        case (.saving, .failedFoundOld), (.saving, .failedReadFailed): Outcome(phase: .failed, hours: typed)
        case (.savingWithNewerEdits, .failedFoundOld), (.savingWithNewerEdits, .failedReadFailed):
            Outcome(phase: .failed, hours: newer)

        case (.clean, .otherDevice), (.saved, .otherDevice): Outcome(phase: .clean, hours: elsewhere)
        case (.dirty, .otherDevice): Outcome(phase: .dirty, hours: typed, elsewhere: true)
        case (.failed, .otherDevice): Outcome(phase: .failed, hours: typed, elsewhere: true)

        case (.saving, .lastScreenClosed), (.savingWithNewerEdits, .lastScreenClosed):
            Outcome(phase: .saving, hours: typed)
        case (.saved, .lastScreenClosed): Outcome(phase: .clean, hours: typed)
        case (_, .lastScreenClosed): Outcome(phase: .clean, hours: stored)

        // Only a save's own 403 can come while it is out; the store fails the save first.
        case (.saving, .forbidden), (.savingWithNewerEdits, .forbidden): nil
        case (.failed, .forbidden): Outcome(phase: .failed, hours: nil, hidden: true)
        case (_, .forbidden): Outcome(phase: .clean, hours: nil, hidden: true)

        default: outcome(state(in: phase))
        }
    }

    private static func outcome(_ state: WorkHoursFormState) -> Outcome {
        Outcome(
            phase: state.phase, hours: state.form.hours, elsewhere: state.changedElsewhere, hidden: state.hidden)
    }

    @Test(
        arguments: [
            WorkHoursFormState.Phase.clean, .dirty, .saving, .savingWithNewerEdits, .saved, .failed,
        ], Event.allCases)
    func everyEventInEveryState(phase: WorkHoursFormState.Phase, event: Event) {
        var state = Self.state(in: phase)
        #expect(state.phase == phase)
        guard let expected = Self.expected(phase, event) else { return }
        let answer: Set<Event> = [
            .answerValues, .answerNull, .failedFoundStored, .failedFoundOld, .failedReadFailed,
        ]
        if answer.contains(event), phase != .saving, phase != .savingWithNewerEdits {
            // No save is out: its answer has nothing to settle.
            state.ownSaveSucceeded(answer: nil)
            state.ownSaveFailed(.general, lost: true)
            state.saveChecked()
        } else {
            Self.apply(event, to: &state)
        }
        #expect(Self.outcome(state) == expected)
    }

    /// The same endings of a save when the last screen closed while it was out, seen on the next visit.
    @Test(arguments: [false, true], [false, true])
    func aSaveThatOutlivesItsVisitIsSilentUnlessItReallyFailed(newerEdits: Bool, reopenedBeforeTheAnswer: Bool) {
        for event in [Event.answerValues, .answerNull, .failedFoundStored, .failedFoundOld, .failedReadFailed] {
            var state = Self.state(in: newerEdits ? .savingWithNewerEdits : .saving)
            state.lastScreenClosed()
            if reopenedBeforeTheAnswer { state.screenOpened() }
            Self.apply(event, to: &state)
            if !reopenedBeforeTheAnswer { state.screenOpened() }

            #expect(!state.saved)
            switch event {
            case .answerNull:
                #expect(Self.outcome(state) == Outcome(phase: .clean, hours: nil))
                #expect(state.form.start == Self.typed.start)
            case .failedFoundOld:
                // In front of the reader the form stays to be sent again; behind their back it does not.
                #expect(state.failure == .general)
                #expect(state.form.hours == (reopenedBeforeTheAnswer ? Self.typed : Self.stored))
            case .failedReadFailed:
                // Not known yet: nothing is claimed until a read decides, either way.
                #expect(state.failure == nil)
                var stored = state
                stored.serverRead(Self.typed)
                #expect(Self.outcome(stored) == Outcome(phase: .clean, hours: Self.typed))
                state.serverRead(Self.stored)
                #expect(state.failure == .general)
                state.lastScreenClosed()
                state.screenOpened()
                #expect(Self.outcome(state) == Outcome(phase: .clean, hours: Self.stored))
            default:
                #expect(Self.outcome(state) == Outcome(phase: .clean, hours: Self.typed))
            }
        }
    }

    @Test func aFailureNobodySawWaitsForTheNextVisit() {
        var state = Self.state(in: .saving)
        state.lastScreenClosed()
        state.ownSaveFailed(.offline, lost: true)
        state.saveChecked()
        // A visit whose read fails too says nothing and forgets nothing.
        state.screenOpened()
        state.lastScreenClosed()
        #expect(state.failure == nil)
        var stored = state
        stored.serverRead(Self.typed)
        #expect(stored.failure == nil)
        state.serverRead(Self.stored)
        #expect(state.failure == .general)
    }

    @Test func closingWhileTheReadAfterAFailureIsOutLeavesTheVerdictToThatRead() {
        var state = Self.state(in: .saving)
        state.ownSaveFailed(.offline, lost: true)
        state.lastScreenClosed()
        state.serverRead(Self.stored)
        state.saveChecked()
        state.screenOpened()
        #expect(state.failure == .general)
        #expect(state.form.hours == Self.stored)
        #expect(!state.dirty)
    }

    @Test func editsTypedOnTheNextVisitSurviveTheAnswerOfTheOldSave() {
        var state = Self.state(in: .saving)
        state.lastScreenClosed()
        state.screenOpened()
        state.edit(Self.put(Self.newer))
        state.ownSaveSucceeded(answer: Self.typed)
        #expect(Self.outcome(state) == Outcome(phase: .dirty, hours: Self.newer))
    }

    @Test func goingBackToTheOldHoursDuringASaveIsAnEditToo() {
        var state = Self.state(in: .saving)
        state.edit(Self.put(Self.stored))
        state.ownSaveSucceeded(answer: Self.typed)
        #expect(Self.outcome(state) == Outcome(phase: .dirty, hours: Self.stored))
    }

    @Test func aLaterReadThatFindsTheLostSaveClearsItsFailure() {
        var state = Self.state(in: .failed)
        #expect(state.failure == .offline)
        state.serverRead(Self.typed)
        #expect(Self.outcome(state) == Outcome(phase: .saved, hours: Self.typed))
        #expect(state.failure == nil)
    }

    @Test func aLostSaveFoundUnderNewerEditsIsNotAnotherDevicesChange() {
        var state = Self.state(in: .failed)
        state.edit(Self.put(Self.newer))
        state.saveStarted(state.form)
        state.ownSaveFailed(.offline, lost: true)
        state.serverRead(Self.typed)
        state.saveChecked()
        #expect(Self.outcome(state) == Outcome(phase: .failed, hours: Self.newer))
    }

    @Test func theSameHoursSetElsewhereLeaveNothingToSave() {
        var state = Self.state(in: .dirty)
        state.serverRead(Self.typed)
        #expect(Self.outcome(state) == Outcome(phase: .clean, hours: Self.typed))
        state.edit(Self.put(Self.newer))
        #expect(!state.changedElsewhere)

        // Off on both sides: the hours typed behind the switch are no reason to call it unsaved.
        var off = Self.state(in: .dirty)
        off.edit { $0.enabled = false }
        off.serverRead(nil)
        #expect(Self.outcome(off) == Outcome(phase: .clean, hours: nil))
        #expect(off.form.start == Self.typed.start)
    }

    @Test func typingWhatWasSetElsewhereSettlesTheForm() {
        var state = Self.state(in: .dirty)
        state.serverRead(Self.elsewhere)
        state.edit(Self.put(Self.elsewhere))
        #expect(Self.outcome(state) == Outcome(phase: .clean, hours: Self.elsewhere))
        state.edit(Self.put(Self.newer))
        #expect(!state.changedElsewhere)
    }

    @Test func aChangeElsewhereFoundAfterTheScreenClosedIsTheNextVisitsStartingPoint() {
        var state = Self.state(in: .saving)
        state.lastScreenClosed()
        state.ownSaveFailed(.offline, lost: true)
        state.serverRead(Self.elsewhere)
        state.saveChecked()
        state.screenOpened()
        #expect(state.form.hours == Self.elsewhere)
        state.edit(Self.put(Self.newer))
        #expect(!state.changedElsewhere)
    }

    @Test func hiddenHoursFoundStoredLeaveNoEditsBehind() {
        var state = WorkHoursFormState(stored: Self.stored)
        state.edit { $0.enabled = false }
        state.saveStarted(state.form)
        state.ownSaveFailed(.general, lost: true)
        state.hide()
        state.serverRead(nil)
        state.saveChecked()
        #expect(!state.dirty)
        #expect(state.form.hours == nil)
    }

    @Test func editsTypedAfterTheHoursCameBackSurviveALateLostSave() {
        var state = Self.state(in: .saving)
        state.ownSaveFailed(.general, lost: true)
        state.hide()
        state.serverRead(Self.stored)
        state.saveChecked()
        state.edit(Self.put(Self.newer))
        state.serverRead(Self.typed)
        #expect(Self.outcome(state) == Outcome(phase: .dirty, hours: Self.newer))
    }

    @Test func theChangeElsewhereIsNoLongerNewsOnceSavedOverOrUndoneThere() {
        var state = Self.state(in: .dirty)
        state.serverRead(Self.elsewhere)
        #expect(state.changedElsewhere)
        var undone = state
        undone.serverRead(Self.stored)
        #expect(!undone.changedElsewhere)
        state.saveStarted(state.form)
        state.ownSaveSucceeded(answer: Self.typed)
        #expect(!state.changedElsewhere)
        state.edit(Self.put(Self.newer))
        #expect(!state.changedElsewhere)
    }

    @Test func aFormSentUnchangedIsKeptWhenItsSaveFailed() {
        var state = WorkHoursFormState(stored: Self.stored)
        state.saveStarted(state.form)
        state.ownSaveFailed(.offline, lost: true)
        state.serverRead(Self.elsewhere)
        state.saveChecked()
        #expect(Self.outcome(state) == Outcome(phase: .failed, hours: Self.stored, elsewhere: true))
    }

    @Test func hiddenHoursComeBackAsStoredWithoutTheDroppedForm() {
        var state = Self.state(in: .saving)
        state.ownSaveFailed(.general, lost: true)
        state.hide()
        state.serverRead(Self.stored)
        state.saveChecked()
        #expect(Self.outcome(state) == Outcome(phase: .failed, hours: Self.stored))
        state.serverRead(Self.elsewhere)
        #expect(state.form.hours == Self.elsewhere)
        #expect(!state.changedElsewhere)
    }

    // MARK: A new visit starts afresh

    @Test func editsOfANewVisitStartFromTheHoursItShowed() {
        var state = Self.state(in: .dirty)
        state.serverRead(Self.elsewhere)
        state.lastScreenClosed()
        state.screenOpened()
        state.edit(Self.put(Self.newer))
        #expect(!state.changedElsewhere)
    }

    @Test func aSaveOfTheNewVisitSaysSaved() {
        var state = Self.state(in: .saving)
        state.lastScreenClosed()
        state.ownSaveSucceeded(answer: Self.typed)
        state.screenOpened()
        state.edit(Self.put(Self.newer))
        state.saveStarted(state.form)
        state.ownSaveSucceeded(answer: Self.newer)
        #expect(state.saved)
    }

    @Test func aNewSaveEndsTheWaitForTheOldOnesVerdict() {
        var state = Self.state(in: .saving)
        state.lastScreenClosed()
        Self.apply(.failedReadFailed, to: &state)
        state.screenOpened()
        state.edit(Self.put(Self.newer))
        state.saveStarted(state.form)
        state.ownSaveFailed(.offline, lost: false)
        state.saveChecked()
        state.serverRead(Self.stored)
        // Its own reason, not the general one of the save before it.
        #expect(state.failure == .offline)
    }

    @Test func aFormSentUnchangedOnANewVisitIsKeptToo() {
        var state = WorkHoursFormState(stored: Self.stored)
        state.lastScreenClosed()
        state.screenOpened()
        state.saveStarted(state.form)
        state.ownSaveFailed(.offline, lost: true)
        state.serverRead(Self.elsewhere)
        state.saveChecked()
        #expect(Self.outcome(state) == Outcome(phase: .failed, hours: Self.stored, elsewhere: true))
    }

    /// The change elsewhere was shown and refused on the old visit; the new one starts from it.
    @Test func aFormDroppedAfterItsFailedSaveLeavesNoOldStartingPoint() {
        var state = Self.state(in: .dirty)
        state.serverRead(Self.elsewhere)
        state.saveStarted(state.form)
        state.lastScreenClosed()
        state.ownSaveFailed(.offline, lost: true)
        state.serverRead(Self.elsewhere)
        state.saveChecked()
        state.screenOpened()
        #expect(state.form.hours == Self.elsewhere)
        state.edit(Self.put(Self.newer))
        #expect(!state.changedElsewhere)
    }

    @Test func offOnBothSidesIsNoChangeElsewhereWhateverIsBehindTheSwitch() {
        var state = Self.state(in: .dirty)
        state.serverRead(nil)
        #expect(state.changedElsewhere)
        state.edit { $0.enabled = false }
        // Saving would send the same "off" that is stored already.
        #expect(!state.changedElsewhere)
    }

    /// Neither the save nor the read after it got an answer: "couldn't save" would be a guess.
    @Test(arguments: [false, true])
    func aSaveNobodyAnsweredIsUnconfirmedUntilAReadKnows(stored: Bool) {
        var state = Self.state(in: .saving)
        state.ownSaveFailed(.general, lost: true)
        state.saveChecked()
        #expect(state.failure == .unconfirmed)

        state.serverRead(stored ? Self.typed : Self.stored)

        #expect(state.failure == (stored ? nil : .general))
        #expect(Self.outcome(state) == Outcome(phase: stored ? .saved : .failed, hours: Self.typed))
    }

    @Test func aRefusedSaveIsFailedWithoutARead() {
        var state = Self.state(in: .saving)
        state.ownSaveFailed(.general, lost: false)
        state.saveChecked()
        #expect(state.failure == .general)
    }
}
