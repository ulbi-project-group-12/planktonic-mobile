package app.mobile.notifications

import app.mobile.api.apis.DndApi
import app.mobile.api.apis.WorkHoursApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.data.Clock
import app.mobile.di.ApplicationScope
import app.mobile.tasks.neverLeft
import java.io.IOException
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import retrofit2.HttpException

data class QuietTimeState(
    val dndLoaded: Boolean = false,
    /** The server's end; null is off. An end that has passed stays here, [activeUntil] reads it as off. */
    val dndUntil: Instant? = null,
    val dndExpired: Boolean = true,
    val dndLoading: Boolean = false,
    val dndProblem: QuietTimeProblem? = null,
    val dndFailure: DndFailure? = null,
    /** "Do not disturb is on" (true) or "off": said once, to the visit that asked for it. */
    val dndNews: Boolean? = null,
    val changingDnd: Boolean = false,
    /** Null before the first good read. */
    val hours: WorkHoursFormState? = null,
    val hoursLoading: Boolean = false,
    val hoursProblem: QuietTimeProblem? = null,
    val saving: Boolean = false,
) {
    val activeUntil: Instant? get() = dndUntil.takeUnless { dndExpired }
    val form: WorkHoursFormState? get() = hours?.takeUnless { it.hidden }
}

/** How far the end the server counted may lie from the one expected here, for the two counted choices. */
private val TOLERANCE = Duration.ofMinutes(2)

/** One read, or one write, of a section: which answers count. */
private class Traffic {
    /** Only the answer of the newest read counts, and none that was asked for before a write. */
    var generation = 0
    var reading = 0

    /** From a write's request to the end of the read that follows it. */
    var writing = false

    /** A read is owed once the write has its answer. */
    var readAfterWrite = false

    fun readStarted(): Int {
        reading += 1
        return ++generation
    }

    fun writeStarted() {
        readAfterWrite = reading > 0
        generation += 1
        writing = true
    }
}

/** What one sign-in has going, apart from what the screen shows. */
private class Account(val signIn: Int) {
    val dnd = Traffic()
    val hours = Traffic()
    val screens = mutableSetOf<String>()

    /** Grows when the last screen closes: what was started before belongs to an old visit. */
    var visit = 0
    var expiry: Job? = null
}

/**
 * The signed-in account's "do not disturb" period and working hours (UL-675), the twin of iOS's
 * `QuietTimeStore`. Nothing is optimistic: a write shows the server's answer, and after a failed or lost one the
 * section is read again because the server may have stored it. The two sections never wait for each other.
 *
 * It lives as long as the process. Everything runs in [SignIns.bound], and what it changes in `write`; the
 * values of one sign-in are gone before the next can see them.
 */
@Singleton
class QuietTime @Inject constructor(
    private val dnd: SessionApi<DndApi>,
    private val workHours: SessionApi<WorkHoursApi>,
    private val signIns: SignIns,
    private val clock: Clock,
    @param:ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    private val current = MutableStateFlow(QuietTimeState())
    val state: StateFlow<QuietTimeState> = current.asStateFlow()

    // Changed under the sign-in lock only, like the state.
    private var account: Account? = null

    init {
        // A session that ends on its own runs no SignOutHook.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            signIns.changes.collect { signIns.change { if (account?.signIn != signIns.current) forget() } }
        }
    }

    fun load() {
        loadDnd()
        loadHours()
    }

    /** One section's Retry reads that section only. */
    fun loadDnd() = work { account ->
        val read = write {
            // A period that ran out while the device slept: its timer counts only the time awake.
            current.value.dndUntil?.let { if (!it.isAfter(now())) expire() }
            // In one step with the check: a write that started in between would be taken for older than this read.
            if (account.dnd.writing) null.also { account.dnd.readAfterWrite = true } else startDndRead(account)
        }
        if (read != null) readDnd(account, read)
    }

    fun loadHours() = work { account ->
        val read = write { if (account.hours.writing) null.also { account.hours.readAfterWrite = true } else startHoursRead(account) }
        if (read != null) readHours(account, read)
    }

    /** [zone] is the profile's: "until morning" can be recognised only in it. */
    fun setDnd(choice: DndChoice, zone: ZoneId?) = changeDnd(choice, zone)

    fun clearDnd() = changeDnd(null, null)

    fun editHours(change: (WorkHoursForm) -> WorkHoursForm) = work {
        write { if (current.value.form != null) updateHours { it.edit(change) } }
    }

    /** A settings screen is up. The same one again, after a rotation, changes nothing. */
    fun screenOpened(screen: String) = work { account ->
        write {
            val first = account.screens.isEmpty()
            account.screens += screen
            if (!first) return@write
            // An old change's outcome is not this visit's news.
            current.update { it.copy(dndFailure = null, dndNews = null) }
            updateHours { it.screenOpened() }
        }
    }

    fun screenClosed(screen: String) = work { account ->
        write {
            if (!account.screens.remove(screen) || account.screens.isNotEmpty()) return@write
            account.visit += 1
            current.update { it.copy(dndFailure = null, dndNews = null) }
            updateHours { it.lastScreenClosed() }
        }
    }

    fun saveHours() = work { account ->
        val form = write {
            val shown = current.value.form?.form
            if (current.value.saving || shown == null) return@write null
            val problem = shown.validate()
            if (problem != null) {
                // Cleared first: the same refusal again is news again.
                updateHours { it.edit { form -> form }.refusedLocally(problem) }
                return@write null
            }
            updateHours { it.saveStarted(shown) }
            current.update { it.copy(saving = true) }
            account.hours.writeStarted()
            shown
        } ?: return@work
        val answer = request { workHours { workHoursSet(form.request()) } }
        write {
            val stored = (answer as? Answer.Ok)?.value?.workHours
            val read = stored?.let { WorkHours.read(it.days, it.start, it.end) }
            if (answer is Answer.Ok && (stored == null || read != null)) {
                updateHours { it.saveSucceeded(read) }
                current.update { it.copy(hoursProblem = null) }
            } else {
                val failure = (answer as? Answer.Failed)?.failure
                updateHours { it.saveFailed(failure?.hoursText() ?: WorkHoursFailure.GENERAL, lost = failure?.mayBeStored ?: true) }
                if (failure?.gone == true) hideHours()
                account.hours.readAfterWrite = true
            }
        }
        while (true) {
            val read = write {
                if (account.hours.readAfterWrite) {
                    account.hours.readAfterWrite = false
                    startHoursRead(account)
                } else {
                    account.hours.writing = false
                    updateHours { it.saveChecked() }
                    current.update { it.copy(saving = false) }
                    null
                }
            } ?: break
            readHours(account, read)
        }
    }

    override suspend fun onSignOut() = forget()

    private fun forget() {
        account?.expiry?.cancel()
        account = null
        current.value = QuietTimeState()
    }

    /** Runs [block] for the sign-in of this moment. Its first step is taken at once, so calls keep their order. */
    private fun work(block: suspend SignedIn.(Account) -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            signIns.boundOr(Unit) {
                val mine = write {
                    account?.takeIf { it.signIn == signIn } ?: run {
                        forget()
                        Account(signIn).also { account = it }
                    }
                }
                block(mine)
            }
        }
    }

    private fun changeDnd(choice: DndChoice?, zone: ZoneId?) = work { account ->
        var asked = Instant.EPOCH
        var visit = 0
        var before: Instant? = null
        val begun = write {
            if (current.value.changingDnd) return@write false
            asked = now()
            visit = account.visit
            before = current.value.activeUntil
            current.update { it.copy(changingDnd = true, dndFailure = null, dndNews = null) }
            account.dnd.writeStarted()
            true
        }
        if (!begun) return@work
        val answer = request {
            if (choice == null) dnd { dndClear() } else dnd { dndSet(choice.request(asked)) }
        }
        write {
            when (answer) {
                is Answer.Ok -> {
                    applyDnd(account, answer.value.until?.toInstant())
                    current.update { it.copy(dndProblem = null) }
                }
                is Answer.Failed -> {
                    if (answer.failure.gone) hideDnd(account)
                    account.dnd.readAfterWrite = true
                }
            }
        }
        var readBack = false
        while (true) {
            val read = write {
                if (account.dnd.readAfterWrite) {
                    account.dnd.readAfterWrite = false
                    return@write startDndRead(account)
                }
                account.dnd.writing = false
                var changed = answer is Answer.Ok
                var failure = (answer as? Answer.Failed)?.failure?.dndText(choice)
                if ((answer as? Answer.Failed)?.failure?.mayBeStored == true) {
                    when (if (readBack) holds(choice, asked, before, zone) else null) {
                        true -> {
                            changed = true
                            failure = null
                        }
                        false -> Unit
                        null -> failure = DndFailure.UNCONFIRMED
                    }
                }
                // What is stored has settled; the outcome is news only for the visit that asked for it.
                val here = account.visit == visit
                current.update {
                    it.copy(
                        changingDnd = false,
                        dndFailure = failure.takeIf { here },
                        dndNews = (choice != null).takeIf { here && changed && account.screens.isNotEmpty() },
                    )
                }
                null
            } ?: break
            // The latest read alone tells: one before it proves nothing once this one hid the section.
            readBack = readDnd(account, read)
        }
    }

    /** Whether what was just read is what [choice] asked for at [asked]; null when that cannot be told. */
    private fun holds(choice: DndChoice?, asked: Instant, before: Instant?, zone: ZoneId?): Boolean? {
        val stored = current.value.dndUntil
        // Off is what the server says, not this device's clock, which can run ahead.
        if (choice == null) return stored == null
        val expected = when (choice) {
            DndChoice.HalfHour -> asked.plusSeconds(30 * 60L)
            DndChoice.Hour -> asked.plusSeconds(60 * 60L)
            is DndChoice.Until -> choice.moment
            DndChoice.Morning -> zone?.let { nextMorning(asked, it) }
        }
        val end = current.value.activeUntil
        // Off, unless the period is over already.
            ?: return if (expected != null && !expected.isAfter(now())) null else false
        // The server counts an hour from its own clock, a little after the tap. Nine o'clock is nine o'clock.
        val matches = when {
            expected == null -> false
            choice == DndChoice.Morning -> end == expected
            else -> Duration.between(expected, end).abs() < TOLERANCE
        }
        return when {
            matches -> true
            choice == DndChoice.HalfHour || choice is DndChoice.Until -> false
            // Another end than before: ours by a clock unlike this one, or another device's.
            else -> if (end == before) false else null
        }
    }

    /** In the `write` that decided on the read: its number, newer than every read and write before it. */
    private fun startDndRead(account: Account): Int = account.dnd.readStarted().also { current.update { it.copy(dndLoading = true) } }

    private fun startHoursRead(account: Account): Int = account.hours.readStarted().also { current.update { it.copy(hoursLoading = true) } }

    /** True when this [read] is the latest and the server's end in it could be read. */
    private suspend fun SignedIn.readDnd(account: Account, read: Int): Boolean {
        val answer = request { dnd { dndGet() } }
        return write {
            val traffic = account.dnd
            traffic.reading -= 1
            current.update { it.copy(dndLoading = traffic.reading > 0) }
            if (read != traffic.generation) return@write false
            // An end this version cannot read is off.
            if (answer is Answer.Failed && !answer.failure.unreadableTime) {
                if (answer.failure.gone) hideDnd(account)
                current.update { it.copy(dndProblem = answer.failure.readProblem()) }
                return@write false
            }
            applyDnd(account, (answer as? Answer.Ok)?.value?.until?.toInstant())
            val readable = answer is Answer.Ok
            // A readable end is what is stored: there is no doubt left to tell.
            current.update {
                it.copy(dndProblem = null, dndFailure = it.dndFailure.takeIf { said -> !readable || said != DndFailure.UNCONFIRMED })
            }
            readable
        }
    }

    private suspend fun SignedIn.readHours(account: Account, read: Int) {
        val answer = request { workHours { workHoursGet() } }
        write {
            val traffic = account.hours
            traffic.reading -= 1
            current.update { it.copy(hoursLoading = traffic.reading > 0) }
            if (read != traffic.generation) return@write
            if (answer is Answer.Failed) {
                if (answer.failure.gone) hideHours()
                current.update { it.copy(hoursProblem = answer.failure.readProblem()) }
                return@write
            }
            val stored = (answer as Answer.Ok).value.workHours
            val hours = stored?.let { WorkHours.read(it.days, it.start, it.end) }
            if (stored != null && hours == null) {
                current.update { it.copy(hoursProblem = QuietTimeProblem.UNREADABLE) }
                return@write
            }
            current.update { it.copy(hours = it.hours?.serverRead(hours) ?: WorkHoursFormState.of(hours), hoursProblem = null) }
        }
    }

    private fun updateHours(event: (WorkHoursFormState) -> WorkHoursFormState) =
        current.update { state -> state.copy(hours = state.hours?.let(event)) }

    private fun hideHours() = updateHours { it.hide() }

    private fun hideDnd(account: Account) {
        account.expiry?.cancel()
        current.update { it.copy(dndLoaded = false, dndUntil = null, dndExpired = true, dndNews = null) }
    }

    private fun now(): Instant = Instant.ofEpochMilli(clock.now())

    private fun expire() = current.update { if (it.dndExpired) it else it.copy(dndExpired = true, dndNews = null) }

    /** In `write`: shows the server's end and switches it off by the clock when it passes, without a request. */
    private fun applyDnd(account: Account, until: Instant?) {
        account.expiry?.cancel()
        val active = until != null && until.isAfter(now())
        current.update {
            it.copy(dndLoaded = true, dndUntil = until, dndExpired = !active, dndNews = it.dndNews.takeIf { _ -> it.dndUntil == until })
        }
        if (until == null || !active) return
        account.expiry = scope.launch {
            while (true) {
                val left = Duration.between(now(), until).toMillis()
                if (left <= 0) break
                delay(left)
            }
            signIns.boundOr(Unit, account.signIn) { write { if (current.value.dndUntil == until) expire() } }
        }
    }

    private sealed interface Answer<out T> {
        data class Ok<T>(val value: T) : Answer<T>

        data class Failed(val failure: Failure) : Answer<Nothing>
    }

    /** Why a request failed. An error body reads once, so everything is read from it here. */
    private class Failure(error: Exception) {
        private val status = (error as? HttpException)?.code()
        private val issue: String? = if (status == 400) issueCode(error as HttpException) else null
        private val neverLeft = error.neverLeft()
        private val noConnection = error is IOException
        val unreadableTime = error is DateTimeException
        private val unreadable = error is SerializationException || error is IllegalArgumentException

        /** 403 or 404: nothing of the section may stay visible until a later read succeeds. */
        val gone = status == 403 || status == 404

        /** The server did not refuse it (a 408 is a proxy giving up), and it may have left the device. */
        val mayBeStored = !neverLeft && (status == null || status !in 400..499 || status == 408)

        fun readProblem() = when {
            gone -> QuietTimeProblem.GONE
            noConnection -> QuietTimeProblem.OFFLINE
            unreadable -> QuietTimeProblem.UNREADABLE
            else -> QuietTimeProblem.UNAVAILABLE
        }

        fun dndText(choice: DndChoice?) = when {
            // A half hour is counted by this device: in the past means that its clock is wrong.
            issue == "dnd.until_in_past" && choice != DndChoice.HalfHour -> DndFailure.UNTIL_IN_PAST
            issue == "dnd.until_too_far" -> DndFailure.UNTIL_TOO_FAR
            noConnection -> DndFailure.OFFLINE
            else -> DndFailure.GENERAL
        }

        fun hoursText() = when {
            issue == "work_hours.days_repeated" -> WorkHoursFailure.DAYS_REPEATED
            issue == "work_hours.end_before_start" -> WorkHoursFailure.END_BEFORE_START
            noConnection -> WorkHoursFailure.OFFLINE
            else -> WorkHoursFailure.GENERAL
        }

        private fun issueCode(error: HttpException): String? {
            val body = try {
                Serializer.kotlinxSerializationJson.parseToJsonElement(error.response()?.errorBody()?.string().orEmpty()) as? JsonObject
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            val first = (body?.get("issues") as? JsonArray)?.firstOrNull() as? JsonObject
            return ((first?.get("code") ?: body?.get("code")) as? JsonPrimitive)?.contentOrNull
        }
    }

    private suspend fun <T> request(call: suspend () -> T): Answer<T> = try {
        Answer.Ok(call())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: SignInChangedException) {
        throw ended
    } catch (error: Exception) {
        Answer.Failed(Failure(error))
    }
}
