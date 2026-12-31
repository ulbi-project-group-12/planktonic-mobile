package app.mobile.ui.profile

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.auth.MissingCodes
import app.mobile.auth.SetupStep
import app.mobile.auth.TwoFactorFailure
import app.mobile.auth.TwoFactorQuestion
import app.mobile.auth.TwoFactorSettings
import app.mobile.auth.TwoFactorState
import app.mobile.auth.TwoFactorTask
import app.mobile.auth.twoFactorCodeOf
import app.mobile.ui.SecureDialog
import app.mobile.ui.SecureWindow
import app.mobile.ui.auth.PasswordField
import app.mobile.ui.feed.rememberSecondsUntil
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** Hands the screen the process's [TwoFactorSettings], which outlives it. */
@HiltViewModel
class SecurityViewModel @Inject constructor(val twoFactor: TwoFactorSettings) : ViewModel()

/**
 * The Security screen, as the web's: two-factor authentication (UL-717), its status and then the setup or the codes in
 * its place, and under the status [passkeys] (UL-719), which is told whether two-factor is on.
 */
@Composable
internal fun SecurityScreen(twoFactor: TwoFactorSettings, onBack: () -> Unit, passkeys: @Composable (twoFactorOn: Boolean?) -> Unit = {}) {
    val state by twoFactor.state.collectAsStateWithLifecycle()
    val signIn by twoFactor.signIn.collectAsStateWithLifecycle(null)
    val activity = LocalActivity.current
    LaunchedEffect(signIn) { twoFactor.enter() }
    LifecycleStartEffect(twoFactor) {
        twoFactor.onReturned()
        onStopOrDispose {}
    }
    DisposableEffect(twoFactor) {
        // An activity that goes without finishing is not left: rotated, for instance.
        onDispose {
            val comesBack = activity is LifecycleOwner && activity.lifecycle.currentState == Lifecycle.State.DESTROYED && !activity.isFinishing
            if (!comesBack) twoFactor.leave()
        }
    }
    val heading = remember { FocusRequester() }
    FocusOnPage(if (state.codes != null) "codes" else state.step?.name ?: "status", heading)
    val codes = state.codes
    val step = state.step
    if (codes != null || step == SetupStep.CONNECT) SecureWindow()
    when {
        codes != null -> RecoveryCodesPage(codes, heading, onClose = twoFactor::closeCodes)
        step != null -> SetupPage(step, state, twoFactor, heading)
        else -> StatusPage(state, twoFactor, heading, onBack, passkeys)
    }
    state.question?.let { QuestionDialog(it, state, twoFactor) }
    ReauthDialog(twoFactor.reauthentication)
}

/** The button that had the focus went with its page: the heading of the new one takes it, for TalkBack and a keyboard. */
@Composable
private fun FocusOnPage(page: String, heading: FocusRequester) {
    val context = LocalContext.current
    val input = LocalInputModeManager.current
    // A rotation moves nothing.
    var seen by rememberSaveable { mutableStateOf(page) }
    LaunchedEffect(page) {
        if (seen == page) return@LaunchedEffect
        seen = page
        val talkBack = (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)?.isTouchExplorationEnabled == true
        if (talkBack || input.inputMode == InputMode.Keyboard) heading.requestFocus()
    }
}

/** A page of the screen under its bar; [heading] is what it is about. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SecurityPage(@StringRes title: Int, heading: FocusRequester, onBack: () -> Unit, snackbar: SnackbarHostState? = null, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        TopAppBar(
            title = { BarTitle(R.string.security_title) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                }
            },
        )
        Box(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp).padding(bottom = BelowContent),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(
                        stringResource(title),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.focusRequester(heading).focusable().semantics { heading() },
                    )
                    content()
                }
            }
            snackbar?.let { SnackbarHost(it, Modifier.align(Alignment.BottomCenter)) }
        }
    }
}

@Composable
private fun StatusPage(
    state: TwoFactorState,
    twoFactor: TwoFactorSettings,
    heading: FocusRequester,
    onBack: () -> Unit,
    passkeys: @Composable (twoFactorOn: Boolean?) -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    News(snackbar, if (state.turnedOff) R.string.security_turned_off else null)
    SecurityPage(R.string.security_two_factor, heading, onBack, snackbar) {
        val status = state.status
        if (status != null) {
            Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(if (status.enabled) R.string.security_on else R.string.security_off), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Body(if (status.enabled) R.string.security_on_body else R.string.security_off_body)
                status.codesLeft?.takeIf { status.enabled }?.let { Text(stringResource(R.string.security_codes_left, it), style = MaterialTheme.typography.bodyMedium) }
            }
        } else if (state.loadFailure == null) {
            val loading = stringResource(R.string.security_loading)
            CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).semantics { contentDescription = loading })
        }
        state.missing?.let { missing ->
            OutlinedCard(Modifier.fillMaxWidth().shownWith(missing)) {
                Text(
                    stringResource(if (missing == MissingCodes.TURNED_ON) R.string.security_codes_missing else R.string.security_codes_maybe_replaced),
                    Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        // Of a question that is closed by now.
        if (state.question == null) state.failure?.let { ErrorText(failureText(it), it) }
        if (status?.enabled == true) {
            WaitButton(R.string.security_new_codes, state.task == TwoFactorTask.NEW_CODES, enabled = state.task == null) { twoFactor.ask(TwoFactorQuestion.NEW_CODES) }
            WaitButton(R.string.security_turn_off, state.task == TwoFactorTask.TURN_OFF, enabled = state.task == null, danger = true) { twoFactor.ask(TwoFactorQuestion.TURN_OFF) }
        } else if (status != null) {
            WaitButton(R.string.security_turn_on, state.task != null, enabled = state.task == null, main = true, onClick = twoFactor::openSetup)
        }
        state.loadFailure?.let {
            ErrorText(stringResource(R.string.security_load_failed) + " " + failureText(it), it)
            OutlinedButton(onClick = twoFactor::reload, enabled = !state.loading && state.task == null, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.action_retry))
            }
        }
        // Once the status has its place, or what is under it would move under a finger.
        if (status != null || state.loadFailure != null) passkeys(status?.enabled)
    }
}

/** Password and code for turning it off and for new codes. Both live here only, and go with the dialog. */
@Composable
private fun QuestionDialog(question: TwoFactorQuestion, state: TwoFactorState, twoFactor: TwoFactorSettings) {
    var password by retain(question) { mutableStateOf("") }
    var typed by retain(question) { mutableStateOf("") }
    val turnsOff = question == TwoFactorQuestion.TURN_OFF
    val busy = state.task != null
    val left = rememberSecondsUntil(state.manageRetryAt)
    val code = twoFactorCodeOf(typed)
    AlertDialog(
        onDismissRequest = twoFactor::dismissQuestion,
        properties = SecureDialog,
        title = { Text(stringResource(if (turnsOff) R.string.security_turn_off_title else R.string.security_new_codes_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (turnsOff) R.string.security_turn_off_body else R.string.security_new_codes_body))
                PasswordField(password, R.string.field_password, ImeAction.Next, ContentType.Password, isError = state.failure == TwoFactorFailure.WRONG_PASSWORD) { password = it }
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    label = { Text(stringResource(R.string.two_factor_code_field)) },
                    supportingText = { Text(stringResource(R.string.security_code_hint)) },
                    singleLine = true,
                    isError = state.failure == TwoFactorFailure.WRONG_CODE,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.SmsOtpCode },
                )
                FailureOrWait(state.failure, state.manageRetryAt, left)
            }
        },
        confirmButton = {
            WaitTextButton(if (turnsOff) R.string.security_turn_off else R.string.security_create, busy, enabled = !busy && left == 0 && password.isNotEmpty() && code != null) {
                code?.let { twoFactor.answer(question, password, it) }
            }
        },
        dismissButton = { TextButton(onClick = twoFactor::dismissQuestion, enabled = !busy) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
internal fun Body(@StringRes text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Said to TalkBack when [cause] brings it. */
@Composable
internal fun ErrorText(text: String, cause: Any) {
    Text(text, Modifier.shownWith(cause), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

/** [left] seconds of a 429's wait, also of one from an earlier visit; else what went wrong. */
@Composable
internal fun FailureOrWait(failure: TwoFactorFailure?, retryAt: Long?, left: Int) {
    if (left > 0 || failure == TwoFactorFailure.RATE_LIMITED) RateLimitText(retryAt, left) else failure?.let { ErrorText(failureText(it), it) }
}

@Composable
internal fun RateLimitText(retryAt: Long?, left: Int) {
    // Read out once, not at every second.
    val first = remember(retryAt) { left }
    val spoken = waitText(if (left == 0) 0 else first)
    Text(
        waitText(left),
        Modifier.shownWith(retryAt).clearAndSetSemantics { contentDescription = spoken },
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
}

/** The limits last from a minute to a day. */
@Composable
private fun waitText(seconds: Int): String = when {
    seconds <= 0 -> stringResource(R.string.error_can_retry)
    seconds <= 60 -> stringResource(R.string.error_rate_limited_seconds, seconds)
    seconds <= 5_400 -> stringResource(R.string.error_rate_limited_minutes, (seconds + 59) / 60)
    else -> stringResource(R.string.security_error_rate_hours, (seconds + 3_599) / 3_600)
}

@Composable
private fun failureText(failure: TwoFactorFailure): String = stringResource(
    when (failure) {
        TwoFactorFailure.WRONG_CODE -> R.string.error_two_factor_invalid
        TwoFactorFailure.WRONG_PASSWORD -> R.string.security_error_password
        TwoFactorFailure.PASSWORD_REQUIRED -> R.string.security_error_no_password
        TwoFactorFailure.SETUP_EXPIRED -> R.string.security_error_expired
        TwoFactorFailure.LOCKED -> R.string.security_error_locked
        TwoFactorFailure.NOT_CONFIRMED -> R.string.security_error_not_confirmed
        TwoFactorFailure.RATE_LIMITED -> R.string.error_rate_limited
        TwoFactorFailure.OFFLINE -> R.string.error_offline
        TwoFactorFailure.UNCONFIRMED -> R.string.security_error_unconfirmed
        TwoFactorFailure.GENERAL -> R.string.error_unavailable
    },
)

/** Keeps its size and its place while the request runs, and with them TalkBack's focus. */
@Composable
internal fun WaitButton(@StringRes text: Int, busy: Boolean, enabled: Boolean, main: Boolean = false, danger: Boolean = false, onClick: () -> Unit) {
    val waiting = stringResource(R.string.security_waiting)
    val modifier = Modifier.fillMaxWidth().semantics { if (busy) stateDescription = waiting }
    if (main) {
        Button(onClick, modifier, enabled) { Waiting(text, busy) }
    } else {
        val colors = if (danger) ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.outlinedButtonColors()
        OutlinedButton(onClick, modifier, enabled, colors = colors) { Waiting(text, busy) }
    }
}

@Composable
internal fun WaitTextButton(@StringRes text: Int, busy: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val waiting = stringResource(R.string.security_waiting)
    TextButton(onClick, Modifier.semantics { if (busy) stateDescription = waiting }, enabled) { Waiting(text, busy) }
}

@Composable
private fun Waiting(@StringRes text: Int, busy: Boolean) {
    Box(contentAlignment = Alignment.Center) {
        Text(stringResource(text), Modifier.alpha(if (busy) 0f else 1f), textAlign = TextAlign.Center)
        if (busy) CircularProgressIndicator(Modifier.size(16.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
    }
}
