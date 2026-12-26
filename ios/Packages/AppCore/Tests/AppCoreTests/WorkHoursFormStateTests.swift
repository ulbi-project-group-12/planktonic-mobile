import Foundation
import Testing

@testable import AppCore

/// The screen-independent rules of the working-hours editor: what a read may replace, what an
/// answer to our own save may change, and when the visible values count as saved.
struct WorkHoursFormStateTests {
    private func hours(_ days: Set<Int>, _ start: Int, _ end: Int) -> WorkHours {
        WorkHours(days: days, start: start, end: end)
    }

    @Test func ownNullAnswerKeepsTypedHoursBehindTheSwitch() {
        var state = WorkHoursFormState(stored: hours([1, 2], 600, 960))
        state.edit { $0.enabled = false }
        let sent = state.form

        state.saveStarted()
        state.ownSaveSucceeded(answer: nil, sent: sent)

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
        let sent = state.form
        let answer = hours([3], 660, 900)

        state.saveStarted()
        state.ownSaveSucceeded(answer: answer, sent: sent)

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
        state.saveStarted()
        state.ownSaveSucceeded(answer: answer, sent: sent)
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

        state.saveStarted()
        // This answer equals the form now being saved, but it may predate the write. Treating it
        // as settled would make a later failed save look clean even though the server never answered.
        state.serverRead(hours([1], 600, 1080))

        #expect(state.form == sent)
        #expect(state.dirty)
        #expect(!state.saved)

        state.ownSaveSucceeded(answer: hours([1], 600, 1080), sent: sent)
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

        state.saveStarted()
        state.ownSaveFailed()

        #expect(state.form == typed)
        #expect(state.dirty)
        #expect(!state.saved)
    }

    @Test func editsMadeWhileASaveIsOutSurviveItsAnswer() {
        var state = WorkHoursFormState(stored: hours([1], 540, 1080))
        state.edit { $0.start = 600 }
        let sent = state.form

        state.saveStarted()
        state.edit { form in
            form.days = [1, 2]
            form.end = 900
        }
        let edited = state.form
        state.ownSaveSucceeded(answer: hours([1], 600, 1080), sent: sent)

        #expect(state.form == edited)
        #expect(state.dirty)
        #expect(!state.saved)
    }
}
