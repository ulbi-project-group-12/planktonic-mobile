package app.mobile

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** Entry point. The screens arrive with UL-510 (app skeleton); this module only proves the toolchain builds. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // targetSdk 36: Android 16 always draws the app edge to edge, so the content keeps clear of
        // the system bars and the display cutout itself.
        //
        // The app is light only for now (Theme.Material.Light, MaterialTheme's light colors), so the
        // bars are always styled light, with dark icons. The default style follows the system's dark
        // mode and would draw light icons on the light window there. Dark theme arrives with UL-510,
        // which switches both the theme and these styles together.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            // The scrims only show on API 28 and below (no system-enforced contrast); these are the
            // ones the default style uses.
            navigationBarStyle = SystemBarStyle.light(LIGHT_SCRIM, DARK_SCRIM),
        )
        setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                    // The label comes from the build (packages/config/product.ts), never a literal.
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLarge)
                }
            }
        }
    }
}

private val LIGHT_SCRIM = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
private val DARK_SCRIM = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
