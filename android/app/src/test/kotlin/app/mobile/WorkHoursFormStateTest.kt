package app.mobile

import app.mobile.notifications.WorkHours
import app.mobile.notifications.WorkHoursFailure
import app.mobile.notifications.WorkHoursForm
import app.mobile.notifications.WorkHoursFormState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private val B = WorkHours(setOf(1), 540, 600)
private val T = WorkHoursForm(true, setOf(2), 540, 600)
private val N = WorkHoursForm(true, setOf(3), 540, 600)
private val E = WorkHours(setOf(4), 540, 600)

/** The working-hours form (UL-675): every event in every state of scratchpad's table. */
class WorkHoursFormStateTest {
    private val clean = WorkHoursFormState.of(B)
    private val dirty = clean.edit { T }
    private val saving = dirty.saveStarted(T)
    private val newer = saving.edit { N }
    private val saved = saving.saveSucceeded(T.hours)
    private val failed = saving.saveFailed(WorkHoursFailure.GENERAL, lost = false).saveChecked()

    private fun WorkHoursFormState.lose() = saveFailed(WorkHoursFailure.GENERAL, lost = true)

    private fun check(state: WorkHoursFormState, form: WorkHoursForm, saved: Boolean = false, failure: WorkHoursFailure? = null) {
        assertEquals(form, state.form)
        assertEquals("saved", saved, state.saved)
        assertEquals(failure, state.failure)
    }

    @Test
    fun answersToASave() {
        check(saved, T, saved = true)
        check(newer.saveSucceeded(T.hours), N)
        check(saving.saveSucceeded(null), T.copy(enabled = false), saved = true)
        check(newer.saveSucceeded(null), N)
    }

    @Test
    fun aLostAnswerIsSettledByARead() {
        check(saving.lose().serverRead(T.hours).saveChecked(), T, saved = true)
        check(newer.lose().serverRead(T.hours).saveChecked(), N)
        check(saving.lose().serverRead(B).saveChecked(), T, failure = WorkHoursFailure.GENERAL)
        check(newer.lose().serverRead(B).saveChecked(), N, failure = WorkHoursFailure.GENERAL)
        val unknown = saving.lose().saveChecked()
        check(unknown, T, failure = WorkHoursFailure.UNCONFIRMED)
        check(unknown.serverRead(T.hours), T, saved = true)
        check(unknown.serverRead(B), T, failure = WorkHoursFailure.GENERAL)
    }

    @Test
    fun anotherDevicesHours() {
        check(clean.serverRead(E), WorkHoursForm.of(E))
        assertTrue(dirty.serverRead(E).changedElsewhere)
        check(dirty.serverRead(E), T)
        assertEquals("a read that may predate the write is ignored", saving, saving.serverRead(E))
        check(saved.serverRead(E), WorkHoursForm.of(E))
        assertTrue(failed.serverRead(E).changedElsewhere)
        assertFalse(dirty.serverRead(E).edit { WorkHoursForm.of(E) }.changedElsewhere)
    }

    @Test
    fun offOnBothSidesIsNoChangeElsewhere() {
        val off = WorkHoursFormState.of(null).edit { it.copy(days = setOf(7)) }

        assertFalse(off.serverRead(null).changedElsewhere)
        // Switched on here, stored off there, then switched off here too: only hidden days differ.
        val both = clean.edit { it.copy(days = setOf(7)) }.serverRead(null)
        assertTrue(both.changedElsewhere)
        assertFalse(both.edit { it.copy(enabled = false) }.changedElsewhere)
    }

    @Test
    fun theLastScreenCloses() {
        val form = WorkHoursForm.of(B)
        check(clean.lastScreenClosed(), form)
        check(dirty.lastScreenClosed(), form)
        check(saving.lastScreenClosed(), T)
        check(newer.lastScreenClosed(), T)
        check(saved.lastScreenClosed(), T)
        check(failed.lastScreenClosed(), form)
        // The save that outlived its visit is silent when it went through.
        check(saving.lastScreenClosed().saveSucceeded(T.hours), T)
        // And says it failed only once a read shows other hours.
        val lost = newer.lastScreenClosed().lose().saveChecked()
        check(lost, form)
        check(lost.screenOpened().serverRead(B), form, failure = WorkHoursFailure.GENERAL)
        check(lost.screenOpened().serverRead(T.hours), T)
    }

    @Test
    fun aDroppedFormLeavesNoOldStartingPoint() {
        val closed = dirty.serverRead(E).saveStarted(T).lastScreenClosed().lose().serverRead(E).saveChecked()

        assertFalse(closed.screenOpened().edit { N }.changedElsewhere)
    }

    @Test
    fun aRefusalOfTheSectionTakesTheEdits() {
        assertTrue(dirty.hide().hidden)
        val back = dirty.hide().serverRead(E)

        assertFalse(back.hidden)
        check(back, WorkHoursForm.of(E))
    }

    @Test
    fun anEarlierUnansweredSaveOfOursIsNoChangeElsewhere() {
        val twice = saving.lose().saveChecked().edit { N }.saveStarted(N).lose().saveChecked()

        val read = twice.serverRead(T.hours)

        assertFalse(read.changedElsewhere)
        check(read, N, failure = WorkHoursFailure.GENERAL)
    }

    @Test
    fun anEditClearsWhatWasSaid() {
        check(failed.edit { N }, N)
        check(saved.edit { N }, N)
    }
}
