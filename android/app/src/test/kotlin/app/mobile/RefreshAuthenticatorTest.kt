package app.mobile

import kotlinx.coroutines.runBlocking
import app.mobile.api.apis.MessagesApi
import app.mobile.auth.AskedSignIn
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.data.local.CurrentUserEntity
import app.mobile.auth.SignInCalls
import app.mobile.auth.AuthResult
import app.mobile.auth.AuthRepository
import app.mobile.api.apis.UsersApi
import app.mobile.api.apis.RefreshApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.TokenPair
import app.mobile.auth.BearerTokenInterceptor
import app.mobile.chats.DrainResult
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import okhttp3.EventListener
import java.net.InetSocketAddress
import java.net.Proxy
import app.mobile.auth.RefreshAuthenticator
import app.mobile.auth.TokenRefresher
import app.mobile.auth.TokenStore
import app.mobile.auth.Tokens
import app.mobile.auth.refreshClient
import app.mobile.auth.sessionClient
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    /** The same for a refresh. */
    @Volatile
    private var onRefresh: () -> Unit = {}

    private val refreshes = AtomicInteger()

    /** False: the refresh route takes the request and never answers. */
    @Volatile
    private var refreshAnswers = true
    private val closing = CountDownLatch(1)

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

    /**
     * Reads one request and answers 200 or 401 by its bearer token; the refresh route answers with
     * the pair a2/r2.
     */
    private fun answer(socket: Socket) {
        try {
            socket.use {
                val reader = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val isRefresh = reader.readLine()?.startsWith("POST /api/auth/refresh") ?: return
                var token: String? = null
                var length = 0
                while (true) {
                    val line = reader.readLine() ?: return
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    val value = line.substring(colon + 1).trim()
                    when (line.substring(0, colon.coerceAtLeast(0)).lowercase()) {
                        "authorization" -> token = value.removePrefix("Bearer ")
                        "content-length" -> length = value.toInt()
                    }
                }
                repeat(length) { reader.read() }
                if (isRefresh) {
                    refreshes.incrementAndGet()
                    onRefresh()
                    if (refreshAnswers) reply(it, "200 OK", """{"accessToken":"a2","refreshToken":"r2"}""") else closing.await()
                    return
                }
                sentTokens += token
                onRequest()
                reply(it, if (token == validToken) "200 OK" else "401 Unauthorized", "{}")
            }
        } catch (_: IOException) {
            // The client went away; the test's assertions report what matters.
        }
    }

    private fun reply(socket: Socket, status: String, body: String) {
        val response = "HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        socket.getOutputStream().apply { write(response.toByteArray(Charsets.ISO_8859_1)); flush() }
    }

    @After
    fun closeListener() {
        closing.countDown()
        listener.close()
        accepted.toList().forEach(Socket::close)
    }

    private val url get() = "http://127.0.0.1:${listener.localPort}/api/auth/me"

    private fun client(store: MemoryTokenStore, api: FakeRefreshApi) =
        OkHttpClient.Builder()
            .addInterceptor(BearerTokenInterceptor(store))
            .authenticator(RefreshAuthenticator(TokenRefresher(store, api)))
            .build()

    /** A request started in the store's sign-in, as [SignInCalls] makes it. */
    private fun request(store: MemoryTokenStore) =
        Request.Builder().url(url).tag(AskedSignIn::class.java, AskedSignIn(store.current.signIn)).build()

    private fun get(client: OkHttpClient, request: Request) = client.newCall(request).execute().use { it.code }

    @Test
    fun anExpiredTokenIsRefreshedOnceAndTheRequestRetried() {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { TokenPair(accessToken = "a2", refreshToken = "r2") }

        assertEquals(200, get(client(store, api), request(store)))
        assertEquals(listOf<String?>("a1", "a2"), sentTokens.toList())
        assertEquals(listOf<String?>("r1"), api.sent)
    }

    @Test
    fun concurrentRequestsWithTheExpiredTokenTriggerASingleRefresh() {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi {
            Thread.sleep(100) // keep the refresh in flight while the others get their 401
            TokenPair(accessToken = "a2", refreshToken = "r2")
        }
        val client = client(store, api)
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val codes = (1..4).map { pool.submit<Int> { start.await(); get(client, request(store)) } }
        start.countDown()

        assertEquals(List(4) { 200 }, codes.map { it.get(10, TimeUnit.SECONDS) })
        assertEquals(listOf<String?>("r1"), api.sent)
        pool.shutdown()
    }

    @Test
    fun aRequestThatNamesNoSignInIsNotSent() {
        for (store in listOf(MemoryTokenStore(), MemoryTokenStore(Tokens("a1", "r1")))) {
            val api = FakeRefreshApi { error("must not refresh") }
            val failure = runCatching { get(client(store, api), Request.Builder().url(url).build()) }.exceptionOrNull()

            assertTrue("$failure", failure is SignInChangedException)
            assertEquals(emptyList<String?>(), sentTokens.toList() + api.sent)
        }
    }

    @Test
    fun aRefreshThatDoesNotHelpIsNotRetriedAgain() {
        validToken = "never"
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { TokenPair(accessToken = "a2", refreshToken = "r2") }

        assertEquals(401, get(client(store, api), request(store)))
        assertEquals(listOf<String?>("a1", "a2"), sentTokens.toList())
    }

    @Test
    fun aRequestOfAnEarlierSignInIsNeverRepeatedWithTheNewToken() {
        validToken = "b1"
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val api = FakeRefreshApi { error("must not refresh") }
        // The user signs in to another account while the request is out.
        onRequest = { store.save(Tokens("b1", "s1")) }

        assertEquals(401, get(client(store, api), request(store)))
        assertEquals(listOf<String?>("a1"), sentTokens.toList())
        assertEquals(Tokens("b1", "s1"), store.tokens.value)
    }

    /** The clients as the app builds them (AppModule), with the refresh going over HTTP too. */
    private fun appClient(store: MemoryTokenStore, base: OkHttpClient = OkHttpClient()): OkHttpClient {
        val api = Retrofit.Builder()
            .baseUrl("http://127.0.0.1:${listener.localPort}/")
            .client(refreshClient(base))
            .addConverterFactory(Serializer.kotlinxSerializationJson.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(RefreshApi::class.java)
        return sessionClient(base, store, TokenRefresher(store, api))
    }

    /** The answers of 8 parallel calls, in the order they ended. */
    private fun eightAtOnce(client: OkHttpClient, store: MemoryTokenStore): List<Int> {
        val codes = Collections.synchronizedList(mutableListOf<Int>())
        val done = CountDownLatch(8)
        repeat(8) {
            client.newCall(request(store)).enqueue(
                object : Callback {
                    override fun onResponse(call: Call, response: Response) {
                        response.use { codes += it.code }
                        done.countDown()
                    }

                    override fun onFailure(call: Call, e: IOException) {
                        done.countDown()
                    }
                },
            )
        }
        try {
            assertTrue("the calls never end", done.await(15, TimeUnit.SECONDS))
        } finally {
            client.dispatcher.cancelAll()
        }
        return codes.toList()
    }

    @Test
    fun moreExpiredCallsThanTheHostLimitStillGetTheirRefresh() {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val client = appClient(store)
        // The first 401s go out only when every place of the dispatcher is taken.
        val full = CountDownLatch(client.dispatcher.maxRequestsPerHost)
        onRequest = {
            full.countDown()
            full.await(10, TimeUnit.SECONDS)
        }

        assertEquals(List(8) { 200 }, eightAtOnce(client, store))
        assertEquals(1, refreshes.get())
        assertEquals(Tokens("a2", "r2"), store.tokens.value)
    }

    @Test
    fun aRefreshWithoutAnAnswerFailsTheCallsAndKeepsTheSession() {
        refreshAnswers = false
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val base = OkHttpClient.Builder().readTimeout(500, TimeUnit.MILLISECONDS).build()

        assertEquals(List(8) { 401 }, eightAtOnce(appClient(store, base), store))
        assertEquals(Tokens("a1", "r1"), store.tokens.value)
    }

    /** The profile writes over the app's own call factory and client; [users] holds the signed-in account. */
    private fun profileWrites(store: MemoryTokenStore, users: FakeCurrentUserDao, base: OkHttpClient): AuthRepository {
        val api = Retrofit.Builder()
            .baseUrl("http://127.0.0.1:${listener.localPort}/")
            .callFactory(SignInCalls(appClient(store, base)))
            .addConverterFactory(Serializer.kotlinxSerializationJson.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(UsersApi::class.java)
        return AuthRepository(
            store, users, FakeLoginApi { error("not used") }, FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }),
            FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
            SessionApi(api), FakeAppLanguage(), emptySet(), store.signIns,
        )
    }

    /** Another account signs in after the request was made and before it gets its token. */
    private fun signInBeforeSending(store: MemoryTokenStore) =
        OkHttpClient.Builder().addInterceptor { store.save(Tokens("b1", "s1")); it.proceed(it.request()) }.build()

    @Test
    fun aSaveThatWaitedThroughANewSignInIsNotSentToTheNewAccount() = runBlocking {
        val store = MemoryTokenStore(Tokens("a1", "r1"))

        val result = profileWrites(store, FakeCurrentUserDao(), signInBeforeSending(store)).updateProfile(name = "Ada")

        assertEquals(AuthResult.SignInEnded, result)
        assertEquals(emptyList<String?>(), sentTokens.toList())
    }

    @Test
    fun anAutomaticLanguageWriteIsNotSentToTheNewAccount() = runBlocking {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("ada", "ada@example.com", "Ada", true, null, "UTC") }

        profileWrites(store, users, signInBeforeSending(store)).syncSystemLanguage()

        assertEquals("the write was tried", Tokens("b1", "s1"), store.tokens.value)
        assertEquals(emptyList<String?>(), sentTokens.toList())
    }

    @Test
    fun aSaveWithAnExpiredTokenIsStillRefreshedAndRepeated() = runBlocking {
        val store = MemoryTokenStore(Tokens("a1", "r1"))

        // The listener's answer is no profile; only what was sent matters here.
        runCatching { profileWrites(store, FakeCurrentUserDao(), OkHttpClient()).updateProfile(name = "Ada") }

        assertEquals(listOf<String?>("a1", "a2"), sentTokens.toList())
    }

    /** The queue over the app's own calls, with [base] below them. */
    private fun queue(store: MemoryTokenStore, base: OkHttpClient, dao: FakeMessageDao = FakeMessageDao()): MessageRepository {
        val api = Retrofit.Builder()
            .baseUrl("http://127.0.0.1:${listener.localPort}/")
            .callFactory(SignInCalls(appClient(store, base)))
            .addConverterFactory(Serializer.kotlinxSerializationJson.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(MessagesApi::class.java)
        val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "ada@example.com", "Ada", true, null, "UTC") }
        return MessageRepository(dao, SessionApi(api), SessionApi(FakeWorkspaceApi()), users, FakeSendScheduler(), Clock { 1L }, store.signIns)
    }

    private fun sendOne(store: MemoryTokenStore, base: OkHttpClient, beforeDrain: suspend (MessageRepository, MessageEntity) -> Unit = { _, _ -> }) = runBlocking {
        val messages = queue(store, base)
        messages.send("$CHANNEL", "mine")
        beforeDrain(messages, messages.observe("$CHANNEL").first().single())
        messages.drain("$CHANNEL")
    }

    /** While the request waits for its connection: only what is on it is in the network. */
    private fun whileItConnects(what: () -> Unit) = OkHttpClient.Builder().eventListener(
        object : EventListener() {
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) = what()
        },
    ).build()

    @Test
    fun aMessageThatWaitsForItsConnectionDoesNotGoOutAfterASignOut() {
        val store = MemoryTokenStore(Tokens("a2", "r1"))
        sendOne(store, whileItConnects { store.noteSignOut() })
        assertEquals(emptyList<String?>(), sentTokens.toList())

        sendOne(MemoryTokenStore(Tokens("a2", "r1")), OkHttpClient())
        assertEquals("nothing else holds it", listOf<String?>("a2"), sentTokens.toList())
    }

    @Test
    fun norDoesOneThatWasDeleted() {
        var delete: () -> Unit = {}
        sendOne(MemoryTokenStore(Tokens("a2", "r1")), whileItConnects { delete() }) { messages, row ->
            delete = { runBlocking { messages.delete(row.authorId, row.clientMsgId) } }
        }
        assertEquals(emptyList<String?>(), sentTokens.toList())
    }

    /** Over the socket, after an attempt whose answer was lost. */
    @Test
    fun norDoesOneThatTurnsOutToBeThere() {
        var arrive: () -> Unit = {}
        sendOne(MemoryTokenStore(Tokens("a2", "r1")), whileItConnects { arrive() }) { messages, row ->
            arrive = { runBlocking { messages.applyLive(serverMessage(1, author = ME, body = "mine", clientMsgId = UUID.fromString(row.clientMsgId))) } }
        }
        assertEquals(emptyList<String?>(), sentTokens.toList())
    }

    /** A dispatcher whose threads are watched; the function waits for their end and returns what ended them. */
    private fun watchedThreads(): Pair<Dispatcher, () -> List<Throwable>> {
        val threads = Collections.synchronizedList(mutableListOf<Thread>())
        val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
        val executor = Executors.newCachedThreadPool { work ->
            Thread(work).also { thread ->
                thread.setUncaughtExceptionHandler { _, crash -> crashes += crash }
                threads += thread
            }
        }
        return Dispatcher(executor) to {
            executor.shutdown()
            threads.toList().forEach { it.join(10_000) }
            crashes.toList()
        }
    }

    /** The check runs on a thread of OkHttp, where anything but an IOException ends the app. */
    @Test
    fun aCheckThatFailsBeforeTheRequestIsWrittenOnlyFailsThatAttempt() {
        val failures = listOf(IllegalStateException("disk"), SecurityException("keys"), CancellationException("closed"), InterruptedException())
        for (failure in failures) for (ofRoom in listOf(true, false)) {
            val label = "$failure, of Room: $ofRoom"
            sentTokens.clear()
            val (dispatcher, crashes) = watchedThreads()
            val dao = FakeMessageDao()
            val store = MemoryTokenStore(Tokens("a2", "r1"))
            val base = whileItConnects { if (ofRoom) dao.afterFind = { throw failure } else store.checkFailure = failure }
                .newBuilder().dispatcher(dispatcher).build()
            runBlocking {
                val messages = queue(store, base, dao)
                messages.send("$CHANNEL", "mine")
                assertEquals(label, DrainResult.Retry, messages.drain("$CHANNEL"))
            }
            assertEquals(label, emptyList<Throwable>(), crashes())
            assertEquals(label, emptyList<String?>(), sentTokens.toList())
            assertEquals(label, MessageStatus.PENDING, dao.messages.value.single().status)

            dao.afterFind = {}
            store.checkFailure = null
            runBlocking { queue(store, OkHttpClient(), dao).drain("$CHANNEL") }
            assertEquals("$label: goes out with the next pass", listOf<String?>("a2"), sentTokens.toList())
        }
    }

    /** The end of the session cannot be stored. */
    @Test
    fun neitherDoesARefreshThatFailsOnTheDevice() {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        val broken = object : TokenStore by store {
            override fun rotate(refreshToken: String, tokens: Tokens?): Boolean = throw IllegalStateException("disk")
        }
        val (dispatcher, crashes) = watchedThreads()
        val base = OkHttpClient.Builder().dispatcher(dispatcher).build()
        val failed = CompletableFuture<IOException?>()
        sessionClient(base, store, TokenRefresher(broken, FakeRefreshApi { throw httpError(401) })).newCall(request(store)).enqueue(
            object : Callback {
                override fun onResponse(call: Call, response: Response) = response.use { failed.complete(null) }.let {}

                override fun onFailure(call: Call, e: IOException) {
                    failed.complete(e)
                }
            },
        )
        assertNotNull(failed.get(10, TimeUnit.SECONDS))
        assertEquals(emptyList<Throwable>(), crashes())
    }

    /** The first attempt went out before "Sign out"; its repetition with the new token would be after it. */
    @Test
    fun aMessageIsNotRepeatedWhenSignOutIsPressedDuringTheRefresh() {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        onRefresh = { store.noteSignOut() }
        sendOne(store, OkHttpClient())
        assertEquals(1, refreshes.get())
        assertEquals("the session itself goes on", Tokens("a2", "r2"), store.tokens.value)
        assertEquals(listOf<String?>("a1"), sentTokens.toList())
    }

    @Test
    fun theRefreshHasALimitInAllAndOtherCallsDoNot() {
        val base = OkHttpClient()

        assertEquals(20_000, refreshClient(base).callTimeoutMillis)
        assertEquals(0, sessionClient(base, MemoryTokenStore(), TokenRefresher(MemoryTokenStore(), FakeRefreshApi { error("not used") })).callTimeoutMillis)
    }
}
