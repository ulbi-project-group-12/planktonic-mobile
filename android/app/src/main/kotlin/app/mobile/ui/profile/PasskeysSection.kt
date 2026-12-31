package app.mobile.ui.profile

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.auth.AuthResult
import app.mobile.auth.PasskeyFlags
import app.mobile.auth.PasskeySettings
import app.mobile.auth.PasskeysFailure
import app.mobile.auth.PasskeysState
import app.mobile.auth.SavedPasskey
import app.mobile.auth.twoFactorCodeOf
import app.mobile.ui.SecureDialog
import app.mobile.ui.SecureWindow
import app.mobile.ui.auth.AuthViewModel
import app.mobile.ui.auth.FormState
import app.mobile.ui.auth.Notice
import app.mobile.ui.auth.PasskeyPromptHost
import app.mobile.ui.auth.PasswordField
import app.mobile.ui.auth.ResultText
import app.mobile.ui.feed.rememberSecondsUntil
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject

/** Hands the screen the process's [PasskeySettings], which outlives it. */
@HiltViewModel
class PasskeysViewModel @Inject constructor(val passkeys: PasskeySettings) : ViewModel()

/** The most passkeys an account may hold (`PASSKEY_LIMIT` of the api). */
internal const val PASSKEY_LIMIT = 20

/** The account's passkeys on the Security screen (UL-719): the list, removing one and adding one. */
@Composable
internal fun PasskeysSection(passkeys: PasskeySettings, authViewModel: AuthViewModel, twoFactorOn: Boolean?) {
    val state by passkeys.state.collectAsStateWithLifecycle()
    val signIn by passkeys.signIn.collectAsStateWithLifecycle(null)
    val activity = LocalActivity.current
    LaunchedEffect(signIn) { passkeys.enter() }
    LifecycleStartEffect(passkeys) {
        passkeys.onReturned()
        onStopOrDispose {}
    }
    DisposableEffect(passkeys) {
        // An activity that goes without finishing is not left: rotated, for instance.
        onDispose {
            val comesBack = activity is LifecycleOwner && activity.lifecycle.currentState == Lifecycle.State.DESTROYED && !activity.isFinishing
            if (!comesBack) {
                passkeys.leave()
                authViewModel.leaveAddPasskey()
            }
        }
    }
    // Turning two-factor on or off changes what is asked for.
    var askedWith by remember { mutableStateOf(twoFactorOn) }
    LaunchedEffect(twoFactorOn) {
        if (askedWith == twoFactorOn) return@LaunchedEffect
        askedWith = twoFactorOn
        passkeys.reload()
    }
    val heading = remember { FocusRequester() }
    FocusAfter(state.gone, heading)
    Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            stringResource(R.string.passkeys_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.focusRequester(heading).focusable().semantics { heading() },
        )
        Body(R.string.passkey_body)
        val list = state.passkeys
        if (list != null) {
            if (list.isEmpty()) Body(R.string.passkeys_empty)
            list.forEach { passkey ->
                key(passkey.id) {
                    PasskeyCard(passkey, busy = state.removing == passkey.id, enabled = state.removing == null && state.proof != null) {
                        passkeys.ask(passkey)
                    }
                }
            }
        } else if (state.loadFailure == null) {
            val loading = stringResource(R.string.passkeys_loading)
            CircularProgressIndicator(
                Modifier.fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).semantics {
                    contentDescription = loading
                    liveRegion = LiveRegionMode.Polite
                },
            )
        }
        state.loadFailure?.let {
            ErrorText(stringResource(R.string.passkeys_load_failed) + " " + failureText(it), it)
            OutlinedButton(onClick = passkeys::reload, enabled = !state.loading && state.removing == null, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.action_retry))
            }
        }
        state.unconfirmed?.let {
            ErrorText(stringResource(R.string.passkeys_unconfirmed, it.name), it)
            OutlinedButton(onClick = passkeys::reload, enabled = !state.loading && state.removing == null, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.security_check))
            }
        }
        state.gone?.let {
            Text(
                stringResource(if (it.removed) R.string.passkeys_removed else R.string.passkeys_gone, it.name),
                Modifier.shownWith(it),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        // Not before the list has its place: the button would move under a finger.
        if (list != null || state.loadFailure != null) AddPasskey(authViewModel, state, full = list != null && list.size >= PASSKEY_LIMIT)
    }
    state.question?.let { RemoveDialog(it, state, passkeys) }
}

@Composable
private fun PasskeyCard(passkey: SavedPasskey, busy: Boolean, enabled: Boolean, onRemove: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // One TalkBack stop.
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(passkey.name, style = MaterialTheme.typography.titleMedium)
                listOfNotNull(
                    passkey.createdAt?.let { stringResource(R.string.passkeys_created, date(it)) },
                    if (passkey.neverUsed) stringResource(R.string.passkeys_never_used) else passkey.lastUsedAt?.let { stringResource(R.string.passkeys_last_used, date(it)) },
                    if (passkey.synced) stringResource(R.string.passkeys_synced) else null,
                ).forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            EndButton(
                stringResource(R.string.passkeys_remove),
                stringResource(R.string.passkeys_remove_label, passkey.name),
                busy,
                enabled,
                ending = stringResource(R.string.security_waiting),
                onClick = onRemove,
            )
        }
    }
}

/** The day in the device's zone and language. */
@Composable
private fun date(at: Instant): String =
    DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(LocalConfiguration.current.locales[0]).format(at.atZone(ZoneId.systemDefault()))

/**
 * Adding a passkey (UL-533): the fields of the proof the account is asked for, both while that is not known. A password
 * or code lives here only, and goes with the screen and with the passkey it has added.
 */
@Composable
private fun AddPasskey(authViewModel: AuthViewModel, state: PasskeysState, full: Boolean) {
    val form by authViewModel.addPasskeyForm.collectAsStateWithLifecycle()
    val notice by authViewModel.notice.collectAsStateWithLifecycle()
    val added = notice == Notice.PASSKEY_ADDED
    PasskeyPromptHost(authViewModel, creating = true)
    var open by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(added) { if (added) open = false }
    if (full) {
        OutlinedButton(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.passkey_add)) }
        Body(R.string.passkeys_limit)
        // The attempt that reached the limit may have lost its answer: that is still to be said.
        AddResult(form, state.addRetryAt, rememberSecondsUntil(state.addRetryAt))
    } else if (open) {
        val options by authViewModel.addOptions.collectAsStateWithLifecycle()
        AddCard(form, state.proof, state.addRetryAt, added, options, authViewModel::addPasskey)
    } else {
        WaitButton(R.string.passkey_add, form.busy, enabled = !form.busy) { open = true }
        // Also of an attempt whose fields went with an earlier visit.
        AddResult(form, state.addRetryAt, rememberSecondsUntil(state.addRetryAt))
    }
    if (added) {
        Box(Modifier.shownWith(Notice.PASSKEY_ADDED)) { NoticeText(stringResource(R.string.passkey_added)) }
    }
}

@Composable
private fun AddCard(form: FormState, proof: PasskeyFlags?, retryAt: Long?, added: Boolean, options: Int, onAdd: (String, String) -> Unit) {
    // Not saved with the instance state: a password stays in memory only.
    var password by remember(added) { mutableStateOf("") }
    // A code is good for one request.
    var code by remember(added, options) { mutableStateOf("") }
    val needsPassword = proof?.password != false
    val needsCode = proof?.code != false
    val left = rememberSecondsUntil(retryAt)
    val ready = proof == null || ((!needsPassword || password.isNotEmpty()) && (!needsCode || code.isNotBlank()))
    // A recovery code is typed in the open.
    if (needsCode) SecureWindow()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (needsPassword) PasswordField(password, R.string.field_password, if (needsCode) ImeAction.Next else ImeAction.Done, ContentType.Password) { password = it }
            if (needsCode) CodeField(code, isError = false) { code = it }
            when {
                proof == null -> Text(stringResource(R.string.passkey_reauth_hint), style = MaterialTheme.typography.bodySmall)
                !needsPassword && !needsCode -> Text(stringResource(R.string.passkeys_recent), style = MaterialTheme.typography.bodySmall)
            }
            AddResult(form, retryAt, left)
            WaitButton(R.string.passkey_add, form.busy, enabled = !form.busy && left == 0 && ready, main = true) {
                onAdd(if (needsPassword) password else "", if (needsCode) twoFactorCodeOf(code) ?: code else "")
            }
        }
    }
}

/** What became of adding. A 429 is waited out also after the screen was left. */
@Composable
private fun AddResult(form: FormState, retryAt: Long?, left: Int) {
    if (left > 0 || form.result is AuthResult.RateLimited) RateLimitText(retryAt, left) else Box(Modifier.shownWith(form.result)) { ResultText(form.result, 0) }
}

/** Six digits, or a recovery code with letters (XXXX-XXXX). */
@Composable
private fun CodeField(code: String, isError: Boolean, onCode: (String) -> Unit) {
    OutlinedTextField(
        value = code,
        onValueChange = onCode,
        label = { Text(stringResource(R.string.passkey_code_label)) },
        singleLine = true,
        isError = isError,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.SmsOtpCode },
    )
}

/** "Remove this passkey?" with the proof the server names. What is typed lives here only and goes with the dialog. */
@Composable
private fun RemoveDialog(passkey: SavedPasskey, state: PasskeysState, passkeys: PasskeySettings) {
    var password by remember(passkey.id) { mutableStateOf("") }
    var code by remember(passkey.id) { mutableStateOf("") }
    val proof = state.proof ?: return
    val busy = state.removing != null
    val left = rememberSecondsUntil(state.removeRetryAt)
    val ready = (!proof.password || password.isNotEmpty()) && (!proof.code || twoFactorCodeOf(code) != null)
    AlertDialog(
        onDismissRequest = passkeys::dismissQuestion,
        properties = SecureDialog,
        title = { Text(stringResource(R.string.passkeys_remove_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.passkeys_remove_body, passkey.name))
                if (proof.password) {
                    PasswordField(
                        password,
                        R.string.field_password,
                        if (proof.code) ImeAction.Next else ImeAction.Done,
                        ContentType.Password,
                        isError = state.failure == PasskeysFailure.WRONG_PASSWORD,
                    ) { password = it }
                }
                if (proof.code) CodeField(code, isError = state.failure == PasskeysFailure.WRONG_CODE) { code = it }
                if (!proof.password && !proof.code) Text(stringResource(R.string.passkeys_recent))
                if (left > 0 || state.failure == PasskeysFailure.RATE_LIMITED) {
                    RateLimitText(state.removeRetryAt, left)
                } else {
                    state.failure?.let { ErrorText(failureText(it), it) }
                }
            }
        },
        confirmButton = {
            WaitTextButton(R.string.passkeys_remove, busy, enabled = !busy && left == 0 && ready) { passkeys.remove(passkey, password, code) }
        },
        dismissButton = { TextButton(onClick = passkeys::dismissQuestion, enabled = !busy) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun failureText(failure: PasskeysFailure): String = stringResource(
    when (failure) {
        PasskeysFailure.WRONG_PASSWORD -> R.string.security_error_password
        PasskeysFailure.WRONG_CODE -> R.string.error_two_factor_invalid
        PasskeysFailure.SIGN_IN_AGAIN -> R.string.passkeys_error_sign_in_again
        PasskeysFailure.RATE_LIMITED -> R.string.error_rate_limited
        PasskeysFailure.OFFLINE -> R.string.error_offline
        PasskeysFailure.GENERAL -> R.string.error_unavailable
    },
)
