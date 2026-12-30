package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.push.PendingPushOpen
import app.mobile.push.PushDeviceResponse
import app.mobile.push.PushDevicesApi
import app.mobile.push.PushExtras
import app.mobile.push.PushRegistrar
import app.mobile.push.PushState
import app.mobile.push.PushTarget
import app.mobile.push.PushTokenSource
import app.mobile.push.RegisterPushDeviceRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class FakePushTokenSource(override val available: Boolean = true) : PushTokenSource {
    var current = "fcm-1"
    var prepared = 0
    var deleted = 0

    override fun prepare() {
        prepared++
    }

    override suspend fun token(): String = current

    var failDelete = false

    override suspend fun delete() {
        if (failDelete) throw IOException("offline")
        deleted++
        current = "fcm-${deleted + 1}"
    }
}

class MemoryPushState(override var registered: Boolean = false) : PushState

class FakePushDevicesApi : PushDevicesApi {
    val registered = mutableListOf<RegisterPushDeviceRequest>()
    var answer: () -> PushDeviceResponse = { PushDeviceResponse("019a8f00-0000-7000-8000-000000000001") }

    override suspend fun register(body: RegisterPushDeviceRequest): PushDeviceResponse {
        registered += body
        return answer()
    }
}

private const val WORKSPACE = "019a8f00-0000-7000-8000-00000000000a"
private const val PUSH_CHANNEL = "019a8f00-0000-7000-8000-00000000000b"

@OptIn(ExperimentalCoroutinesApi::class)
class PushTest {
    private val source = FakePushTokenSource()
    private val api = FakePushDevicesApi()

    private val state = MemoryPushState()

    private fun TestScope.registrar(store: MemoryTokenStore, source: PushTokenSource = this@PushTest.source) =
        PushRegistrar(source, SessionApi(api), store.signIns, state, "1.2.3", backgroundScope)

    @Test
    fun aLaunchWhileSignedInSendsTheToken() = runTest(UnconfinedTestDispatcher()) {
        val store = MemoryTokenStore(Tokens("a", "r"))
        registrar(store).start()
        advanceUntilIdle()

        assertEquals(1, source.prepared)
        assertEquals(listOf(RegisterPushDeviceRequest("android", "fcm-1", "1.2.3")), api.registered)
    }

    @Test
    fun signingInSendsItAndSigningOutDeletesIt() = runTest(UnconfinedTestDispatcher()) {
        val store = MemoryTokenStore()
        val registrar = registrar(store)
        registrar.start()
        advanceUntilIdle()
        assertTrue(api.registered.isEmpty())

        store.save(Tokens("a", "r"))
        advanceUntilIdle()
        assertEquals("fcm-1", api.registered.single().token)

        registrar.onSignOut()
        store.save(null)
        assertEquals(1, source.deleted)
        store.save(Tokens("a2", "r2"))
        advanceUntilIdle()
        assertEquals("fcm-2", api.registered.last().token)
    }

    @Test
    fun aSessionReplacedByAnotherRegistersTheDeviceForTheNewOne() = runTest {
        val store = MemoryTokenStore(Tokens("a", "r"))
        val sessions = mutableListOf<String>()
        val recording = object : PushDevicesApi {
            override suspend fun register(body: RegisterPushDeviceRequest): PushDeviceResponse {
                sessions += store.current.tokens.accessToken
                return api.register(body)
            }
        }
        val registrar = PushRegistrar(source, SessionApi(recording), store.signIns, state, "1.2.3", backgroundScope)
        registrar.start()
        runCurrent()

        // As AuthRepository.beginSession: the hooks, then the new pair, never signed out in between.
        store.signIns.change {
            registrar.onSignOut()
            store.save(Tokens("a2", "r2"))
        }
        runCurrent()

        assertEquals(listOf("a", "a2"), sessions)
        assertEquals(listOf("fcm-1", "fcm-2"), api.registered.map { it.token })
    }

    @Test
    fun aTokenRefreshDoesNotRegisterAgain() = runTest {
        val store = MemoryTokenStore(Tokens("a", "r"))
        registrar(store).start()
        runCurrent()

        assertTrue(store.rotate("r", Tokens("a2", "r2")))
        runCurrent()

        assertEquals(1, api.registered.size)
    }

    @Test
    fun theHourlyLimitOnReturningIsPerSignIn() = runTest {
        val store = MemoryTokenStore(Tokens("a", "r"))
        var now = 0L
        val registrar = PushRegistrar(source, SessionApi(api), store.signIns, state, "1.2.3", backgroundScope, clock = { now })
        registrar.start()
        runCurrent()
        registrar.onForeground()
        runCurrent()
        assertEquals(1, api.registered.size)

        api.answer = { throw IOException("offline") }
        store.save(Tokens("a2", "r2"))
        runCurrent()
        assertEquals(2, api.registered.size)

        // The new account's registration failed: the last one's must not hold the retry up.
        api.answer = { PushDeviceResponse("019a8f00-0000-7000-8000-000000000001") }
        registrar.onForeground()
        runCurrent()
        assertEquals(3, api.registered.size)
        now += 60 * 60 * 1000L - 1
        registrar.onForeground()
        runCurrent()
        assertEquals(3, api.registered.size)

        now += 1
        registrar.onForeground()
        runCurrent()
        assertEquals(4, api.registered.size)
    }

    @Test
    fun aNewTokenIsSentEvenUnchanged() = runTest(UnconfinedTestDispatcher()) {
        val registrar = registrar(MemoryTokenStore(Tokens("a", "r")))

        registrar.onNewToken("fcm-new")
        registrar.onNewToken("fcm-new")
        advanceUntilIdle()

        assertEquals(listOf("fcm-new", "fcm-new"), api.registered.map { it.token })
    }

    @Test
    fun nothingWithoutAFirebaseProjectOrASession() = runTest(UnconfinedTestDispatcher()) {
        val off = FakePushTokenSource(available = false)
        val registrar = registrar(MemoryTokenStore(Tokens("a", "r")), off)
        registrar.start()
        registrar.onSignOut()
        advanceUntilIdle()
        assertFalse(registrar.available)
        assertEquals(0, off.prepared)
        assertEquals(0, off.deleted)
        assertTrue(api.registered.isEmpty())

        assertFalse(registrar(MemoryTokenStore()).register("t"))
        assertTrue(api.registered.isEmpty())
    }

    @Test
    fun aFailedRegistrationWaitsForTheNextChance() = runTest(UnconfinedTestDispatcher()) {
        val registrar = registrar(MemoryTokenStore(Tokens("a", "r")))
        api.answer = { throw IOException("offline") }
        assertFalse(registrar.register())

        api.answer = { throw httpError(403, """{"code":"push_device.forbidden"}""") }
        assertFalse(registrar.register())

        api.answer = { PushDeviceResponse("019a8f00-0000-7000-8000-000000000001") }
        assertTrue(registrar.register())
    }

    @Test
    fun aNewTokenWithoutAnAnswerDoesNotHoldTheSignOut() = runTest {
        val store = MemoryTokenStore(Tokens("a", "r"))
        val hanging = object : PushDevicesApi {
            override suspend fun register(body: RegisterPushDeviceRequest): PushDeviceResponse = awaitCancellation()
        }
        val registrar = PushRegistrar(source, SessionApi(hanging), store.signIns, state, "1.2.3", backgroundScope)
        registrar.onNewToken("fcm-new")
        runCurrent()
        registrar.onSignOut()
        assertEquals(0, testScheduler.currentTime)
        assertEquals(1, source.deleted)
    }

    @Test
    fun aRegistrationWithoutAnAnswerHoldsNeitherTheSignOutNorTheNextSignIn() = runTest {
        val store = MemoryTokenStore(Tokens("a", "r"))
        val hanging = object : PushDevicesApi {
            override suspend fun register(body: RegisterPushDeviceRequest): PushDeviceResponse {
                api.register(body)
                if (body.token == "fcm-1") awaitCancellation()
                return api.answer()
            }
        }
        val registrar = PushRegistrar(source, SessionApi(hanging), store.signIns, state, "1.2.3", backgroundScope)
        registrar.start()
        runCurrent()
        store.signIns.change {
            store.save(null)
            registrar.onSignOut()
        }
        assertEquals(0, testScheduler.currentTime)
        assertEquals(1, source.deleted)
        store.save(Tokens("a2", "r2"))
        runCurrent()
        assertEquals(listOf("fcm-1", "fcm-2"), api.registered.map { it.token })
    }

    @Test
    fun aNewTokenWithoutAnAnswerDoesNotHoldTheNextSignInsRegistration() = runTest {
        val store = MemoryTokenStore(Tokens("a", "r"))
        val hanging = object : PushDevicesApi {
            override suspend fun register(body: RegisterPushDeviceRequest): PushDeviceResponse {
                api.register(body)
                if (body.token == "fcm-new") awaitCancellation()
                return api.answer()
            }
        }
        val registrar = PushRegistrar(source, SessionApi(hanging), store.signIns, state, "1.2.3", backgroundScope)
        registrar.start()
        runCurrent()
        registrar.onNewToken("fcm-new")
        // Waits behind it, and goes with it.
        registrar.onForeground()
        registrar.onNewToken("fcm-old")
        runCurrent()
        store.signIns.change {
            registrar.onSignOut()
            store.save(Tokens("a2", "r2"))
        }
        runCurrent()

        assertEquals(0, testScheduler.currentTime)
        assertEquals(listOf("fcm-1", "fcm-new", "fcm-2"), api.registered.map { it.token })
    }

    /** As FCM: it deletes to the end, also when nobody waits, and gives out the old token until then. */
    private class SlowPushTokenSource(private val scope: CoroutineScope, private val millis: Long, var fails: Boolean = false) : PushTokenSource {
        override val available = true
        var current = "fcm-1"
        var deletions = 0

        override fun prepare() = Unit

        override suspend fun token(): String = current

        override suspend fun delete() {
            deletions++
            scope.async {
                delay(millis)
                if (!fails) current = "fcm-${deletions + 1}"
            }.await()
            if (fails) throw IOException("offline")
        }
    }

    @Test
    fun duringASlowDeletionTheNextPersonTakesTheTokenOverAndThenRegistersTheNewOne() = runTest {
        val phone = SlowPhone(this)
        phone.signIn("a")
        phone.signOut()
        assertEquals("the sign-out waits no longer", 5_000, testScheduler.currentTime)

        phone.signIn("b")
        assertEquals("at once", listOf("a fcm-1", "b fcm-1"), phone.sent)
        advanceTimeBy(14_999)
        assertEquals("not before the deletion is over", 2, phone.sent.size)
        advanceTimeBy(2)
        assertEquals(listOf("a fcm-1", "b fcm-1", "b fcm-2"), phone.sent)
        assertTrue(state.registered)
    }

    /** A phone whose deletion takes 20 seconds; [sent] is what reached the server, in order. */
    private inner class SlowPhone(
        private val test: TestScope,
        val source: SlowPushTokenSource = SlowPushTokenSource(test.backgroundScope, 20_000),
        private val asked: PushTokenSource = source,
    ) {
        val store = MemoryTokenStore()
        val sent = mutableListOf<String>()
        var answer: suspend (String) -> Unit = {}
        private val devices = object : PushDevicesApi {
            override suspend fun register(body: RegisterPushDeviceRequest): PushDeviceResponse {
                sent += "${store.current.tokens.accessToken} ${body.token}"
                answer(sent.last())
                return PushDeviceResponse("id")
            }
        }
        val registrar = PushRegistrar(asked, SessionApi(devices), store.signIns, state, "1.2.3", test.backgroundScope).also {
            it.start()
            test.runCurrent()
        }

        suspend fun signIn(who: String) {
            store.signIns.change { store.save(Tokens(who, "r-$who")) }
            test.runCurrent()
        }

        suspend fun signOut() = store.signIns.change {
            store.save(null)
            registrar.onSignOut()
        }
    }

    @Test
    fun theThirdPersonTakesTheTokenOverFromTheSecond() = runTest {
        val phone = SlowPhone(this)
        phone.signIn("a")
        phone.signOut()
        phone.signIn("b")
        phone.signOut()
        phone.signIn("c")
        assertEquals(listOf("a fcm-1", "b fcm-1", "c fcm-1"), phone.sent)
        advanceTimeBy(60_000)

        assertEquals(listOf("c fcm-2"), phone.sent.drop(3))
        assertEquals("the second one found nothing to do", 1, phone.source.deletions)
        assertTrue(state.registered)
    }

    @Test
    fun aFailedTakeOverIsTriedAgainWhileTheDeletionRuns() = runTest {
        val phone = SlowPhone(this)
        phone.signIn("a")
        phone.signOut()
        phone.answer = { throw IOException("offline") }
        phone.signIn("b")
        phone.answer = {}
        advanceTimeBy(2_001)
        assertEquals(listOf("b fcm-1", "b fcm-1"), phone.sent.drop(1))
        advanceTimeBy(60_000)
        assertEquals(listOf("b fcm-2"), phone.sent.drop(3))
    }

    /** One token per session: a take-over that lands after the new token would remove it. */
    @Test
    fun theNewTokenWaitsForASlowTakeOver() = runTest {
        val phone = SlowPhone(this)
        phone.signIn("a")
        phone.signOut()
        val slow = CompletableDeferred<Unit>()
        phone.answer = { if (it == "b fcm-1") slow.await() }
        phone.signIn("b")
        advanceTimeBy(60_000)
        assertEquals(listOf("a fcm-1", "b fcm-1"), phone.sent)
        slow.complete(Unit)
        runCurrent()
        assertEquals("b fcm-2", phone.sent.last())
    }

    @Test
    fun aDeletionThatFailsLateLeavesTheTokenWithTheNewPerson() = runTest {
        val phone = SlowPhone(this, SlowPushTokenSource(backgroundScope, 20_000, fails = true))
        phone.signIn("a")
        phone.signOut()
        phone.signIn("b")
        advanceTimeBy(60_000)
        assertEquals(listOf("a fcm-1", "b fcm-1", "b fcm-1"), phone.sent)
        assertTrue(state.registered)
    }

    @Test
    fun aTokenAnnouncedDuringTheDeletionIsNotSentAfterTheNewOne() = runTest {
        val phone = SlowPhone(this)
        phone.signIn("a")
        phone.signOut()
        phone.signIn("b")
        phone.registrar.onNewToken("fcm-1")
        advanceTimeBy(60_000)
        assertEquals("fcm-2", phone.source.current)
        assertEquals(setOf("b fcm-2"), phone.sent.drop(2).toSet())
    }

    @Test
    fun aNewTokenIsNeverSentWithoutTheMark() = runTest {
        val read = CompletableDeferred<Unit>()
        val slow = SlowPushTokenSource(backgroundScope, 20_000)
        val waiting = object : PushTokenSource by slow {
            override suspend fun token(): String {
                if (slow.deletions == 1) read.await()
                return slow.token()
            }
        }
        val phone = SlowPhone(this, slow, waiting)
        phone.signIn("a")
        phone.signOut()
        phone.signIn("b")
        advanceTimeBy(60_000)
        phone.answer = { awaitCancellation() }
        read.complete(Unit)
        runCurrent()
        assertEquals(listOf("a fcm-1", "b fcm-2"), phone.sent)

        phone.signOut()
        advanceTimeBy(60_000)
        assertEquals("the new token is deleted too", 2, slow.deletions)
    }

    /** The process ended during the deletion: the mark is still there, and the next one deletes while somebody signs in. */
    @Test
    fun aDeletionAtTheStartDoesNotHoldUpWhoSignsIn() = runTest {
        state.registered = true
        val phone = SlowPhone(this)
        assertEquals(1, phone.source.deletions)
        phone.signIn("b")
        assertEquals(listOf("b fcm-1"), phone.sent)
        assertTrue("until it is over", state.registered)
        advanceTimeBy(60_000)
        assertEquals(listOf("b fcm-1", "b fcm-2"), phone.sent)
        assertTrue(state.registered)
    }

    @Test
    fun aSecondSignOutHookDeletesNothingTwice() = runTest {
        val store = MemoryTokenStore(Tokens("a", "r"))
        val slow = SlowPushTokenSource(backgroundScope, 7_000)
        val registrar = registrar(store, slow)
        registrar.start()
        runCurrent()
        store.signIns.change {
            store.save(null)
            registrar.onSignOut()
        }
        // As [AuthRepository.beginSession] does right after it.
        store.signIns.change {
            registrar.onSignOut()
            store.save(Tokens("b", "s"))
        }
        advanceTimeBy(60_000)

        assertEquals(1, slow.deletions)
        assertEquals("fcm-2", api.registered.last().token)
        assertTrue(state.registered)
    }

    /** UL-783: the mark would have the next launch delete a token that no session has. */
    @Test
    fun aTokenReadAfterTheEndLeavesNoMark() = runTest {
        val store = MemoryTokenStore(Tokens("a", "r"))
        val read = CompletableDeferred<Unit>()
        val waiting = object : PushTokenSource by source {
            override suspend fun token(): String {
                read.await()
                return "fcm-1"
            }
        }
        val registration = async { registrar(store, waiting).register() }
        runCurrent()
        store.save(null)
        read.complete(Unit)

        assertFalse(registration.await())
        assertFalse(state.registered)
        assertTrue(api.registered.isEmpty())
    }

    /** UL-619, from the gate of #109: whoever waits for a replaced opening is told at once. */
    @Test
    fun aReplacedOpeningIsToldThatItWillNotOpen() = runTest {
        val pending = PendingPushOpen()
        val older = pending.set(PushTarget("team", "a"))
        val newer = pending.set(PushTarget("team", "b"))

        assertTrue(older.isOpen.isCompleted)
        assertFalse(older.isOpen.await())
        assertFalse(newer.isOpen.isCompleted)
        assertTrue(older.asked < newer.asked)
    }

    @Test
    fun aSignOutDropsWhatWaitsForTheShell() = runTest {
        val pending = PendingPushOpen()
        pending.openings.offer(openingOf("a"))
        pending.onSignOut()
        assertNull(pending.openings.waiting.value)
    }

    @Test
    fun aMessagePushNamesItsConversation() {
        val data = mapOf("type" to "message", "workspaceId" to WORKSPACE.uppercase(), "channelId" to PUSH_CHANNEL, "messageId" to "m")

        assertEquals(PushTarget(WORKSPACE, PUSH_CHANNEL), PushExtras.target(data::get))
        assertNull(PushExtras.target((data + ("type" to "other"))::get))
        assertNull(PushExtras.target((data + ("channelId" to "../x"))::get))
        assertNull(PushExtras.target((data - "workspaceId")::get))
    }

    @Test
    fun aTappedNotificationIsTakenOnce() {
        val pending = PendingPushOpen()
        pending.set(PushTarget(WORKSPACE, PUSH_CHANNEL))

        assertEquals(PushTarget(WORKSPACE, PUSH_CHANNEL), pending.take()?.target)
        assertNull(pending.take())
    }

    @Test
    fun aSignOutThatCouldNotDeleteTheTokenFinishesAtTheNextLaunch() = runTest(UnconfinedTestDispatcher()) {
        val store = MemoryTokenStore(Tokens("a", "r"))
        val first = registrar(store)
        assertTrue(first.register())
        source.failDelete = true
        first.onSignOut()
        store.save(null)
        assertTrue(state.registered)

        source.failDelete = false
        registrar(store).start()
        advanceUntilIdle()

        assertEquals(1, source.deleted)
        assertFalse(state.registered)
    }

    @Test
    fun aDeviceNeverRegisteredHasNothingToDelete() = runTest(UnconfinedTestDispatcher()) {
        registrar(MemoryTokenStore()).onSignOut()

        assertEquals(0, source.deleted)
    }

    @Test
    fun signingOutDropsAWaitingTap() = runTest {
        val pending = PendingPushOpen()
        pending.set(PushTarget(WORKSPACE, PUSH_CHANNEL))

        pending.onSignOut()

        assertNull(pending.take())
    }
}
