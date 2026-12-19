package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import app.mobile.api.models.UsersUpdateMeRequest
import app.mobile.auth.AccountLock
import app.mobile.auth.AuthRepository
import app.mobile.auth.TokenResponse
import app.mobile.auth.Tokens
import app.mobile.auth.User
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.settings.StoredThemeStore
import app.mobile.ui.profile.EditProfileScreen
import app.mobile.ui.profile.ProfileViewModel
import app.mobile.ui.theme.AppTheme
import app.mobile.version.AppVersion
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The profile editor (UL-713): what it sends, and what typing survives. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class EditProfileScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val usersApi = FakeUsersApi()
    private val repository = AuthRepository(
        MemoryTokenStore(), FakeCurrentUserDao(), FakeLoginApi { TokenResponse(accessToken = "a1", refreshToken = "r1") },
        FakeRegisterApi(), FakeMeApi { me(verified = true) }, FakeEmailVerificationApi(), FakeLogoutApi(), FakeTwoFactorApi(),
        FakeEmailLinkApi(), FakeEmailLinkSignInApi(), usersApi, FakeAppLanguage(), emptySet(), AccountLock(),
    )
    private val viewModel = ProfileViewModel(
        repository, StoredThemeStore({ null }, {}), FakeAppLanguage(),
        AppConfiguration.Ready(AppEnvironment.DEV, "https://app.example.com"), AppVersion(1, 0, 0),
    )
    private var user by mutableStateOf(User("ada", "ada@example.com", "Ada", emailVerified = true, locale = "en", timeZone = "UTC"))
    private var closed = false
    private val restoration = StateRestorationTester(compose)

    private fun show() {
        runTest { repository.beginSession(Tokens("a1", "r1")) }
        restoration.setContent { AppTheme { EditProfileScreen(user, viewModel, onClose = { closed = true }) } }
    }

    @Test
    fun onlyTheEditedFieldIsSentEvenWhenTheProfileReloadsBehindTheEditor() {
        show()
        compose.onNodeWithText("Save").assertIsNotEnabled()

        // Changed on the web while the editor is open.
        user = user.copy(timeZone = "Europe/Berlin", locale = "ru")
        compose.waitForIdle()
        compose.onNodeWithText("Save").assertIsNotEnabled()

        compose.onNodeWithText("Ada").performTextReplacement(" Grace ")
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(listOf(UsersUpdateMeRequest(name = "Grace")), usersApi.sent)
        assertTrue("a saved profile closes the editor", closed)
    }

    @Test
    fun typedTextSurvivesARotation() {
        show()
        compose.onNodeWithText("Ada").performTextReplacement("Grace")

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("Grace").assertExists()
        compose.onNodeWithText("Save").assertIsEnabled()
    }

    @Test
    fun theSystemBackClosesTheEditor() {
        show()

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()

        assertTrue(closed)
    }
}
