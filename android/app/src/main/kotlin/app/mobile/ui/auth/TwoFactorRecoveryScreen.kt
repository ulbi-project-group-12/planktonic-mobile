package app.mobile.ui.auth

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.auth.AuthResult
import app.mobile.ui.feed.rememberSecondsUntil
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Recovery without the authenticator and the recovery codes (UL-723), inside the second step: what will
 * happen and the button, then when it happens. Back returns to the code entry, which still works.
 */
@Composable
internal fun TwoFactorRecoveryScreen(state: RecoveryState, onRequest: () -> Unit, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val sent = state.sent
    // From the deadline, not from the answer: a rotation or a way back does not start it again.
    val retryIn = rememberSecondsUntil(state.retryAt)
    // From the top: centred, every text that comes with an answer would move the buttons under a finger.
    FormColumn(Alignment.Top) {
        ResetTitle(if (sent == null) R.string.two_factor_recovery_title else R.string.two_factor_recovery_sent_title)
        if (sent == null) {
            Note(stringResource(R.string.two_factor_recovery_hint))
            Button(onClick = onRequest, enabled = !state.form.busy && retryIn == 0, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.two_factor_recovery_action))
            }
        } else {
            val locale = LocalConfiguration.current.locales[0]
            Note(
                sent.disabledAt?.let { stringResource(R.string.two_factor_recovery_sent_body, recoveryTime(it, locale)) }
                    ?: stringResource(R.string.two_factor_recovery_sent_body_no_time),
            )
        }
        TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.two_factor_recovery_back))
        }
        // Below the buttons: where it all fits, neither moves when a text appears.
        RecoveryResult(state.warning, state.form.result, state.form.busy, retryIn)
    }
}

/** The phone's date and time, as the web shows them (medium date, short time). */
internal fun recoveryTime(at: Instant, locale: Locale, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale).withZone(zone).format(at)

/** The limits last for minutes or a day: only a wait that ends within the minute is counted down. */
@Composable
private fun RecoveryResult(warning: AuthResult?, result: AuthResult?, busy: Boolean, retryIn: Int) {
    // On a short screen or with large text it is below the fold: scrolled to, or nothing tells the user.
    val view = remember { BringIntoViewRequester() }
    // With each answer, also one that says the same again; not at the tap, which changes the result too.
    LaunchedEffect(warning, result, busy) { if (!busy && (warning != null || result != null)) view.bringIntoView() }
    // Always there: TalkBack reads what changes in a live region, not a new one.
    Column(
        Modifier.bringIntoViewRequester(view).semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // A letter may be out (UL-900): said beside whatever the last request was refused with.
        ResultText(warning, 0)
        val wait = (result as? AuthResult.RateLimited)?.let { it.retryAfterSeconds ?: Int.MAX_VALUE }
        when {
            wait == null || (retryIn == 0 && wait != Int.MAX_VALUE) -> ResultText(result, retryIn)
            wait > MAX_RETRY_WAIT -> Text(
                stringResource(R.string.error_two_factor_recovery_later),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
            else -> {
                // Read out once, not at every second.
                val left = remember(result) { retryIn }
                val spoken = stringResource(R.string.error_rate_limited_seconds, left)
                Box(Modifier.clearAndSetSemantics { contentDescription = spoken }) { ResultText(result, retryIn) }
            }
        }
    }
}
