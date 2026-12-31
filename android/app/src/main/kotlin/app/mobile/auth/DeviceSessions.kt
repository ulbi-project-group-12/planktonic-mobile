package app.mobile.auth

import app.mobile.api.apis.SessionsApi
import app.mobile.di.ApplicationScope
import app.mobile.di.SingleShot
import app.mobile.tasks.neverLeft
import java.io.IOException
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import retrofit2.HttpException

/** One signed-in device of the account (packages/contracts/src/auth/sessions.ts); the api tells no place. */
data class DeviceSession(
    val id: UUID,
    val browser: String?,
    val os: String?,
    val signedInAt: Instant,
    val lastActiveAt: Instant,
    val isCurrent: Boolean,
)

/** What the screen asks about, and then ends. */
sealed interface SessionsToEnd {
    data class One(val session: DeviceSession) : SessionsToEnd

    /** Every session but this device's. */
    data object Others : SessionsToEnd
}

/** Why the list could not be read or a session not be ended, in the terms the screen explains. */
enum class DevicesFailure {
    RATE_LIMITED,
    OFFLINE,

    /** The request may have worked, and the list could not be read to find out. */
    UNCONFIRMED,
    GENERAL,
}

data class DeviceSessionsState(
    /** In the server's order, always with this device's; null until read. */
    val sessions: List<DeviceSession>? = null,
    val loading: Boolean = false,
    /** The user pulled the list and waits for it. */
    val refreshing: Boolean = false,
    val loadFailure: DevicesFailure? = null,
    val question: SessionsToEnd? = null,
    /** Out now, up to the end of the read that follows it. */
    val ending: SessionsToEnd? = null,
    val endFailure: DevicesFailure? = null,
    /** What was ended last, for the screen to say. */
    val ended: SessionsToEnd? = null,
)

/**
 * The account's active sessions and ending them (UL-715), as the web's Devices page. Nothing is optimistic:
 * a session goes from the list when the server said that it is over, and after every answer, or none, the
 * list is read again.
 *
 * Everything runs in [SignIns.bound] and changes the state in `write`, so an answer for one account never
 * shows for the next: an account change, or a session the server ended, empties the state ([onSignOut]).
 */
@Singleton
class DeviceSessions @Inject constructor(
    private val api: SessionApi<SessionsApi>,
    /** A repeat by OkHttp itself could end a session that has signed in since. */
    @param:SingleShot private val endApi: SessionApi<SessionsApi>,
    private val signIns: SignIns,
    @param:ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    private val current = MutableStateFlow(DeviceSessionsState())
    val state: StateFlow<DeviceSessionsState> = current.asStateFlow()

    /** For the screen to load again when another sign-in begins under it. */
    val signIn: Flow<Int?> = signIns.changes

    // Changed under the sign-in lock only, like the state.
    private var visible = false

    /** Counts the visits to the screen: what became of an end is no news in the next one. */
    private var visit = 0

    /** Counts the reads: an answer never replaces a later one's, nor what an end has changed since. */
    private var loads = 0

    /** The screen is up; after a rotation it still is. */
    fun enter() = work {
        val entered = write { !visible.also { visible = true } }
        if (entered) load()
    }

    /** The app is in front again: another device may have changed the list meanwhile. */
    fun onReturned() = work { if (write { !current.value.loading && current.value.ending == null }) load() }

    /** The user left the screen. The next visit reads the list anew and never shows this one's. */
    fun leave() = work {
        write {
            visible = false
            visit += 1
            loads += 1
            current.value = DeviceSessionsState(ending = current.value.ending)
        }
    }

    /** While an end is out, its own read of the list is the answer. */
    fun reload() = work {
        val reads = write {
            current.update { it.copy(refreshing = it.sessions != null) }
            current.value.ending == null
        }
        if (reads) load()
    }

    /** This device's session ends through the sign-out only. */
    fun ask(question: SessionsToEnd) = work {
        if (question is SessionsToEnd.One && question.session.isCurrent) return@work
        write { if (current.value.ending == null) current.update { it.copy(question = question, endFailure = null) } }
    }

    fun dismissQuestion() = work { write { current.update { it.copy(question = null) } } }

    /** The answer yes to [question], once. */
    fun confirm(question: SessionsToEnd) = work {
        var startedIn = 0
        val asked = write {
            if (current.value.question != question || current.value.ending != null) return@write null
            startedIn = visit
            current.update { it.copy(question = null, ending = question, endFailure = null, ended = null) }
            when (question) {
                is SessionsToEnd.One -> setOf(question.session.id)
                SessionsToEnd.Others -> current.value.sessions.orEmpty().filterNot { it.isCurrent }.map { it.id }.toSet()
            }
        } ?: return@work
        val answer = request {
            when (question) {
                is SessionsToEnd.One -> unlessGone { endApi { authRevokeSession(question.session.id) } }
                SessionsToEnd.Others -> endApi { authRevokeOtherSessions() }
            }
        }
        write {
            // A read asked before this answer may still carry what has just ended.
            loads += 1
            if (answer is Answer.Ok) current.update { it.copy(sessions = it.sessions?.filterNot { session -> session.id in asked }) }
        }
        val read = load()
        write {
            val failure = (answer as? Answer.Failed)?.let {
                // All others: also none that came meanwhile, or "ended" would stand over a list that shows one.
                val left = current.value.sessions.orEmpty().any { session ->
                    if (question == SessionsToEnd.Others) !session.isCurrent else session.id in asked
                }
                when {
                    read && !left -> null
                    !read && it.unclear -> DevicesFailure.UNCONFIRMED
                    else -> it.reason
                }
            }
            val here = visit == startedIn
            current.update { it.copy(ending = null, endFailure = failure.takeIf { here }, ended = question.takeIf { here && failure == null }) }
        }
    }

    override suspend fun onSignOut() {
        visible = false
        visit += 1
        loads += 1
        current.value = DeviceSessionsState()
    }

    /** Runs [block] for the sign-in of this moment. Its first step is taken at once, so taps keep their order. */
    private fun work(block: suspend SignedIn.() -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { signIns.boundOr(Unit) { block() } }
    }

    /** True when this read's answer is what the state shows now. */
    private suspend fun SignedIn.load(): Boolean {
        val load = write {
            if (!visible) return@write null
            current.update { it.copy(loading = true) }
            ++loads
        } ?: return false
        val answer = request { sessions() }
        return write {
            if (load != loads) return@write false
            current.update {
                val read = it.copy(loading = false, refreshing = false)
                when (answer) {
                    is Answer.Ok -> read.copy(
                        sessions = answer.value,
                        loadFailure = null,
                        // The list tells it now.
                        endFailure = it.endFailure.takeIf { failure -> failure != DevicesFailure.UNCONFIRMED },
                    )
                    is Answer.Failed ->
                        if (answer.refused) read.copy(sessions = null, question = null, loadFailure = answer.reason) else read.copy(loadFailure = answer.reason)
                }
            }
            answer is Answer.Ok
        }
    }

    /**
     * An answer that does not name this device's session is no list: the screen could not tell which one
     * must not be ended.
     */
    private suspend fun SignedIn.sessions(): List<DeviceSession> {
        val rows = api { authListSessions() }.map {
            DeviceSession(it.id, it.browser, it.os, it.signedInAt.toInstant(), it.lastActiveAt.toInstant(), it.isCurrent)
        }
        if (rows.none { it.isCurrent }) throw SerializationException("The list has no current session")
        return rows
    }

    /** `auth.session_not_found`: already over, as asked. Any other 404 is a failure. */
    private suspend fun unlessGone(call: suspend () -> Unit) {
        try {
            call()
        } catch (error: HttpException) {
            if (error.code() != 404 || GitHubSignIn.errorCode(error.response()?.errorBody()?.string()) != "auth.session_not_found") throw error
        }
    }

    private sealed interface Answer<out T> {
        data class Ok<T>(val value: T) : Answer<T>

        /** [unclear]: the server may have done it. [refused]: 403 or 404. */
        data class Failed(val reason: DevicesFailure, val unclear: Boolean = false, val refused: Boolean = false) : Answer<Nothing>
    }

    private suspend fun <T> request(call: suspend () -> T): Answer<T> = try {
        Answer.Ok(readAnswer(call))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (ended: SignInChangedException) {
        throw ended
    } catch (error: HttpException) {
        when (val status = error.code()) {
            429 -> Answer.Failed(DevicesFailure.RATE_LIMITED)
            else -> Answer.Failed(DevicesFailure.GENERAL, unclear = status >= 500, refused = status == 403 || status == 404)
        }
    } catch (error: IOException) {
        Answer.Failed(DevicesFailure.OFFLINE, unclear = !error.neverLeft())
    } catch (_: SerializationException) {
        // Not the api's answer: a Wi-Fi sign-in page, for instance.
        Answer.Failed(DevicesFailure.GENERAL, unclear = true)
    }
}
