package app.mobile

import app.mobile.auth.AppleAndroidApi
import app.mobile.auth.EmailLinkSignInApi
import app.mobile.auth.GoogleApi
import app.mobile.auth.PasskeyApi
import app.mobile.auth.PasskeySignInApi
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.di.AppModule
import app.mobile.push.PushDevicesApi
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Retrofit looks for the converters of a method at its first call, so a type without a serializer
 * fails there, before anything is sent (UL-815). Here the app's own Retrofit builds every method of
 * every API at once, also of those the app does not call yet.
 */
class ApiMethodsTest {
    private val retrofit = AppModule.publicRetrofit(AppConfiguration.Ready(AppEnvironment.DEV, "http://localhost"), OkHttpClient())
        .newBuilder().validateEagerly(true).build()

    private fun failures(apis: List<Class<*>>) = apis.mapNotNull { api ->
        runCatching { retrofit.create(api) }.exceptionOrNull()?.let { "${api.simpleName}: ${it.message}" }
    }

    @Test
    fun everyGeneratedMethodCanBeCalled() {
        val files = File("../api/src/main/kotlin/app/mobile/api/apis").listFiles().orEmpty()
        val apis = files.map { Class.forName("app.mobile.api.apis.${it.nameWithoutExtension}") }

        assertTrue("no generated API found", apis.isNotEmpty())
        assertEquals(emptyList<String>(), failures(apis))
    }

    @Test
    fun everyHandWrittenMethodCanBeCalled() {
        val apis = listOf(
            AppleAndroidApi::class.java, EmailLinkSignInApi::class.java, GoogleApi::class.java,
            PasskeyApi::class.java, PasskeySignInApi::class.java, PushDevicesApi::class.java,
        )

        assertEquals(emptyList<String>(), failures(apis))
    }
}
