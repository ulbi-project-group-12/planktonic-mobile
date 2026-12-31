package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import app.mobile.auth.AuthResult
import app.mobile.ui.auth.ResultText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a blocked account reads at sign-in (UL-1102): the web's words. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BlockedAccountTextTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun shows(text: String) {
        compose.activity.setContent { ResultText(AuthResult.AccountDeactivated, retryIn = 0) }
        compose.onNodeWithText(text).assertExists()
    }

    @Test
    fun inEnglish() = shows("This account is blocked. Contact support.")

    @Test
    @Config(qualifiers = "ru")
    fun inRussian() = shows("Аккаунт заблокирован. Напишите в поддержку.")
}
