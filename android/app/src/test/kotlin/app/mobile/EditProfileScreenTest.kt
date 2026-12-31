package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.ui.theme.paintWindow
import androidx.core.view.WindowCompat
import java.io.IOException
import app.mobile.ui.profile.ProfileHome
import app.mobile.ui.profile.QuietTimeViewModel
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.runtime.CompositionLocalProvider
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertFalse
import kotlinx.coroutines.CompletableDeferred
import app.mobile.ui.profile.ProfileMainScreen
import app.mobile.ui.EnvironmentBadge
import androidx.lifecycle.SavedStateHandle
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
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
    private val tokens = MemoryTokenStore()
    private val repository = AuthRepository(
        tokens, FakeCurrentUserDao(), FakeLoginApi { TokenResponse(accessToken = "a1", refreshToken = "r1") },
        FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }), FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(),
        FakeEmailLinkApi(), FakeEmailLinkSignInApi(), SessionApi(usersApi), FakeAppLanguage(), emptySet(), tokens.signIns,
    )
    private fun newViewModel() = ProfileViewModel(
        repository, StoredThemeStore({ null }, {}), FakeAppLanguage(),
        AppConfiguration.Ready(AppEnvironment.DEV, "https://app.example.com"), AppVersion(1, 0, 0),
    )
    private val viewModel = newViewModel()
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
        compose.onNodeWithText("Save").assertIsEnabled().performScrollTo().performClick()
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

    @Test
    fun theSystemBackWaitsForASaveThatIsOut() {
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            gate.await()
            me(verified = true)
        }
        show()
        compose.onNodeWithText("Ada").performTextReplacement("Grace")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitForIdle()

        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertFalse(closed)

        gate.complete(Unit)
        compose.waitForIdle()
        assertTrue(closed)
    }

    @Test
    fun anEditDoesNotCutARateLimitShort() {
        usersApi.answer = { throw httpError(429, """{"statusCode":429,"code":"rate_limited"}""") }
        show()
        compose.onNodeWithText("Ada").performTextReplacement("Grace")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Grace").performTextReplacement("Hopper")
        compose.waitForIdle()

        compose.onNodeWithText("Save").assertIsNotEnabled()
    }

    @Test
    fun aSaveOfAnEarlierSignInNeitherBlocksNorClosesTheEditorOfTheSameAccount() {
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        usersApi.answer = { (if (usersApi.sent.size == 1) first else second).await(); me(verified = true) }
        show()
        compose.onNodeWithText("Ada").performTextReplacement("Grace")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Save").assertIsNotEnabled()

        runTest { repository.beginSession(Tokens("b1", "s1")) }
        compose.waitForIdle()
        compose.onNodeWithText("Save").assertIsEnabled().performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("the new sign-in saves while the old request is out", 2, usersApi.sent.size)

        first.complete(Unit)
        compose.waitForIdle()
        assertFalse(closed)
        compose.onNodeWithText("Save").assertIsNotEnabled()

        second.complete(Unit)
        compose.waitForIdle()
        assertTrue(closed)
    }

    @Test
    fun anEditClearsTheLastError() {
        usersApi.answer = { throw IOException("offline") }
        show()
        compose.onNodeWithText("Ada").performTextReplacement("Grace")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitForIdle()
        val error = compose.activity.getString(R.string.error_offline)
        compose.onNodeWithText(error).assertExists()

        compose.onNodeWithText("Grace").performTextReplacement("Hopper")
        compose.waitForIdle()

        compose.onNodeWithText(error).assertDoesNotExist()
    }

    /** `enableEdgeToEdge` styles the bars again when the window is resized without a new activity. */
    @Test
    fun aResizeKeepsTheBarsOfTheChosenTheme() {
        var dark = false
        compose.runOnUiThread {
            val activity = compose.activity
            activity.paintWindow { dark }
            dark = true
            activity.paintWindow { true }
            activity.window.decorView.dispatchConfigurationChanged(activity.resources.configuration)

            val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            assertFalse(bars.isAppearanceLightNavigationBars)
            assertFalse(bars.isAppearanceLightStatusBars)
        }
    }

    /** The badge of dev and staging builds lies over the top of every screen (AppRoot). */
    @Test
    @Config(qualifiers = "ru-w360dp-h740dp")
    fun theProfileActionsWorkUnderTheEnvironmentBadge() {
        val opened = mutableListOf<String>()
        showProfile(onEdit = { opened += "edit" }, onSettings = { opened += "settings" })

        compose.onNodeWithText("Изменить").performClick()
        compose.onNodeWithText("Настройки").performClick()

        assertEquals(listOf("edit", "settings"), opened)
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h740dp")
    fun theTitlesStayOnOneLineAtTheLargestFont() {
        RuntimeEnvironment.setFontScale(2f)
        show()

        assertTrue("a title line at 200% is under 80dp", compose.onNodeWithText("Редактировать профиль").getBoundsInRoot().height < 80.dp)
    }

    @Test
    @Config(qualifiers = "w740dp-h360dp-land")
    fun aFailedSaveIsShownBesideTheButtonInLandscape() {
        usersApi.answer = { throw IOException("offline") }
        show()
        compose.onNodeWithText("Ada").performTextReplacement("Grace")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithText(compose.activity.getString(R.string.error_offline)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w740dp-h360dp-land")
    fun aServerErrorAtAFieldIsScrolledTo() {
        usersApi.answer = {
            throw httpError(400, """{"statusCode":400,"code":"validation.failed","issues":[{"path":"name","code":"validation.too_long"}]}""")
        }
        show()
        compose.onNodeWithText("Ada").performTextReplacement("Grace")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithText(compose.activity.getString(R.string.error_name_too_long)).assertIsDisplayed()
    }

    @Test
    fun aSaveOfTheLastAccountDoesNotCloseTheNextOnesEditor() {
        val gate = CompletableDeferred<Unit>()
        usersApi.answer = {
            gate.await()
            me(verified = true)
        }
        val owner = object : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
            override val viewModelStore = ViewModelStore()
            override val defaultViewModelProviderFactory = viewModelFactory {
                initializer { newViewModel() }
                initializer { QuietTimeViewModel(quietTime(MemoryTokenStore())) }
            }
        }
        val auth = authViewModel(repository, MemoryTokenStore(), appLinksFor(), SavedStateHandle())
        runTest { repository.beginSession(Tokens("a1", "r1")) }
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { AppTheme { ProfileHome(user, auth, onSignOut = {}) } }
        }
        compose.onNodeWithText("Edit").performClick()
        compose.onNodeWithText("Ada").performTextReplacement("Grace")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.waitForIdle()

        user = user.copy(id = "bob", name = "Bob")
        compose.waitForIdle()
        gate.complete(Unit)
        compose.waitForIdle()

        compose.onNodeWithText("Edit profile").assertExists()
        compose.onNodeWithText("Bob").assertExists()
    }

    private fun showProfile(onEdit: () -> Unit = {}, onSettings: () -> Unit = {}) {
        val store = MemoryTokenStore()
        val auth = authViewModel(repository, store, appLinksFor(), SavedStateHandle())
        val staging = AppConfiguration.Ready(AppEnvironment.STAGING, "https://staging.example.com")
        compose.setContent {
            AppTheme {
                Box(Modifier.fillMaxSize()) {
                    ProfileMainScreen(user, "en", auth, onSignOut = {}, onEdit = onEdit, onSettings = onSettings, onLinkedAccounts = {}, onSecurity = {}, onDevices = {})
                    EnvironmentBadge(staging, AppVersion(1, 0, 0), Modifier.align(Alignment.TopEnd))
                }
            }
        }
    }
}
