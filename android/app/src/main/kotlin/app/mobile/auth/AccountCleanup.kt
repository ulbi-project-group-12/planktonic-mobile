package app.mobile.auth

import app.mobile.data.local.CurrentUserDao
import app.mobile.di.ApplicationScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What belongs to an account follows its session (UL-876). A session the server ended (a rejected
 * refresh) takes the account's data along at once, also at a launch while signed out, for a process that
 * ended in between. After a sign-out of the person there is nothing left to do. Once somebody is signed in
 * and known, the hooks hear who it is.
 */
@Singleton
class AccountCleanup @Inject constructor(
    private val signIns: SignIns,
    private val users: CurrentUserDao,
    private val hooks: Set<@JvmSuppressWildcards SignOutHook>,
    @ApplicationScope private val scope: CoroutineScope,
) {
    fun start() {
        scope.launch { signIns.change { each { it.onStart() } } }
        scope.launch {
            signIns.changes.collect { signIn ->
                // In turn with a sign-in: once a new session is stored, what is cached is its own.
                if (signIn == null) signIns.change { if (signIns.current == null) endSession() }
            }
        }
        scope.launch {
            combine(signIns.changes, signIns.user, users.observe().map { it?.id }) { signIn, user, cached -> signIn to user.takeIf { it == cached } }
                .distinctUntilChanged()
                .onEach { (signIn, userId) -> if (signIn != null && userId != null) signIns.boundOr(Unit, signIn) { announce() } }
                // Room failed.
                .retry {
                    delay(RETRY_PAUSE_MS)
                    true
                }
                .collect {}
        }
    }

    private suspend fun endSession() {
        each { it.onSignOut() }
        try {
            users.clear()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // As in [each].
        }
    }

    private suspend fun SignedIn.announce() = write {
        // Read again: the one that was seen may be the last account's.
        val userId = signIns.user.value ?: return@write
        each { it.onSignedIn(userId) }
    }

    /** One that fails stops no other, and has its next chance at the next start or sign-in. */
    private suspend fun each(call: suspend (SignOutHook) -> Unit) {
        for (hook in hooks) {
            try {
                call(hook)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
    }

    private companion object {
        const val RETRY_PAUSE_MS = 60_000L
    }
}
