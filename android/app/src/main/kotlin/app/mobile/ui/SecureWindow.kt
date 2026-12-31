package app.mobile.ui

import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

/**
 * No screenshots, and an empty card among the recent apps, for as long as this is in the composition. Nothing else sets
 * the flag, and two of these are never up at once: the first to go would clear it for both.
 */
@Composable
internal fun SecureWindow() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

/** The same for a dialog, which has a window of its own. */
internal val SecureDialog = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
