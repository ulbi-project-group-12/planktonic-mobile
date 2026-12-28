package app.mobile.notifications

/**
 * The working-hours editor as a state machine; [QuietTime] feeds it every event, and each gives the next state.
 * It is the twin of iOS's `WorkHoursFormState`.
 *
 * Unsaved edits live as long as the settings screen is open ([lastScreenClosed]). A save that outlives its
 * visit settles the form in silence: "saved" is never said on a later visit, and a failure only once a read
 * shows that the stored hours differ from what was sent.
 */
data class WorkHoursFormState(
    val form: WorkHoursForm,
    /** The last settled server state, plus the local hours kept behind an off switch. */
    private val baseline: WorkHoursForm,
    /** The stored hours the edits on screen started from. */
    private val seen: WorkHours?,
    val saved: Boolean = false,
    val failure: WorkHoursFailure? = null,
    /** A 403 or 404: nothing of the hours may show until a later read succeeds. */
    val hidden: Boolean = false,
    private val save: Save? = null,
    /** Forms sent without a good answer, the latest last: the server may have stored any of them. */
    private val unconfirmed: List<WorkHoursForm> = emptyList(),
    /** No settings screen is open. */
    private val left: Boolean = false,
    /** The save that is out, or the last one, outlived the visit it was made in. */
    private val saveOutlivedVisit: Boolean = false,
    /** Such a save failed, and only a read can tell whether that is worth saying. */
    private val awaitsVerdict: Boolean = false,
    /** The form of the last save was dropped since: what is on screen came from the server. */
    private val formDropped: Boolean = false,
) {
    /** A save from its request to the end of the read that follows a failed one. */
    data class Save(
        val sent: WorkHoursForm,
        /** It got no good answer; the read after it is out. */
        val failed: Boolean = false,
        /** The server may have stored it all the same: it did not refuse, and the request may have left. */
        val lost: Boolean = false,
        /** A read asked after it has told what is stored. */
        val readBack: Boolean = false,
        val failure: WorkHoursFailure? = null,
    )

    val dirty: Boolean get() = form != baseline

    /** The stored hours are no longer those the edits started from: Save would overwrite the newer ones. */
    val changedElsewhere: Boolean get() = baseline.hours != seen && form.hours != baseline.hours

    fun edit(change: (WorkHoursForm) -> WorkHoursForm): WorkHoursFormState {
        val next = copy(form = change(form), saved = false, failure = null, formDropped = false)
        return if (next.dirty) next else next.copy(seen = next.baseline.hours)
    }

    /** The form cannot be sent as it is. */
    fun refusedLocally(problem: WorkHoursFailure) = copy(saved = false, failure = problem)

    /**
     * A server value that is not the answer to this form's own save. One that arrives before that answer may
     * predate the write, so it is ignored; the store reads again after a write.
     */
    fun serverRead(stored: WorkHours?): WorkHoursFormState {
        if (save != null && !save.failed) return this
        var state = this
        if (hidden) {
            val fresh = WorkHoursForm.of(stored)
            state = copy(hidden = false, form = fresh, baseline = fresh, seen = stored)
        }
        val last = state.unconfirmed.lastOrNull()
        if (last != null && last.hours == stored) return state.settle(last)
        state = state.copy(
            save = state.save?.copy(readBack = true),
            // Known now: the hours of the save that got no answer are not the stored ones.
            failure = if (state.failure == WorkHoursFailure.UNCONFIRMED) WorkHoursFailure.GENERAL else state.failure,
        )
        val read = WorkHoursForm.keeping(stored, state.baseline)
        if (read != state.baseline) {
            val keepsForm = state.dirty || (!state.formDropped && (state.failure != null || state.save != null))
            state = state.copy(baseline = read, saved = false)
            state = when {
                !keepsForm -> state.copy(form = read, seen = stored)
                // The same hours were set there: nothing is left to save.
                state.form.hours == stored -> state.copy(baseline = state.form, seen = stored)
                // An earlier save of ours that got no answer, not another device's change.
                state.unconfirmed.any { it.hours == stored } -> state.copy(seen = stored)
                else -> state
            }
        }
        return if (state.awaitsVerdict) state.copy(awaitsVerdict = false, failure = WorkHoursFailure.GENERAL) else state
    }

    fun saveStarted(sent: WorkHoursForm) = copy(
        save = Save(sent), saved = false, failure = null, saveOutlivedVisit = false, awaitsVerdict = false, formDropped = false,
    )

    /** The answer to the save that is out. Null means only "off": the days and times stay behind the switch. */
    fun saveSucceeded(answer: WorkHours?): WorkHoursFormState {
        val sent = save?.sent ?: return this
        return settle(WorkHoursForm.keeping(answer, sent))
    }

    /** The save got no good answer. Nothing is said yet: the read that follows may find it stored. */
    fun saveFailed(failure: WorkHoursFailure, lost: Boolean): WorkHoursFormState {
        val out = save ?: return this
        return copy(
            save = out.copy(failed = true, failure = failure, lost = lost),
            unconfirmed = unconfirmed + out.sent,
            awaitsVerdict = awaitsVerdict || saveOutlivedVisit,
        )
    }

    /**
     * The read after a failed save has ended. If it could not tell what is stored either, a lost save is not
     * called failed until a later read knows.
     */
    fun saveChecked(): WorkHoursFormState {
        val ended = save ?: return this
        var state = copy(save = null)
        if (left) state = state.copy(form = baseline, formDropped = true, seen = baseline.hours)
        if (saveOutlivedVisit) return state
        val unknown = ended.failure != null && ended.lost && !ended.readBack
        return state.copy(failure = if (unknown) WorkHoursFailure.UNCONFIRMED else ended.failure)
    }

    /** 403 or 404: what was typed goes with the hours it belonged to. */
    fun hide(): WorkHoursFormState {
        val none = WorkHoursForm.of(null)
        return copy(hidden = true, saved = false, form = none, baseline = none, seen = null, formDropped = true)
    }

    fun screenOpened() = copy(left = false)

    /** The last settings screen closed. Edits go, except those a save is sending right now. */
    fun lastScreenClosed(): WorkHoursFormState {
        val state = copy(left = true, saved = false, failure = null)
        val out = save ?: return state.copy(
            form = baseline, formDropped = true, seen = baseline.hours, unconfirmed = if (awaitsVerdict) unconfirmed else emptyList(),
        )
        return state.copy(saveOutlivedVisit = true, awaitsVerdict = awaitsVerdict || out.failed, form = if (hidden) form else out.sent)
    }

    /** The server holds [stored], which came from this form. */
    private fun settle(stored: WorkHoursForm): WorkHoursFormState {
        // While the save is out any difference from what it sent is newer typing, even back to the old hours.
        val newer = if (save != null) form != save.sent else dirty && form != unconfirmed.lastOrNull()
        val state = copy(
            baseline = stored,
            form = if (!formDropped && newer) form else stored,
            seen = stored.hours,
            save = null,
            unconfirmed = emptyList(),
            failure = null,
            awaitsVerdict = false,
        )
        return state.copy(saved = !state.dirty && !saveOutlivedVisit)
    }

    companion object {
        fun of(stored: WorkHours?): WorkHoursFormState {
            val form = WorkHoursForm.of(stored)
            return WorkHoursFormState(form, form, stored)
        }
    }
}
