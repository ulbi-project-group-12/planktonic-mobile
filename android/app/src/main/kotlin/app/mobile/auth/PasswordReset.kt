package app.mobile.auth

import app.mobile.api.apis.MeApi
import app.mobile.api.apis.PasswordResetApi
import app.mobile.api.models.AuthConfirmPasswordResetRequest
import app.mobile.api.models.AuthRequestPasswordResetRequest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/** Password reset by the letter's link (UL-813). Nobody is signed in by it, and no session is needed for it. */
@Singleton
class PasswordResetRepository @Inject constructor(
    private val api: PasswordResetApi,
    private val meApi: SessionApi<MeApi>,
    private val signIns: SignIns,
) {
    /**
     * Asks for the letter. The server answers the same for any well-formed address, so success says only
     * that the request was accepted; [onAccepted] gets the minutes a link works.
     */
    suspend fun request(email: String, onAccepted: (minutes: Int) -> Unit): AuthResult = AuthRepository.call {
        onAccepted(api.authRequestPasswordReset(AuthRequestPasswordResetRequest(email.trim())).expiresInMinutes)
        AuthResult.Success
    }

    /**
     * Spends the link's [token]: the server ends every session of its account and starts none.
     * [AuthResult.LinkExpired] for a link that is unknown, used, expired or replaced by a newer letter.
     */
    suspend fun confirm(token: String, password: String, confirmation: String): AuthResult = AuthRepository.call {
        api.authConfirmPasswordReset(AuthConfirmPasswordResetRequest(confirmPassword = confirmation, password = password, token = token))
        // Here, not on the reset's screen: a newer link may have taken that by now.
        signIns.endUnfinished()
        AuthResult.Success
    }

    /** The app's own sign-in of this moment; null when signed out. */
    val signIn: Int? get() = signIns.current

    /**
     * Asks the server about this app's own session: its account's address while it stands. Null says
     * nothing by itself (signed out, offline); a session the server has ended is signed out by its
     * rejected refresh ([TokenRefresher]), as at any other request.
     */
    suspend fun standingAccount(): String? = signIns.boundOr(null) {
        try {
            meApi { authMe() }.email
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}
