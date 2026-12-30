package app.mobile.ui.profile

import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.auth.DeviceSession
import app.mobile.auth.DeviceSessions
import app.mobile.auth.DeviceSessionsState
import app.mobile.auth.DevicesFailure
import app.mobile.auth.SessionsToEnd
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import kotlinx.coroutines.delay

/** Hands the screen the process's [DeviceSessions], which outlives it. */
@HiltViewModel
class DevicesViewModel @Inject constructor(val devices: DeviceSessions) : ViewModel()

/** Where the account is signed in (UL-715), as the web's Devices page and iOS's DevicesView. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DevicesScreen(devices: DeviceSessions, onBack: () -> Unit) {
    val state by devices.state.collectAsStateWithLifecycle()
    val signIn by devices.signIn.collectAsStateWithLifecycle(null)
    val activity = LocalActivity.current
    LaunchedEffect(signIn) { devices.enter() }
    LifecycleStartEffect(devices) {
        devices.onReturned()
        onStopOrDispose {}
    }
    DisposableEffect(devices) {
        // An activity that goes without finishing is not left: rotated, for instance.
        onDispose {
            val comesBack = activity is LifecycleOwner && activity.lifecycle.currentState == Lifecycle.State.DESTROYED && !activity.isFinishing
            if (!comesBack) devices.leave()
        }
    }
    BackHandler(onBack = onBack)
    val snackbar = remember { SnackbarHostState() }
    val heading = remember { FocusRequester() }
    // Before the news: TalkBack reads the new focus first, and then what is said politely.
    FocusAfter(state.ended.takeIf { state.sessions != null }, heading)
    News(
        snackbar,
        when (state.ended) {
            is SessionsToEnd.One -> R.string.devices_ended
            SessionsToEnd.Others -> R.string.devices_ended_others
            null -> null
        },
    )
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = { BarTitle(R.string.devices_title) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                }
            },
        )
        Box(Modifier.fillMaxSize()) {
            PullToRefreshBox(isRefreshing = state.refreshing, onRefresh = devices::reload, modifier = Modifier.fillMaxSize()) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp).padding(bottom = BelowContent),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(
                            stringResource(R.string.devices_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        state.endFailure?.let {
                            Failure(if (it == DevicesFailure.UNCONFIRMED) R.string.devices_end_unconfirmed else R.string.devices_end_failed, it)
                        }
                        val sessions = state.sessions
                        if (sessions != null) {
                            Sessions(sessions, state, devices, heading)
                        } else if (state.loadFailure == null) {
                            Loading(Modifier.align(Alignment.CenterHorizontally))
                        }
                        // Under the buttons, so none of them moves when it comes.
                        state.loadFailure?.let {
                            Failure(R.string.devices_load_failed, it)
                            OutlinedButton(onClick = devices::reload, enabled = !state.loading && state.ending == null, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.action_retry))
                            }
                        }
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
    state.question?.let { Question(it, onConfirm = { devices.confirm(it) }, onDismiss = devices::dismissQuestion) }
}

/**
 * The button that had the focus went with its session: the list's heading takes it, for TalkBack and a
 * keyboard. Under a finger the page would only scroll.
 */
@Composable
private fun FocusAfter(ended: SessionsToEnd?, heading: FocusRequester) {
    val context = LocalContext.current
    val input = LocalInputModeManager.current
    // A rotation moves nothing.
    var done by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(ended) {
        if (ended == null) done = false
        if (ended == null || done) return@LaunchedEffect
        done = true
        val talkBack = context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
        if (talkBack || input.inputMode == InputMode.Keyboard) heading.requestFocus()
    }
}

@Composable
private fun Sessions(sessions: List<DeviceSession>, state: DeviceSessionsState, devices: DeviceSessions, heading: FocusRequester) {
    // "5 minutes ago" goes on without a change of the list; a new list is measured from its own moment.
    val now by produceState(Instant.now(), sessions) {
        while (true) {
            value = Instant.now()
            delay(DateUtils.MINUTE_IN_MILLIS)
        }
    }
    Text(
        stringResource(R.string.devices_list),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.focusRequester(heading).focusable().semantics { heading() },
    )
    sessions.forEach { session ->
        key(session.id) {
            SessionCard(session, now, busy = (state.ending as? SessionsToEnd.One)?.session?.id == session.id, enabled = state.ending == null) {
                devices.ask(SessionsToEnd.One(session))
            }
        }
    }
    if (sessions.any { !it.isCurrent }) {
        EndButton(stringResource(R.string.devices_end_others), null, state.ending == SessionsToEnd.Others, state.ending == null) {
            devices.ask(SessionsToEnd.Others)
        }
    }
}

@Composable
private fun SessionCard(session: DeviceSession, now: Instant, busy: Boolean, enabled: Boolean, onEnd: () -> Unit) {
    val name = deviceName(session)
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // One TalkBack stop.
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium)
                if (session.isCurrent) {
                    Text(stringResource(R.string.devices_current), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
                listOf(
                    stringResource(R.string.devices_signed_in, moment(session.signedInAt, now)),
                    stringResource(R.string.devices_last_active, lastActive(session.lastActiveAt, now)),
                ).forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (!session.isCurrent) EndButton(stringResource(R.string.devices_end), stringResource(R.string.devices_end_label, name), busy, enabled, onEnd)
        }
    }
}

/** Keeps its size and its place while the request runs, and with them TalkBack's focus. */
@Composable
private fun EndButton(text: String, label: String?, busy: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val ending = stringResource(R.string.devices_ending)
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        modifier = Modifier.fillMaxWidth().semantics {
            if (label != null) contentDescription = label
            if (busy) stateDescription = ending
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(text, Modifier.alpha(if (busy) 0f else 1f))
            if (busy) CircularProgressIndicator(Modifier.size(16.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
        }
    }
}

/** "Chrome 130 · Windows 11"; the server sends null for what it could not read. */
@Composable
private fun deviceName(session: DeviceSession): String =
    listOfNotNull(session.browser, session.os).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { stringResource(R.string.devices_unknown) }

/** "November 20 at 2:32 PM", in the device's zone; the year only when it is not this one. */
@Composable
private fun moment(at: Instant, now: Instant): String {
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    val local = at.atZone(zone)
    val year = if (local.year == now.atZone(zone).year) "" else "y"
    val time = if (DateFormat.is24HourFormat(LocalContext.current)) "Hm" else "hm"
    return DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "${year}MMMMd$time"), locale).format(local)
}

/** As the web: whole minutes and hours rounded down, and the moment itself from a day up. */
@Composable
private fun lastActive(at: Instant, now: Instant): String {
    val age = now.toEpochMilli() - at.toEpochMilli()
    return when {
        // Also when the server's clock is ahead.
        age < DateUtils.MINUTE_IN_MILLIS -> stringResource(R.string.devices_just_now)
        age < DateUtils.DAY_IN_MILLIS -> DateUtils.getRelativeTimeSpanString(at.toEpochMilli(), now.toEpochMilli(), DateUtils.MINUTE_IN_MILLIS).toString()
        else -> moment(at, now)
    }
}

@Composable
private fun Loading(modifier: Modifier) {
    val text = stringResource(R.string.devices_loading)
    CircularProgressIndicator(
        modifier.semantics {
            contentDescription = text
            liveRegion = LiveRegionMode.Polite
        },
    )
}

@Composable
private fun Failure(@StringRes title: Int, failure: DevicesFailure) {
    Box(Modifier.shownWith(failure)) {
        Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text(stringResource(failure.text), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private val DevicesFailure.text: Int
    get() = when (this) {
        DevicesFailure.RATE_LIMITED -> R.string.devices_error_rate_limited
        DevicesFailure.OFFLINE -> R.string.devices_error_offline
        DevicesFailure.UNCONFIRMED -> R.string.devices_error_unconfirmed
        DevicesFailure.GENERAL -> R.string.devices_error_general
    }

@Composable
private fun Question(question: SessionsToEnd, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val (title, body) = when (question) {
        is SessionsToEnd.One -> R.string.devices_end_title to stringResource(R.string.devices_end_body, deviceName(question.session))
        SessionsToEnd.Others -> R.string.devices_end_others_title to stringResource(R.string.devices_end_others_body)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        // At a large font the text is taller than the dialog.
        text = { Text(body, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = onConfirm, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text(stringResource(R.string.devices_end))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
