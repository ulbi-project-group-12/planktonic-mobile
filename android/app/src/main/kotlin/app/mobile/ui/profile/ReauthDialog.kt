package app.mobile.ui.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.auth.ReauthFailure
import app.mobile.auth.ReauthLetter
import app.mobile.auth.ReauthMethod
import app.mobile.auth.ReauthState
import app.mobile.auth.Reauthentication
import app.mobile.ui.SecureDialog
import app.mobile.ui.auth.PasswordField
import app.mobile.ui.feed.rememberSecondsUntil

/** "Confirm it's you", over the screen whose request was refused: the password, or a code from a letter. */
@Composable
internal fun ReauthDialog(reauthentication: Reauthentication) {
    val open by reauthentication.state.collectAsStateWithLifecycle()
    val state = open ?: return
    // Here only, and gone with the dialog.
    var password by retain { mutableStateOf("") }
    var code by retain { mutableStateOf("") }
    val left = rememberSecondsUntil(state.retryAt)
    val byPassword = state.method == ReauthMethod.PASSWORD
    val typed = if (byPassword) password.isNotEmpty() else state.letter != null && code.length == CODE_LENGTH
    AlertDialog(
        onDismissRequest = reauthentication::cancel,
        properties = SecureDialog,
        title = { Text(stringResource(R.string.reauth_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state.method) {
                    ReauthMethod.PASSWORD -> {
                        Text(stringResource(R.string.reauth_password_body))
                        PasswordField(password, R.string.field_password, ImeAction.Done, ContentType.Password, isError = state.failure == ReauthFailure.WRONG) { password = it }
                    }
                    ReauthMethod.EMAIL_CODE -> EmailCode(state, code, { code = it }, reauthentication::sendCode)
                    null -> if (state.loading) {
                        val loading = stringResource(R.string.security_waiting)
                        CircularProgressIndicator(Modifier.semantics { contentDescription = loading })
                    }
                }
                if (left > 0 || state.failure == ReauthFailure.TOO_MANY_ATTEMPTS) RateLimitText(state.retryAt, left) else state.failure?.let { ErrorText(reauthFailureText(it), it) }
            }
        },
        confirmButton = {
            if (state.method == null) {
                TextButton(onClick = reauthentication::reload, enabled = !state.loading) { Text(stringResource(R.string.action_retry)) }
            } else {
                WaitTextButton(R.string.security_confirm, state.busy, enabled = !state.busy && left == 0 && typed) {
                    if (byPassword) reauthentication.confirmPassword(password) else reauthentication.confirmCode(code)
                }
            }
        },
        dismissButton = { TextButton(onClick = reauthentication::cancel) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun EmailCode(state: ReauthState, code: String, onCode: (String) -> Unit, onSend: () -> Unit) {
    val wait = rememberSecondsUntil(state.resendAt)
    Text(
        stringResource(
            when (state.letter) {
                null -> R.string.reauth_email_body
                ReauthLetter.SENT -> R.string.reauth_sent_body
                ReauthLetter.MAYBE_SENT -> R.string.reauth_maybe_sent_body
            },
        ),
    )
    if (state.letter != null) {
        OutlinedTextField(
            value = code,
            onValueChange = { text -> onCode(text.filter { it in '0'..'9' }.take(CODE_LENGTH)) },
            label = { Text(stringResource(R.string.reauth_code)) },
            supportingText = { Text(stringResource(R.string.reauth_code_hint)) },
            singleLine = true,
            isError = state.failure == ReauthFailure.WRONG,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.SmsOtpCode },
        )
    }
    TextButton(onClick = onSend, enabled = !state.busy && wait == 0) {
        val text = stringResource(if (state.letter == null) R.string.reauth_send else R.string.reauth_resend)
        Text(
            when {
                wait > 60 -> stringResource(R.string.reauth_resend_minutes, text, (wait + 59) / 60)
                wait > 0 -> stringResource(R.string.reauth_resend_seconds, text, wait)
                else -> text
            },
        )
    }
}

@Composable
private fun reauthFailureText(failure: ReauthFailure): String = stringResource(
    when (failure) {
        ReauthFailure.WRONG -> R.string.reauth_error_wrong
        ReauthFailure.OTHER_METHOD -> R.string.reauth_error_method
        ReauthFailure.TOO_MANY_ATTEMPTS -> R.string.error_rate_limited
        ReauthFailure.TOO_MANY_LETTERS -> R.string.reauth_error_letters
        ReauthFailure.MAIL_UNAVAILABLE -> R.string.reauth_error_mail
        ReauthFailure.OFFLINE -> R.string.error_offline
        ReauthFailure.GENERAL -> R.string.error_unavailable
    },
)

private const val CODE_LENGTH = 6
