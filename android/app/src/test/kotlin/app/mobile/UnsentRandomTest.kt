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
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/**
 * Two people on one phone (UL-876): sends, sign-outs, sessions the server ends, sign-ins and new processes in
 * any order and at any step of each other, with commits and Room failing at times. Whatever happened, no unsent
 * message is lost, doubled, shown or sent as somebody else's, none goes out once its author has pressed "Sign
 * out", and none that was written before that comes back. A process ends as it does on a phone: the next one has
 * what was on disk at that step, and nothing that the old one had not written yet.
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

    /** A process, and whether it still runs: what is left of an ended one is let run, but tells nothing. */
    private class Process {
        var alive = true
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

        /** Whatever its author had not sent before it. */
        fun covers(message: Sent) = who == message.author && at > message.at && (erased || noted)
    }

    private inner class Run(seed: Int) {
        val random = Random(seed)
        val turns = Turns(random)
        private val files = Files.createTempDirectory("unsent").toFile()
        private var starts = 0
        private var process = Process()
        var db = open()
        var preferences = FakePreferences()

        /** On disk, so that a moment of it can be copied, also in the middle of a transaction. */
        private fun open() = Room.databaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java, File(files, "$starts.db").path)
            .allowMainThreadQueries().setQueryCoroutineContext(turns).build()

        lateinit var scope: CoroutineScope
        lateinit var store: EncryptedTokenStore
        lateinit var messages: MessageRepository
        lateinit var auth: AuthRepository
        var step = 0
        var roomFails = false
        var profileFails = false
        var last: UUID = ME
        val sent = mutableListOf<Sent>()
        val signOuts = mutableListOf<SignOut>()
        val toDelete = mutableSetOf<String>()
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
                val process = process
                if (!process.alive) throw IOException("the process has ended")
                val who = person()
                val body = messagesCreateRequest.body.orEmpty()
                if (!body.startsWith("$who")) problems += "$body is sent as $who"
                if (signOuts.any { !it.undone && it.id == store.session.value?.signInId }) problems += "$body is sent after the sign-out was asked for"
                yield()
                if (!process.alive || random.nextInt(4) == 0) throw IOException("before")
                val row = delivered.firstOrNull { it.clientMsgId == messagesCreateRequest.clientMsgId }
                    ?: serverMessage(delivered.size + 1L, author = requireNotNull(who), body = body, clientMsgId = messagesCreateRequest.clientMsgId).also { delivered += it }
                yield()
                if (random.nextInt(4) == 0) throw IOException("the answer is lost")
                return row
            }
        }

        fun start() {
            scope = CoroutineScope(SupervisorJob() + turns)
            val process = process
            store = EncryptedTokenStore(FakeCipher(), preferences.file("tokens"), preferences.file("signed_out"))
            // A sign-out that one start has finished is not undone by the next.
            if (signOuts.any { it.noted && it.id == store.session.value?.signInId }) problems += "the account is open again"
            signOuts.filter { signOut -> store.signedOut.any { it.id == signOut.id } }.forEach { it.noted = true }
            signOuts.filter { it.id != null && it.id == store.session.value?.signInId }.forEach { it.undone = true }
            val signIns = SignIns(store)
            val users = db.currentUserDao()
            messages = MessageRepository(
                db.messageDao(), SessionApi(server), SessionApi(FakeWorkspaceApi()), users, FakeSendScheduler(), Clock { 1_800_000_000_000L + step }, signIns,
            )
            val profile = FakeMeApi {
                val who = person()
                yield()
                if (who == null || profileFails || random.nextInt(5) == 0) throw IOException("profile")
                me().copy(id = who)
            }
            val logout = FakeLogoutApi {
                // From here on the erase is through, whatever becomes of the note.
                if (process.alive && !roomFails) signOuts.filter { it.id == store.session.value?.signInId }.forEach { it.erased = true }
                repeat(random.nextInt(20)) { yield() }
                if (random.nextInt(3) == 0) throw httpError(401)
            }
            auth = AuthRepository(
                store, users, FakeLoginApi { error("not used") }, FakeRegisterApi(), SessionApi(profile), FakeEmailVerificationApi(),
                SessionApi(FakeEmailVerificationApi()), SessionApi(logout), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
                SessionApi(FakeUsersApi()), FakeAppLanguage(), setOf(messages), signIns,
            )
            // The feed is open all the time, and before the clean-up of the start.
            for (feed in listOf(messages.observe(channel), messages.observeConfirmed(channel))) {
                scope.launch(start = CoroutineStart.UNDISPATCHED) { feed.collect { if (process.alive) see(it) } }
            }
            AccountCleanup(signIns, users, setOf(messages), scope).start()
        }

        /** What a reader of the messages gets, as it is handed over: the unsent ones are the signed-in user's. */
        private fun see(rows: List<MessageEntity>) {
            val who = person()
            for (row in rows.filter { it.status != MessageStatus.SENT }) {
                read += 1
                if (row.authorId != "$who") problems += "${row.body} is read by $who"
            }
        }

        /** Unsent messages that were handed to a reader. */
        var read = 0

        /** The process ends here: a copy of the disk is all that the next one has. */
        fun restart() {
            files.listFiles().orEmpty().filter { it.name == "$starts.db" || it.name == "$starts.db-wal" || it.name == "$starts.db-journal" }.forEach {
                it.copyTo(File(files, it.name.replaceFirst("$starts", "${starts + 1}")))
            }
            val disk = preferences.copyOfDisk()
            process.alive = false
            end()
            starts += 1
            process = Process()
            preferences = disk
            db = open()
            start()
        }

        private fun end() {
            scope.cancel()
            turns.run()
            db.close()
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

        private val name get() = if (last == ME) "A" else "B"

        fun send() {
            val message = Sent("$last#$step", last, step, store.last?.id)
            sent += message
            log += "$step $name sends"
            val process = process
            go { messages.send(channel, message.body).let { if (process.alive) message.result = it } }
        }

        fun signOut() {
            val signOut = SignOut(last, step, store.last?.id)
            signOuts += signOut
            log += "$step $name signs out"
            val process = process
            go {
                auth.signOut()
                if (process.alive && !roomFails) signOut.erased = true
            }
        }

        fun signIn(who: UUID) {
            log += "$step ${if (who == ME) "A" else "B"} signs in"
            go { auth.beginSession(Tokens(token(who), "r$step")) }
            turns.run()
        }

        fun serverEnds() {
            val session = store.session.value ?: return
            log += "$step the server ends $name"
            store.rotate(session.tokens.refreshToken, null)
        }

        /** The next step of a script; the time of what happens in it. */
        fun next(block: Run.() -> Unit) {
            step += 1
            person()?.let { last = it }
            block()
            val process = process
            go { messages.observe(channel).onEach { if (process.alive) see(it) }.first() }
        }

        fun act(kind: Int = random.nextInt(16)) = next {
            val session = store.session.value
            when (kind) {
                0, 1, 2 -> send()
                3, 4 -> go { messages.drain(channel) }
                5 -> go { messages.refreshLatest(channel) }
                6 -> serverEnds()
                7 -> {
                    signOut()
                    // Often the process ends in one of its steps.
                    if (random.nextInt(3) == 0) {
                        turns.run(random.nextInt(60))
                        log += "$step new process in the middle"
                        restart()
                    }
                }
                8, 9 -> if (session == null) signIn(if (random.nextBoolean()) ME else bob)
                10 -> go { auth.refreshProfile() }
                11 -> go { unsent()?.let { messages.retry(it.authorId, it.clientMsgId) } }
                12 -> go {
                    val message = unsent() ?: return@go
                    val process = process
                    toDelete += message.body
                    messages.delete(message.authorId, message.clientMsgId)
                    if (process.alive) deleted += message.body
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
                    preferences.broken = if (random.nextInt(3) == 0) "tokens" else null
                    log += "$step commits ${if (preferences.fails) "fail" else "work"}${if (preferences.broken != null) ", none of the pair" else ""}"
                }
            }
        }

        private fun rows(table: String) = db.query("SELECT authorId, body, status FROM $table", null).use { cursor ->
            generateSequence { if (cursor.moveToNext()) Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2)) else null }.toList()
        }

        /** The last version stored neither the pair nor its messages with an id. */
        fun update() {
            preferences.file("tokens").write(FakeCipher().encrypt("""{"accessToken":"${token(ME)}","refreshToken":"r0"}""".toByteArray()))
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
                if (message.result == SendResult.Queued && here + there == 0 && message.body !in toDelete && own.none { it.at >= message.at }) problems += "${message.at} is lost"
                if (here > 0 && own.any { it.covers(message) }) problems += "${message.at} is back after the sign-out"
                if (here > 0 && message.body in deleted) problems += "${message.at} is back after it was deleted"
            }
            return problems
        }

        fun close() {
            end()
            files.deleteRecursively()
        }
    }

    @Test
    fun whateverHappensTheUnsentMessagesAreTheirAuthors() {
        var queued = 0
        var read = 0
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
                read += run.read
            } finally {
                run.close()
            }
        }
        assertEquals("${wrong.size} runs\n" + wrong.take(4).joinToString("\n"), 0, wrong.size)
        assertTrue("few messages were stored: $queued", queued > SEEDS)
        assertTrue("few messages were read: $read", read > queued)
    }

    private enum class Trouble { NONE, COMMITS, ROOM, BOTH, PAIR, SERVER_ENDS_IT }

    /**
     * The process ends after each step of a sign-out. The author has a message of this sign-in and one that waits
     * from the session before, and so has another person. Then the author or the other person signs in and writes.
     */
    @Test
    fun aSignOutCutAtAnyStepLeavesNothingOfItsAuthorOnly() {
        val wrong = mutableListOf<String>()
        var noted = 0
        for (trouble in Trouble.entries) for (steps in 0..STEPS) for (back in listOf(ME, bob)) {
            val run = Run(steps)
            try {
                run.start()
                for (who in listOf(bob, ME)) {
                    run.next { signIn(who) }
                    run.next { send(); turns.run() }
                    run.next { serverEnds(); turns.run() }
                }
                run.profileFails = true
                run.next { signIn(ME) }
                run.next { send(); turns.run() }
                run.preferences.fails = trouble == Trouble.COMMITS || trouble == Trouble.BOTH
                run.preferences.broken = if (trouble == Trouble.PAIR) "tokens" else null
                run.room(trouble == Trouble.ROOM || trouble == Trouble.BOTH)
                run.next { signOut() }
                if (trouble == Trouble.SERVER_ENDS_IT) {
                    run.turns.run(steps / 2)
                    run.next { serverEnds() }
                    run.turns.run(steps - steps / 2)
                } else {
                    run.turns.run(steps)
                }
                if (steps == STEPS) assertEquals("$trouble: it was not over", null, run.store.session.value)
                // The trouble lasts for the next process, and its end is as sudden.
                run.restart()
                run.turns.run()
                run.restart()
                run.preferences.fails = false
                run.preferences.broken = null
                run.room(false)
                run.turns.run()
                run.profileFails = false
                if (run.store.session.value == null) run.next { signIn(back) }
                run.next { send(); turns.run() }
                if (run.signOuts.single().let { it.noted || it.erased }) noted += 1
                run.check().take(1).forEach { wrong += "$trouble, $steps steps, then ${if (back == ME) "A" else "B"}: $it, in ${run.log.joinToString()}" }
            } finally {
                run.close()
            }
        }
        assertEquals("${wrong.size} runs\n" + wrong.take(4).joinToString("\n"), 0, wrong.size)
        assertTrue("$noted", noted > STEPS * 6)
    }

    private companion object {
        /** More than a sign-out has. */
        const val STEPS = 100
        const val SEEDS = 1000
    }
}
