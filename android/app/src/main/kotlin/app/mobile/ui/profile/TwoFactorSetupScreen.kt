package app.mobile.ui.profile

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import app.mobile.R
import app.mobile.auth.RecoveryCodes
import app.mobile.auth.SetupKey
import app.mobile.auth.SetupStep
import app.mobile.auth.TwoFactorFailure
import app.mobile.auth.TwoFactorSettings
import app.mobile.auth.TwoFactorState
import app.mobile.auth.TwoFactorTask
import app.mobile.ui.feed.rememberSecondsUntil
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter

/** The three steps before the codes (UL-717). */
@Composable
internal fun SetupPage(step: SetupStep, state: TwoFactorState, twoFactor: TwoFactorSettings, heading: FocusRequester) {
    val title = when (step) {
        SetupStep.INTRO -> R.string.security_intro_title
        SetupStep.CONNECT -> R.string.security_connect_title
        SetupStep.VERIFY -> R.string.security_verify_title
    }
    SecurityPage(title, heading, onBack = twoFactor::back) {
        Progress(step.ordinal + 1)
        when (step) {
            SetupStep.INTRO -> Intro(state, twoFactor)
            SetupStep.CONNECT -> state.key?.let { Connect(it, twoFactor) }
            SetupStep.VERIFY -> Verify(state, twoFactor)
        }
    }
}

@Composable
private fun Progress(step: Int) {
    Text(stringResource(R.string.security_progress, step), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun Intro(state: TwoFactorState, twoFactor: TwoFactorSettings) {
    Body(R.string.security_intro_body)
    Text(stringResource(R.string.security_apps_title), style = MaterialTheme.typography.titleSmall)
    Body(R.string.security_apps)
    Body(R.string.security_apps_hint)
    val left = rememberSecondsUntil(state.setupRetryAt)
    FailureOrWait(state.failure, state.setupRetryAt, left)
    WaitButton(R.string.security_have_app, state.task != null, enabled = state.task == null && left == 0, main = true, onClick = twoFactor::start)
}

@Composable
private fun ColumnScope.Connect(key: SetupKey, twoFactor: TwoFactorSettings) {
    val context = LocalContext.current
    Body(R.string.security_connect_body)
    var opened by rememberSaveable { mutableStateOf(false) }
    Button(
        onClick = {
            opened = true
            openAuthenticator(context, key.address)
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.security_open_app)) }
    // It cannot be known whether the right app took it.
    if (opened) Text(stringResource(R.string.security_open_app_hint), Modifier.shownWith(true), style = MaterialTheme.typography.bodyMedium)
    Text(stringResource(R.string.security_key), style = MaterialTheme.typography.titleSmall)
    Text(key.secret.chunked(4).joinToString(" "), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge)
    CopyButton(R.string.security_copy_key) { key.secret }
    // A tablet is seldom where the authenticator is.
    val wide = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } >= 600.dp
    var showsQr by rememberSaveable { mutableStateOf(wide) }
    OutlinedButton(onClick = { showsQr = !showsQr }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (showsQr) R.string.security_hide_qr else R.string.security_show_qr), textAlign = TextAlign.Center)
    }
    if (showsQr) {
        Body(R.string.security_scan_hint)
        QrCode(key.address, Modifier.align(Alignment.CenterHorizontally))
    }
    Text(stringResource(R.string.security_secret_warning), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
    Button(onClick = twoFactor::connected, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.security_continue)) }
}

@Composable
private fun Verify(state: TwoFactorState, twoFactor: TwoFactorSettings) {
    // Here only, and gone with the step.
    var code by retain { mutableStateOf("") }
    val left = rememberSecondsUntil(state.setupRetryAt)
    val busy = state.task != null
    val ready = !busy && left == 0 && code.length == 6
    val submit = { if (ready) twoFactor.confirm(code) }
    Body(R.string.security_verify_body)
    OutlinedTextField(
        value = code,
        onValueChange = { text -> code = text.filter { it in '0'..'9' }.take(6) },
        label = { Text(stringResource(R.string.two_factor_code_field)) },
        supportingText = { Text(stringResource(R.string.security_verify_hint)) },
        singleLine = true,
        isError = state.failure == TwoFactorFailure.WRONG_CODE,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { submit() }),
        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.SmsOtpCode },
    )
    FailureOrWait(state.failure, state.setupRetryAt, left)
    if (state.failure == TwoFactorFailure.UNCONFIRMED) {
        WaitButton(R.string.security_check, state.loading, enabled = !busy && !state.loading, onClick = twoFactor::reload)
    }
    WaitButton(R.string.security_confirm, busy, enabled = ready, main = true, onClick = submit)
}

/** The codes, once: the server keeps only their hashes, so closing without a tick is asked about. */
@Composable
internal fun RecoveryCodesPage(codes: RecoveryCodes, heading: FocusRequester, onClose: () -> Unit) {
    val context = LocalContext.current
    // Of these codes only: a tick restored after the process ended would count for the next ones.
    var saved by retain(codes) { mutableStateOf(false) }
    var closing by retain(codes) { mutableStateOf(false) }
    val text = { codes.codes.joinToString("\n") }
    SecurityPage(R.string.security_codes_title, heading, onBack = { if (saved) onClose() else closing = true }) {
        if (codes.turnedOn) {
            Progress(4)
            Text(stringResource(R.string.security_turned_on), style = MaterialTheme.typography.bodyMedium)
        }
        Body(R.string.security_codes_body)
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                codes.codes.forEachIndexed { index, code ->
                    // One TalkBack stop each, letter by letter.
                    val spelled = stringResource(R.string.security_code_label, index + 1, code.filter { it != '-' }.toList().joinToString(" "))
                    Text(code, Modifier.fillMaxWidth().semantics { contentDescription = spelled }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        CopyButton(R.string.security_copy_codes, text)
        var unshared by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { unshared = !share(context, text()) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.security_share)) }
        if (unshared) ErrorText(stringResource(R.string.channel_link_not_sent), true)
        Row(
            Modifier.fillMaxWidth().toggleable(saved, role = Role.Checkbox) { saved = it }.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = saved, onCheckedChange = null)
            Text(stringResource(R.string.security_codes_saved), Modifier.padding(start = 12.dp))
        }
        Button(onClick = onClose, enabled = saved, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.security_done)) }
    }
    if (closing) {
        AlertDialog(
            onDismissRequest = { closing = false },
            title = { Text(stringResource(R.string.security_close_title)) },
            text = { Text(stringResource(R.string.security_close_body), Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { closing = false }) { Text(stringResource(R.string.security_close_back)) } },
            dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.security_close_anyway)) } },
        )
    }
}

@Composable
private fun CopyButton(@StringRes label: Int, text: () -> String) {
    val context = LocalContext.current
    var told by remember { mutableStateOf<Int?>(null) }
    OutlinedButton(onClick = { told = if (copySecret(context, text())) R.string.security_copied else R.string.channel_link_not_sent }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(label))
    }
    told?.let { Text(stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium) }
}

/** Dark on white in both themes, with the four modules of white around it that scanners need. Its description does not read the key. */
@Composable
private fun QrCode(address: String, modifier: Modifier) {
    val matrix = remember(address) { qrMatrix(address) } ?: return
    val description = stringResource(R.string.security_qr)
    Canvas(
        modifier.size(240.dp).semantics {
            contentDescription = description
            role = Role.Image
        },
    ) {
        drawRect(Color.White)
        // Whole pixels, or thin lines show between the modules.
        val module = (size.minDimension / matrix.width).toInt().coerceAtLeast(1).toFloat()
        val start = ((size.minDimension - module * matrix.width) / 2).toInt().toFloat()
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            if (matrix[x, y]) drawRect(Color.Black, Offset(start + x * module, start + y * module), Size(module, module))
        }
    }
}

/** One module a cell; null when [text] is too long for a code. */
internal fun qrMatrix(text: String): BitMatrix? = try {
    QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 4))
} catch (_: WriterException) {
    null
}

private fun openAuthenticator(context: Context, address: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, address.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        // The hint under the button says what to do then.
    } catch (_: SecurityException) {
        // An app that lets nobody open it: the same.
    }
}

/** Android 13 and newer hide a sensitive clip in their preview; an older one ignores the mark. */
@SuppressLint("InlinedApi")
private fun copySecret(context: Context, text: String): Boolean = try {
    val clip = ClipData.newPlainText(null, text)
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard?.setPrimaryClip(clip)
    clipboard != null
} catch (_: RuntimeException) {
    // Some devices refuse it by policy.
    false
}

private fun share(context: Context, text: String): Boolean = try {
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
    true
} catch (_: ActivityNotFoundException) {
    false
}
