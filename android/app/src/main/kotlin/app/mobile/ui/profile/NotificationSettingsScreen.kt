package app.mobile.ui.profile

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.notifications.QuietTime
import app.mobile.notifications.knownZone
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject

/** Hands the screens the process's [QuietTime], which outlives them. */
@HiltViewModel
class QuietTimeViewModel @Inject constructor(val quietTime: QuietTime) : ViewModel()

/**
 * The notification settings (UL-675): a list of sections, each in its own composable. [profileZone] is the
 * profile's IANA id; times are picked and shown in it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NotificationSettingsScreen(quietTime: QuietTime, profileZone: String?, onBack: () -> Unit) {
    val state by quietTime.state.collectAsStateWithLifecycle()
    val known = remember(profileZone) { knownZone(profileZone) }
    val zone = known ?: ZoneId.systemDefault()
    val activity = LocalActivity.current
    // Kept through a rotation: the store then sees the same screen, and unsaved hours stay.
    val screen = rememberSaveable { UUID.randomUUID().toString() }
    DisposableEffect(quietTime, screen) {
        quietTime.screenOpened(screen)
        onDispose {
            val comesBack = activity is LifecycleOwner && activity.lifecycle.currentState == Lifecycle.State.DESTROYED && !activity.isFinishing
            if (!comesBack) quietTime.screenClosed(screen)
        }
    }
    // Another device may have changed them meanwhile.
    LifecycleStartEffect(quietTime) {
        quietTime.load()
        onStopOrDispose {}
    }
    BackHandler(onBack = onBack)
    // What was just done is said over the page: it is seen wherever the page is scrolled, and no button moves.
    val snackbar = remember { SnackbarHostState() }
    val news = when {
        state.dndNews == true -> R.string.quiet_dnd_now_on
        state.dndNews == false -> R.string.quiet_dnd_now_off
        else -> null
    }
    News(snackbar, news)
    News(snackbar, R.string.quiet_hours_saved.takeIf { state.form != null && state.hours?.saved == true })
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = { BarTitle(R.string.quiet_title) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                }
            },
        )
        Box(Modifier.fillMaxSize()) {
            PullToRefreshBox(
                isRefreshing = (state.dndLoading && state.dndLoaded) || (state.hoursLoading && state.hours != null),
                onRefresh = quietTime::load,
                modifier = Modifier.fillMaxSize(),
            ) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp).padding(bottom = BelowContent),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(32.dp)) {
                        DndSection(state, quietTime, zone, checkZone = known)
                        WorkHoursSection(state, quietTime, zone)
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** Says [message] over the page. */
@Composable
internal fun News(snackbar: SnackbarHostState, @StringRes message: Int?) {
    val text = message?.let { stringResource(it) }
    // The news stays in the state: what was shown to its end is not said again after a rotation.
    var shown by rememberSaveable { mutableStateOf<Int?>(null) }
    LaunchedEffect(message) {
        if (message == null) shown = null
        if (text == null || message == shown) return@LaunchedEffect
        // The latest news does not wait for an older one to time out.
        snackbar.currentSnackbarData?.dismiss()
        snackbar.showSnackbar(text)
        shown = message
    }
}
