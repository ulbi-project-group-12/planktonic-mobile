package app.mobile.auth

import app.mobile.api.apis.TwoFactorApi
import app.mobile.api.models.AuthTwoFactorDisableRequest
import app.mobile.api.models.AuthTwoFactorSetupConfirmRequest
import app.mobile.data.Clock
import app.mobile.di.ApplicationScope
import app.mobile.di.SingleShot
import app.mobile.files.secondsUntil
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** [codesLeft] is null when only the first is known. */
data class TwoFactorStatus(val enabled: Boolean, val codesLeft: Int?)

/** The new authenticator's key and the `otpauth://` address with it. No data class: it must not be printed. */
class SetupKey(val secret: String, val address: String)

/** Shown once: the server keeps only their hashes. No data class either. */
class RecoveryCodes(val codes: List<String>, /** With them two-factor was turned on, and the other devices were signed out. */ val turnedOn: Boolean)

enum class SetupStep { INTRO, CONNECT, VERIFY }

enum class TwoFactorQuestion { TURN_OFF, NEW_CODES }

enum class TwoFactorTask { START, CONFIRM, TURN_OFF, NEW_CODES }

/** Codes this app never showed; new ones help in both cases. */
enum class MissingCodes {
    /** Two-factor is on, turned on by a request whose answer was lost, or elsewhere. */
    TURNED_ON,

    /** A lost answer: the old codes may have been replaced. */
    MAYBE_REPLACED,
}

enum class TwoFactorFailure {
    WRONG_CODE,
    WRONG_PASSWORD,

    /** An account without a password cannot turn it on. */
    PASSWORD_REQUIRED,
    SETUP_EXPIRED,

    /** A platform admin cannot turn it off. */
    LOCKED,

    /** Asked for a second time right after the user confirmed. */
    NOT_CONFIRMED,
    RATE_LIMITED,
    OFFLINE,

    /** The request may have worked, and the status could not be read to find out. */
    UNCONFIRMED,
    GENERAL,
}

data class TwoFactorState(
    /** Null until read. */
    val status: TwoFactorStatus? = null,
    val loading: Boolean = false,
    val loadFailure: TwoFactorFailure? = null,
    /** The open step of the setup; the codes come after it. */
    val step: SetupStep? = null,
    val key: SetupKey? = null,
    /** Until the user says that they are saved, or closes them all the same. */
    val codes: RecoveryCodes? = null,
    val question: TwoFactorQuestion? = null,
    /** Out now, up to the end of the read that follows it. */
    val task: TwoFactorTask? = null,
    /** Of the open step or question, else of the last one. */
    val failure: TwoFactorFailure? = null,
    val missing: MissingCodes? = null,
    /** For the screen to say. */
    val turnedOff: Boolean = false,
    /** No code of the setup, or no password and code of a question, before this moment of [Clock.elapsedRealtime]. */
    val setupRetryAt: Long? = null,
    val manageRetryAt: Long? = null,
)

/**
 * Two-factor authentication of the account (UL-717), as the web's Security page: its status, the setup, turning it
 * off and new recovery codes. The key and the codes are in this state only: they go with the setup, with the sign-in
 * and with the process. Codes that nobody has seen yet also outlive a visit to another tab.
 *
 * As in [DeviceSessions], everything runs in [SignIns.bound] and changes the state in `write`. Every change is sent
 * once, and after a lost answer the status is read to tell what happened.
 */
@Singleton
class TwoFactorSettings @Inject constructor(
    private val api: SessionApi<TwoFactorApi>,
    @param:SingleShot private val changeApi: SessionApi<TwoFactorApi>,
    val reauthentication: Reauthentication,
    private val devices: DeviceSessions,
    private val signIns: SignIns,
    private val clock: Clock,
    @param:ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    private val current = MutableStateFlow(TwoFactorState())
    val state: StateFlow<TwoFactorState> = current.asStateFlow()

    /** For the screen to load again when another sign-in begins under it. */
    val signIn: Flow<Int?> = signIns.changes

    // Changed under the sign-in lock only, like the state.
    private var visible = false

    /** Counts the reads: an answer never replaces a later one's, nor what a change has told since. */
    private var loads = 0

    /**
     * The answer to a code of the setup was lost: should two-factor turn out to be on, its codes were never shown. Until
     * they are shown or that is told; a read that says "off" does not end it, the lost request may still arrive.
     */
    private var confirmLost = false

    /** A code of the setup is out, and its answer may still bring the codes. */
    private var codesAwaited = false

    /** The screen is up; after a rotation it still is. */
    fun enter() = work { if (write { !visible.also { visible = true } }) load() }

    /** The app is in front again, from the authenticator for instance. */
    fun onReturned() = work { if (write { !current.value.loading && current.value.task == null }) load() }

    fun reload() = work { if (write { current.value.task == null }) load() }

    /** The user left the screen, and with it the setup. A request that is out goes on. */
    fun leave() {
        work {
            write {
                visible = false
                loads += 1
                tidy()
            }
        }
        // After it, or a refusal in between would open the dialog again.
        reauthentication.cancel()
    }

    /** What the next visit finds: codes not saved yet, what must still be told, and what is out. */
    private fun tidy() = current.update {
        val confirming = it.task == TwoFactorTask.CONFIRM
        TwoFactorState(
            step = it.step.takeIf { confirming }, key = it.key.takeIf { confirming }, codes = it.codes, task = it.task, missing = it.missing,
            setupRetryAt = it.setupRetryAt, manageRetryAt = it.manageRetryAt,
        )
    }

    /** Not over codes that are still shown, like [ask]: they are closed first. */
    fun openSetup() = change { if (it.status?.enabled == false && it.task == null && it.codes == null) it.copy(step = SetupStep.INTRO, failure = null, turnedOff = false) else it }

    /** One step back, and from the first one out. The key stays good, so a way back and forth asks for no other. */
    fun back() {
        val starting = state.value.task == TwoFactorTask.START
        change {
            when {
                it.task == TwoFactorTask.CONFIRM -> it
                it.step == SetupStep.VERIFY -> it.copy(step = SetupStep.CONNECT, failure = null)
                it.step == SetupStep.CONNECT -> it.copy(step = SetupStep.INTRO, failure = null)
                else -> it.copy(step = null, key = null, failure = null)
            }
        }
        if (starting) reauthentication.cancel()
    }

    /** From the first step to the key. */
    fun start() = work {
        val asks = begin(TwoFactorTask.START, { it.setupRetryAt }) { it.step == SetupStep.INTRO && it.key == null }
        if (!asks) return@work write { current.update { if (it.step == SetupStep.INTRO && it.key != null) it.copy(step = SetupStep.CONNECT, failure = null) else it } }
        val reply = reply { reauthentication.confirmed(this, { openAt(SetupStep.INTRO) }) { changeApi { authTwoFactorSetupStart() } } }
        finish {
            when {
                // Closed meanwhile. A wait holds for the next setup too.
                it.step != SetupStep.INTRO -> it.copy(setupRetryAt = (reply as? Reply.Failed)?.let(::retryAt) ?: it.setupRetryAt)
                reply is Reply.Ok -> reply.value?.let { key -> it.copy(step = SetupStep.CONNECT, key = SetupKey(key.secret, key.otpauthUrl)) } ?: it
                else -> it.refused(reply as Reply.Failed)
            }
        }
        if (reply is Reply.Failed && reply.code == ALREADY_ON) load()
    }

    /** The key is in the authenticator. */
    fun connected() = change { if (it.step == SetupStep.CONNECT) it.copy(step = SetupStep.VERIFY) else it }

    /** The first code of the authenticator turns two-factor on. */
    fun confirm(code: String) = work {
        if (!begin(TwoFactorTask.CONFIRM, { it.setupRetryAt }) { it.step == SetupStep.VERIFY }) return@work
        write { codesAwaited = true }
        val reply = reply {
            reauthentication.confirmed(this, { openAt(SetupStep.VERIFY) }) { changeApi { authTwoFactorSetupConfirm(AuthTwoFactorSetupConfirmRequest(code)) } }
        }
        write {
            codesAwaited = false
            if (reply is Reply.Failed && reply.unclear) confirmLost = true
        }
        if (reply is Reply.Ok) {
            finish { reply.value?.let { answer -> it.showing(answer.recoveryCodes, turnedOn = true) } ?: it.settled() }
            // The server has signed the others out.
            if (reply.value != null) devices.reload()
            return@work
        }
        reply as Reply.Failed
        if (reply.unclear) {
            val read = load()
            finish { if (it.step == null) it else it.refused(reply, read).settled() }
        } else {
            finish { it.refused(reply).settled() }
            if (reply.code == ALREADY_ON) load()
        }
    }

    /** The dialog may open for [step] only while the user is there. */
    private fun openAt(step: SetupStep) = visible && current.value.step == step

    /** What a read has said while the codes were awaited counts now that they did not come. */
    private fun TwoFactorState.settled() = if (status?.enabled == true) knowing(status) else this

    /** The user has saved the codes, or closes them without. */
    fun closeCodes() = change { it.copy(codes = null) }

    fun ask(question: TwoFactorQuestion) =
        change { if (it.status?.enabled == true && it.task == null && it.codes == null) it.copy(question = question, failure = null, turnedOff = false) else it }

    fun dismissQuestion() = change { if (it.task == null) it.copy(question = null, failure = null) else it }

    /** The answer yes to the open question. [code] is the authenticator's or a recovery code. */
    fun answer(question: TwoFactorQuestion, password: String, code: String) = work {
        val task = if (question == TwoFactorQuestion.TURN_OFF) TwoFactorTask.TURN_OFF else TwoFactorTask.NEW_CODES
        if (!begin(task, { it.manageRetryAt }) { it.question == question }) return@work
        val proof = AuthTwoFactorDisableRequest(code = code, password = password)
        when (question) {
            TwoFactorQuestion.TURN_OFF -> turnOff(reply { changeApi { authTwoFactorDisable(proof) } })
            TwoFactorQuestion.NEW_CODES -> showNewCodes(reply { changeApi { authTwoFactorRecoveryCodes(proof) }.recoveryCodes })
        }
    }

    private suspend fun SignedIn.turnOff(reply: Reply<Unit>) {
        // Off already is what was asked for.
        if (reply is Reply.Ok || (reply as Reply.Failed).code == NOT_ON) return finish { it.told(OFF).copy(turnedOff = it.question != null) }
        if (!reply.unclear) return finish { it.refused(reply) }
        val asked = write { current.value.question != null }
        val read = load()
        finish {
            when {
                read && it.status?.enabled == false -> it.copy(turnedOff = asked)
                it.question != null -> it.refused(reply, read)
                else -> it
            }
        }
    }

    private suspend fun SignedIn.showNewCodes(reply: Reply<List<String>>) {
        when {
            reply is Reply.Ok -> finish { it.showing(reply.value, turnedOn = false) }
            (reply as Reply.Failed).code == NOT_ON -> finish { it.told(OFF) }
            // No read can tell the old codes from new ones.
            reply.unclear -> {
                write { current.update { it.copy(question = null, missing = MissingCodes.MAYBE_REPLACED) } }
                load()
                finish { it }
            }
            else -> finish { it.refused(reply) }
        }
    }

    override suspend fun onSignOut() {
        visible = false
        loads += 1
        confirmLost = false
        codesAwaited = false
        current.value = TwoFactorState()
        reauthentication.reset()
    }

    /** Runs [block] for the sign-in of this moment. Its first step is taken at once, so taps keep their order. */
    private fun work(block: suspend SignedIn.() -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { signIns.boundOr(Unit) { block() } }
    }

    private fun change(to: (TwoFactorState) -> TwoFactorState) = work { write { current.update(to) } }

    /** Takes the turn for [task], one at a time and not before the wait of the last 429 is over. */
    private suspend fun SignedIn.begin(task: TwoFactorTask, waits: (TwoFactorState) -> Long?, asked: (TwoFactorState) -> Boolean): Boolean = write {
        val now = current.value
        if (now.task != null || !asked(now) || secondsUntil(waits(now), clock.elapsedRealtime()) > 0) return@write false
        current.value = now.copy(task = task, failure = null)
        true
    }

    private suspend fun SignedIn.finish(to: (TwoFactorState) -> TwoFactorState) = write {
        current.update { to(it).copy(task = null) }
        if (!visible) tidy()
    }

    private fun TwoFactorState.showing(codes: List<String>, turnedOn: Boolean): TwoFactorState {
        confirmLost = false
        return copy(codes = RecoveryCodes(codes, turnedOn), step = null, key = null, question = null, missing = null)
            .told(TwoFactorStatus(enabled = true, codesLeft = codes.size))
    }

    /** The answer to a change says it. A read asked before may still tell of the time before. */
    private fun TwoFactorState.told(status: TwoFactorStatus): TwoFactorState {
        loads += 1
        return copy(loading = false, loadFailure = null).knowing(status, answered = true)
    }

    /**
     * What the server says of the status. On, with an open setup or after a lost answer to one: the setup is over, and
     * its codes were never shown here. Not while the answer that has them may still come: [answered] is false for a read.
     */
    private fun TwoFactorState.knowing(status: TwoFactorStatus, answered: Boolean = false): TwoFactorState {
        if (!status.enabled) {
            // The setup may go on; a question about what is off may not.
            return copy(status = status, question = null, missing = null, failure = failure.takeIf { step != null && it != TwoFactorFailure.UNCONFIRMED })
        }
        val awaited = codesAwaited && !answered
        val over = codes == null && !awaited && (confirmLost || step != null)
        if (!over) return copy(status = status, failure = failure.takeIf { it != TwoFactorFailure.UNCONFIRMED })
        confirmLost = false
        return copy(status = status, step = null, key = null, failure = null, missing = missing ?: MissingCodes.TURNED_ON)
    }

    /** When a 429 lets the next request through; null for any other failure. */
    private fun retryAt(reply: Reply.Failed): Long? =
        if (reply.status == 429) clock.elapsedRealtime() + (reply.retryAfterMs ?: Reauthentication.DEFAULT_WAIT_MS) else null

    /** [read]: the status was read after it, and the request had not worked; null when that was not asked. */
    private fun TwoFactorState.refused(reply: Reply.Failed, read: Boolean? = null): TwoFactorState {
        val retryAt = retryAt(reply)
        val waiting = if (step != null) copy(setupRetryAt = retryAt ?: setupRetryAt) else copy(manageRetryAt = retryAt ?: manageRetryAt)
        fun because(failure: TwoFactorFailure) = waiting.copy(failure = failure)
        return when {
            read == false -> because(TwoFactorFailure.UNCONFIRMED)
            reply.status == null -> because(TwoFactorFailure.OFFLINE)
            reply.status == 429 -> because(TwoFactorFailure.RATE_LIMITED)
            else -> when (reply.code) {
                "auth.two_factor_invalid" -> because(TwoFactorFailure.WRONG_CODE)
                "auth.invalid_credentials" -> because(TwoFactorFailure.WRONG_PASSWORD)
                "auth.two_factor_password_required" -> because(TwoFactorFailure.PASSWORD_REQUIRED)
                "auth.two_factor_setup_expired", "auth.two_factor_setup_not_started" ->
                    because(TwoFactorFailure.SETUP_EXPIRED).copy(step = SetupStep.INTRO, key = null)
                "platform.two_factor_locked" -> because(TwoFactorFailure.LOCKED).copy(question = null)
                ALREADY_ON -> told(TwoFactorStatus(enabled = true, codesLeft = null))
                Reauthentication.REQUIRED -> because(TwoFactorFailure.NOT_CONFIRMED)
                else -> because(TwoFactorFailure.GENERAL)
            }
        }
    }

    /** True when this read's answer is what the state shows now. Nothing is read for a screen that was left: the next visit does. */
    private suspend fun SignedIn.load(): Boolean {
        val load = write {
            if (!visible) return@write null
            current.update { it.copy(loading = true) }
            ++loads
        } ?: return false
        val reply = reply { api { authTwoFactorStatus() } }
        return write {
            if (load != loads) return@write false
            current.update {
                val read = it.copy(loading = false)
                when (reply) {
                    is Reply.Ok -> read.copy(loadFailure = null).knowing(TwoFactorStatus(reply.value.enabled, reply.value.recoveryCodesRemaining))
                    is Reply.Failed -> {
                        val failure = when (reply.status) {
                            null -> TwoFactorFailure.OFFLINE
                            429 -> TwoFactorFailure.RATE_LIMITED
                            else -> TwoFactorFailure.GENERAL
                        }
                        if (reply.status == 403 || reply.status == 404) read.copy(status = null, question = null, loadFailure = failure) else read.copy(loadFailure = failure)
                    }
                }
            }
            reply is Reply.Ok
        }
    }

    private companion object {
        const val ALREADY_ON = "auth.two_factor_already_enabled"
        const val NOT_ON = "auth.two_factor_not_enabled"
        val OFF = TwoFactorStatus(enabled = false, codesLeft = 0)
    }
}

/** Eight characters without the dash that the server asks for. */
private val UNDASHED = Regex("[A-Za-z2-9]{8}")

/** What the server takes for the typed [text]: spaces dropped, a recovery code's dash put in; null for anything else. */
fun twoFactorCodeOf(text: String): String? {
    val code = text.filterNot(Char::isWhitespace)
    return (if (UNDASHED.matches(code)) "${code.take(4)}-${code.drop(4)}" else code).takeIf(AuthRepository::isTwoFactorCode)
}
