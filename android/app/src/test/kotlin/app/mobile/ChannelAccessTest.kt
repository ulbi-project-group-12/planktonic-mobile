package app.mobile

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.MessagesApi
import app.mobile.api.apis.PinsApi
import app.mobile.api.apis.ReactionsApi
import app.mobile.api.apis.ReadStateApi
import app.mobile.api.apis.SavedMessagesApi
import app.mobile.api.apis.ThreadsApi
import app.mobile.api.models.ChannelMarkReadRequest
import app.mobile.api.models.ChannelUpdateRequest
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesForwardRequest
import app.mobile.api.models.MessagesUpdateRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.SessionRetrofit
import app.mobile.auth.TokenRefresher
import app.mobile.chats.ChannelAccess
import app.mobile.chats.PendingRemovals
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.di.AppModule
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import retrofit2.HttpException

/** Through the clients the app is built with: which answers show that the user is in a channel (UL-938). */
class ChannelAccessTest {
    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

    @Volatile
    private var status = "200 OK"

    @Volatile
    private var answer = "{}"

    /** Runs while a request is with the server. */
    @Volatile
    private var onRequest: () -> Unit = {}

    /** Method and path of each request that has come. */
    private val arrived = CopyOnWriteArrayList<String>()

    init {
        thread(isDaemon = true) {
            while (!listener.isClosed) {
                try {
                    listener.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val request = input.readLine() ?: return@use
                        arrived += request.substringBeforeLast(' ').substringBefore('?')
                        var length = 0
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
                            if (line.isEmpty()) break
                        }
                        repeat(length) { input.read() }
                        onRequest()
                        val body = if (status.startsWith("204")) "" else "Content-Type: application/json\r\nContent-Length: ${answer.length}\r\n"
                        socket.getOutputStream().write("HTTP/1.1 $status\r\n${body}Connection: close\r\n\r\n${if (body.isEmpty()) "" else answer}".toByteArray())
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
    private val removals = PendingRemovals()
    private val store = signedInStore()
    private val base = OkHttpClient()
    private val configuration = AppConfiguration.Ready(AppEnvironment.DEV, "http://127.0.0.1:${listener.localPort}")
    private val refresher = TokenRefresher(store, AppModule.refreshApi(configuration, base))
    private val session = AppModule.sessionRetrofit(configuration, base, store, refresher, access, removals)

    private val channel = UUID.fromString("ABCDEF00-0000-4000-8000-000000000001")

    /**
     * How many times [channel] was noted during [request], which must reach the server as [route].
     * The body is not one the client can read, which changes nothing.
     */
    private fun <A> noted(api: SessionApi<A>, route: String, request: suspend A.() -> Unit): Int = runBlocking {
        val before = access.count(channel.toString())
        arrived.clear()
        runCatching { store.signIns.bound { api { request() } } }
        assertEquals(setOf(route), arrived.toSet())
        access.count(channel.toString().uppercase()) - before
    }

    private fun channels(retrofit: SessionRetrofit) = retrofit.create(ChannelsApi::class.java)

    @Test
    fun everyAnswerOfTheChannelCounts() {
        val messages = session.create(MessagesApi::class.java)
        assertEquals("newest", 1, noted(messages, "GET /api/channels/$channel/messages") { messagesList(channel) })
        assertEquals("older", 1, noted(messages, "GET /api/channels/$channel/messages") { messagesList(channel, beforeSeq = "5") })
        assertEquals("newer", 1, noted(messages, "GET /api/channels/$channel/messages") { messagesList(channel, afterSeq = "5") })
        assertEquals("window", 1, noted(messages, "GET /api/channels/$channel/messages") { messagesList(channel, aroundSeq = "5") })
        assertEquals("details", 1, noted(channels(session), "GET /api/workspaces/team/channels/$channel") { channelGetById("team", channel) })
        assertEquals("invitation", 1, noted(channels(session), "POST /api/workspaces/team/channels/$channel/invites/$channel/accept") { channelAcceptInvite("team", channel, channel) })
        assertEquals("archive state", 1, noted(channels(session), "PATCH /api/workspaces/team/channels/$channel") { channelUpdate("team", channel, ChannelUpdateRequest()) })
        assertEquals("members", 1, noted(channels(session), "GET /api/workspaces/team/channels/$channel/members") { channelListMembers("team", channel) })
        assertEquals("read mark", 1, noted(session.create(ReadStateApi::class.java), "POST /api/channels/$channel/read") { channelMarkRead(channel, ChannelMarkReadRequest(seq = "5")) })
    }

    /** UL-608: a refusal may be about the target, and a copy the server has comes back whoever may read the source. No press goes twice by itself. */
    @Test
    fun aForwardSaysNothingOfItsChannelAndIsNotRepeated() {
        val messages = AppModule.singleShotRetrofit(configuration, base, store, refresher).create(MessagesApi::class.java)
        val before = runBlocking { access.observeLosses(channel.toString()).first() }
        for (one in listOf("200 OK", "404 Not Found", "503 Service Unavailable")) {
            status = one
            answer = """{"code":"channel.not_found"}"""
            val request = MessagesForwardRequest(clientMsgId = UUID.randomUUID(), targetChannelId = UUID.randomUUID())
            assertEquals(one, 0, noted(messages, "POST /api/channels/$channel/messages/$channel/forward") { messagesForward(channel, channel, request) })
            assertEquals(one, 1, arrived.size)
        }
        assertEquals(before, runBlocking { access.observeLosses(channel.toString()).first() })
    }

    @Test
    fun aRefusalAnotherChannelAndAListOfAProjectDoNot() {
        val other = UUID.randomUUID()
        assertEquals(0, noted(channels(session), "GET /api/workspaces/team/channels/$other") { channelGetById("team", other) })
        assertEquals(0, noted(channels(session), "GET /api/workspaces/team/projects/key/channels") { channelList("team", "key") })
        for (refusal in listOf("403 Forbidden", "404 Not Found", "500 Internal Server Error")) {
            status = refusal
            assertEquals(refusal, 0, noted(channels(session), "GET /api/workspaces/team/channels/$channel") { channelGetById("team", channel) })
        }
    }

    /** UL-596: every route of the channel, listed or not; an answer that is no refusal says nothing. */
    @Test
    fun aRefusedRequestOfTheChannelIsALoss() {
        val messages = session.create(MessagesApi::class.java)
        val message = UUID.randomUUID()
        val path = "/api/channels/$channel"
        val losses = { runBlocking { access.observeLosses(channel.toString().uppercase()).first() } }
        val bodies = listOf("{\"code\":\"channel.not_found\"}" to true, "<html>" to false)
        for ((body, isOfApi) in bodies) for ((refusal, counts) in mapOf("403 Forbidden" to 1, "404 Not Found" to 1, "409 Conflict" to 0, "500 Internal Server Error" to 0, "200 OK" to 0)) {
            status = refusal
            answer = body
            val before = losses()
            noted(messages, "GET $path/messages") { messagesList(channel) }
            noted(messages, "PATCH $path/messages/$message") { messagesUpdate(channel, message, MessagesUpdateRequest(body = "hi", version = 1)) }
            noted(session.create(ReadStateApi::class.java), "POST $path/read") { channelMarkRead(channel, ChannelMarkReadRequest(seq = "5")) }
            noted(channels(session), "GET /api/workspaces/team/channels/$channel") { channelGetById("team", channel) }
            noted(channels(session), "GET /api/workspaces/team/channels/${UUID(0, 1)}") { channelGetById("team", UUID(0, 1)) }
            assertEquals("$refusal $body", if (isOfApi) counts * 4 else 0, losses() - before)
        }
    }

    /** A message that is gone says nothing against its channel, whatever is done with it; no other code is taken for that. One without a code is not of the api. */
    @Test
    fun aMissingMessageIsNoLoss() {
        val message = UUID.randomUUID()
        val path = "/api/channels/$channel"
        val messages = session.create(MessagesApi::class.java)
        val losses = { runBlocking { access.observeLosses(channel.toString()).first() } }
        val all = mapOf<String, () -> Unit>(
            "save" to { noted(session.create(SavedMessagesApi::class.java), "PUT $path/messages/$message/saved") { savedMessageSave(channel, message) } },
            "edit" to { noted(messages, "PATCH $path/messages/$message") { messagesUpdate(channel, message, MessagesUpdateRequest(body = "hi", version = 1)) } },
            "delete" to { noted(messages, "DELETE $path/messages/$message") { messagesDelete(channel, message) } },
            "pin" to { noted(session.create(PinsApi::class.java), "PUT $path/pins/$message") { pinsPin(channel, message) } },
            "reaction" to { noted(session.create(ReactionsApi::class.java), "PUT $path/messages/$message/reactions/x") { reactionsAdd(channel, message, "x") } },
            "thread" to { noted(session.create(ThreadsApi::class.java), "GET $path/messages/$message/replies") { threadsList(channel, message) } },
        )
        val answers = mapOf("message.not_found" to 0, "message.send_forbidden" to 0, "auth.email_not_verified" to 0, "impersonation.forbidden" to 0, "channel.not_found" to 1, "invite.not_found" to 1, null to 0)
        val random = Random(1)
        // In any order: each answer counts by itself.
        repeat(200) {
            val (what, request) = all.entries.random(random)
            val (code, isLoss) = answers.entries.random(random)
            val isForbidden = random.nextInt(4) == 0
            status = if (isForbidden) "403 Forbidden" else "404 Not Found"
            answer = code?.let { "{\"code\":\"$it\"}" } ?: listOf("", "<html>", "{}").random(random)
            val before = losses()
            request()
            assertEquals("$what $status $answer", isLoss, losses() - before)
        }
    }

    /** The code is read on the way, and whoever asked still gets all of it. */
    @Test
    fun theRefusalReachesTheCallerWhole() = runBlocking {
        status = "404 Not Found"
        answer = "{\"code\":\"message.not_found\",\"x\":\"${"y".repeat(20_000)}\"}"
        val failure = runCatching { store.signIns.bound { session.create(MessagesApi::class.java).invoke { messagesDelete(channel, UUID.randomUUID()) } } }.exceptionOrNull()
        assertEquals(answer, (failure as HttpException).response()?.errorBody()?.string())
        assertEquals(0, access.observeLosses(channel.toString()).first())
    }

    /** The ids of a list are plain text, and each source may write them in its own case. */
    @Test
    fun theCaseOfAnIdDoesNotMatter() {
        access.note(channel.toString().uppercase())
        assertEquals(1, access.count(channel.toString()))
    }

    @Test
    fun theLeaveItselfDoesNot() {
        val post = AppModule.singleShotRetrofit(configuration, base, store, refresher)
        assertEquals(0, noted(channels(post), "POST /api/workspaces/team/channels/$channel/leave") { channelLeave("team", channel) })
    }

    /** UL-902. */
    @Test
    fun anAnswerTakesAnEarlierRemovalBackButNotOneNotedWhileItWasOut() {
        val messages = session.create(MessagesApi::class.java)
        val ask: suspend MessagesApi.() -> Unit = { messagesList(channel) }
        removals.note("1", listOf(channel.toString().uppercase()))
        onRequest = { removals.note("1", listOf(channel.toString())) }
        noted(messages, "GET /api/channels/$channel/messages", ask)
        assertNotNull("asked before the removal", removals.of(channel.toString()))

        onRequest = {}
        status = "404 Not Found"
        noted(messages, "GET /api/channels/$channel/messages", ask)
        assertNotNull("refused", removals.of(channel.toString()))

        status = "200 OK"
        noted(messages, "GET /api/channels/$channel/messages", ask)
        assertNull(removals.of(channel.toString()))
    }

    /** Only a read says that the user can read there: the server may accept a write, or repeat its answer, on another ground. */
    @Test
    fun onlyAReadTakesARemovalBack() {
        val messages = session.create(MessagesApi::class.java)
        val message = UUID.randomUUID()
        val path = "/api/channels/$channel"
        val writes = mapOf<String, suspend MessagesApi.() -> Unit>(
            "POST $path/messages" to { messagesCreate(channel, MessagesCreateRequest(clientMsgId = UUID.randomUUID(), body = "hi")) },
            "PATCH $path/messages/$message" to { messagesUpdate(channel, message, MessagesUpdateRequest(body = "hi", version = 1)) },
            "DELETE $path/messages/$message" to { messagesDelete(channel, message) },
        )
        removals.note("1", listOf(channel.toString()))
        for ((route, write) in writes) {
            assertEquals("a running question sees it: $route", 1, noted(messages, route, write))
            assertNotNull(route, removals.of(channel.toString()))
        }
        noted(session.create(ReadStateApi::class.java), "POST $path/read") { channelMarkRead(channel, ChannelMarkReadRequest(seq = "5")) }
        assertNotNull("read mark", removals.of(channel.toString()))

        noted(messages, "GET $path/messages") { messagesList(channel) }
        assertNull(removals.of(channel.toString()))
    }

    /** What is written or attached after a removal is asked about again once the user could read there, and not sooner (UL-889). */
    @Test
    fun onlyAReadAskedForAfterARemovalEndsIt() {
        val messages = session.create(MessagesApi::class.java)
        val id = channel.toString()
        val read: suspend MessagesApi.() -> Unit = { messagesList(channel) }
        onRequest = { access.noteRemoved(id.uppercase()) }
        noted(messages, "GET /api/channels/$channel/messages", read)
        assertTrue("asked before it", access.isRemoved(id))

        onRequest = {}
        noted(messages, "POST /api/channels/$channel/messages") { messagesCreate(channel, MessagesCreateRequest(clientMsgId = UUID.randomUUID(), body = "hi")) }
        access.note(id)
        access.notePush(id)
        access.noteEverywhere()
        assertTrue("a write, a link, a push or an invitation", access.isRemoved(id))
        status = "404 Not Found"
        noted(messages, "GET /api/channels/$channel/messages", read)
        assertTrue("refused", access.isRemoved(id))

        status = "200 OK"
        noted(messages, "GET /api/channels/$channel/messages", read)
        assertFalse(access.isRemoved(id))
    }

    /** By either client: the process may end before the deletion. */
    @Test
    fun theAnswerToALeaveKeepsTheNoteForTheNextProcess() {
        val preferences = FakePreferences()
        val removals = PendingRemovals(preferences.file("channels"))
        val clients = listOf(
            AppModule.singleShotRetrofit(configuration, base, store, refresher),
            AppModule.sessionRetrofit(configuration, base, store, refresher, access, removals),
        )
        status = "204 No Content"
        removals.note("1", listOf(channel.toString()))
        for (client in clients) {
            noted(channels(client), "POST /api/workspaces/team/channels/$channel/leave") { channelLeave("team", channel) }
        }

        preferences.restart()
        assertNotNull(PendingRemovals(preferences.file("channels")).of(channel.toString()))
    }
}
