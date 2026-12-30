package app.mobile

import app.mobile.realtime.ConnectionState
import app.mobile.realtime.FrameSocket
import app.mobile.realtime.FrameSocketFactory
import app.mobile.realtime.RealtimeAuth
import app.mobile.realtime.RealtimeClient
import app.mobile.realtime.RealtimeHandler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FakeFrameSocket : FrameSocket {
    override val frames = Channel<String>(Channel.UNLIMITED)
    val sent = mutableListOf<String>()
    var closed = false
    override var isBehind = false

    override fun send(text: String): Boolean {
        if (closed) return false
        sent += text
        return true
    }

    override fun close() {
        closed = true
        frames.close()
    }

    /** The server's side of a handshake that accepts. */
    fun accept() {
        frames.trySend(OPEN)
        frames.trySend("""40{"sid":"socket"}""")
    }

    companion object {
        const val OPEN = """0{"sid":"engine","upgrades":[],"pingInterval":25000,"pingTimeout":20000}"""
    }
}

class FakeRealtimeAuth(var current: String? = "token-1", var next: String? = "token-2") : RealtimeAuth {
    val refreshed = mutableListOf<String>()

    /** True: a refresh that returns null failed on the way, and the session goes on. */
    var keepsSession = false

    override fun token(): String? = current

    override suspend fun refresh(rejected: String): String? {
        refreshed += rejected
        if (next != null || !keepsSession) current = next
        return next
    }
}

class RecordingHandler : RealtimeHandler {
    var connects = 0
    val events = mutableListOf<String>()
    val states = mutableListOf<ConnectionState>()

    var onEachState: () -> Unit = {}

    override fun onState(state: ConnectionState) {
        onEachState()
        states += state
    }

    override suspend fun onConnected() {
        connects++
    }

    override suspend fun onEvent(name: String, payload: JsonElement?) {
        events += name
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RealtimeClientTest {
    private val sockets = mutableListOf<FakeFrameSocket>()
    private val auth = FakeRealtimeAuth()
    private val handler = RecordingHandler()
    private val client = RealtimeClient(
        url = "wss://app.example.com/socket.io/?EIO=4&transport=websocket",
        factory = FrameSocketFactory { FakeFrameSocket().also { sockets += it } },
        auth = auth,
        handler = handler,
        random = Random(42),
    )

    private fun TestScope.started() = backgroundScope.launch { client.run() }.also { runCurrent() }

    @Test
    fun itConnectsWithTheTokenCatchesUpAndThenSaysConnected() = runTest {
        started()
        assertEquals(ConnectionState.CONNECTING, client.state.value)

        val socket = sockets.single()
        socket.frames.send(FakeFrameSocket.OPEN)
        runCurrent()
        assertEquals(listOf("""40{"token":"token-1"}"""), socket.sent)

        socket.frames.send("""40{"sid":"socket"}""")
        runCurrent()
        assertEquals(1, handler.connects)
        assertEquals(ConnectionState.CONNECTED, client.state.value)
    }

    /** A flow's collector may sleep through a drop; what depends on every one of them must not. */
    @Test
    fun theHandlerHearsOfEveryStateBeforeItShows() = runTest {
        val shown = mutableListOf<ConnectionState>()
        handler.onEachState = { shown += client.state.value }
        val job = started()
        sockets.single().accept()
        runCurrent()
        sockets.single().frames.close()
        runCurrent()
        job.cancel()
        runCurrent()

        val states = listOf(
            ConnectionState.CONNECTING, ConnectionState.SYNCING, ConnectionState.CONNECTED, ConnectionState.RECONNECTING, ConnectionState.OFFLINE,
        )
        assertEquals(states, handler.states)
        assertEquals("each is still the one before", listOf(ConnectionState.OFFLINE) + states.dropLast(1), shown)
    }

    @Test
    fun pingsAreAnsweredAndEventsHandedOn() = runTest {
        started()
        val socket = sockets.single()
        socket.accept()
        runCurrent()

        socket.frames.send("2")
        socket.frames.send("""42["message:new",{"message":{}}]""")
        socket.frames.send("""42["channel:removed",{"channelIds":["a"]}]""")
        runCurrent()

        assertEquals("3", socket.sent[1])
        assertEquals(listOf("message:new", "channel:removed"), handler.events)
    }

    @Test
    fun aLostConnectionComesBackAfterABackoffAndCatchesUpAgain() = runTest {
        started()
        sockets.single().accept()
        runCurrent()

        sockets.single().frames.close()
        runCurrent()
        assertEquals(ConnectionState.RECONNECTING, client.state.value)
        assertEquals(1, sockets.size)

        advanceTimeBy(RealtimeClientBackoff.MAX_FIRST + 1)
        runCurrent()
        assertEquals(2, sockets.size)
        sockets.last().accept()
        runCurrent()

        assertEquals(2, handler.connects)
        assertEquals(ConnectionState.CONNECTED, client.state.value)
    }

    @Test
    fun withoutAPingTheConnectionIsConsideredDead() = runTest {
        started()
        sockets.single().accept()
        runCurrent()

        advanceTimeBy(45_000 + 1)
        runCurrent()

        assertTrue(sockets.first().closed)
        assertEquals(ConnectionState.RECONNECTING, client.state.value)
    }

    @Test
    fun aRefusedTokenIsRefreshedAndTheNewOneUsedAtOnce() = runTest {
        started()
        val first = sockets.single()
        first.frames.send(FakeFrameSocket.OPEN)
        first.frames.send("""44{"message":"Unauthorized","data":{"code":"auth.unauthorized"}}""")
        runCurrent()

        assertEquals(listOf("token-1"), auth.refreshed)
        assertEquals(2, sockets.size)
        sockets.last().frames.send(FakeFrameSocket.OPEN)
        runCurrent()
        assertEquals(listOf("""40{"token":"token-2"}"""), sockets.last().sent)
    }

    @Test
    fun aSessionThatCannotBeRefreshedStopsTheConnection() = runTest {
        auth.next = null
        val job = started()
        sockets.single().frames.send(FakeFrameSocket.OPEN)
        sockets.single().frames.send("""44{"data":{"code":"auth.unauthorized"}}""")
        runCurrent()

        assertTrue(job.isCompleted)
        assertEquals(ConnectionState.OFFLINE, client.state.value)
        assertEquals(1, sockets.size)
    }

    @Test
    fun aFailedRefreshOfALivingSessionIsTriedAgainLater() = runTest {
        auth.next = null
        auth.keepsSession = true
        started()
        sockets.single().frames.send(FakeFrameSocket.OPEN)
        sockets.single().frames.send("""44{"message":"Unauthorized","data":{"code":"auth.unauthorized"}}""")
        runCurrent()
        assertEquals(ConnectionState.RECONNECTING, client.state.value)
        assertEquals("not at once", 1, sockets.size)

        // Meanwhile another call refreshed the pair.
        auth.current = "token-2"
        advanceTimeBy(1_501)
        runCurrent()
        assertEquals(2, sockets.size)
        sockets[1].accept()
        runCurrent()

        assertEquals("""40{"token":"token-2"}""", sockets[1].sent.first())
        assertEquals(ConnectionState.CONNECTED, client.state.value)
    }

    @Test
    fun anUnconfirmedAccountIsNotRetried() = runTest {
        val job = started()
        sockets.single().frames.send(FakeFrameSocket.OPEN)
        sockets.single().frames.send("""44{"data":{"code":"auth.email_not_verified"}}""")
        runCurrent()

        assertTrue(job.isCompleted)
        assertEquals(1, sockets.size)
    }

    @Test
    fun stoppingClosesTheSocketAndSaysOffline() = runTest {
        val job = started()
        sockets.single().accept()
        runCurrent()

        job.cancel()
        runCurrent()

        assertTrue(sockets.single().closed)
        assertEquals(ConnectionState.OFFLINE, client.state.value)
    }

    @Test
    fun theBackoffGrowsWithJitterUpToACap() {
        val first = client.backoff(0)
        assertTrue(first in 1_000L..1_500L)
        assertTrue(client.backoff(3) in 8_000L..12_000L)
        assertTrue(client.backoff(20) in 30_000L..45_000L)
    }

    private val payload = buildJsonObject { put("channelId", "c") }
    private val packet = """42["typing",{"channelId":"c"}]"""

    @Test
    fun nothingIsEmittedBeforeTheServerAccepted() = runTest {
        assertFalse(client.emit("typing", payload))
        started()
        val socket = sockets.single()
        assertFalse(client.emit("typing", payload))
        socket.frames.send(FakeFrameSocket.OPEN)
        runCurrent()
        assertFalse(client.emit("typing", payload))
        socket.frames.send("""40{"sid":"socket"}""")
        runCurrent()
        assertEquals("only the handshake", 1, socket.sent.size)
        assertTrue(client.emit("typing", payload))
        assertEquals(packet, socket.sent.last())
    }

    @Test
    fun emitWithoutAConnectionSendsNothingLater() = runTest {
        started()
        sockets.single().accept()
        runCurrent()
        sockets.single().frames.close()
        runCurrent()
        // Some socket still takes what it can no longer send.
        sockets.single().closed = false
        assertFalse(client.emit("typing", payload))
        advanceTimeBy(60_000)
        runCurrent()
        sockets.last().accept()
        runCurrent()
        assertEquals(ConnectionState.CONNECTED, client.state.value)
        assertFalse(sockets.any { packet in it.sent })
    }

    @Test
    fun anEmitGoesToTheConnectionThatIsUp() = runTest {
        started()
        sockets.single().accept()
        runCurrent()
        sockets.single().frames.close()
        advanceTimeBy(60_000)
        runCurrent()
        sockets.last().accept()
        runCurrent()
        assertTrue(client.emit("typing", payload))
        assertEquals(listOf(sockets.last()), sockets.filter { packet in it.sent })
    }

    @Test
    fun onlyOneWriteWaitsAtATime() = runTest {
        started()
        val socket = sockets.single()
        socket.accept()
        runCurrent()
        socket.isBehind = true
        assertFalse(client.emit("typing", payload))
        assertFalse(packet in socket.sent)
        socket.isBehind = false
        assertTrue(client.emit("typing", payload))
    }

    @Test
    fun aRunThatIsStoppedTakesNothingMore() = runTest {
        val job = started()
        sockets.single().accept()
        runCurrent()
        job.cancel()
        runCurrent()
        assertFalse(client.emit("typing", payload))
    }
}

/** The first retry waits at most 1 s plus half again of jitter. */
private object RealtimeClientBackoff {
    const val MAX_FIRST = 1_500L
}
