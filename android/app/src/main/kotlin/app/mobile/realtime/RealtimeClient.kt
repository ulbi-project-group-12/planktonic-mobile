package app.mobile.realtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.random.Random

/** CONNECTION_STATES in packages/contracts/src/realtime.ts. */
enum class ConnectionState {
    CONNECTING,
    CONNECTED,

    /** Connected again, reading what was missed meanwhile. */
    SYNCING,
    RECONNECTING,

    /** No network, in the background, or signed out: the stored data shows. */
    OFFLINE,
}

/** What screens read: the live connection's state. */
interface Realtime {
    val state: StateFlow<ConnectionState>

    /**
     * Writes an event to the connection that is up, now or never: false when there is none that the server has accepted, or
     * when it does not take it at once. Nothing is kept for later. It never blocks.
     */
    fun emit(name: String, payload: JsonObject): Boolean = false
}

/** One WebSocket. Text frames arrive on [frames]; it is closed (and the channel too) on failure. */
interface FrameSocket {
    val frames: Channel<String>

    fun send(text: String): Boolean

    /** Whether something that [send] took is not written yet: the network does not keep up, or is gone. */
    val isBehind: Boolean

    fun close()
}

fun interface FrameSocketFactory {
    fun open(url: String): FrameSocket
}

/** What the client does with the connection: catch up after each connect, apply each event. */
interface RealtimeHandler {
    /** Every state, in order and before anyone else sees it: [Realtime.state] may skip a short drop. */
    fun onState(state: ConnectionState)

    /** After every (re)connect: read through REST what the socket could not deliver. */
    suspend fun onConnected()

    suspend fun onEvent(name: String, payload: JsonElement?)
}

/** The access token to connect with, and a fresh one when the server refused it. */
interface RealtimeAuth {
    fun token(): String?

    /** A new token after a refusal; null when the session is over or the server could not be reached. */
    suspend fun refresh(rejected: String): String?
}

/**
 * The live connection (UL-518): a Socket.IO client over one WebSocket, kept up while [run] runs.
 *
 * Socket.IO delivers at most once and keeps nothing for a client that is away (ADR-0001/0006), so
 * every connect, the first one included, is followed by a REST catch-up ([RealtimeHandler.onConnected])
 * before the state says CONNECTED. A lost connection is retried with exponential backoff and
 * jitter; a refused token is refreshed once and retried at once, or after the same backoff when the
 * refresh failed but the session goes on. The heartbeat is the server's:
 * without a ping for `pingInterval + pingTimeout`, the connection is considered dead.
 */
class RealtimeClient(
    private val url: String,
    private val factory: FrameSocketFactory,
    private val auth: RealtimeAuth,
    private val handler: RealtimeHandler,
    private val random: Random = Random.Default,
) : Realtime {
    private val mutableState = MutableStateFlow(ConnectionState.OFFLINE)
    override val state: StateFlow<ConnectionState> = mutableState.asStateFlow()

    /** The socket of this moment, from the server's yes until the connection ends. */
    @Volatile
    private var accepted: FrameSocket? = null

    override fun emit(name: String, payload: JsonObject): Boolean {
        val socket = accepted ?: return false
        return !socket.isBehind && socket.send(SocketIo.event(name, payload))
    }

    private fun enter(state: ConnectionState) {
        handler.onState(state)
        mutableState.value = state
    }

    /** Why one connection ended. */
    internal enum class Ending { LOST, REFUSED_TOKEN, REFUSED_FOR_GOOD }

    /** Keeps the connection up until cancelled; then the state is OFFLINE. */
    suspend fun run() {
        var failures = 0
        var refusals = 0
        var everConnected = false
        try {
            while (true) {
                val token = auth.token() ?: return
                enter(if (everConnected || failures > 0) ConnectionState.RECONNECTING else ConnectionState.CONNECTING)
                val ending = connectOnce(token) {
                    everConnected = true
                    failures = 0
                    refusals = 0
                }
                when (ending) {
                    Ending.REFUSED_TOKEN -> {
                        if (auth.refresh(token) == null) {
                            if (auth.token() == null) return
                            // Signed in, but the refresh got no answer: that says nothing about the session.
                            enter(ConnectionState.RECONNECTING)
                            delay(backoff(failures++))
                        } else if (++refusals > 1) {
                            // A fresh token refused again: back off instead of a tight loop.
                            delay(backoff(failures++))
                        }
                    }
                    Ending.REFUSED_FOR_GOOD -> return
                    Ending.LOST -> {
                        enter(ConnectionState.RECONNECTING)
                        delay(backoff(failures++))
                    }
                }
            }
        } finally {
            enter(ConnectionState.OFFLINE)
        }
    }

    internal fun backoff(failures: Int): Long {
        val base = (INITIAL_BACKOFF_MS shl failures.coerceAtMost(5)).coerceAtMost(MAX_BACKOFF_MS)
        // Up to half again at random, so many clients do not come back in the same second.
        return base + random.nextLong(base / 2 + 1)
    }

    private suspend fun connectOnce(token: String, onAccepted: () -> Unit): Ending {
        val socket = factory.open(url)
        try {
            val open = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { nextUseful(socket) } as? Frame.Open ?: return Ending.LOST
            val deadline = open.pingIntervalMs + open.pingTimeoutMs
            if (!socket.send(SocketIo.connect(token))) return Ending.LOST
            when (val answer = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { nextUseful(socket) }) {
                Frame.Connected -> Unit
                is Frame.ConnectError -> return when (answer.code) {
                    "auth.unauthorized" -> Ending.REFUSED_TOKEN
                    // An unconfirmed account gets no feed; retrying will not change that.
                    "auth.email_not_verified" -> Ending.REFUSED_FOR_GOOD
                    else -> Ending.LOST
                }
                else -> return Ending.LOST
            }
            onAccepted()
            accepted = socket
            return coroutineScope {
                // Events that arrive during the catch-up are applied as they come; the catch-up
                // merges with them (the newer copy of a message wins).
                enter(ConnectionState.SYNCING)
                val sync = launch {
                    try {
                        handler.onConnected()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A failed read leaves the stored data; the next connect tries again.
                    }
                    if (mutableState.value == ConnectionState.SYNCING) enter(ConnectionState.CONNECTED)
                }
                val ending = listen(socket, deadline)
                sync.cancel()
                ending
            }
        } finally {
            accepted = null
            socket.close()
        }
    }

    private suspend fun listen(socket: FrameSocket, heartbeatMs: Long): Ending {
        while (true) {
            val text = withTimeoutOrNull(heartbeatMs) { socket.frames.receiveCatching() } ?: return Ending.LOST
            val frame = text.getOrNull()?.let(SocketIo::decode) ?: return Ending.LOST
            when (frame) {
                Frame.Ping -> if (!socket.send(SocketIo.PONG)) return Ending.LOST
                is Frame.Event -> try {
                    handler.onEvent(frame.name, frame.payload)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // One bad event must not end the connection; the next catch-up repairs the data.
                }
                Frame.Closed -> return Ending.LOST
                is Frame.ConnectError -> return Ending.LOST
                else -> Unit
            }
        }
    }

    /** The next frame that is not a ping (answered on the way), or null when the socket closed. */
    private suspend fun nextUseful(socket: FrameSocket): Frame? {
        while (true) {
            val text = socket.frames.receiveCatching().getOrNull() ?: return null
            val frame = SocketIo.decode(text)
            if (frame == Frame.Ping) socket.send(SocketIo.PONG) else if (frame != Frame.Other) return frame
        }
    }

    internal companion object {
        const val HANDSHAKE_TIMEOUT_MS = 20_000L
        const val INITIAL_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
    }
}
