package app.mobile

import app.mobile.realtime.Frame
import app.mobile.realtime.SocketIo
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class SocketIoFramesTest {
    @Test
    fun theUrlIsTheApiHostOnTheWebSocketScheme() {
        assertEquals("wss://app.example.com/socket.io/?EIO=4&transport=websocket", SocketIo.url("https://app.example.com/"))
        assertEquals("ws://10.0.2.2:3001/socket.io/?EIO=4&transport=websocket", SocketIo.url("http://10.0.2.2:3001"))
    }

    @Test
    fun theConnectFrameCarriesTheHandshakeAuth() {
        assertEquals("""40{"token":"abc"}""", SocketIo.connect("abc"))
    }

    @Test
    fun anEventIsWrittenAsItIsRead() {
        val packet = SocketIo.event("typing", buildJsonObject { put("channelId", "a \"b\"") })
        assertEquals("""42["typing",{"channelId":"a \"b\""}]""", packet)
        assertEquals(Frame.Event("typing", buildJsonObject { put("channelId", "a \"b\"") }), SocketIo.decode(packet))
    }

    @Test
    fun engineFrames() {
        assertEquals(Frame.Open(25_000, 20_000), SocketIo.decode("""0{"sid":"x","upgrades":[],"pingInterval":25000,"pingTimeout":20000,"maxPayload":1000000}"""))
        assertEquals(Frame.Ping, SocketIo.decode("2"))
        assertEquals(Frame.Closed, SocketIo.decode("1"))
        assertEquals(Frame.Other, SocketIo.decode(""))
    }

    @Test
    fun socketIoPackets() {
        assertEquals(Frame.Connected, SocketIo.decode("""40{"sid":"y"}"""))
        assertEquals(Frame.Closed, SocketIo.decode("41"))
        assertEquals(
            Frame.ConnectError("auth.unauthorized"),
            SocketIo.decode("""44{"message":"Unauthorized","data":{"code":"auth.unauthorized"}}"""),
        )
        assertEquals(Frame.ConnectError(null), SocketIo.decode("""44{"message":"x"}"""))
        // Another namespace is not ours.
        assertEquals(Frame.Other, SocketIo.decode("""40/admin,{"sid":"z"}"""))
    }

    @Test
    fun eventsKeepTheirNameAndPayload() {
        val event = SocketIo.decode("""42["channel:changed",{"workspaceSlug":"team","channelId":"c"}]""") as Frame.Event
        assertEquals("channel:changed", event.name)
        assertEquals(JsonPrimitive("team"), event.payload?.jsonObject?.get("workspaceSlug"))

        val withAck = SocketIo.decode("""4212["message:new",{}]""") as Frame.Event
        assertEquals("message:new", withAck.name)

        assertEquals(Frame.Other, SocketIo.decode("42not json"))
        assertEquals(Frame.Other, SocketIo.decode("""42[1,2]"""))
    }
}
