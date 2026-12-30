package app.mobile

import app.mobile.network.ClientHeadersInterceptor
import app.mobile.network.UpdateRequiredInterceptor
import app.mobile.version.AppVersion
import app.mobile.version.MobileConfig
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The interceptors in a real OkHttp chain; the last interceptor answers instead of a server. */
class NetworkInterceptorsTest {
    private var seen: Request? = null

    private fun server(code: Int, body: String) = Interceptor { chain ->
        seen = chain.request()
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private fun call(client: OkHttpClient): Response =
        client.newCall(Request.Builder().url("http://10.0.2.2:3001/api/me").build()).execute()

    @Test
    fun everyRequestNamesThePlatformAndVersion() {
        val client = OkHttpClient.Builder()
            .addInterceptor(ClientHeadersInterceptor(AppVersion(1, 4, 0)))
            .addInterceptor(server(200, "{}"))
            .build()
        call(client).close()

        assertEquals("android", seen?.header("X-Client"))
        assertEquals("1.4.0", seen?.header("X-App-Version"))
    }

    /** The api's `parseUserAgent` reads `Android (\\d+)`; without a number it must not find the word Linux either. */
    @Test
    fun theUserAgentNamesTheSystemAndNothingElseOfTheDevice() {
        for ((release, expected) in listOf("16" to "app/1.4.0 (Android 16)", "8.1.0" to "app/1.4.0 (Android 8)", "Б" to "app/1.4.0 (Android)", null to "app/1.4.0 (Android)")) {
            val client = OkHttpClient.Builder()
                .addInterceptor(ClientHeadersInterceptor(AppVersion(1, 4, 0), release))
                .addInterceptor(server(200, "{}"))
                .build()
            call(client).close()
            assertEquals(expected, seen?.header("User-Agent"))
        }
    }

    @Test
    fun a426IsRecordedAndStillReachesTheCaller() {
        val recorded = mutableListOf<MobileConfig>()
        val client = OkHttpClient.Builder()
            .addInterceptor(UpdateRequiredInterceptor { recorded += it })
            .addInterceptor(server(426, fixture("app-update-required.json").replace("\"ios\"", "\"android\"")))
            .build()
        val response = call(client)

        assertEquals(426, response.code)
        assertTrue(response.body.string().contains("app.update_required"))
        assertEquals(listOf(MobileConfig("1.10.0", "https://apps.apple.com/app/id0000000000")), recorded)
    }

    @Test
    fun anAnswerForAnotherPlatformOrAnUnreadableBodyIsIgnored() {
        val recorded = mutableListOf<MobileConfig>()
        for (body in listOf(fixture("app-update-required.json"), "not json", "{}")) {
            val client = OkHttpClient.Builder()
                .addInterceptor(UpdateRequiredInterceptor { recorded += it })
                .addInterceptor(server(426, body))
                .build()
            call(client).close()
        }
        assertEquals(emptyList<MobileConfig>(), recorded)
    }

    @Test
    fun otherStatusesAreLeftAlone() {
        val recorded = mutableListOf<MobileConfig>()
        val client = OkHttpClient.Builder()
            .addInterceptor(UpdateRequiredInterceptor { recorded += it })
            .addInterceptor(server(400, fixture("app-update-required.json")))
            .build()
        call(client).close()
        assertEquals(emptyList<MobileConfig>(), recorded)
    }

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name)) { "fixture $name" }
            .use { it.readBytes().toString(Charsets.UTF_8) }
}
