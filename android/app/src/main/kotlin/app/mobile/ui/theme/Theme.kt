package app.mobile.ui.theme

import android.content.res.Resources
import android.graphics.drawable.ColorDrawable
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

// The web's color tokens (apps/web/src/_app/styles/tokens/colors.css), so both clients look alike.
private val LightBackground = Color(0xFFF7F8FA)
private val DarkBackground = Color(0xFF12141A)

/** The first frame's window color for an effective theme, before Compose has measured anything. */
fun windowBackgroundArgb(dark: Boolean): Int = (if (dark) DarkBackground else LightBackground).toArgb()

private val LightColors = lightColorScheme(
    primary = Color(0xFF6C5CE7),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE6E5F8),
    onPrimaryContainer = Color(0xFF5A4BD1),
    background = LightBackground,
    onBackground = Color(0xFF171A21),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF171A21),
    surfaceVariant = Color(0xFFEFF1F4),
    onSurfaceVariant = Color(0xFF5B6472),
    outline = Color(0xFF7F8899),
    outlineVariant = Color(0xFFE3E6EB),
)

// Dark: the light violet steps for text and accents (#9c90ff, 5.8:1 on the dark surface).
private val DarkColors = darkColorScheme(
    primary = Color(0xFF9C90FF),
    onPrimary = Color(0xFF12141A),
    primaryContainer = Color(0xFF20203B),
    onPrimaryContainer = Color(0xFF9C90FF),
    background = DarkBackground,
    onBackground = Color(0xFFEDEFF3),
    surface = Color(0xFF1B1F28),
    onSurface = Color(0xFFEDEFF3),
    surfaceVariant = Color(0xFF232836),
    onSurfaceVariant = Color(0xFFA6ADBA),
    outline = Color(0xFF707A8F),
    outlineVariant = Color(0xFF2C3242),
)

/** Light or dark after the system setting unless the user's choice says otherwise. */
@Composable
fun AppTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (darkTheme) DarkColors else LightColors) {
        SystemBars(darkTheme)
        content()
    }
}

/** The window behind Compose and the system bars follow the same effective theme. */
@Composable
private fun SystemBars(darkTheme: Boolean) {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    SideEffect { activity.paintWindow { darkTheme } }
}

/**
 * Edge to edge with bars for the theme [dark] answers: the icons and, on Android 8 and 9, the
 * navigation bar's own background. The defaults of `enableEdgeToEdge` would follow the device.
 * The first call's [dark] is kept and asked again on a resize, so it must read the current choice.
 */
fun ComponentActivity.paintWindow(dark: (Resources) -> Boolean) {
    window.setBackgroundDrawable(ColorDrawable(windowBackgroundArgb(dark(resources))))
    enableEdgeToEdge(
        statusBarStyle = SystemBarStyle.auto(Color.Transparent.toArgb(), Color.Transparent.toArgb(), dark),
        navigationBarStyle = SystemBarStyle.auto(LightScrim.toArgb(), DarkScrim.toArgb(), dark),
    )
}

// The scrims `enableEdgeToEdge` uses by default.
private val LightScrim = Color(0xE6FFFFFF)
private val DarkScrim = Color(0x801B1B1B)
