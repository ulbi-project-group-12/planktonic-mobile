package app.mobile

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.MessagesApi
import app.mobile.api.apis.ReadStateApi
import app.mobile.api.models.ChannelMarkReadRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionRetrofit
import app.mobile.auth.TokenRefresher
import app.mobile.chats.ChannelAccess
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.di.AppModule
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread

/** Through the clients the app is built with: which answers show that the user is in a channel (UL-938). */
class ChannelAccessTest {
    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

    @Volatile
    private var status = "200 OK"

    init {
        thread(isDaemon = true) {
            while (!listener.isClosed) {
                try {
                    listener.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        var length = 0
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
                            if (line.isEmpty()) break
                        }
                        repeat(length) { input.read() }
                        socket.getOutputStream().write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray())
                    }
                } catch (_: IOException) {
                    // Closed, by the test or by the client.
                }
            }
        }
    }

    @After
    fun close() = listener.close()

    private val access = ChannelAccess()
    private val store = signedInStore()
    private val base = OkHttpClient()
    private val configuration = AppConfiguration.Ready(AppEnvironment.DEV, "http://127.0.0.1:${listener.localPort}")
    private val refresher = TokenRefresher(store, AppModule.refreshApi(configuration, base))
    private val session = AppModule.sessionRetrofit(configuration, base, store, refresher, access)

    private val channel = UUID.fromString("ABCDEF00-0000-4000-8000-000000000001")

    /** How many times [channel] was noted during [request]; the body is not one the client can read, which changes nothing. */
    private fun <A> noted(api: SessionApi<A>, request: suspend A.() -> Unit): Int = runBlocking {
        val before = access.count(channel.toString())
        runCatching { store.signIns.bound { api { request() } } }
        access.count(channel.toString().uppercase()) - before
    }

    private fun channels(retrofit: SessionRetrofit) = retrofit.create(ChannelsApi::class.java)

    @Test
    fun everyAnswerOfTheChannelCounts() {
        val messages = session.create(MessagesApi::class.java)
        assertEquals("newest", 1, noted(messages) { messagesList(channel) })
        assertEquals("older", 1, noted(messages) { messagesList(channel, beforeSeq = "5") })
        assertEquals("newer", 1, noted(messages) { messagesList(channel, afterSeq = "5") })
        assertEquals("window", 1, noted(messages) { messagesList(channel, aroundSeq = "5") })
        assertEquals("details", 1, noted(channels(session)) { channelGetById("team", channel) })
        assertEquals("members", 1, noted(channels(session)) { channelListMembers("team", channel) })
        assertEquals("read mark", 1, noted(session.create(ReadStateApi::class.java)) { channelMarkRead(channel, ChannelMarkReadRequest(seq = "5")) })
    }

    @Test
    fun aRefusalAnotherChannelAndAListOfAProjectDoNot() {
        assertEquals(0, noted(channels(session)) { channelGetById("team", UUID.randomUUID()) })
        assertEquals(0, noted(channels(session)) { channelList("team", "key") })
        for (refusal in listOf("403 Forbidden", "404 Not Found", "500 Internal Server Error")) {
            status = refusal
            assertEquals(refusal, 0, noted(channels(session)) { channelGetById("team", channel) })
        }
    }

    /** The ids of a list are plain text, and each source may write them in its own case. */
    @Test
    fun theCaseOfAnIdDoesNotMatter() {
        access.note(channel.toString().uppercase())
        assertEquals(1, access.count(channel.toString()))
    }

    @Test
    fun theLeavesOwnRequestsDoNot() {
        val question = AppModule.leaveQuestionRetrofit(configuration, base, store, refresher)
        val post = AppModule.singleShotRetrofit(configuration, base, store, refresher)
        assertEquals(0, noted(channels(question)) { channelGetById("team", channel) })
        assertEquals(0, noted(channels(post)) { channelLeave("team", channel) })
    }
}
