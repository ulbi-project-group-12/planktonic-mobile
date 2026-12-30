package app.mobile.ui.auth

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.auth.AppLinks
import app.mobile.auth.AuthResult

/**
 * "Forgot password?" (UL-813): asks for the letter with the reset link. The answer is the same for every
 * address, so the screen never says that it has an account or that a letter was sent.
 */
@Composable
fun ForgotPasswordScreen(viewModel: PasswordResetViewModel, @StringRes back: Int, onBack: () -> Unit) {
    val form by viewModel.request.collectAsStateWithLifecycle()
    val requested by viewModel.requested.collectAsStateWithLifecycle()
    var email by rememberSaveable { mutableStateOf("") }
    val leave = {
        viewModel.clearRequest()
        onBack()
    }
    BackHandler(onBack = leave)
    FormColumn {
        val sent = requested
        ResetTitle(if (sent == null) R.string.reset_request_title else R.string.reset_requested_title)
        if (sent == null) {
            Note(stringResource(R.string.reset_request_hint))
            EmailField(email) {
                email = it
                if (!form.busy) viewModel.clearRequest()
            }
            ResetResult(form.result)
            Button(
                onClick = { viewModel.requestLetter(email) },
                enabled = !form.busy && email.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.reset_request_action)) }
        } else {
            Note(stringResource(R.string.reset_requested_body, sent.email, sent.minutes))
            Note(stringResource(R.string.reset_requested_hint))
        }
        TextButton(onClick = leave, modifier = Modifier.fillMaxWidth()) { Text(stringResource(back)) }
    }
}

/**
 * The screen of a reset link (UL-813): the new password, then its result, or a link that does not work.
 * It opens signed in too and says what that means, since the link does not tell whose account it is.
 */
@Composable
fun PasswordResetScreen(reset: OpenReset, viewModel: PasswordResetViewModel, signedIn: Boolean) {
    val leave = if (signedIn) R.string.reset_close else R.string.reset_back_to_sign_in
    if (reset.step == ResetStep.Request) {
        ForgotPasswordScreen(viewModel, back = leave, onBack = viewModel::close)
        return
    }
    val form by viewModel.form.collectAsStateWithLifecycle()
    // A password on its way keeps the screen: its answer says whether it was changed.
    BackHandler { if (!form.busy) viewModel.close() }
    FormColumn {
        when (val step = reset.step) {
            ResetStep.NewPassword -> {
                ResetTitle(R.string.reset_title, reset.number)
                NewPasswordForm(viewModel, form, signedIn)
            }
            ResetStep.InvalidLink -> {
                ResetTitle(R.string.reset_invalid_title, reset.number)
                Note(stringResource(R.string.reset_invalid_body))
                Button(onClick = viewModel::requestNewLink, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.reset_invalid_action))
                }
                TextButton(onClick = viewModel::close, modifier = Modifier.fillMaxWidth()) { Text(stringResource(leave)) }
            }
            ResetStep.Request -> Unit
            is ResetStep.Done -> {
                ResetTitle(R.string.reset_done_title, reset.number)
                Note(stringResource(if (signedIn) R.string.reset_done_signed_in else R.string.reset_done_body))
                if (signedIn && step.stillSignedInAs != null) Note(stringResource(R.string.reset_done_other_account, step.stillSignedInAs))
                Button(onClick = viewModel::close, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (signedIn) R.string.reset_close else R.string.sign_in_action))
                }
            }
        }
    }
}

@Composable
private fun NewPasswordForm(viewModel: PasswordResetViewModel, form: FormState, signedIn: Boolean) {
    val problem = newPasswordProblem(viewModel.password, viewModel.confirmation)
    val tooShort = problem == NewPasswordProblem.TOO_SHORT && viewModel.password.isNotEmpty()
    val tooLong = problem == NewPasswordProblem.TOO_LONG
    val mismatch = problem == NewPasswordProblem.MISMATCH && viewModel.confirmation.isNotEmpty()
    Note(stringResource(R.string.reset_hint))
    if (signedIn) Note(stringResource(R.string.reset_signed_in_warning))
    PasswordField(viewModel.password, R.string.reset_password_field, ImeAction.Next, ContentType.NewPassword, isError = tooShort || tooLong) {
        viewModel.password = it
    }
    Text(
        if (tooLong) stringResource(R.string.error_password_too_long, PASSWORD_MAX_LENGTH) else stringResource(R.string.register_password_hint, PASSWORD_MIN_LENGTH),
        style = MaterialTheme.typography.bodySmall,
        color = if (tooShort || tooLong) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    PasswordField(viewModel.confirmation, R.string.reset_confirm_field, ImeAction.Done, ContentType.NewPassword, isError = mismatch) {
        viewModel.confirmation = it
    }
    if (mismatch) {
        Text(stringResource(R.string.error_passwords_mismatch), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    Note(stringResource(R.string.reset_keep_open))
    ResetResult(form.result)
    Button(onClick = viewModel::submit, enabled = !form.busy && problem == null, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.reset_action))
    }
    TextButton(onClick = viewModel::close, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (signedIn) R.string.reset_cancel else R.string.reset_back_to_sign_in))
    }
}

/**
 * The screen's title. It takes the focus when it changes, or when a newer link ([number]) brings the same
 * one, so TalkBack starts at the new content; a rotation moves nothing.
 */
@Composable
internal fun ResetTitle(@StringRes title: Int, number: Int = 0) {
    val requester = remember { FocusRequester() }
    val shown = "$number-$title"
    var focused by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(shown) {
        if (focused == shown) return@LaunchedEffect
        requester.requestFocus()
        focused = shown
    }
    Text(
        stringResource(title),
        style = MaterialTheme.typography.headlineMedium,
        modifier = Modifier.focusRequester(requester).focusable().semantics { heading() },
    )
}

@Composable
internal fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * [ResultText] of a reset. Its limits last for minutes and some are per address, so the wait is told, not
 * enforced: another address may go through at once.
 */
@Composable
private fun ResetResult(result: AuthResult?) {
    // Always there: TalkBack reads what changes in a live region, not a new one.
    Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        val own = when (result) {
            is AuthResult.RateLimited -> {
                val seconds = result.retryAfterSeconds
                when {
                    seconds == null -> stringResource(R.string.error_rate_limited)
                    seconds <= 60 -> stringResource(R.string.error_rate_limited_seconds, seconds)
                    else -> stringResource(R.string.error_rate_limited_minutes, (seconds + 59) / 60)
                }
            }
            // The only field of the request; a new password is refused with a code of its own.
            is AuthResult.Invalid -> if (result.issues.any { it.path == "email" }) stringResource(R.string.error_email_invalid) else null
            else -> null
        }
        if (own != null) {
            Text(own, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        } else {
            ResultText(result, retryIn = 0)
        }
    }
}

/**
 * A version that may only show the update screen leaves the reset link to the browser: whoever lost their
 * password must not have to update first. It opens by itself only in a browser that [Browsers] can be sure
 * of, again at each return to the app if that failed; otherwise the person picks one here.
 */
@Composable
fun ResetLinkInBrowser(appLinks: AppLinks) {
    val context = LocalContext.current
    val link by appLinks.resetLink.collectAsStateWithLifecycle()
    val busy = link?.busy?.collectAsStateWithLifecycle()?.value == true
    var choice by remember { mutableStateOf(emptyList<Browser>()) }
    fun open(browser: Browser): Boolean {
        val waiting = link ?: return false
        val url = appLinks.resetUrl(waiting) ?: return false
        return openInBrowser(context, browser, url).also { if (it) appLinks.closeReset(waiting) }
    }
    LifecycleResumeEffect(link, busy) {
        choice = emptyList()
        if (!busy && link?.let(appLinks::resetUrl) != null) {
            val browsers = Browsers.installed(context)
            if (browsers.sure?.let(::open) != true) choice = browsers.all
        }
        onPauseOrDispose {}
    }
    if (link == null) return
    // There before its content: TalkBack reads what changes in a live region, not a new one.
    Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        if (busy) {
            BrowserNote(R.string.reset_waiting)
        } else if (choice.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                BrowserNote(R.string.reset_in_browser)
                choice.forEach { browser ->
                    OutlinedButton(onClick = { if (!open(browser)) choice = choice - browser }) {
                        Text(stringResource(R.string.reset_open_in, browser.label))
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserNote(@StringRes text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

private data class Browser(val packageName: String, val label: String, val preinstalled: Boolean)

/** Every browser but this app, and the one that may get a secret link unasked: any app can declare itself a browser. */
private class Browsers(val all: List<Browser>, default: String?) {
    /** The default one; without it the only one, else the only preinstalled one. */
    val sure: Browser? = all.find { it.packageName == default } ?: all.singleOrNull() ?: all.singleOrNull { it.preinstalled }

    companion object {
        fun installed(context: Context): Browsers {
            // Not "https://": its host is empty, not absent, and an app for the host "*" would match.
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https:")).addCategory(Intent.CATEGORY_BROWSABLE)
            val packages = context.packageManager
            val all = packages.queryIntentActivities(web, PackageManager.MATCH_ALL or PackageManager.MATCH_DEFAULT_ONLY)
                .map { it.activityInfo.applicationInfo }
                .filter { it.packageName != context.packageName }
                .distinctBy { it.packageName }
                .map { Browser(it.packageName, it.loadLabel(packages).toString(), it.flags and ApplicationInfo.FLAG_SYSTEM != 0) }
            // Without a default this is the system's own chooser, which is not in the list.
            return Browsers(all, packages.resolveActivity(web, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName)
        }
    }
}

/**
 * Opens [url] in [browser] alone: without its name the system would bring this app's own link back here.
 * Without Custom Tabs it opens as an ordinary page. False if it did not open.
 */
private fun openInBrowser(context: Context, browser: Browser, url: String): Boolean =
    try {
        CustomTabsIntent.Builder().build().apply { intent.setPackage(browser.packageName) }.launchUrl(context, Uri.parse(url))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
