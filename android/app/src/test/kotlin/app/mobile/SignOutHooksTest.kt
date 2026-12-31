package app.mobile

import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.DeviceSessions
import app.mobile.auth.LinkedAccounts
import app.mobile.auth.SignOutHook
import app.mobile.auth.TwoFactorSettings
import java.security.Security
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The hooks as Hilt hands them to the sign-out: without its binding a class compiles, and what it holds of one
 * person stays for the next.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = IdleApplication::class)
class SignOutHooksTest {
    @Before
    fun addKeyStore() {
        Security.addProvider(EmptyKeyStoreProvider())
    }

    @After
    fun removeKeyStore() = Security.removeProvider("AndroidKeyStore")

    @Test
    fun theAccountsScreensAreEmptiedAtASignOut() {
        val component = ApplicationProvider.getApplicationContext<IdleApplication>().generatedComponent()
        // Dagger's own method for the set; it has no public way out.
        val hooks = component.javaClass.getDeclaredMethod("setOfSignOutHook").apply { isAccessible = true }.invoke(component) as Set<*>

        assertTrue(hooks.all { it is SignOutHook })
        assertTrue("DeviceSessions", hooks.any { it is DeviceSessions })
        assertTrue("TwoFactorSettings", hooks.any { it is TwoFactorSettings })
        assertTrue("LinkedAccounts", hooks.any { it is LinkedAccounts })
    }
}
