package app.mobile

import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.activity.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.auth.AppLinks
import app.mobile.ui.AppRoot
import app.mobile.ui.AppViewModel
import app.mobile.settings.ThemeStore
import app.mobile.ui.theme.AppTheme
import app.mobile.ui.theme.windowBackgroundArgb
import app.mobile.push.PendingPushOpen
import app.mobile.push.PushExtras
import app.mobile.workspace.InviteLink
import app.mobile.workspace.PendingInvite
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** The single activity: theme, then the root gate (configuration, minimum version, home). */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: AppViewModel by viewModels()

    @Inject
    lateinit var appLinks: AppLinks

    @Inject
    lateinit var pendingInvite: PendingInvite

    @Inject
    lateinit var pendingPushOpen: PendingPushOpen

    @Inject
    lateinit var themeStore: ThemeStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A recreated activity (rotation, process restore) gets the same intent again: its link, its
        // invitation and its tapped notification were handled then, and a sign-in token may be spent.
        if (savedInstanceState == null) takeIntent(intent)
        // The stored choice is synchronous, so even the activity window never first paints the
        // other theme. Android 12's system splash is shown before app code and follows the device.
        val systemDark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val initialDark = themeStore.appearance.value.dark(systemDark)
        window.setBackgroundDrawable(ColorDrawable(windowBackgroundArgb(initialDark)))
        // targetSdk 36 always draws edge to edge; SystemBars in AppTheme keeps the bar icons readable.
        enableEdgeToEdge()
        setContent {
            val appearance by themeStore.appearance.collectAsStateWithLifecycle()
            AppTheme(darkTheme = appearance.dark(isSystemInDarkTheme())) {
                val state = viewModel.state.collectAsStateWithLifecycle()
                AppRoot(state.value)
            }
        }
    }

    /** singleTask: a link or a tapped notification while the app runs arrives here (UL-513, UL-520). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeIntent(intent)
    }

    private fun takeIntent(intent: Intent?) {
        offerLink(intent)
        takeInvite(intent)
        takePushOpen(intent)
    }

    private fun offerLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        // Reopened from Recents, the system hands back the original link, whose token is spent.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        appLinks.offer(intent.dataString)
    }

    /** A tapped message notification (UL-520): its conversation opens once the chats are shown. */
    private fun takePushOpen(intent: Intent?) {
        // Reopened from Recents, the task's first intent comes again: that tap was handled.
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val extras = intent.extras ?: return
        PushExtras.target { key -> extras.getString(key) }?.let(pendingPushOpen::set)
        PushExtras.KEYS.forEach(intent::removeExtra)
    }

    /**
     * An invitation link (`/invite/<token>`, UL-515). The verified App Link filter for the product
     * domain is UL-494's; whichever link reaches the app, the token waits in [PendingInvite] until the
     * user is signed in, and is never logged.
     */
    private fun takeInvite(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        InviteLink.token(intent.dataString ?: return)?.let(pendingInvite::set)
    }
}
