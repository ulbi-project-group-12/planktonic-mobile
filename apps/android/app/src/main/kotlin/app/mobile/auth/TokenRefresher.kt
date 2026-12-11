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
 * One refresh in flight (UL-511). Requests that got a 401 at the same time all call [refresh] with
 * the access token they sent; the first takes the lock and refreshes, the others wait, see that the
 * stored token already changed and reuse it instead of sending the (now rotated) refresh token again,
 * which would end the session.
 */
@Singleton
class TokenRefresher @Inject constructor(
    private val store: TokenStore,
    private val api: RefreshApi,
) {
    private val mutex = Mutex()

    /** A fresh access token to retry with, or null: signed out, or the server could not be reached. */
    suspend fun refresh(rejectedAccessToken: String): String? = mutex.withLock {
        val current = store.tokens.value ?: return null
        if (current.accessToken != rejectedAccessToken) return current.accessToken
        try {
            val answer = api.authRefresh(AuthLogoutRequest(refreshToken = current.refreshToken))
            // A native client always gets the rotated token in the body; without one the session
            // cannot continue, since the old token no longer works.
            val rotated = answer.refreshToken ?: run {
                store.save(null)
                return null
            }
            store.save(Tokens(answer.accessToken, rotated))
            answer.accessToken
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: HttpException) {
            // 401: expired, revoked or reused. 400: a token the server no longer accepts. Either way
            // the session is over; 5xx keeps it for the next attempt.
            if (rejected.code() == 401 || rejected.code() == 400) store.save(null)
            null
        } catch (_: Exception) {
            null
        }
    }
}
