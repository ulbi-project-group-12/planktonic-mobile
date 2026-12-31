package app.mobile

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import dagger.hilt.android.internal.managers.ApplicationComponentManager
import dagger.hilt.android.internal.modules.ApplicationContextModule
import dagger.hilt.internal.GeneratedComponentManagerHolder
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app's own dependencies, without what [MobileApplication] starts (realtime, push, sync). */
class IdleApplication : Application(), GeneratedComponentManagerHolder {
    private val components = ApplicationComponentManager {
        DaggerMobileApplication_HiltComponents_SingletonC.builder().applicationContextModule(ApplicationContextModule(this)).build()
    }

    override fun componentManager() = components

    override fun generatedComponent(): Any = components.generatedComponent()
}

/** Android's key store with nothing in it: the JVM has none, and the token store opens it when it is made. */
class EmptyKeyStore : KeyStoreSpi() {
    override fun engineGetKey(alias: String?, password: CharArray?): Key? = null
    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
    override fun engineGetCertificate(alias: String?): Certificate? = null
    override fun engineGetCreationDate(alias: String?): Date? = null
    override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<Certificate>?) = unused()
    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<Certificate>?) = unused()
    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = unused()
    override fun engineDeleteEntry(alias: String?) = unused()
    override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
    override fun engineContainsAlias(alias: String?) = false
    override fun engineSize() = 0
    override fun engineIsKeyEntry(alias: String?) = false
    override fun engineIsCertificateEntry(alias: String?) = false
    override fun engineGetCertificateAlias(cert: Certificate?): String? = null
    override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
    override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
}

internal class EmptyKeyStoreProvider : Provider("AndroidKeyStore", 1.0, "") {
    init {
        putService(object : Service(this, "KeyStore", "AndroidKeyStore", EmptyKeyStore::class.java.name, null, null) {
            override fun newInstance(constructorParameter: Any?): Any = EmptyKeyStore()
        })
    }
}

/** The real activity takes the links it is opened with (UL-813); it is never shown, so no screen starts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = IdleApplication::class)
class MainActivityTest {
    @Before
    fun addKeyStore() {
        Security.addProvider(EmptyKeyStoreProvider())
    }

    @After
    fun removeKeyStore() = Security.removeProvider("AndroidKeyStore")

    // The debug build's api host (DEV_API_URL).
    private fun link() = Intent(Intent.ACTION_VIEW, Uri.parse("https://${Uri.parse(BuildConfig.DEV_API_URL).host}/reset-password#$LINK_TOKEN"))

    private val MainActivity.token get() = appLinks.resetLink.value?.token

    @Test
    fun aNewActivityTakesTheLinkItIsStartedWith() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, link()).create().get()
        assertEquals(LINK_TOKEN, activity.token)
        assertNull("cleared from the intent it keeps", activity.intent.data)
    }

    @Test
    fun aRecreatedActivityLeavesTheLinkHandledBefore() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, link()).create(Bundle()).get()
        assertNull(activity.token)
    }

    @Test
    fun aRunningActivityTakesANewLink() {
        val running = Robolectric.buildActivity(MainActivity::class.java).create()
        assertNull(running.get().token)
        val intent = link()
        running.newIntent(intent)
        assertEquals(LINK_TOKEN, running.get().token)
        assertNull("cleared from the intent it keeps", intent.data)
    }

    /** The invitation to a private channel goes the same way (UL-621). */
    @Test
    fun anInvitationLinkIsTakenOnce() {
        val path = "/channel-invite/team/${idOf("secret")}/${idOf("invite")}"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://${Uri.parse(BuildConfig.DEV_API_URL).host}$path"))
        val running = Robolectric.buildActivity(MainActivity::class.java).create()
        assertNull(running.get().pendingChannelInvite.opened.value)

        running.newIntent(intent)

        assertEquals("team", running.get().pendingChannelInvite.opened.value?.link?.slug)
        assertNull("cleared from the intent it keeps", intent.data)
    }
}
