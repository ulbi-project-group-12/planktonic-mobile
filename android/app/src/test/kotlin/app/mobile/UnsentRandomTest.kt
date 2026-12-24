package app.mobile

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.api.apis.MessagesApi
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesList200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.auth.AccountCleanup
import app.mobile.auth.AuthRepository
import app.mobile.auth.EncryptedTokenStore
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.Tokens
import app.mobile.auth.tokenUserId
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendResult
import app.mobile.data.Clock
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.MessageStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.Base64
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/**
 * Two people on one phone (UL-876): sends, sign-outs, sessions the server ends, sign-ins and new processes in
 * any order and at any step of each other, with commits and Room failing at times. Whatever happened, no unsent
 * message is lost, doubled, shown or sent as somebody else's, and none that was written before its author signed
 * out comes back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class UnsentRandomTest {
    private val channel = CHANNEL.toString()
    private val bob = idOf("user:Bob")

    /** Runs what waits in a random order. */
    private class Turns(val random: Random) : CoroutineDispatcher() {
        private val waiting = mutableListOf<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(waiting) { waiting += block }
        }

        fun run(most: Int = 100_000) {
            repeat(most) {
                val next = synchronized(waiting) { if (waiting.isEmpty()) null else waiting.removeAt(random.nextInt(waiting.size)) }
                (next ?: return).run()
            }
            check(most < 100_000) { "never ends" }
        }
    }

    private class Sent(val body: String, val author: UUID, val at: Int, val signIn: String?) {
        var result: SendResult? = null
    }

    private class SignOut(val who: UUID, val at: Int, val id: String?) {
        /** It ran to its end and Room worked. */
        var erased = false

        /** The note of it reached the disk. */
        var noted = false

        /** Neither the note nor the end of the session did, and a new process is still signed in. */
        var undone = false
        var over = Int.MAX_VALUE

        /**
         * With Room failing only the note is left, and it names one sign-in: a message of another one, or given
         * back to another one since ([signIns]), still waits for its author.
         */
        fun covers(message: Sent, signIns: List<Int>) = who == message.author && at > message.at &&
            (erased || noted && message.signIn == id && signIns.none { it in message.at..at })
    }

    private inner class Run(seed: Int) {
        val random = Random(seed)
        val turns = Turns(random)
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().setQueryCoroutineContext(turns).build()
        val preferences = FakePreferences()
        lateinit var scope: CoroutineScope
        lateinit var store: EncryptedTokenStore
        lateinit var messages: MessageRepository
        lateinit var auth: AuthRepository
        var step = 0
        var roomFails = false
        var last: UUID = ME
        val sent = mutableListOf<Sent>()
        val signOuts = mutableListOf<SignOut>()
        val signIns = mutableListOf<Int>()
        val deleted = mutableSetOf<String>()
        val delivered = mutableListOf<MessagesList200ResponseMessagesInner>()
        val problems = mutableListOf<String>()
        val log = mutableListOf<String>()

        fun person(): UUID? = store.session.value?.let { UUID.fromString(tokenUserId(it.tokens.accessToken)) }

        private val server = object : MessagesApi by FakeMessagesApi() {
            override suspend fun messagesList(channelId: UUID, afterSeq: String?, beforeSeq: String?, aroundSeq: String?, limit: String?): MessagesList200Response {
                yield()
                if (random.nextInt(6) == 0) throw IOException("list")
                val page = delivered.filter { afterSeq == null || it.seq.toLong() > afterSeq.toLong() }
                yield()
                return MessagesList200Response(hasMore = false, messages = page)
            }

            override suspend fun messagesCreate(channelId: UUID, messagesCreateRequest: MessagesCreateRequest): MessagesList200ResponseMessagesInner {
                val who = person() ?: throw httpError(401)
                val body = messagesCreateRequest.body.orEmpty()
                if (!body.startsWith("$who")) problems += "$body is sent as $who"
                if (signOuts.any { !it.undone && it.id == store.session.value?.signInId }) problems += "$body is sent after the sign-out was asked for"
                yield()
                if (random.nextInt(4) == 0) throw IOException("before")
                val row = delivered.firstOrNull { it.clientMsgId == messagesCreateRequest.clientMsgId }
                    ?: serverMessage(delivered.size + 1L, author = who, body = body, clientMsgId = messagesCreateRequest.clientMsgId).also { delivered += it }
                yield()
                if (random.nextInt(4) == 0) throw IOException("the answer is lost")
                return row
            }
        }

        fun start() {
            scope = CoroutineScope(SupervisorJob() + turns)
            preferences.restart()
            store = EncryptedTokenStore(FakeCipher(), preferences.file("tokens"), preferences.file("signed_out"))
            signOuts.filter { it.id in store.signedOut }.forEach { it.noted = true }
            signOuts.filter { it.id != null && it.id == store.session.value?.signInId }.forEach { it.undone = true }
            val signIns = SignIns(store)
            val users = db.currentUserDao()
            messages = MessageRepository(
                db.messageDao(), SessionApi(server), SessionApi(FakeWorkspaceApi()), users, FakeSendScheduler(), Clock { 1_800_000_000_000L + step }, signIns,
            )
            val profile = FakeMeApi {
                val who = person()
                yield()
                if (who == null || random.nextInt(5) == 0) throw IOException("profile")
                me().copy(id = who)
            }
            val logout = FakeLogoutApi {
                repeat(random.nextInt(20)) { yield() }
                if (random.nextInt(3) == 0) throw httpError(401)
            }
            auth = AuthRepository(
                store, users, FakeLoginApi { error("not used") }, FakeRegisterApi(), SessionApi(profile), FakeEmailVerificationApi(),
                SessionApi(FakeEmailVerificationApi()), SessionApi(logout), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
                SessionApi(FakeUsersApi()), FakeAppLanguage(), setOf(messages), signIns,
            )
            AccountCleanup(signIns, users, setOf(messages), scope).start()
        }

        /** The process ends with what is on its way. */
        fun restart() {
            scope.cancel()
            turns.run()
            start()
        }

        private fun go(block: suspend () -> Unit) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { runCatching { block() } }
        }

        fun room(fails: Boolean) {
            roomFails = fails
            listOf("messages", "kept_messages").forEach { trigger(it, fails) }
        }

        private fun trigger(it: String, fails: Boolean) {
            db.openHelper.writableDatabase.execSQL(
                if (fails) "CREATE TRIGGER IF NOT EXISTS no_$it BEFORE DELETE ON $it BEGIN SELECT RAISE(ABORT, 'disk'); END" else "DROP TRIGGER IF EXISTS no_$it",
            )
        }

        private suspend fun unsent() = messages.observe(channel).first().filter { it.status == MessageStatus.FAILED }.randomOrNull(random)

        fun act(kind: Int = random.nextInt(16)) {
            step += 1
            val session = store.session.value
            person()?.let { last = it }
            val name = if (last == ME) "A" else "B"
            when (kind) {
                0, 1, 2 -> {
                    val message = Sent("$last#$step", last, step, store.last?.id)
                    sent += message
                    log += "$step $name sends"
                    go { message.result = messages.send(channel, message.body) }
                }
                3, 4 -> go { messages.drain(channel) }
                5 -> go { messages.refreshLatest(channel) }
                6 -> if (session != null) {
                    log += "$step the server ends $name"
                    store.rotate(session.tokens.refreshToken, null)
                }
                7 -> {
                    val signOut = SignOut(last, step, store.last?.id)
                    signOuts += signOut
                    log += "$step $name signs out"
                    go {
                        try {
                            auth.signOut()
                            if (!roomFails) signOut.erased = true
                        } finally {
                            signOut.over = step
                        }
                    }
                }
                8, 9 -> if (session == null) {
                    val who = if (random.nextBoolean()) ME else bob
                    log += "$step ${if (who == ME) "A" else "B"} signs in"
                    val claims = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"$who"}""".toByteArray())
                    signIns += step
                    go { auth.beginSession(Tokens("h.$claims.s", "r$step")) }
                    turns.run()
                }
                10 -> go { auth.refreshProfile() }
                11 -> go { unsent()?.let { messages.retry(it.authorId, it.clientMsgId) } }
                12 -> go {
                    val message = unsent() ?: return@go
                    messages.delete(message.authorId, message.clientMsgId)
                    deleted += message.body
                }
                13 -> {
                    log += "$step new process"
                    restart()
                }
                14 -> {
                    turns.run()
                    val fails = random.nextBoolean()
                    log += "$step Room ${if (fails) "fails" else "works"}"
                    room(fails)
                }
                15 -> {
                    preferences.fails = random.nextBoolean()
                    log += "$step commits ${if (preferences.fails) "fail" else "work"}"
                }
            }
        }

        private fun rows(table: String) = db.query("SELECT authorId, body, status FROM $table", null).use { cursor ->
            generateSequence { if (cursor.moveToNext()) Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2)) else null }.toList()
        }

        /** The last version stored neither the pair nor its messages with an id. */
        fun update() {
            val claims = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sub":"$ME"}""".toByteArray())
            preferences.file("tokens").write(FakeCipher().encrypt("""{"accessToken":"h.$claims.s","refreshToken":"r0"}""".toByteArray()))
            val message = Sent("$ME#0", ME, 0, "").apply { result = SendResult.Queued }
            sent += message
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO messages (authorId, clientMsgId, channelId, body, createdAt, deleted, deletedByModerator, version, status) " +
                    "VALUES ('$ME', '${UUID(7, 1)}', '$channel', '${message.body}', 1, 0, 0, 1, 'PENDING')",
            )
        }

        private fun profile() = db.query("SELECT id FROM current_user", null).use { if (it.moveToNext()) it.getString(0) else null }

        fun check(): List<String> {
            room(fails = false)
            turns.run()
            restart()
            turns.run()
            val feed = rows("messages").filter { it.third != "SENT" }
            val kept = rows("kept_messages")
            for ((author, body) in feed + kept) if (!body.startsWith(author)) problems += "$body is $author's"
            for ((author, body) in feed) if (author != "${person()}") problems += "$body is shown to ${person()}"
            for ((author, body) in kept) if (author == "${person()}" && author == profile()) problems += "$body is hidden from its author"
            for (message in sent) {
                val here = (feed + kept).count { it.second == message.body }
                val there = delivered.count { it.body == message.body }
                if (here > 1 || there > 1) problems += "${message.at} is there twice"
                val own = signOuts.filter { it.who == message.author && it.id != null }
                if (message.result == SendResult.Queued && here + there == 0 && message.body !in deleted && own.none { it.over >= message.at }) problems += "${message.at} is lost"
                if (here > 0 && own.any { it.covers(message, signIns) }) problems += "${message.at} is back after the sign-out"
                if (here > 0 && message.body in deleted) problems += "${message.at} is back after it was deleted"
            }
            return problems
        }

        fun close() {
            scope.cancel()
            turns.run()
            db.close()
        }
    }

    @Test
    fun whateverHappensTheUnsentMessagesAreTheirAuthors() {
        var queued = 0
        val wrong = mutableListOf<String>()
        for (seed in 0 until SEEDS) {
            val run = Run(seed)
            try {
                if (seed % 4 == 0) run.update()
                run.start()
                if (seed % 4 != 0) run.act(8)
                repeat(30) {
                    run.act()
                    run.turns.run(run.random.nextInt(40))
                }
                run.check().take(1).forEach { wrong += "seed $seed: $it, in ${run.log.joinToString()}" }
                queued += run.sent.count { it.result == SendResult.Queued }
            } finally {
                run.close()
            }
        }
        assertEquals("${wrong.size} runs\n" + wrong.take(4).joinToString("\n"), 0, wrong.size)
        assertTrue("few messages were stored: $queued", queued > SEEDS)
    }

    private companion object {
        const val SEEDS = 1000
    }
}
