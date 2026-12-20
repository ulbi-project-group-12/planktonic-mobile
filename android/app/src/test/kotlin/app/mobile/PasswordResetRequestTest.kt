package app.mobile

import app.mobile.auth.AuthResult
import app.mobile.auth.PasswordResetRepository
import app.mobile.auth.TokenRefresher
import app.mobile.auth.Tokens
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.di.AppModule
import app.mobile.version.AppVersion
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The reset over the app's own clients, Retrofit and converter (AppModule) against a loopback server (UL-813). */
class PasswordResetRequestTest {
    private class Received(val path: String, val headers: Map<String, String>, val body: String)

    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val received: MutableList<Received> = Collections.synchronizedList(mutableListOf())

    /** Status and body by path. */
    @Volatile
    private var answers: Map<String, Pair<Int, String>> = emptyMap()

    /** Runs before each answer. */
    @Volatile
    private var beforeAnswer: (path: String) -> Unit = {}

    init {
        Thread {
            while (!listener.isClosed) {
                try {
                    listener.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val path = (reader.readLine() ?: return@use).split(' ')[1]
                        val headers = generateSequence { reader.readLine()?.ifEmpty { null } }
                            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                        val body = String(CharArray(headers["content-length"]?.toInt() ?: 0) { reader.read().toChar() })
                        received += Received(path, headers, body)
                        beforeAnswer(path)
                        val (status, answer) = answers[path] ?: (404 to "{}")
                        socket.getOutputStream().write(
                            "HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${answer.length}\r\nConnection: close\r\n\r\n$answer"
                                .toByteArray(Charsets.ISO_8859_1),
                        )
                    }
                } catch (_: IOException) {
                    // The client went away, or the test is over.
                }
            }
        }.apply { isDaemon = true }.start()
    }

    @After
    fun closeListener() = listener.close()

    private val store = MemoryTokenStore(Tokens("a1", "r1"))

    private val repository by lazy {
        val configuration = AppConfiguration.Ready(AppEnvironment.DEV, "http://127.0.0.1:${listener.localPort}")
        val base = AppModule.baseClient(checkNotNull(AppVersion.parse("1.2.3")), { FakeMobileConfigRepository() }, CoroutineScope(Dispatchers.Unconfined))
        val session = AppModule.sessionRetrofit(configuration, base, store, TokenRefresher(store, AppModule.refreshApi(configuration, base)))
        PasswordResetRepository(AppModule.passwordResetApi(AppModule.publicRetrofit(configuration, base)), AppModule.meApi(session), store.signIns)
    }

    private val request = "/api/auth/password-reset/request"
    private val confirm = "/api/auth/password-reset/confirm"

    @Test
    fun bothRequestsGoOutWithoutTheSessionAndOutliveASignInChange() = runBlocking {
        answers = mapOf(request to (202 to """{"expiresInMinutes":30}"""), confirm to (200 to """{"status":"password_reset"}"""))
        var signIns = 1
        beforeAnswer = { signIns += 1; store.save(Tokens("a$signIns", "r$signIns")) }
        var minutes = 0

        // Also from work that belongs to a sign-in.
        val results = listOf(
            repository.request(" ada@example.com ") { minutes = it },
            repository.confirm("t1", "p1", "p2"),
        )
        store.save(null)
        val signedOut = repository.confirm("t1", "p1", "p2")

        assertEquals(List(3) { AuthResult.Success }, results + signedOut)
        assertEquals(30, minutes)
        assertEquals(listOf(request, confirm, confirm), received.map { it.path })
        assertEquals("""{"email":"ada@example.com"}""", received[0].body)
        assertEquals("""{"confirmPassword":"p2","password":"p1","token":"t1"}""", received[1].body)
        assertEquals(List(3) { null }, received.map { it.headers["authorization"] })
        assertEquals(List(3) { "android" }, received.map { it.headers["x-client"] })
    }

    @Test
    fun aRefusalIsReadFromTheAnswer() = runBlocking {
        answers = mapOf(confirm to (410 to """{"statusCode":410,"code":"auth.password_reset_invalid"}"""), request to (503 to """{"code":"auth.password_reset_unavailable"}"""))
        assertEquals(AuthResult.LinkExpired, repository.confirm("t1", "p1", "p1"))
        assertEquals(AuthResult.PasswordResetUnavailable, repository.request("a@b.c") {})
        answers = mapOf(confirm to (200 to "<html>"))
        assertEquals(AuthResult.Unavailable, repository.confirm("t1", "p1", "p1"))
    }

    @Test
    fun aSessionTheResetEndedIsSignedOutOnceByItsRejectedRefresh() = runBlocking {
        answers = mapOf("/api/auth/me" to (401 to "{}"), "/api/auth/refresh" to (401 to "{}"))
        val ended = mutableListOf<Int?>()
        assertNull(repository.standingAccount())
        ended += store.signIns.current
        assertNull(repository.standingAccount())

        assertNull(store.tokens.value)
        assertEquals(listOf<Int?>(null), ended)
        assertEquals("asked once, refreshed once, and no logout", listOf("/api/auth/me", "/api/auth/refresh"), received.map { it.path })
    }

    @Test
    fun aSessionThatStandsOrCannotBeAskedStays() = runBlocking {
        answers = mapOf("/api/auth/me" to (200 to """{"id":"00000000-0000-4000-8000-000000000001","email":"ada@example.com","name":"Ada","emailVerified":true,"locale":"en","tz":"UTC"}"""))
        assertEquals("ada@example.com", repository.standingAccount())
        assertEquals("Bearer a1", received.single().headers["authorization"])
        answers = mapOf("/api/auth/me" to (503 to "{}"))
        assertNull(repository.standingAccount())
        listener.close()
        assertNull(repository.standingAccount())
        assertEquals(Tokens("a1", "r1"), store.tokens.value)
    }
}
