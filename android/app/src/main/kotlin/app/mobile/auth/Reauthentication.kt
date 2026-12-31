package app.mobile.auth

import app.mobile.api.apis.ReauthApi
import app.mobile.api.models.AuthReauthRequest
import app.mobile.data.Clock
import app.mobile.di.ApplicationScope
import app.mobile.di.SingleShot
import app.mobile.files.secondsUntil
import app.mobile.json.Nullable
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.HttpException

/** How the account proves its owner (packages/contracts/src/auth/reauth.ts). */
enum class ReauthMethod { PASSWORD, EMAIL_CODE }

/** What is known of the letter with the code. */
enum class ReauthLetter {
    SENT,

    /** The answer was lost, or one was sent a moment ago. */
    MAYBE_SENT,
}

enum class ReauthFailure {
    /** The password or the code. */
    WRONG,

    /** The account proves itself the other way by now; its field is up. */
    OTHER_METHOD,
    TOO_MANY_ATTEMPTS,
    TOO_MANY_LETTERS,
    MAIL_UNAVAILABLE,
    OFFLINE,
    GENERAL,
}

/** The open "Confirm it's you". What the user types is the dialog's own and never here. */
data class ReauthState(
    /** Null until read. */
    val method: ReauthMethod? = null,
    val loading: Boolean = true,
    val letter: ReauthLetter? = null,
    /** A proof or the wish for a letter is out. */
    val busy: Boolean = false,
    val failure: ReauthFailure? = null,
    /** No proof, or no wish for a letter, before this moment of [Clock.elapsedRealtime]. */
    val retryAt: Long? = null,
    val resendAt: Long? = null,
)

/**
 * "Confirm it's you" (UL-484, UL-717), for any request the api may refuse with `auth.reauth_required`: [confirmed]
 * asks the user and repeats the request once. The screen of that request shows [state] with `ReauthDialog`.
 *
 * Each owner has one of its own, and passes on its sign-out ([reset]) and the end of its screen ([cancel]).
 */
class Reauthentication @Inject constructor(
    private val api: SessionApi<ReauthApi>,
    /** A repeat by OkHttp itself would spend the code from the letter, an attempt or a second letter. */
    @param:SingleShot private val proofApi: SessionApi<ReauthApi>,
    private val signIns: SignIns,
    private val clock: Clock,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    private val current = MutableStateFlow<ReauthState?>(null)

    /** Null while nothing is asked. */
    val state: StateFlow<ReauthState?> = current.asStateFlow()

    // Changed under the sign-in lock only, like the state.
    private var asked: CompletableDeferred<Boolean>? = null

    /** For the next time it is asked: the waits, and a letter whose code is still good. */
    private var kept = ReauthState()
    private var letterGoodUntil = 0L

    /** Counts the letters that may have been sent: a proof puts away only the one it was sent for. */
    private var letters = 0

    /**
     * [action], and once more after the user confirmed. Null when they did not. A second refusal is thrown like any
     * other: it is never asked twice for one action. [wanted] is read under the sign-in lock before the question: false
     * when the user has left the action meanwhile, and null comes back unasked.
     */
    suspend fun <T : Any> confirmed(work: SignedIn, wanted: () -> Boolean = { true }, action: suspend () -> T): T? {
        try {
            return action()
        } catch (error: HttpException) {
            if (!needsReauth(error)) throw error
        }
        return if (work.ask(wanted)) action() else null
    }

    private suspend fun SignedIn.ask(wanted: () -> Boolean): Boolean {
        val answer = CompletableDeferred<Boolean>()
        val asks = write {
            if (!wanted()) return@write false
            asked?.complete(false)
            asked = answer
            current.value = kept.copy(letter = goodLetter())
            true
        }
        if (!asks) return false
        work { readMethod(answer) }
        try {
            return answer.await()
        } finally {
            // Only when the caller was cancelled.
            if (!answer.isCompleted) withContext(NonCancellable) { signIns.change { if (asked === answer) close() } }
        }
    }

    /** Reads the method again after a failure. */
    fun reload() = work {
        readMethod(write { asked?.takeIf { current.value?.loading == false }?.also { change { it.copy(loading = true, failure = null) } } } ?: return@work)
    }

    fun confirmPassword(password: String) = prove(AuthReauthRequest(password = Nullable(password)))

    fun confirmCode(code: String) = prove(AuthReauthRequest(code = Nullable(code.trim())))

    fun sendCode() = work {
        val answer = begin { it.resendAt } ?: return@work
        val reply = reply { proofApi { authReauthSendCode() } }
        write {
            if (reply is Reply.Ok) noteLetter(ReauthLetter.SENT, reply.value.resendAfterSeconds * 1_000L)
            if (reply is Reply.Failed) {
                if (reply.status == 429) noteLetter(kept.letter ?: ReauthLetter.MAYBE_SENT, reply.retryAfterMs ?: DEFAULT_WAIT_MS)
                if (reply.unclear && reply.code != MAIL_UNAVAILABLE) noteLetter(ReauthLetter.MAYBE_SENT, null)
            }
            if (reply is Reply.Ok || (reply as Reply.Failed).unclear && reply.code != MAIL_UNAVAILABLE) letters += 1
            // The letter and the wait are the account's: a dialog opened since shows them too. The rest is this one's.
            change { it.copy(letter = goodLetter(), resendAt = kept.resendAt) }
            if (asked === answer) change { it.copy(busy = false, failure = (reply as? Reply.Failed)?.let(::failureOf)) }
        }
        if (reply is Reply.Failed && reply.code == OTHER_METHOD) readMethod(answer)
    }

    /** The user closed the dialog, or left the screen it belongs to. */
    fun cancel() = work { write { close() }?.complete(false) }

    /** For the owner's [SignOutHook.onSignOut]. */
    fun reset() {
        kept = ReauthState()
        close()?.complete(false)
    }

    private fun close(): CompletableDeferred<Boolean>? = asked.also {
        asked = null
        current.value = null
    }

    private fun work(block: suspend SignedIn.() -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { signIns.boundOr(Unit) { block() } }
    }

    private fun change(to: (ReauthState) -> ReauthState) = current.update { it?.let(to) }

    /** Takes the turn, or null while another request is out or the time [waits] names has not come. */
    private suspend fun SignedIn.begin(waits: (ReauthState) -> Long?): CompletableDeferred<Boolean>? = write {
        val state = current.value ?: return@write null
        if (state.busy || state.method == null || secondsUntil(waits(state), clock.elapsedRealtime()) > 0) return@write null
        change { it.copy(busy = true, failure = null) }
        asked
    }

    private fun prove(proof: AuthReauthRequest) = work {
        val answer = begin { it.retryAt } ?: return@work
        val sentFor = write { letters }
        val reply = reply { proofApi { authReauth(proof) } }
        // A code works once: after a lost answer the server is asked whether it has worked.
        val confirmed = reply is Reply.Ok || ((reply as Reply.Failed).unclear && reply { api { authReauthStatus() } }.let { it is Reply.Ok && it.value.expiresAt != null })
        val closed = write {
            if (confirmed && letters == sentFor) kept = kept.copy(letter = null)
            if (reply is Reply.Failed && reply.status == 429) kept = kept.copy(retryAt = later(kept.retryAt, clock.elapsedRealtime() + (reply.retryAfterMs ?: DEFAULT_WAIT_MS)))
            // As in [sendCode].
            change { it.copy(letter = goodLetter(), retryAt = kept.retryAt) }
            if (asked !== answer) return@write null
            if (confirmed) return@write close()
            change { it.copy(busy = false, failure = failureOf(reply as Reply.Failed)) }
            null
        }
        closed?.complete(true)
        if (reply is Reply.Failed && reply.code == OTHER_METHOD) readMethod(answer)
    }

    private suspend fun SignedIn.readMethod(answer: CompletableDeferred<Boolean>) {
        val reply = reply { api { authReauthStatus() } }
        val method = (reply as? Reply.Ok)?.let {
            when (it.value.method) {
                "password" -> ReauthMethod.PASSWORD
                "email_code" -> ReauthMethod.EMAIL_CODE
                else -> null
            }
        }
        write {
            if (asked !== answer) return@write
            change {
                it.copy(
                    method = method,
                    loading = false,
                    failure = if (method == null) (reply as? Reply.Failed)?.let(::failureOf) ?: ReauthFailure.GENERAL else it.failure,
                )
            }
        }
    }

    private fun goodLetter() = kept.letter.takeIf { clock.elapsedRealtime() < letterGoodUntil }

    private fun noteLetter(letter: ReauthLetter, waitMs: Long?) {
        val now = clock.elapsedRealtime()
        kept = kept.copy(letter = letter, resendAt = waitMs?.let { later(kept.resendAt, now + it) } ?: kept.resendAt)
        letterGoodUntil = now + CODE_TTL_MS
    }

    /** A late answer never shortens a wait that a newer one has named. */
    private fun later(kept: Long?, named: Long) = maxOf(kept ?: named, named)

    private fun failureOf(failed: Reply.Failed): ReauthFailure = when {
        failed.status == null -> ReauthFailure.OFFLINE
        failed.code == "auth.reauth_invalid" -> ReauthFailure.WRONG
        // A code of another shape is refused before it is looked at.
        failed.status == 400 -> ReauthFailure.WRONG
        failed.code == OTHER_METHOD -> ReauthFailure.OTHER_METHOD
        failed.code == MAIL_UNAVAILABLE -> ReauthFailure.MAIL_UNAVAILABLE
        failed.code == "auth.too_many_reauth_codes" -> ReauthFailure.TOO_MANY_LETTERS
        failed.status == 429 -> ReauthFailure.TOO_MANY_ATTEMPTS
        else -> ReauthFailure.GENERAL
    }

    companion object {
        const val REQUIRED = "auth.reauth_required"
        private const val OTHER_METHOD = "auth.reauth_method_unavailable"
        private const val MAIL_UNAVAILABLE = "auth.reauth_code_unavailable"

        /** `REAUTH_CODE_TTL_MINUTES`. */
        private const val CODE_TTL_MS = 10 * 60_000L

        /** For a 429 that names no wait. */
        internal const val DEFAULT_WAIT_MS = 60_000L

        /** By a copy of the body: whoever gets the error next can still read it. */
        private fun needsReauth(error: HttpException): Boolean =
            error.code() == 403 && GitHubSignIn.errorCode(error.response()?.errorBody()?.source()?.peek()?.readUtf8()) == REQUIRED
    }
}
