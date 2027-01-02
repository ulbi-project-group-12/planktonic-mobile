package app.mobile

import app.mobile.api.apis.SearchApi
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.di.AppModule
import app.mobile.search.SearchFilters
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import java.time.LocalDate
import java.time.ZoneId

/** The `date-time` of the server's contract (openapi.json): seconds always, and no seconds in an offset. */
private val SERVER_TIME = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:\d{2})""")

/** The address that the app's own Retrofit makes of the dates of a search. */
class SearchQueryTest {
    private fun sent(zone: String, filters: SearchFilters): HttpUrl {
        var url: HttpUrl? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            url = chain.request().url
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503).message("").body("".toResponseBody()).build()
        }.build()
        val api = AppModule.publicRetrofit(AppConfiguration.Ready(AppEnvironment.PROD, "https://app.example.com"), client).create(SearchApi::class.java)
        val (from, to) = filters.apiInterval(ZoneId.of(zone))
        runBlocking {
            try {
                api.searchMessages(slug = "acme", q = "ship", from = from, to = to)
            } catch (_: HttpException) {
                // Only the address matters here.
            }
        }
        return url!!
    }

    private fun times(url: HttpUrl) = listOf(url.queryParameter("from")!!, url.queryParameter("to")!!)

    @Test
    fun aMidnightHasItsSeconds() {
        val day = LocalDate.of(2026, 12, 1)
        assertEquals(listOf("2026-11-30T21:00:00Z", "2026-12-01T21:00:00Z"), times(sent("+03:00", SearchFilters(from = day, to = day))))
        assertEquals(listOf("2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z"), times(sent("Z", SearchFilters(from = day, to = day))))
    }

    @Test
    fun anOffsetWithSecondsIsSentInUtc() {
        // Moscow was 2:30:17 ahead of Greenwich then.
        val day = LocalDate.of(1900, 3, 1)
        val times = times(sent("Europe/Moscow", SearchFilters(from = day, to = day)))
        assertEquals("1900-02-28T21:29:43Z", times.first())
        assertTrue("$times", times.all(SERVER_TIME::matches))
    }
}
