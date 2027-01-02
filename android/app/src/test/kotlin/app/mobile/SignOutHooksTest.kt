package app.mobile

import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.DeviceSessions
import app.mobile.auth.LinkedAccounts
import app.mobile.auth.PasskeySettings
import app.mobile.auth.SignOutHook
import app.mobile.auth.TwoFactorSettings
import app.mobile.workspace.WorkspaceMembersRepository
import java.lang.reflect.Proxy
import java.security.Security
import javax.inject.Provider
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit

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

    private fun hooks(): Set<*> {
        val component = ApplicationProvider.getApplicationContext<IdleApplication>().generatedComponent()
        // Dagger's own method for the set; it has no public way out.
        return component.javaClass.getDeclaredMethod("setOfSignOutHook").apply { isAccessible = true }.invoke(component) as Set<*>
    }

    private fun field(of: Any, name: String): Any = of.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(of)!!

    /** Whether the client under the `SessionApi` in [name] sends a request again by itself. */
    private fun repeats(owner: Any, name: String): Boolean {
        val handler = Proxy.getInvocationHandler(field(field(owner, name), "api"))
        val retrofit = handler.javaClass.declaredFields.onEach { it.isAccessible = true }.firstNotNullOf { it.get(handler) as? Retrofit }
        return (field(retrofit.callFactory(), "calls") as OkHttpClient).retryOnConnectionFailure
    }

    /** Without its mark a parameter gets the other client, and nothing says so. */
    @Test
    fun theChangesGetTheClientThatSendsOnce() {
        val hooks = hooks()
        val twoFactor = hooks.first { it is TwoFactorSettings } as TwoFactorSettings
        for ((owner, change, read) in listOf(
            Triple(twoFactor, "changeApi", "api"),
            Triple(twoFactor.reauthentication, "proofApi", "api"),
            Triple(hooks.first { it is DeviceSessions }!!, "endApi", "api"),
            Triple(hooks.first { it is LinkedAccounts }!!, "unlinkApi", "list"),
            Triple(hooks.first { it is PasskeySettings }!!, "removeApi", "api"),
            Triple(hooks.first { it is WorkspaceMembersRepository }!!, "changeApi", "api"),
            Triple(hooks.first { it is WorkspaceMembersRepository }!!, "ownershipApi", "api"),
        )) {
            assertFalse("${owner.javaClass.simpleName}.$change", repeats(owner, change))
            assertTrue("${owner.javaClass.simpleName}.$read", repeats(owner, read))
        }
    }

    /** It is no hook, so its provider is asked. */
    @Test
    fun addingPasskeysSendsOnce() {
        val component = ApplicationProvider.getApplicationContext<IdleApplication>().generatedComponent()
        val provider = generateSequence<Class<*>>(component.javaClass) { it.superclass }.flatMap { it.declaredFields.asSequence() }
            .first { it.name == "passkeyRepositoryProvider" }.apply { isAccessible = true }.get(component) as Provider<*>
        assertFalse(repeats(provider.get()!!, "api"))
    }

    @Test
    fun theAccountsScreensAreEmptiedAtASignOut() {
        val hooks = hooks()

        assertTrue(hooks.all { it is SignOutHook })
        assertTrue("DeviceSessions", hooks.any { it is DeviceSessions })
        assertTrue("TwoFactorSettings", hooks.any { it is TwoFactorSettings })
        assertTrue("LinkedAccounts", hooks.any { it is LinkedAccounts })
        assertTrue("PasskeySettings", hooks.any { it is PasskeySettings })
        assertTrue("WorkspaceMembersRepository", hooks.any { it is WorkspaceMembersRepository })
    }
}
