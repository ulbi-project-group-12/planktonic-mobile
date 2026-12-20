package app.mobile.ui.auth

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.AppLinks
import app.mobile.auth.AuthResult
import app.mobile.auth.PasswordResetRepository
import app.mobile.auth.ResetLink
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Maximum password length (PASSWORD_MAX_LENGTH in packages/contracts/src/auth/register.ts). */
const val PASSWORD_MAX_LENGTH = 128

enum class NewPasswordProblem { TOO_SHORT, TOO_LONG, MISMATCH }

/**
 * What the contract's NewPasswordSchema refuses: it counts the minimum in code points, the maximum in
 * UTF-16 units, and compares the two passwords by unit.
 */
fun newPasswordProblem(password: String, confirmation: String): NewPasswordProblem? = when {
    password.codePointCount(0, password.length) < PASSWORD_MIN_LENGTH -> NewPasswordProblem.TOO_SHORT
    password.length > PASSWORD_MAX_LENGTH -> NewPasswordProblem.TOO_LONG
    password != confirmation -> NewPasswordProblem.MISMATCH
    else -> null
}

/** What the screen of a reset link shows. */
sealed interface ResetStep {
    data object NewPassword : ResetStep

    /** Malformed, unknown, used, expired or replaced by a newer letter: the server does not say which. */
    data object InvalidLink : ResetStep

    /** Asking for another letter, from [InvalidLink]. */
    data object Request : ResetStep

    /**
     * The password is changed and every session of the link's account is over. [stillSignedInAs] is the
     * account of this app's session once the server has answered that it stands: another one then.
     */
    data class Done(val stillSignedInAs: String? = null) : ResetStep
}

/** The open reset link: [number] tells a newer link from the last one at the same [step]. */
data class OpenReset(val number: Int, val step: ResetStep)

/** The address a reset letter was asked for, and the minutes its link works. */
data class ResetRequested(val email: String, val minutes: Int)

/**
 * "Forgot password?" and the screen of the letter's link (UL-813). The link's token and the passwords
 * are in memory only, never in saved state: they survive a rotation, and after the process dies the
 * person opens the link again.
 */
@HiltViewModel
class PasswordResetViewModel @Inject constructor(
    private val appLinks: AppLinks,
    private val repository: PasswordResetRepository,
) : ViewModel() {
    private val openState = MutableStateFlow<OpenReset?>(null)

    /** null while no reset link is open. */
    val open: StateFlow<OpenReset?> = openState.asStateFlow()

    private val formState = MutableStateFlow(FormState())

    /** The new password's submission. */
    val form: StateFlow<FormState> = formState.asStateFlow()

    var password by mutableStateOf("")
    var confirmation by mutableStateOf("")

    private val requestState = MutableStateFlow(FormState())

    /** The request for a letter. */
    val request: StateFlow<FormState> = requestState.asStateFlow()

    private val requestedState = MutableStateFlow<ResetRequested?>(null)

    /** Set once a request was accepted, whether or not the address has an account. */
    val requested: StateFlow<ResetRequested?> = requestedState.asStateFlow()

    private var requestJob: Job? = null
    private var link: ResetLink? = null
    private var number = 0

    init {
        viewModelScope.launch { appLinks.resetLink.collect(::show) }
    }

    /** A newer link replaces all of the last one's screen; null closes it. */
    private fun show(opened: ResetLink?) {
        // A spent one is left when the activity was finished on its result: there is nothing to open.
        val next = opened?.takeIf { it.malformed || it.token != null }
        link = next
        number += 1
        formState.value = FormState()
        clearRequest()
        go(next?.let { if (it.malformed) ResetStep.InvalidLink else ResetStep.NewPassword })
    }

    private fun go(step: ResetStep?) {
        password = ""
        confirmation = ""
        openState.value = step?.let { OpenReset(number, it) }
    }

    fun submit() {
        val asked = link ?: return
        val token = asked.token ?: return
        if (formState.value.busy || newPasswordProblem(password, confirmation) != null) return
        formState.value = FormState(busy = true)
        asked.busy.value = true
        val signIn = repository.signIn
        viewModelScope.launch {
            val result = repository.confirm(token, password, confirmation)
            // Another link took the screen, or it was closed: this answer is not about what it shows.
            if (link !== asked) {
                // The password is changed all the same, and this app's session may have ended with it.
                if (result == AuthResult.Success) repository.standingAccount()
                return@launch
            }
            when (result) {
                AuthResult.Success -> {
                    finish(asked, ResetStep.Done())
                    // Asked after the result is shown, and never a sign-out of our own: the link does not
                    // say whose it is, and this app may be signed in to another account.
                    val account = repository.standingAccount()
                    // A sign-in begun since may be to the link's own account, with the new password.
                    if (link === asked && account != null && repository.signIn == signIn) go(ResetStep.Done(account))
                }
                AuthResult.LinkExpired -> finish(asked, ResetStep.InvalidLink)
                else -> formState.value = FormState(result = result)
            }
        }.invokeOnCompletion { asked.busy.value = false }
    }

    private fun finish(link: ResetLink, step: ResetStep) {
        link.forgetToken()
        formState.value = FormState()
        go(step)
    }

    fun requestNewLink() {
        if (openState.value?.step == ResetStep.InvalidLink) go(ResetStep.Request)
    }

    fun close() {
        link?.let(appLinks::closeReset)
    }

    fun requestLetter(email: String) {
        if (requestState.value.busy) return
        requestState.value = FormState(busy = true)
        requestJob = viewModelScope.launch {
            val result = repository.request(email) { requestedState.value = ResetRequested(email.trim(), it) }
            requestState.value = FormState(result = result.takeUnless { it == AuthResult.Success })
        }
    }

    /** Leaving the request, or an edit that answers its error: nothing of it comes back. */
    fun clearRequest() {
        requestJob?.cancel()
        requestState.value = FormState()
        requestedState.value = null
    }
}
