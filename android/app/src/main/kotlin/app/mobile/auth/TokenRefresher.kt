package app.mobile.auth

import app.mobile.api.apis.RefreshApi
import app.mobile.api.models.AuthLogoutRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One refresh in flight per sign-in (UL-511, UL-775). Requests that got a 401 at the same time all
 * call [refresh] with the session that signed them; the first takes the lock and refreshes, the
 * others wait, see that the stored token already changed and reuse it instead of sending the (now
 * rotated) refresh token again, which would end the session. They share a failure too: the server may
 * have rotated the token although its answer was lost, and forgives only one repeat. A late answer of
 * an earlier sign-in neither gets the new session's token nor changes what is stored.
 */
@Singleton
class TokenRefresher @Inject constructor(
    private val store: TokenStore,
    private val api: RefreshApi,
) {
    private class Turn(val signIn: Int) {
        val mutex = Mutex()

        /** Refreshes that failed so far; changed under [mutex]. */
        @Volatile
        var failures = 0
    }

    private var turn: Turn? = null

    /**
     * A fresh access token to retry what [used] signed, or null: signed out, signed in again, or the
     * server could not be reached.
     */
    suspend fun refresh(used: StoredSession): String? {
        val turn = turnOf(used.signIn) ?: return null
        val failuresBefore = turn.failures
        return turn.mutex.withLock {
            val current = store.session.value?.takeIf { it.signIn == used.signIn }?.tokens ?: return null
            if (current.accessToken != used.tokens.accessToken) return current.accessToken
            // The refresh this call waited for failed: that is its answer too.
            if (turn.failures != failuresBefore) return null
            try {
                val answer = api.authRefresh(AuthLogoutRequest(refreshToken = current.refreshToken))
                // A native client always gets the rotated token in the body; without one the session
                // cannot continue, since the old token no longer works.
                val rotated = answer.refreshToken?.let { Tokens(answer.accessToken, it) }
                if (store.rotate(current.refreshToken, rotated)) rotated?.accessToken else null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: HttpException) {
                // 401: expired, revoked or reused. 400: a token the server no longer accepts. Either
                // way that session is over; 5xx keeps it for the next attempt.
                if (rejected.code() == 401 || rejected.code() == 400) store.rotate(current.refreshToken, null)
                turn.failures++
                null
            } catch (_: Exception) {
                turn.failures++
                null
            }
        }
    }

    /** A turn per sign-in, so a slow refresh of the last one never holds up the new one; null for a past one. */
    @Synchronized
    private fun turnOf(signIn: Int): Turn? {
        val latest = turn
        if (latest != null && latest.signIn > signIn) return null
        if (latest?.signIn == signIn) return latest
        return Turn(signIn).also { turn = it }
    }
}
