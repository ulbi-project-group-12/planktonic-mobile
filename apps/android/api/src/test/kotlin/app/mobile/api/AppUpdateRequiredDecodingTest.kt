package app.mobile.api

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.AppUpdateRequiredResponse
import app.mobile.api.models.MobilePlatform
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.URI

/**
 * Decodes the shared 426 fixture of the minimum app version (UL-493) with the generated model. Any
 * route can answer it, so the app decodes it in one place, by `code`; the contracts package checks
 * the same fixture against its zod schema.
 */
class AppUpdateRequiredDecodingTest {
    private val json = Serializer.kotlinxSerializationJson

    @Test
    fun decodesTheUpdateRequiredBody() {
        val text = checkNotNull(javaClass.classLoader.getResourceAsStream("app-update-required.json"))
            .use { it.readBytes().toString(Charsets.UTF_8) }
        val body = json.decodeFromString<AppUpdateRequiredResponse>(text)

        assertEquals(426, body.statusCode)
        assertEquals(AppUpdateRequiredResponse.Code.APP_PERIOD_UPDATE_REQUIRED, body.code)
        assertEquals(MobilePlatform.IOS, body.platform)
        assertEquals("1.10.0", body.minVersion)
        assertEquals(URI("https://apps.apple.com/app/id0000000000"), body.storeUrl)
    }
}
