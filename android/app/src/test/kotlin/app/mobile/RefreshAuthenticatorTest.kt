package app.mobile

import app.mobile.api.models.AuthRefresh200Response
import app.mobile.auth.BearerTokenInterceptor
import app.mobile.auth.RefreshAuthenticator
import app.mobile.auth.TokenRefresher
import app.mobile.auth.Tokens
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The bearer interceptor and the authenticator in a real OkHttp client against a minimal HTTP server
 * on a loopback socket: 401 unless the request carries the currently valid token. Every response
 * closes its connection, so each try (the first and the authenticator's retry) is a request of its own.
 */
class RefreshAuthenticatorTest {
    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val accepted: MutableList<Socket> = Collections.synchronizedList(mutableListOf())

    private val sentTokens: MutableList<String?> = Collections.synchronizedList(mutableListOf())

    @Volatile
    private var validToken = "a2"

    /** Runs when a request has arrived, before it is answered. */
    @Volatile
    private var onRequest: () -> Unit = {}

    init {
        Thread {
            while (!listener.isClosed) {
                try {
                    val socket = listener.accept()
                    accepted += socket
                    Thread { answer(socket) }.apply { isDaemon = true }.start()
                } catch (_: IOException) {
                    // Closed after the test.
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** Reads one request's head (a GET has no body) and answers 200 or 401 by its bearer token. */
    private fun answer(socket: Socket) {
        try {
            socket.use {
                val reader = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                var token: String? = null
                while (true) {
                    val line = reader.readLine() ?: return
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0 && line.substring(0, colon).equals("Authorization", ignoreCase = true)) {
                        token = line.substring(colon + 1).trim().removePrefix("Bearer ")
                    }
                }
                sentTokens += token
                onRequest()
                val status = if (token == validToken) "200 OK" else "401 Unauthorized"
                val response = "HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
                    "Content-Length: 2\r\nConnection: close\r\n\r\n{}"
                it.getOutputStream().apply { write(response.toByteArray(Charsets.ISO_8859_1)); flush() }
            }
        } catch (_: IOException) {
            // The client went away; the test's assertions report what matters.
        }
    }

    @After
    fun closeListener() {
        listener.close()
        accepted.toList().forEach(Socket::close)
    }

    private val url get() = "http://127.0.0.1:${listener.localPort}/api/auth/me"

    private fun client(store: MemoryTokenStore, api: FakeRefreshApi) =
        OkHttpClient.Builder()
            .addInterceptor(BearerTokenInterceptor(store))
            .authenticator(RefreshAuthenticator(TokenRefresher(store, api)))
            .build()

    private fun get(client: OkHttpClient, request: Request = Request.Builder().url(url).build()) =
        client.newCall(request).execute().use { it.code }

    @Test
    fun anExpiredTokenIsRefreshedOnceAndTheRequestRetried() {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { AuthRefresh200Response(accessToken = "a2", refreshToken = "r2") }

        assertEquals(200, get(client(store, api)))
        assertEquals(listOf<String?>("a1", "a2"), sentTokens.toList())
        assertEquals(listOf<String?>("r1"), api.sent)
    }

    @Test
    fun concurrentRequestsWithTheExpiredTokenTriggerASingleRefresh() {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi {
            Thread.sleep(100) // keep the refresh in flight while the others get their 401
            AuthRefresh200Response(accessToken = "a2", refreshToken = "r2")
        }
        val client = client(store, api)
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val codes = (1..4).map { pool.submit<Int> { start.await(); get(client) } }
        start.countDown()

        assertEquals(List(4) { 200 }, codes.map { it.get(10, TimeUnit.SECONDS) })
        assertEquals(listOf<String?>("r1"), api.sent)
        pool.shutdown()
    }

    @Test
    fun aRequestWithoutASessionIsNeverRefreshed() {
        val api = FakeRefreshApi { error("must not refresh") }

        assertEquals(401, get(client(MemoryTokenStore(), api)))
        assertEquals(emptyList<String?>(), api.sent)
    }

    @Test
    fun aRefreshThatDoesNotHelpIsNotRetriedAgain() {
        validToken = "never"
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { AuthRefresh200Response(accessToken = "a2", refreshToken = "r2") }

        assertEquals(401, get(client(store, api)))
        assertEquals(listOf<String?>("a1", "a2"), sentTokens.toList())
    }

    @Test
    fun aRequestOfAnEarlierSignInIsNeverRepeatedWithTheNewToken() {
        validToken = "b1"
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { error("must not refresh") }
        // The user signs in to another account while the request is out.
        onRequest = { store.save(Tokens("b1", "s1")) }

        assertEquals(401, get(client(store, api)))
        assertEquals(listOf<String?>("a1"), sentTokens.toList())
        assertEquals(Tokens("b1", "s1"), store.tokens.value)
    }
}
