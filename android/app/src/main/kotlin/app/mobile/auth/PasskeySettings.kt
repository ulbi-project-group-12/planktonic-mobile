package app.mobile.auth

import app.mobile.data.Clock
import app.mobile.di.ApplicationScope
import app.mobile.di.SingleShot
import app.mobile.files.secondsUntil
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One passkey of the account. A date the app cannot read is null, and [neverUsed] is only the server's own "never". */
data class SavedPasskey(
    val id: String,
    val name: String,
    val createdAt: Instant?,
    val lastUsedAt: Instant?,
    val neverUsed: Boolean,
    val synced: Boolean,
)

enum class PasskeysFailure {
    WRONG_PASSWORD,
    WRONG_CODE,

    /** An account with neither a password nor two-factor, signed in too long ago. */
    SIGN_IN_AGAIN,
    RATE_LIMITED,
    OFFLINE,
    GENERAL,
}

/** A passkey that was to be removed and is gone. [removed]: the server's answer said so, not only a later list. */
data class GonePasskey(val name: String, val removed: Boolean)

data class PasskeysState(
    /** In the server's order; null until read. */
    val passkeys: List<SavedPasskey>? = null,
    /** What adding and removing ask for, as the last read said; null until read. */
    val proof: PasskeyFlags? = null,
    val loading: Boolean = false,
    val loadFailure: PasskeysFailure? = null,
    /** The removal the user is asked about. */
    val question: SavedPasskey? = null,
    /** Out now, up to the end of the read that follows it. */
    val removing: String? = null,
    /** Of the open question. */
    val failure: PasskeysFailure? = null,
    /** The answer to a removal was lost, and the list does not tell that it worked. */
    val unconfirmed: SavedPasskey? = null,
    val gone: GonePasskey? = null,
    /** No removal, or no new passkey, before this moment of [Clock.elapsedRealtime]. */
    val removeRetryAt: Long? = null,
    val addRetryAt: Long? = null,
)

/**
 * The account's passkeys (UL-719), as the web's Security page lists them: reading them and removing one. Adding one is
 * [PasskeyRepository]'s, which tells here when the list is to be read again and how long a 429 makes it wait.
 *
 * As in [DeviceSessions], everything runs in [SignIns.bound] and changes the state in `write`. The removal is sent
 * once. Its proof is in the request itself, so it has a dialog of its own and not [Reauthentication]'s.
 */
@Singleton
class PasskeySettings @Inject constructor(
    private val api: SessionApi<PasskeyApi>,
    @param:SingleShot private val removeApi: SessionApi<PasskeyApi>,
    private val signIns: SignIns,
    private val clock: Clock,
    @param:ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    private val current = MutableStateFlow(PasskeysState())
    val state: StateFlow<PasskeysState> = current.asStateFlow()

    /** For the screen to load again when another sign-in begins under it. */
    val signIn: Flow<Int?> = signIns.changes

    // Changed under the sign-in lock only, like the state.
    private var visible = false

    /** Counts the visits to the screen: what became of a removal is no news in the next one. */
    private var visit = 0

    /** Counts the reads: an answer never replaces a later one's, nor what a removal has changed since. */
    private var loads = 0

    /** The number of the read that gave the list held now. */
    private var listed = 0

    /** The screen is up; after a rotation it still is. */
    fun enter() = work { if (write { !visible.also { visible = true } }) load() }

    /** The app is in front again: another device may have changed the list meanwhile. */
    fun onReturned() = work { if (write { !current.value.loading && current.value.removing == null }) load() }

    /** While a removal is out, its own read of the list is the answer. */
    fun reload() = work { if (write { current.value.removing == null }) load() }

    /** The user left the screen. A request that is out goes on, and the waits hold. */
    fun leave() = work {
        write {
            visible = false
            visit += 1
            loads += 1
            current.update { PasskeysState(removing = it.removing, removeRetryAt = it.removeRetryAt, addRetryAt = it.addRetryAt) }
        }
    }

    fun ask(passkey: SavedPasskey) = work {
        write { current.update { if (it.removing == null && it.passkeys != null) it.copy(question = passkey, failure = null) else it } }
    }

    fun dismissQuestion() = work { write { current.update { if (it.removing == null) it.copy(question = null, failure = null) else it } } }

    /**
     * The answer yes to the open question, once. [password] and [code] are sent only if the account is asked for them,
     * and are kept nowhere.
     */
    fun remove(passkey: SavedPasskey, password: String, code: String) = work {
        var startedIn = 0
        var sentAfter = 0
        val body = write {
            val now = current.value
            val proof = now.proof ?: return@write null
            if (now.question != passkey || now.removing != null || secondsUntil(now.removeRetryAt, clock.elapsedRealtime()) > 0) return@write null
            val typed = if (proof.code) twoFactorCodeOf(code) ?: return@write null else null
            if (proof.password && password.isEmpty()) return@write null
            startedIn = visit
            sentAfter = loads
            current.value = now.copy(removing = passkey.id, failure = null, unconfirmed = null, gone = null)
            buildJsonObject {
                if (proof.password) put("password", password)
                if (typed != null) put("code", typed)
            }
        } ?: return@work
        val reply = reply { removeApi { delete(passkey.id, body) } }
        val refused = reply as? Reply.Failed
        // Already gone is what was asked for.
        val done = refused == null || (refused.status == 404 && refused.code == NOT_FOUND)
        write {
            if (refused?.status == 429) {
                val until = clock.elapsedRealtime() + (refused.retryAfterMs ?: Reauthentication.DEFAULT_WAIT_MS)
                current.update {
                    it.copy(
                        removeRetryAt = later(it.removeRetryAt, until),
                        // Adding counts its attempts in the same budget.
                        addRetryAt = if (refused.code == SHARED_LIMIT) later(it.addRetryAt, until) else it.addRetryAt,
                    )
                }
            }
            // A read asked before this answer may still carry what has just been removed.
            if (done || refused!!.unclear) loads += 1
            current.update {
                when {
                    done -> {
                        val left = it.copy(passkeys = it.passkeys?.filterNot { key -> key.id == passkey.id })
                        if (visit == startedIn) left.copy(question = null, gone = GonePasskey(passkey.name, removed = true)) else left
                    }
                    visit != startedIn -> it
                    refused!!.unclear -> it.copy(question = null)
                    else -> it.copy(failure = failureOf(refused))
                }
            }
        }
        // Also after a refused proof: what is asked for may have changed.
        if (done || refused!!.unclear || refused.status == 403) load()
        write {
            current.update {
                val unclear = !done && refused!!.unclear && visit == startedIn
                // By the list held now, whichever read gave it; one asked before the removal tells nothing.
                val there = listed <= sentAfter || it.passkeys?.any { key -> key.id == passkey.id } != false
                it.copy(
                    removing = null,
                    unconfirmed = if (unclear && there) passkey else it.unconfirmed,
                    gone = if (unclear && !there) GonePasskey(passkey.name, removed = false) else it.gone,
                )
            }
        }
    }

    /** A passkey was being added: whatever came of it, the list and what is asked for may be others now. */
    fun addEnded() = work { load() }

    /** A 429 on the way to a new passkey, waited out also after the screen was left. [shared]: it holds removals too. */
    internal suspend fun addRefused(work: SignedIn, waitMs: Long, shared: Boolean) = work.write {
        val until = clock.elapsedRealtime() + waitMs
        current.update { it.copy(addRetryAt = later(it.addRetryAt, until), removeRetryAt = if (shared) later(it.removeRetryAt, until) else it.removeRetryAt) }
    }

    override suspend fun onSignOut() {
        visible = false
        visit += 1
        loads += 1
        current.value = PasskeysState()
    }

    /** Runs [block] for the sign-in of this moment. Its first step is taken at once, so taps keep their order. */
    private fun work(block: suspend SignedIn.() -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { signIns.boundOr(Unit) { block() } }
    }

    /** Only the answer of the read asked last is taken. */
    private suspend fun SignedIn.load() {
        val load = write {
            if (!visible) return@write null
            current.update { it.copy(loading = true) }
            ++loads
        } ?: return
        val reply = reply { api { list() } }
        write {
            if (load != loads) return@write
            if (reply is Reply.Ok) listed = load
            current.update {
                val read = it.copy(loading = false)
                when (reply) {
                    is Reply.Ok -> {
                        val passkeys = reply.value.passkeys.map(::saved)
                        val lost = it.unconfirmed
                        read.copy(
                            passkeys = passkeys,
                            proof = reply.value.reauthentication,
                            loadFailure = null,
                            // The list tells it now.
                            unconfirmed = null,
                            gone = if (lost != null && passkeys.none { key -> key.id == lost.id }) GonePasskey(lost.name, removed = false) else it.gone,
                        )
                    }
                    is Reply.Failed ->
                        if (reply.status == 403 || reply.status == 404) {
                            read.copy(passkeys = null, proof = null, question = null, loadFailure = failureOf(reply))
                        } else {
                            read.copy(loadFailure = failureOf(reply))
                        }
                }
            }
        }
    }

    private fun saved(row: PasskeyRow) =
        SavedPasskey(row.id, row.name, instant(row.createdAt), instant(row.lastUsedAt), neverUsed = row.lastUsedAt == null, synced = row.backedUp)

    private fun instant(text: String?): Instant? = try {
        text?.let { OffsetDateTime.parse(it).toInstant() }
    } catch (_: DateTimeException) {
        null
    }

    /** A late answer never shortens a wait that a newer one has named. */
    private fun later(kept: Long?, named: Long) = maxOf(kept ?: named, named)

    private fun failureOf(failed: Reply.Failed): PasskeysFailure = when {
        failed.status == null -> PasskeysFailure.OFFLINE
        failed.status == 429 -> PasskeysFailure.RATE_LIMITED
        else -> when (failed.code) {
            "auth.invalid_credentials" -> PasskeysFailure.WRONG_PASSWORD
            "auth.two_factor_invalid" -> PasskeysFailure.WRONG_CODE
            RECENT_SIGN_IN -> PasskeysFailure.SIGN_IN_AGAIN
            else -> PasskeysFailure.GENERAL
        }
    }

    companion object {
        internal const val RECENT_SIGN_IN = "auth.recent_sign_in_required"

        /** The attempts of adding and removing are counted together. */
        internal const val SHARED_LIMIT = "auth.too_many_two_factor_attempts"
        private const val NOT_FOUND = "auth.passkey_not_found"
    }
}
