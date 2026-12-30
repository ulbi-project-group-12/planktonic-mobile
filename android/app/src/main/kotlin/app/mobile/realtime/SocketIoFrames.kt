package app.mobile.realtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** A text frame of Engine.IO 4 / Socket.IO 5 over a WebSocket, as far as this app needs it. */
sealed interface Frame {
    /** Engine.IO OPEN: the server's heartbeat timing. */
    data class Open(val pingIntervalMs: Long, val pingTimeoutMs: Long) : Frame

    data object Ping : Frame

    /** Engine.IO CLOSE, or Socket.IO DISCONNECT of the main namespace. */
    data object Closed : Frame

    /** Socket.IO CONNECT accepted: the handshake (auth) passed. */
    data object Connected : Frame

    /** Socket.IO CONNECT_ERROR, with the server's code (`auth.unauthorized`, ...) when it gave one. */
    data class ConnectError(val code: String?) : Frame

    data class Event(val name: String, val payload: JsonElement?) : Frame

    /** Anything else (binary placeholders, acks, other namespaces): ignored. */
    data object Other : Frame
}

/**
 * The protocol of the server's socket.io 4 (apps/api/src/modules/realtime), WebSocket transport
 * only: `0{…}` open, `2`/`3` ping/pong, `40{auth}` connect, `40{sid}` accepted, `44{…}` refused,
 * `42["name",payload]` event, `41` and `1` close. The query `EIO=4&transport=websocket` asks for it.
 */
object SocketIo {
    private val json = Json { ignoreUnknownKeys = true }

    /** `wss://host/socket.io/?EIO=4&transport=websocket` for an `https://host` API base. */
    fun url(apiBaseUrl: String, path: String = SOCKET_PATH): String {
        val base = apiBaseUrl.trimEnd('/')
        val ws = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> base
        }
        return "$ws$path/?EIO=4&transport=websocket"
    }

    /** CONNECT to the main namespace with `SocketHandshakeAuth` (packages/contracts/src/realtime.ts). */
    fun connect(token: String): String = "40" + buildJsonObject { put("token", token) }.toString()

    /** EVENT in the main namespace, without an acknowledgement. */
    fun event(name: String, payload: JsonObject): String = "42" + JsonArray(listOf(JsonPrimitive(name), payload)).toString()

    const val PONG = "3"

    fun decode(text: String): Frame {
        if (text.isEmpty()) return Frame.Other
        return when (text[0]) {
            '0' -> open(text.substring(1))
            '1' -> Frame.Closed
            '2' -> Frame.Ping
            '4' -> socketIo(text.substring(1))
            else -> Frame.Other
        }
    }

    private fun open(body: String): Frame {
        val data = parse(body) as? JsonObject ?: return Frame.Other
        val interval = (data["pingInterval"] as? JsonPrimitive)?.longOrNull ?: DEFAULT_PING_INTERVAL_MS
        val timeout = (data["pingTimeout"] as? JsonPrimitive)?.longOrNull ?: DEFAULT_PING_TIMEOUT_MS
        return Frame.Open(interval, timeout)
    }

    private fun socketIo(packet: String): Frame {
        if (packet.isEmpty()) return Frame.Other
        val rest = packet.substring(1)
        // A namespace other than "/" starts with "/name,": not ours.
        if (rest.startsWith("/")) return Frame.Other
        return when (packet[0]) {
            '0' -> Frame.Connected
            '1' -> Frame.Closed
            '2' -> event(rest)
            '4' -> {
                val data = parse(rest) as? JsonObject
                val code = (data?.get("data") as? JsonObject)?.get("code")?.jsonPrimitive?.contentOrNull
                Frame.ConnectError(code)
            }
            else -> Frame.Other
        }
    }

    private fun event(body: String): Frame {
        // An ack id may precede the array: `42 12["name", …]`.
        val start = body.indexOf('[')
        if (start < 0) return Frame.Other
        val array = parse(body.substring(start)) as? JsonArray ?: return Frame.Other
        val name = (array.firstOrNull() as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return Frame.Other
        return Frame.Event(name, array.getOrNull(1))
    }

    private fun parse(body: String): JsonElement? =
        try {
            json.parseToJsonElement(body)
        } catch (_: IllegalArgumentException) {
            null
        }

    /** SOCKET_PATH in packages/contracts/src/realtime.ts. */
    const val SOCKET_PATH = "/socket.io"

    private const val DEFAULT_PING_INTERVAL_MS = 25_000L
    private const val DEFAULT_PING_TIMEOUT_MS = 20_000L
}
