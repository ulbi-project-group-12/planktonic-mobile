package app.mobile

import app.mobile.api.apis.SessionsApi
import app.mobile.api.models.AuthListSessions200ResponseInner
import app.mobile.api.models.AuthRevokeOtherSessions200Response
import app.mobile.auth.AccountCleanup
import app.mobile.auth.DeviceSession
import app.mobile.auth.DeviceSessions
import app.mobile.auth.DeviceSessionsState
import app.mobile.auth.DevicesFailure
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionsToEnd
import app.mobile.auth.Tokens
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.di.AppModule
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit

val THIS_PHONE = serverSession("phone", current = true, browser = null, os = "Android 16")
val OTHER_LAPTOP = serverSession("laptop")
val OTHER_TABLET = serverSession("tablet", browser = "Safari 18", os = "iOS 18.2")

fun serverSession(
    name: String,
    current: Boolean = false,
    browser: String? = "Chrome 130",
    os: String? = "Windows 11",
    signedInAt: String = "2026-12-01T10:00:00Z",
    lastActiveAt: String = signedInAt,
) = AuthListSessions200ResponseInner(browser, idOf("session:$name"), current, OffsetDateTime.parse(lastActiveAt), os, OffsetDateTime.parse(signedInAt))

/** The server's sessions. [onList] runs between the read and its answer, [onEnd] before and [afterEnd] after an end. */
class FakeSessionsApi(vararg sessions: AuthListSessions200ResponseInner = arrayOf(THIS_PHONE, OTHER_LAPTOP, OTHER_TABLET)) : SessionsApi {
    var sessions = sessions.toList()
    var lists = 0
    val ends = mutableListOf<UUID?>()
    var onList: suspend () -> Unit = {}
    var onEnd: suspend () -> Unit = {}
    var afterEnd: suspend () -> Unit = {}

    override suspend fun authListSessions(): List<AuthListSessions200ResponseInner> {
        lists += 1
        val answer = sessions
        onList()
        return answer
    }

    override suspend fun authRevokeSession(sessionId: UUID) {
        ends += sessionId
        onEnd()
        if (sessions.none { it.id == sessionId }) throw httpError(404, """{"code":"auth.session_not_found"}""")
        sessions = sessions.filter { it.id != sessionId }
        afterEnd()
    }

    override suspend fun authRevokeOtherSessions(): AuthRevokeOtherSessions200Response {
        ends += null
        onEnd()
        val others = sessions.count { !it.isCurrent }
        sessions = sessions.filter { it.isCurrent }
        afterEnd()
        return AuthRevokeOtherSessions200Response(others)
    }
}

/** The app's Retrofit with [body] as every answer. */
fun answering(body: String): Retrofit {
    val client = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()
    return AppModule.publicRetrofit(AppConfiguration.Ready(AppEnvironment.DEV, "http://localhost"), client)
}

/** The process's sessions; [scope] runs its work at once, on the caller's thread. */
fun deviceSessions(store: MemoryTokenStore, api: SessionsApi, scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)) =
    DeviceSessions(SessionApi(api), SessionApi(api), store.signIns, scope)

/** The account's sessions (UL-715): what is ended, what the list says after it, and whose it is. */
class DeviceSessionsTest {
    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val server = FakeSessionsApi()
    private val devices = deviceSessions(store, server)
    private val state: DeviceSessionsState get() = devices.state.value
    private val shown: List<UUID>? get() = state.sessions?.map { it.id }

    private fun row(id: UUID): DeviceSession = state.sessions!!.first { it.id == id }

    private fun ask(id: UUID): SessionsToEnd = SessionsToEnd.One(row(id)).also(devices::ask)

    private fun end(id: UUID) = devices.confirm(ask(id))

    private fun endOthers() {
        devices.ask(SessionsToEnd.Others)
        devices.confirm(SessionsToEnd.Others)
    }

    /** As a sign-in does it: the hooks of the last account first. */
    private suspend fun nextAccount() = store.signIns.change {
        devices.onSignOut()
        store.save(Tokens("b1", "s1"))
    }

    @Test
    fun theListIsShownInTheServersOrder() {
        devices.enter()
        assertEquals(listOf(THIS_PHONE.id, OTHER_LAPTOP.id, OTHER_TABLET.id), shown)
        assertEquals(listOf(true, false, false), state.sessions!!.map { it.isCurrent })
        assertFalse(state.loading)
    }

    @Test
    fun endingOneAsksSendsOnceAndReadsTheListAgain() {
        devices.enter()
        val question = SessionsToEnd.One(row(OTHER_LAPTOP.id))
        devices.confirm(question)
        assertTrue("not asked yet", server.ends.isEmpty())
        devices.ask(question)
        assertTrue(server.ends.isEmpty())
        val gate = CompletableDeferred<Unit>()
        server.onEnd = { gate.await() }
        server.sessions += serverSession("new")

        devices.confirm(question)
        assertEquals(question, state.ending)
        assertTrue("still there until the server says so", OTHER_LAPTOP.id in shown!!)
        devices.confirm(question)
        devices.ask(question)
        devices.confirm(question)
        endOthers()
        assertNull(state.question)
        gate.complete(Unit)

        assertEquals(listOf(OTHER_LAPTOP.id), server.ends)
        assertEquals(listOf(THIS_PHONE.id, OTHER_TABLET.id, idOf("session:new")), shown)
        assertEquals(question, state.ended)
        assertNull(state.ending)
        assertNull(state.endFailure)
    }

    @Test
    fun endingTheOthersKeepsThisDevice() {
        devices.enter()
        endOthers()
        assertEquals(listOf<UUID?>(null), server.ends)
        assertEquals(listOf(THIS_PHONE.id), shown)
        assertEquals(SessionsToEnd.Others, state.ended)
    }

    @Test
    fun thisDeviceIsNeverAskedAboutNorEnded() {
        devices.enter()
        end(THIS_PHONE.id)
        assertNull(state.question)
        assertTrue(server.ends.isEmpty())
    }

    @Test
    fun aListWithoutThisDeviceIsNotTaken() {
        server.sessions = listOf(OTHER_LAPTOP)
        devices.enter()
        assertNull(shown)
        assertEquals(DevicesFailure.GENERAL, state.loadFailure)
    }

    @Test
    fun oneThatIsAlreadyGoneCountsAsEnded() {
        devices.enter()
        val question = ask(OTHER_LAPTOP.id)
        server.sessions -= OTHER_LAPTOP
        // Even when the list cannot be read after it.
        server.onList = { throw IOException() }

        devices.confirm(question)

        assertEquals(listOf(THIS_PHONE.id, OTHER_TABLET.id), shown)
        assertNull(state.endFailure)
        assertEquals(question, state.ended)
        assertEquals(DevicesFailure.OFFLINE, state.loadFailure)
    }

    @Test
    fun anotherNotFoundIsAFailure() {
        devices.enter()
        server.onEnd = { throw httpError(404, """{"code":"request.not_found"}""") }
        end(OTHER_LAPTOP.id)
        assertTrue(OTHER_LAPTOP.id in shown!!)
        assertEquals(DevicesFailure.GENERAL, state.endFailure)
        assertNull(state.ended)
    }

    @Test
    fun aRefusalKeepsTheSessionAndSaysWhy() {
        devices.enter()
        val refusals = mapOf(400 to DevicesFailure.GENERAL, 403 to DevicesFailure.GENERAL, 429 to DevicesFailure.RATE_LIMITED, 500 to DevicesFailure.GENERAL)
        for ((status, failure) in refusals) {
            for (end in listOf({ end(OTHER_LAPTOP.id) }, ::endOthers)) {
                val (lists, ends) = server.lists to server.ends.size
                server.onEnd = { throw httpError(status) }
                end()
                assertEquals("$status", failure, state.endFailure)
                assertEquals(listOf(THIS_PHONE.id, OTHER_LAPTOP.id, OTHER_TABLET.id), shown)
                assertEquals("read once", lists + 1, server.lists)
                assertEquals("sent once", ends + 1, server.ends.size)
                assertNull(state.ending)
            }
        }
        devices.ask(SessionsToEnd.Others)
        assertNull("a new question, no old news", state.endFailure)
    }

    @Test
    fun aRefusalIsSaidAsItIsWhenTheListCannotBeRead() {
        devices.enter()
        server.onEnd = { throw httpError(429) }
        server.onList = { throw IOException() }
        end(OTHER_LAPTOP.id)
        assertEquals(DevicesFailure.RATE_LIMITED, state.endFailure)
    }

    @Test
    fun afterALostAnswerTheListTellsWhatHappened() {
        devices.enter()
        server.afterEnd = { throw SocketTimeoutException() }
        end(OTHER_LAPTOP.id)
        assertEquals("it had worked", listOf(THIS_PHONE.id, OTHER_TABLET.id), shown)
        assertNull(state.endFailure)
        assertTrue(state.ended is SessionsToEnd.One)

        server.afterEnd = {}
        server.onEnd = { throw SocketTimeoutException() }
        end(OTHER_TABLET.id)
        assertEquals("it had not", listOf(THIS_PHONE.id, OTHER_TABLET.id), shown)
        assertEquals(DevicesFailure.OFFLINE, state.endFailure)
        assertNull(state.ended)
    }

    @Test
    fun oneOfTheOthersThatIsStillThereIsAFailure() {
        devices.enter()
        server.onEnd = {
            server.sessions -= OTHER_LAPTOP
            throw httpError(500)
        }
        endOthers()
        assertEquals(listOf(THIS_PHONE.id, OTHER_TABLET.id), shown)
        assertEquals(DevicesFailure.GENERAL, state.endFailure)
    }

    @Test
    fun afterALostAnswerTheOthersAreEndedOnlyWhenNoneIsLeft() {
        devices.enter()
        server.afterEnd = { throw SocketTimeoutException() }
        endOthers()
        assertEquals(listOf(THIS_PHONE.id), shown)
        assertEquals(SessionsToEnd.Others, state.ended)

        server.sessions = listOf(THIS_PHONE, OTHER_LAPTOP)
        devices.reload()
        server.afterEnd = {
            server.sessions += serverSession("new")
            throw SocketTimeoutException()
        }
        endOthers()
        assertEquals(listOf(THIS_PHONE.id, idOf("session:new")), shown)
        assertNull("one is listed", state.ended)
        assertEquals(DevicesFailure.OFFLINE, state.endFailure)

        // One session is about that one only.
        server.sessions = listOf(THIS_PHONE, OTHER_LAPTOP)
        devices.reload()
        end(OTHER_LAPTOP.id)
        assertTrue(state.ended is SessionsToEnd.One)
    }

    /** The server had ended them all; a second request would also end the one that signed in after it. */
    @Test
    fun anEndIsSentOnceAlsoWhenA503AsksForItAgainAtOnce() {
        fun json(name: String, current: Boolean = false) =
            """{"id":"${idOf("session:$name")}","browser":null,"os":null,"signedInAt":"2026-12-01T10:00:00Z","lastActiveAt":"2026-12-01T10:00:00Z","isCurrent":$current}"""
        for (others in listOf(true, false)) {
            var rows = listOf(json("phone", current = true), json("laptop"))
            RepeatingServer(store, onRepeated = { rows = listOf(rows.first()) }) { "[${rows.joinToString()}]" }.use { proxy ->
                val devices = DeviceSessions(
                    AppModule.sessionsApi(proxy.regular), AppModule.singleShotSessionsApi(proxy.singleShot), store.signIns, CoroutineScope(Dispatchers.Unconfined),
                )
                devices.enter()
                val read = runBlocking { withTimeout(10_000) { devices.state.first { it.sessions != null && !it.loading } } }
                val question = if (others) SessionsToEnd.Others else SessionsToEnd.One(read.sessions!!.last())
                devices.ask(question)
                devices.confirm(question)
                val end = runBlocking { withTimeout(10_000) { devices.state.first { it.ending == null && it.question == null && (it.ended ?: it.endFailure) != null } } }

                val path = "/api/auth/sessions"
                assertEquals(listOf("GET $path", "DELETE $path" + if (others) "" else "/${OTHER_LAPTOP.id}", "GET $path"), proxy.requests.toList())
                assertEquals("the read tells that it worked", question, end.ended)
                assertEquals(listOf(THIS_PHONE.id), end.sessions?.map { it.id })
            }
        }
    }

    /** Over the app's Retrofit and the generated adapters, which throw something else for each of these. */
    @Test
    fun anAnswerThatCannotBeReadIsAFailedLoad() = runBlocking {
        val good = """{"id":"${THIS_PHONE.id}","browser":null,"os":null,"signedInAt":"2026-12-01T10:00:00Z","lastActiveAt":"2026-12-01T10:00:00Z","isCurrent":true}"""
        for (body in listOf("[$good]", "[${good.replace("2026-12-01T10", "yesterday")}]", "[${good.replace("${THIS_PHONE.id}", "x")}]", "[{}]", "<html>")) {
            val devices = deviceSessions(store, answering(body).create(SessionsApi::class.java))
            devices.enter()
            // Retrofit throws on a thread of its own, and the one of the last round may still hold the sign-in lock:
            // then the load has not even begun here. So this waits for a result, not for the end of the loading.
            val read = withTimeout(10_000) { devices.state.first { it.sessions != null || it.loadFailure != null } }
            assertFalse(read.loading)
            assertEquals(body, DevicesFailure.GENERAL.takeIf { body != "[$good]" }, read.loadFailure)
        }
    }

    @Test
    fun withoutAnAnswerAndAListItIsNotClear() {
        devices.enter()
        for (lost in listOf(SocketTimeoutException(), httpError(502), SerializationException("unreadable"))) {
            server.onList = { throw IOException() }
            server.onEnd = { throw lost }
            end(OTHER_LAPTOP.id)
            assertTrue("not shown as ended", OTHER_LAPTOP.id in shown!!)
            assertEquals(DevicesFailure.UNCONFIRMED, state.endFailure)

            server.onList = {}
            devices.reload()
            assertNull("the list tells it now", state.endFailure)
            assertNull(state.loadFailure)
        }
    }

    @Test
    fun aRequestThatNeverLeftIsAFailure() {
        devices.enter()
        server.onList = { throw UnknownHostException() }
        server.onEnd = { throw UnknownHostException() }
        end(OTHER_LAPTOP.id)
        assertEquals(DevicesFailure.OFFLINE, state.endFailure)
    }

    @Test
    fun aListAskedBeforeTheEndNeverBringsTheSessionBack() {
        devices.enter()
        val old = CompletableDeferred<Unit>()
        val fresh = CompletableDeferred<Unit>()
        server.onList = { old.await() }
        devices.reload()
        server.onList = { fresh.await() }
        end(OTHER_LAPTOP.id)
        assertEquals("the server said so", listOf(THIS_PHONE.id, OTHER_TABLET.id), shown)

        old.complete(Unit)
        assertEquals(listOf(THIS_PHONE.id, OTHER_TABLET.id), shown)
        fresh.complete(Unit)
        assertEquals(listOf(THIS_PHONE.id, OTHER_TABLET.id), shown)
        assertFalse(state.loading || state.refreshing)
    }

    /** The next read comes a moment after the end's answer; an old one that waits in between must not be taken. */
    @Test
    fun anOldListThatWaitsRightBehindTheEndsAnswerIsNotTaken() = runTest {
        devices.enter()
        val (old, answer, lock) = List(3) { CompletableDeferred<Unit>() }
        server.onList = { old.await() }
        devices.reload()
        server.onList = { throw IOException() }
        server.afterEnd = { answer.await() }
        end(OTHER_LAPTOP.id)
        val holder = CoroutineScope(Dispatchers.Unconfined).launch { store.signIns.change { lock.await() } }
        answer.complete(Unit)
        old.complete(Unit)
        lock.complete(Unit)
        holder.join()

        assertEquals(listOf(THIS_PHONE.id, OTHER_TABLET.id), shown)
    }

    @Test
    fun aRefreshDuringAnEndWaitsForTheEndsOwnRead() {
        devices.enter()
        val gate = CompletableDeferred<Unit>()
        server.onEnd = { gate.await() }
        end(OTHER_LAPTOP.id)
        val lists = server.lists
        devices.reload()
        devices.onReturned()
        assertTrue(state.refreshing)
        assertEquals(lists, server.lists)

        gate.complete(Unit)
        assertEquals(lists + 1, server.lists)
        assertFalse(state.refreshing)
    }

    @Test
    fun aFailedReloadKeepsTheListAndARefusedOneHidesIt() {
        devices.enter()
        server.onList = { throw IOException() }
        devices.reload()
        assertEquals(3, shown?.size)
        assertEquals(DevicesFailure.OFFLINE, state.loadFailure)

        for (status in listOf(403, 404)) {
            server.onList = {}
            devices.reload()
            assertNull(state.loadFailure)
            ask(OTHER_LAPTOP.id)
            server.onList = { throw httpError(status) }
            devices.reload()
            assertNull(shown)
            assertNull(state.question)
            assertEquals(DevicesFailure.GENERAL, state.loadFailure)
        }
    }

    @Test
    fun theReturnToTheAppReadsTheListAndAnUnseenScreenDoesNot() {
        devices.onReturned()
        assertEquals(0, server.lists)
        devices.enter()
        devices.enter()
        assertEquals("a rotation is no new visit", 1, server.lists)
        server.sessions -= OTHER_LAPTOP
        devices.onReturned()
        assertEquals(listOf(THIS_PHONE.id, OTHER_TABLET.id), shown)

        val gate = CompletableDeferred<Unit>()
        server.onList = { gate.await() }
        devices.onReturned()
        devices.onReturned()
        assertEquals("one is out", 3, server.lists)
        gate.complete(Unit)
    }

    @Test
    fun whatIsLeftOfAVisitIsNoNewsForTheNext() {
        devices.enter()
        val gate = CompletableDeferred<Unit>()
        server.onEnd = {
            gate.await()
            throw httpError(500)
        }
        end(OTHER_LAPTOP.id)
        devices.leave()
        assertNull("the next visit starts without the old list", shown)
        devices.enter()
        assertTrue("one end at a time, also over two visits", state.ending != null)
        gate.complete(Unit)

        assertNull(state.endFailure)
        assertNull(state.ending)
        assertEquals(3, shown?.size)

        server.onEnd = {}
        end(OTHER_LAPTOP.id)
        ask(OTHER_TABLET.id)
        devices.leave()
        assertEquals(DeviceSessionsState(), state)
    }

    @Test
    fun aListThatArrivesAfterTheScreenWasLeftIsDropped() {
        val gate = CompletableDeferred<Unit>()
        server.onList = { gate.await() }
        devices.enter()
        devices.leave()
        gate.complete(Unit)
        assertEquals(DeviceSessionsState(), state)
    }

    @Test
    fun theNextAccountSeesNothingOfTheLastOne() = runTest {
        devices.enter()
        ask(OTHER_LAPTOP.id)
        nextAccount()
        assertEquals(DeviceSessionsState(), state)

        server.sessions = listOf(serverSession("bobs", current = true))
        devices.enter()
        assertEquals(listOf(idOf("session:bobs")), shown)
    }

    @Test
    fun lateAnswersForTheLastAccountChangeNothingAndSendNothing() = runTest {
        val list = CompletableDeferred<Unit>()
        server.onList = { list.await() }
        devices.enter()
        nextAccount()
        val bob = serverSession("bobs", current = true)
        server.onList = {}
        server.sessions = listOf(bob, OTHER_LAPTOP)
        devices.enter()
        list.complete(Unit)
        assertEquals(listOf(bob.id, OTHER_LAPTOP.id), shown)

        val answer = CompletableDeferred<Unit>()
        server.afterEnd = { answer.await() }
        end(OTHER_LAPTOP.id)
        nextAccount()
        server.sessions = listOf(THIS_PHONE, OTHER_TABLET)
        devices.enter()
        val before = state
        val lists = server.lists
        answer.complete(Unit)
        assertEquals(before, state)
        assertEquals(lists, server.lists)
    }

    @Test
    fun aSessionTheServerEndsEmptiesTheOpenScreen() {
        AccountCleanup(store.signIns, FakeCurrentUserDao(), setOf(devices), CoroutineScope(Dispatchers.Unconfined)).start()
        devices.enter()
        val gate = CompletableDeferred<Unit>()
        server.onEnd = { gate.await() }
        end(OTHER_LAPTOP.id)

        // What a rejected refresh does.
        store.rotate("r1", null)

        assertEquals(DeviceSessionsState(), state)
        gate.complete(Unit)
        devices.reload()
        devices.enter()
        assertEquals(DeviceSessionsState(), state)
        assertEquals(1, server.lists)
    }

    @Test
    fun whateverTheOrderNoSessionIsShownAsEndedThatIsNotAndTheEndIsTrue() = runTest {
        repeat(1000) { seed ->
            val random = Random(seed)
            val say = "seed $seed"
            val store = MemoryTokenStore(Tokens("a1", "r1"))
            val server = FakeSessionsApi()
            val devices = deviceSessions(store, server)
            val held = mutableListOf<CompletableDeferred<Unit>>()
            val step: suspend () -> Unit = {
                if (random.nextInt(3) > 0) CompletableDeferred<Unit>().also(held::add).await()
                when (random.nextInt(8)) {
                    0 -> throw SocketTimeoutException()
                    1 -> throw httpError(listOf(400, 403, 429, 500).random(random))
                }
            }
            server.onList = step
            server.onEnd = step
            server.afterEnd = step
            var account = 0
            var up = false
            repeat(40) {
                val state = devices.state.value
                when (random.nextInt(12)) {
                    0 -> devices.enter().also { up = true }
                    1 -> devices.leave().also { up = false }
                    2 -> devices.reload()
                    3 -> devices.onReturned()
                    4, 5 -> state.sessions?.randomOrNull(random)?.let { devices.ask(SessionsToEnd.One(it)) }
                    6 -> if (up) devices.ask(SessionsToEnd.Others)
                    7, 8 -> state.question?.let { devices.confirm(it) }
                    9 -> if (random.nextInt(4) == 0) {
                        account += 1
                        store.signIns.change {
                            devices.onSignOut()
                            store.save(Tokens("a$account", "r$account"))
                        }
                        up = false
                        server.sessions = listOf(serverSession("own$account", current = true), serverSession("other$account"), serverSession("third$account"))
                    }
                    else -> if (held.isNotEmpty()) held.removeAt(random.nextInt(held.size)).complete(Unit)
                }
                val now = devices.state.value.sessions ?: return@repeat
                val ids = now.map { it.id }
                assertTrue("$say: only this account's", ids.none { id -> account > 0 && id in listOf(THIS_PHONE.id, OTHER_LAPTOP.id, OTHER_TABLET.id) })
                assertTrue("$say: what the server still has is shown", ids.containsAll(server.sessions.map { it.id }))
                assertTrue("$say: this device was never ended", server.sessions.any { it.isCurrent })
            }
            while (held.isNotEmpty()) held.removeAt(random.nextInt(held.size)).complete(Unit)
            server.onList = {}
            devices.enter()
            devices.reload()
            val state = devices.state.value
            assertEquals(say, server.sessions.map { it.id }, state.sessions?.map { it.id })
            assertNull(say, state.ending)
            assertFalse(say, state.loading || state.refreshing)
        }
    }
}
