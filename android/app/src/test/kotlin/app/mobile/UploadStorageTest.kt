package app.mobile

import app.mobile.files.OkHttpUploadStorage
import app.mobile.files.StorageRefusedException
import app.mobile.auth.AskedSignIn
import app.mobile.auth.TokenRefresher
import app.mobile.auth.sessionClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The PUT as the storage sees it, over real HTTP on the loopback (UL-615). */
class UploadStorageTest {
    @get:Rule
    val folder = TemporaryFolder()
    private lateinit var server: HttpServer
    private var status = 200
    private var location: String? = null
    private val headers = mutableListOf<Map<String, List<String>>>()
    private var received = ByteArray(0)
    private val arrived = CountDownLatch(1)
    private var hold: CountDownLatch? = null

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            headers += exchange.requestHeaders.mapKeys { it.key.lowercase() }
            received = exchange.requestBody.readBytes()
            arrived.countDown()
            hold?.await(10, TimeUnit.SECONDS)
            location?.let { exchange.responseHeaders.add("Location", it) }
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        server.executor = Executors.newCachedThreadPool()
        server.start()
    }

    @After
    fun stop() {
        hold?.countDown()
        server.stop(0)
        (server.executor as ExecutorService).shutdownNow()
    }

    private val url get() = "http://127.0.0.1:${server.address.port}/object?signature=s"

    @Test
    fun theFileGoesWithExactlyTheSignedHeaders() = runBlocking {
        val bytes = ByteArray(200_000) { it.toByte() }
        val file = folder.newFile().apply { writeBytes(bytes) }
        val sent = mutableListOf<Long>()

        OkHttpUploadStorage().put(url, "text/plain", file) { sent += it }

        val seen = headers.single()
        assertArrayEquals(bytes, received)
        assertEquals("no charset added", listOf("text/plain"), seen["content-type"])
        assertEquals(listOf("200000"), seen["content-length"])
        assertNull(seen["transfer-encoding"])
        assertNull(seen["authorization"])
        assertNull(seen["cookie"])
        assertEquals(0L, sent.first())
        assertEquals(200_000L, sent.last())
        assertEquals(sent.sorted(), sent)
    }

    @Test
    fun anyAnswerButASuccessIsARefusalWithItsStatus() = runBlocking {
        val file = folder.newFile().apply { writeText("x") }
        for (answer in listOf(403, 500)) {
            status = answer
            val refused = runCatching { OkHttpUploadStorage().put(url, "text/plain", file) {} }.exceptionOrNull()
            assertEquals(answer, (refused as StorageRefusedException).status)
        }
    }

    @Test
    fun aRedirectIsNotFollowed() = runBlocking {
        status = 307
        location = "/elsewhere"
        val refused = runCatching { OkHttpUploadStorage().put(url, "text/plain", folder.newFile().apply { writeText("x") }) {} }.exceptionOrNull()

        assertEquals(307, (refused as StorageRefusedException).status)
        assertEquals(1, headers.size)
    }

    @Test
    fun onlyCompleteWaitsLongForItsAnswer() {
        val waits = mutableListOf<Int>()
        val base = OkHttpClient.Builder().addNetworkInterceptor { chain ->
            waits += chain.readTimeoutMillis()
            chain.proceed(chain.request())
        }.build()
        val store = signedInStore()
        val client = sessionClient(base, store, TokenRefresher(store, FakeRefreshApi { error("not used") }))
        for (path in listOf("api/v1/files/1/complete", "api/v1/files/upload-url")) {
            val request = Request.Builder().url("http://127.0.0.1:${server.address.port}/$path")
                .tag(AskedSignIn::class.java, AskedSignIn(store.current.signIn)).build()
            client.newCall(request).execute().close()
        }
        assertEquals(listOf(60_000, 10_000), waits)
    }

    @Test
    fun aCancelledPutEndsAtOnce() = runBlocking {
        hold = CountDownLatch(1)
        val file = folder.newFile().apply { writeText("x") }
        val put = async(Dispatchers.Default) { OkHttpUploadStorage().put(url, "text/plain", file) {} }
        assertTrue(arrived.await(10, TimeUnit.SECONDS))

        val before = System.nanoTime()
        put.cancelAndJoin()

        assertTrue("does not wait for the answer", System.nanoTime() - before < TimeUnit.SECONDS.toNanos(5))
    }
}
