package app.mobile.api

import app.mobile.api.apis.SearchApi
import app.mobile.api.infrastructure.Serializer
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.UUID

/** `channelIds` takes one id or a list: the client sends the ids, not the name of a class (UL-782). */
class SearchChannelsQueryTest {
    @Test
    fun repeatsTheKeyForEachChannel() {
        var url: HttpUrl? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            url = chain.request().url
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503).message("")
                .body("".toResponseBody()).build()
        }.build()
        val api = Retrofit.Builder().baseUrl("http://localhost/").client(client)
            .addConverterFactory(Serializer.kotlinxSerializationJson.asConverterFactory("application/json".toMediaType()))
            .build().create(SearchApi::class.java)
        val ids = List(2) { UUID.randomUUID() }

        runBlocking {
            try {
                api.searchMessages(slug = "acme", q = "ship", channelIds = ids)
            } catch (_: HttpException) {
                // The answer does not matter here, only the address.
            }
        }

        assertEquals(ids.map { it.toString() }, url?.queryParameterValues("channelIds"))
    }
}
