package app.mobile

import android.app.Application
import androidx.lifecycle.viewModelScope
import app.mobile.auth.AuthRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.SignOutHook
import app.mobile.auth.TokenRefresher
import app.mobile.auth.Tokens
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.di.AppModule
import app.mobile.version.AppVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * The sign-out over the app's own clients, Retrofit and converter (AppModule) against a server on a
 * loopback socket (UL-815): [FakeLogoutApi] skips all of them, so it cannot show that a request is sent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SignOutRequestTest {
    private class Received(val line: String, val headers: Map<String, String>, val body: String)

    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val received: MutableList<Received> = Collections.synchronizedList(mutableListOf())

    /** What follows `HTTP/1.1 `; null closes the connection without an answer. */
    @Volatile
    private var answer: String? = null

    /** A permit per request that has arrived; the server answers once [release] is open. */
    private val arrived = Semaphore(0)

    @Volatile
    private var release = CountDownLatch(0)

    init {
        Thread {
            while (!listener.isClosed) {
                try {
                    listener.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val line = reader.readLine() ?: return@use
                        val headers = generateSequence { reader.readLine()?.ifEmpty { null } }
                            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                        val body = String(CharArray(headers["content-length"]?.toInt() ?: 0) { reader.read().toChar() })
                        received += Received(line, headers, body)
                        arrived.release()
                        release.await()
                        answer?.let { socket.getOutputStream().write("HTTP/1.1 $it".toByteArray(Charsets.ISO_8859_1)) }
                    }
                } catch (_: IOException) {
                    // The client went away, or the test is over.
                }
            }
        }.apply { isDaemon = true }.start()
    }

    @After
    fun closeListener() {
        release.countDown()
        listener.close()
    }

    private fun response(status: String, body: String) =
        "$status\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"

    private val store = MemoryTokenStore()
    private val users = FakeCurrentUserDao()
    private var purges = 0

    private fun repository(): AuthRepository {
        val configuration = AppConfiguration.Ready(AppEnvironment.DEV, "http://127.0.0.1:${listener.localPort}")
        val base = AppModule.baseClient(checkNotNull(AppVersion.parse("1.2.3")), { FakeMobileConfigRepository() }, CoroutineScope(Dispatchers.Unconfined))
        val session = AppModule.sessionRetrofit(configuration, base, store, TokenRefresher(store, AppModule.refreshApi(configuration, base)))
        return AuthRepository(
            store, users, FakeLoginApi { error("not used") }, FakeRegisterApi(), SessionApi(FakeMeApi { me() }), FakeEmailVerificationApi(),
            SessionApi(FakeEmailVerificationApi()), AppModule.logoutApi(session), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
            SessionApi(FakeUsersApi()), FakeAppLanguage(), setOf(SignOutHook { purges += 1 }), store.signIns,
        )
    }

    /** Signs out of a1/r1 and checks that nothing of it is left on the device. */
    private fun signOut() = runBlocking {
        val repository = repository()
        repository.beginSession(Tokens("a1", "r1"))
        assertTrue(repository.signOut())
        assertNull(store.tokens.value)
        assertNull(users.user.value)
    }

    private val logged get() = ShadowLog.getLogsForTag("AuthRepository").map { it.msg }

    @Test
    fun theServerGetsTheRefreshTokenOfTheEndingSession() {
        answer = response("200 OK", "{}")

        signOut()

        val request = received.single()
        assertEquals("POST /api/auth/logout HTTP/1.1", request.line)
        assertEquals("""{"refreshToken":"r1"}""", request.body)
        assertEquals("android", request.headers["x-client"])
        assertEquals("the answer was read", emptyList<String>(), logged)
    }

    @Test
    fun anAnswerThatChangedLaterIsStillASuccess() {
        val bodies = listOf("", """{"endedAt":"2027-01-01"}""", "<html>")
        for (body in bodies) {
            answer = response("200 OK", body)
            signOut()
        }
        answer = "204 No Content\r\nConnection: close\r\n\r\n"
        signOut()

        assertEquals(bodies.size + 1, received.size)
        assertEquals(emptyList<String>(), logged)
    }

    @Test
    fun aRefusedLogoutStillEndsTheLocalSessionAndIsLogged() {
        for (status in listOf("400 Bad Request", "503 Service Unavailable")) {
            answer = response(status, "{}")
            signOut()
        }

        assertEquals(2, received.size)
        assertEquals(2, logged.size)
        assertFalse("a token in $logged", logged.any { "r1" in it || "a1" in it })
    }

    @Test
    fun aRejectedSessionEndsOnce() {
        // The logout's 401 starts a refresh, whose 401 ends the session before the sign-out does.
        answer = response("401 Unauthorized", "{}")

        signOut()

        assertEquals(listOf("/api/auth/logout", "/api/auth/refresh"), received.map { it.line.split(' ')[1] })
        assertEquals("once before the sign-in, once after the sign-out", 2, purges)
    }

    @Test
    fun aScreenClosedDuringTheRequestDoesNotStopTheSignOut() = closedScreen(afterTheRequest = true)

    @Test
    fun aScreenClosedRightAfterTheTapDoesNotStopTheSignOut() = closedScreen(afterTheRequest = false)

    /** The real view model, with a server that takes the logout and never answers. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun closedScreen(afterTheRequest: Boolean) {
        release = CountDownLatch(1)
        Dispatchers.setMain(StandardTestDispatcher())
        try {
            runTest {
                val repository = repository()
                repository.beginSession(Tokens("a1", "r1"))
                purges = 0
                val viewModel = authViewModel(repository, store)
                runCurrent()

                viewModel.signOut()
                if (afterTheRequest) {
                    runCurrent()
                    assertTrue("no request", arrived.tryAcquire(10, TimeUnit.SECONDS))
                }
                viewModel.viewModelScope.cancel()
                advanceTimeBy(9_000)
                assertEquals("the request still has its time", Tokens("a1", "r1"), store.tokens.value)
                assertTrue("no request", afterTheRequest || arrived.tryAcquire(10, TimeUnit.SECONDS))
                advanceTimeBy(1_001)

                assertNull(store.tokens.value)
                assertNull(users.user.value)
                assertEquals(1, purges)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aLogoutWithoutAnAnswerIsLogged() = runTest {
        release = CountDownLatch(1)
        val repository = repository()
        repository.beginSession(Tokens("a1", "r1"))

        assertTrue(repository.signOut())

        assertEquals(10_000, testScheduler.currentTime)
        assertEquals(listOf("logout: no answer in 10 s"), logged)
    }

    @Test
    fun withoutAnAnswerTheLocalSessionStillEnds() {
        signOut()
        assertTrue("the request was sent", received.isNotEmpty())

        listener.close()
        signOut()

        assertEquals("offline is expected", emptyList<String>(), logged)
    }
}
