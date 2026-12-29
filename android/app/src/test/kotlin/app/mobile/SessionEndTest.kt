package app.mobile

import android.app.Application
import android.app.NotificationManager
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.AccountCleanup
import app.mobile.auth.AuthRepository
import app.mobile.auth.EncryptedTokenStore
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignOutNote
import app.mobile.auth.TokenRefresher
import app.mobile.auth.signInIdAfter
import app.mobile.auth.Tokens
import app.mobile.auth.tokenUserId
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.DrainResult
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendResult
import app.mobile.data.Clock
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.CurrentUserDao
import app.mobile.data.local.MessageAttachment
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.attachments
import app.mobile.push.MessageNotifications
import app.mobile.push.ShownNotifications
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.UUID

/**
 * A session that ends without a sign-out (UL-876): the own unsent messages wait for their author, the rest
 * of the account goes at once. Over the real Room, sign-out and refresh; [Phone.start] is a new process. The
 * races step by step are in [SignInBindingTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SessionEndTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val channel = CHANNEL.toString()
    private val bob = idOf("user:Bob")

    private inner class Phone(private val test: TestScope) {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries()
            .setQueryCoroutineContext(StandardTestDispatcher(test.testScheduler)).build()
        val preferences = FakePreferences()
        val server = FakeMessagesApi(pageSize = 50).apply { seed(5) }
        val scheduler = FakeSendScheduler()
        var now = 1_800_000_000_000L
        var user: UUID = ME
        var profileFailure: Exception? = null
        val logout = FakeLogoutApi()

        lateinit var store: EncryptedTokenStore
        lateinit var signIns: SignIns
        lateinit var messages: MessageRepository
        lateinit var auth: AuthRepository
        lateinit var workspaces: WorkspaceRepository
        lateinit var conversations: ConversationRepository
        private lateinit var process: CoroutineScope

        init {
            start()
        }

        /** Nothing of the last process is left but what it stored. */
        fun start(cleanUp: Boolean = true) {
            if (::process.isInitialized) process.cancel()
            process = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
            preferences.restart()
            store = EncryptedTokenStore(FakeCipher(), preferences.file("tokens"), preferences.file("signed_out"))
            signIns = SignIns(store)
            val users = db.currentUserDao()
            workspaces = WorkspaceRepository(
                db.workspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(FakeWorkspaceApi()), SessionApi(FakeInviteApi()), signIns,
            )
            conversations = ConversationRepository(
                db.conversationDao(), SessionApi(FakeChannelsApi()), SessionApi(FakeWorkspaceApi()), users, SessionApi(FakeReadStateApi()), signIns,
            )
            messages = MessageRepository(db.messageDao(), SessionApi(server), SessionApi(FakeWorkspaceApi()), users, scheduler, Clock { atClock?.let { atClock = null; it() }; now }, signIns)
            val broken = object : SignOutHook {
                override suspend fun onSignOut() = if (signIns.current == null && brokenHook) throw IOException("disk") else Unit
            }
            val last = object : SignOutHook {
                override suspend fun onSignOut() {
                    afterHooks?.also { afterHooks = null }?.invoke()
                }
            }
            val hooks = linkedSetOf(broken, messages, conversations, workspaces, ShownNotifications(context), last)
            auth = AuthRepository(
                store, users, FakeLoginApi { error("not used") }, FakeRegisterApi(),
                SessionApi(FakeMeApi { profileFailure?.let { throw it } ?: me().copy(id = user) }), FakeEmailVerificationApi(),
                SessionApi(FakeEmailVerificationApi()), SessionApi(logout), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
                SessionApi(FakeUsersApi()), FakeAppLanguage(), hooks, signIns,
            )
            if (cleanUp) AccountCleanup(signIns, users, hooks, process).start()
            test.runCurrent()
        }

        var brokenHook = false

        /** Happens once: the hooks have run, and the session they ended is still stored. */
        var afterHooks: (suspend () -> Unit)? = null

        /** Happens once, in a message being written: its author is settled, and it does not wait for the lock yet. */
        var atClock: (() -> Unit)? = null

        fun kill() = process.cancel()

        /** [work] as far as it comes now. */
        fun runCurrentOf(work: suspend () -> Unit) {
            scope.launch { work() }
            test.runCurrent()
        }

        /** What the test itself starts, in no process. */
        val scope get() = test.backgroundScope

        /** What runs beside the test comes to its end. */
        fun settle() = if (timeStands) test.runCurrent() else test.advanceUntilIdle()

        /** A sign-out waits for its request, and does not give up on it. */
        var timeStands = false

        suspend fun signIn(who: UUID = ME, accessToken: String = token(who)) {
            user = who
            auth.beginSession(Tokens(accessToken, "r"))
            settle()
        }

        /** As a rejected refresh ends it. */
        suspend fun serverEndsTheSession() {
            TokenRefresher(store, FakeRefreshApi { throw httpError(401) }).refresh(checkNotNull(store.session.value))
            assertNull(store.session.value)
            settle()
        }

        suspend fun feed(): List<MessageEntity> = messages.observe(channel).first()
        suspend fun unsent() = feed().filter { it.status != MessageStatus.SENT }.map { it.body to it.status }
        suspend fun waiting(who: UUID = ME) = db.messageDao().kept(who.toString()).map { it.message.body }

        fun rows(table: String): Int = db.query("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getInt(0) }
    }

    private fun onPhone(test: suspend Phone.() -> Unit) = runTest {
        val phone = Phone(this)
        try {
            phone.test()
        } finally {
            phone.kill()
            phone.db.close()
        }
    }

    private fun failed(vararg bodies: String) = bodies.map { it to MessageStatus.FAILED }

    @Test
    fun theSameUserFindsTheUnsentMessagesAsNotSent() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        val file = MessageAttachment(UUID.randomUUID().toString(), "text/plain", "a.txt", 3, "READY")
        messages.send(channel, "hello <@$bob>", listOf(file))
        now += 1
        messages.send(channel, "again")
        val before = feed().filter { it.status != MessageStatus.SENT }
        scheduler.scheduled.clear()

        serverEndsTheSession()
        assertEquals("not in a feed while signed out", emptyList<MessageEntity>(), feed())
        messages.resumeSending()

        signIn()
        messages.refreshLatest(channel)

        assertEquals(failed("hello <@$bob>", "again"), unsent())
        val after = feed().filter { it.status != MessageStatus.SENT }
        assertEquals(before.map { it.clientMsgId to it.channelId }, after.map { it.clientMsgId to it.channelId })
        assertEquals(listOf(file), after.first().attachments())
        assertEquals("nothing is sent by itself", emptyList<Any>(), server.createRequests + scheduler.scheduled + scheduler.resumed + scheduler.scheduledReplies + scheduler.resumedReplies)
        assertEquals(0, rows("kept_messages"))

        messages.retry("$ME", after.first().clientMsgId)
        messages.delete("$ME", after.last().clientMsgId)
        messages.drain(channel)
        assertEquals(listOf(UUID.fromString(after.first().clientMsgId)), server.createRequests.map { it.clientMsgId })
        assertEquals(listOf(UUID.fromString(file.fileId)), server.createRequests.single().attachmentIds)
        assertEquals(emptyList<Any>(), unsent())
    }

    /** The feed is open and loaded before the profile says whose messages wait. */
    @Test
    fun theOpenFeedOffersRetryAndDelete() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val phone = Phone(this)
        try {
            phone.run {
                signIn()
                messages.send(channel, "one")
                now += 1
                messages.send(channel, "two")
                serverEndsTheSession()
                profileFailure = IOException("offline")
                signIn()
                val feed = FeedViewModel(messages, workspaces, FakeRealtime(), conversations, store, Clock { now })
                feed.open(channel)
                backgroundScope.launch { feed.items.collect {} }
                settle()
                assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), feed.items.value?.map { it.body })

                profileFailure = null
                auth.refreshProfile()
                settle()

                val kept = feed.items.value.orEmpty().drop(5)
                assertEquals(listOf("one", "two"), kept.map { it.body })
                assertTrue(kept.all { it.status == MessageStatus.FAILED && it.own && it.canRetry && it.canDelete })
                feed.retry(kept[0])
                feed.delete(kept[1])
                settle()
                messages.drain(channel)
                settle()
                assertEquals(listOf("m5", "one"), feed.items.value?.map { it.body }?.takeLast(2))
                assertEquals(MessageStatus.SENT, feed.items.value?.last()?.status)
                feed.viewModelScope.cancel()
            }
        } finally {
            phone.kill()
            phone.db.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun everythingElseOfTheAccountGoesAtOnce() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        messages.refreshMembers("team")
        messages.send(channel, "mine")
        MessageNotifications.createChannel(context)
        MessageNotifications.show(context, "Ada", "a secret", emptyMap())
        val shown = context.getSystemService(NotificationManager::class.java)
        assertEquals(1, shown.activeNotifications.size)
        brokenHook = true

        serverEndsTheSession()

        assertEquals(listOf("mine"), waiting())
        for (table in listOf("messages", "channel_history", "members", "conversations", "workspaces", "current_user")) assertEquals(table, 0, rows(table))
        assertEquals(0, shown.activeNotifications.size)
    }

    @Test
    fun aProcessThatEndedBeforeTheCleanUpIsMadeUpForAtTheNextStart() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        messages.send(channel, "mine")
        start(cleanUp = false)
        serverEndsTheSession()
        assertEquals(6, rows("messages"))
        assertEquals(1, rows("current_user"))

        start()
        assertEquals(listOf("mine"), waiting())
        assertEquals(0, rows("messages") + rows("current_user"))

        start()
        signIn()
        assertEquals(failed("mine"), unsent())
    }

    @Test
    fun aProcessThatEndsAroundTheNextSignInLosesNothing() = onPhone {
        signIn()
        messages.send(channel, "mine")
        serverEndsTheSession()
        // Signed in, but the profile, and with it the owner's id, has not come.
        profileFailure = IOException("offline")
        signIn()
        assertEquals(listOf("mine"), waiting())
        assertEquals(emptyList<Any>(), feed())

        start()
        assertEquals(listOf("mine"), waiting())
        profileFailure = null
        auth.refreshProfile()
        settle()
        assertEquals(failed("mine"), unsent())

        // Restored, and ended again.
        serverEndsTheSession()
        assertEquals(listOf("mine"), waiting())
        signIn()
        assertEquals(failed("mine"), unsent())
    }

    @Test
    fun anotherUserNeitherSeesNorDeletesThem() = onPhone {
        signIn()
        messages.send(channel, "of the first")
        serverEndsTheSession()

        signIn(bob)
        messages.refreshLatest(channel)
        messages.send(channel, "of Bob")
        assertEquals(listOf("of Bob" to MessageStatus.PENDING), unsent())
        messages.drain(channel)
        assertEquals(listOf("of Bob"), server.createRequests.map { it.body })
        messages.removeChannels(listOf(channel))
        assertTrue(auth.signOut())
        assertEquals(listOf("of the first"), waiting())

        // Theirs wait beside the first one's.
        signIn(bob)
        messages.send(channel, "later")
        serverEndsTheSession()
        assertEquals(listOf("later"), waiting(bob))

        signIn()
        assertEquals(failed("of the first"), unsent())
        assertEquals(listOf("later"), waiting(bob))
    }

    @Test
    fun aSignOutLeavesNothing() = onPhone {
        signIn()
        messages.send(channel, "mine")
        assertTrue(auth.signOut())
        assertEquals(0, rows("messages") + rows("kept_messages"))
        signIn()
        assertEquals(emptyList<Any>(), unsent())
    }

    @Test
    fun aSignOutWhoseRequestEndsTheSessionLeavesNothing() = onPhone {
        signIn()
        messages.send(channel, "mine")
        logout.answer = {
            serverEndsTheSession()
            throw httpError(401)
        }
        assertTrue(auth.signOut())
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    @Test
    fun aSignOutRightAfterTheEndLeavesNothing() = onPhone {
        signIn()
        messages.send(channel, "mine")
        serverEndsTheSession()
        assertEquals(listOf("mine"), waiting())
        // The button was still on the screen.
        auth.signOut()
        assertEquals(emptyList<String>(), waiting())
    }

    @Test
    fun aMessageWrittenBeforeASignOutIsNotStoredAfterIt() = onPhone {
        timeStands = true
        signIn()
        atClock = {
            scope.launch { auth.signOut() }
            settle()
        }
        assertEquals(SendResult.SignedOut, messages.send(channel, "late"))
        assertNull(store.session.value)
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    /** Over the end of the session and the next sign-in. */
    @Test
    fun aMessageBeingSentStaysItsAuthorsWhenSomebodyElseSignsIn() = onPhone {
        timeStands = true
        signIn()
        atClock = {
            scope.launch {
                serverEndsTheSession()
                signIn(bob)
            }
            settle()
        }
        assertEquals(SendResult.Queued, messages.send(channel, "of the first"))
        assertEquals(listOf("of the first"), waiting())
        assertEquals(emptyList<String>(), waiting(bob) + feed().map { it.body })
        signIn()
        assertEquals(failed("of the first"), unsent())
    }

    /** Left in the feeds, it would go with a channel that the next user loses. */
    @Test
    fun aMessageWrittenAsAnotherSignInTakesOverWaitsAtOnce() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        afterHooks = { assertEquals(SendResult.Queued, messages.send(channel, "of the first")) }
        profileFailure = IOException("offline")
        signIn(bob)
        assertEquals(listOf("of the first"), waiting())
        messages.removeChannels(listOf(channel))
        profileFailure = null
        signIn()
        assertEquals(failed("of the first"), unsent())
    }

    /** The person leaves the chat before their messages are back, and has one more on its way there. */
    @Test
    fun nothingGoesToAChatThatWasLeftMeanwhile() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        messages.send(channel, "of the last session")
        serverEndsTheSession()
        profileFailure = IOException("offline")
        signIn()
        messages.refreshLatest(channel)
        messages.send(channel, "written before leaving")
        messages.removeChannels(listOf(channel))
        scheduler.scheduled.clear()

        profileFailure = null
        auth.refreshProfile()
        settle()
        messages.resumeSending()
        messages.drain(channel)

        assertEquals("only its author may send it", failed("of the last session"), unsent())
        assertEquals(emptyList<Any>(), server.createRequests + scheduler.scheduled + scheduler.resumed + scheduler.scheduledReplies + scheduler.resumedReplies)
    }

    /** Between the press and the first look at who is signed in; another person may be in by then. */
    @Test
    fun aSessionThatEndsRightAfterThePressLosesNoMessage() = onPhone {
        for (next in listOf(null, bob)) {
            signIn()
            val body = "pressed before $next"
            val pressed = messages.press(channel)
            serverEndsTheSession()
            next?.let { signIn(it) }
            assertEquals(SendResult.Queued, messages.send(channel, body, pressed = pressed))
            assertTrue(body in waiting())
            assertEquals(emptyList<Any>(), waiting(bob) + unsent())
            if (next != null) serverEndsTheSession()
        }
        signIn()
        assertEquals(2, unsent().size)
        assertEquals(emptyList<Any>(), server.createRequests)
    }

    @Test
    fun aRemovedChannelStillStopsAPressAlsoWhenTheSessionEnds() = onPhone {
        for (end in listOf(false, true)) {
            signIn()
            val pressed = messages.press(channel)
            messages.removeChannels(listOf(channel))
            if (end) serverEndsTheSession()
            assertEquals(SendResult.ChannelRemoved, messages.send(channel, "late", pressed = pressed))
        }
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    /** Signed in, with a message that waits, and Room cannot give it back. */
    private suspend fun Phone.notGivenBack() {
        signIn()
        messages.send(channel, "mine")
        serverEndsTheSession()
        profileFailure = IOException("offline")
        signIn()
        disk(fails = true)
        profileFailure = null
        timeStands = true
        auth.refreshProfile()
        settle()
        assertEquals(emptyList<Any>(), unsent())
        assertEquals(listOf("mine"), waiting())
    }

    @Test
    fun whatRoomCouldNotGiveBackComesBackInTheSameSignIn() = onPhone {
        notGivenBack()
        disk(fails = false)
        timeStands = false
        settle()
        assertEquals(failed("mine"), unsent())
        assertEquals(0, rows("kept_messages"))
        assertEquals(emptyList<Any>(), server.createRequests)
    }

    @Test
    fun aRoomThatNeverWorksIsNotAskedForEver() = onPhone {
        notGivenBack()
        timeStands = false
        settle()
        assertEquals("the next start does it", listOf("mine"), waiting())
        disk(fails = false)
        start()
        assertEquals(failed("mine"), unsent())
    }

    @Test
    fun theNextSignInDoesNotWaitForTheRepeatOfTheLast() = onPhone {
        notGivenBack()
        disk(fails = false)
        serverEndsTheSession()
        signIn()
        assertEquals(failed("mine"), unsent())
    }

    @Test
    fun theNextPersonDoesNotGetWhatRoomCouldNotGiveBack() = onPhone {
        notGivenBack()
        disk(fails = false)
        serverEndsTheSession()
        timeStands = false
        signIn(bob)
        settle()
        assertEquals(emptyList<Any>(), unsent() + waiting(bob))
        assertEquals(listOf("mine"), waiting())
    }

    /** Neither the token nor a profile of this session tells: the cached one may be somebody else's. */
    @Test
    fun aUserWhoIsNotKnownWritesAndSeesNothingUnsent() = onPhone {
        signIn(accessToken = "a")
        messages.send(channel, "mine")
        assertEquals("the profile has come", listOf("mine"), feed().map { it.body })
        profileFailure = IOException("offline")
        start()
        assertEquals("$ME", db.currentUserDao().observe().first()?.id)
        assertEquals(SendResult.SignedOut, messages.send(channel, "whose"))
        messages.drain(channel)
        assertEquals(emptyList<Any>(), feed() + server.createRequests)

        profileFailure = null
        auth.refreshProfile()
        settle()
        assertEquals(listOf("mine"), feed().map { it.body })
        store.rotate("r", Tokens("a2", "r2"))
        assertEquals("a new token of the same sign-in", listOf("mine"), feed().map { it.body })
        messages.drain(channel)
        assertEquals(listOf("mine"), server.createRequests.map { it.body })
    }

    /** Before the profile has come, the token says who writes. */
    @Test
    fun aMessageSentWithoutAProfileHasItsAuthor() = onPhone {
        profileFailure = IOException("offline")
        signIn(accessToken = token(ME))
        assertEquals(SendResult.Queued, messages.send(channel, "mine"))
        serverEndsTheSession()
        assertEquals(listOf("mine"), waiting())
    }

    private fun lateSignOut(cleanUp: Boolean) = runTest {
        val phone = Phone(this)
        phone.run {
            signIn()
            start(cleanUp)
            val answer = CompletableDeferred<Unit>()
            logout.answer = { answer.await() }
            timeStands = true
            val out = async { auth.signOut() }
            runCurrent()
            signIn(bob)
            messages.send(channel, "of Bob")
            serverEndsTheSession()
            answer.complete(Unit)
            assertEquals(false, out.await())
            start()
            assertEquals(listOf("of Bob"), waiting(bob))
            kill()
            db.close()
        }
    }

    @Test
    fun aLateSignOutLeavesTheKeptMessagesOfTheNextUser() = lateSignOut(cleanUp = true)

    @Test
    fun aLateSignOutLeavesTheFeedOfTheNextUser() = lateSignOut(cleanUp = false)

    @Test
    fun aSignOutAfterTheEndIsForTheLastUserOnly() = onPhone {
        signIn()
        messages.send(channel, "of the first")
        serverEndsTheSession()
        signIn(bob)
        messages.send(channel, "of Bob")
        serverEndsTheSession()
        auth.signOut()
        assertEquals(listOf("of the first"), waiting())
        assertEquals(emptyList<String>(), waiting(bob))
    }

    private fun Phone.disk(fails: Boolean) {
        for (table in listOf("messages", "kept_messages")) {
            db.openHelper.writableDatabase.execSQL(
                if (fails) "CREATE TRIGGER ${table}_fail BEFORE DELETE ON $table BEGIN SELECT RAISE(ABORT, 'disk'); END" else "DROP TRIGGER ${table}_fail",
            )
        }
    }

    /** The room for it fails at the press, and the process ends before the sign-out is over. */
    private fun failedErase(next: suspend Phone.() -> Unit) = runTest {
        val phone = Phone(this)
        phone.run {
            signIn()
            messages.send(channel, "mine")
            disk(fails = true)
            logout.answer = { awaitCancellation() }
            timeStands = true
            val out = launch { runCatching { auth.signOut() } }
            runCurrent()
            assertEquals("the request is out", 1, logout.sent.size)
            assertEquals("the erase before it was tried, and failed", 1, rows("messages"))
            disk(fails = false)
            next()
            assertEquals(0, rows("messages") + rows("kept_messages"))
            out.cancel()
            kill()
            db.close()
        }
    }

    @Test
    fun aSignOutThatCouldNotEraseIsFinishedByTheNextProcess() = failedErase {
        start()
        assertNull("signed out, as asked", store.session.value)
        assertEquals("nothing is left to erase", emptySet<SignOutNote>(), store.signedOut)
    }

    /** The request was answered, and the last step could not erase either. */
    @Test
    fun aSignOutThatCouldNotEraseAtItsEndIsFinishedByTheNextProcess() = onPhone {
        signIn()
        messages.send(channel, "mine")
        disk(fails = true)
        assertTrue(runCatching { auth.signOut() }.isFailure)
        settle()
        assertNull(store.session.value)
        assertEquals(1, rows("messages"))
        disk(fails = false)
        start()
        assertEquals(0, rows("messages") + rows("kept_messages"))
        assertEquals(emptySet<SignOutNote>(), store.signedOut)
    }

    /** Nothing fails, and the process ends while the request is out. */
    @Test
    fun aSignOutErasesBeforeItsRequest() = onPhone {
        signIn()
        messages.send(channel, "mine")
        logout.answer = { awaitCancellation() }
        timeStands = true
        scope.launch { runCatching { auth.signOut() } }
        settle()
        assertEquals(1, logout.sent.size)
        assertEquals(0, rows("messages") + rows("kept_messages"))
        start()
        assertNull(store.session.value)
    }

    /** The preferences cannot be written at all: the person can leave, and what they erased is gone. */
    @Test
    fun aSignOutWithoutItsNoteHasErasedAllTheSame() = onPhone {
        signIn()
        messages.send(channel, "mine")
        logout.answer = { awaitCancellation() }
        timeStands = true
        preferences.fails = true
        scope.launch { runCatching { auth.signOut() } }
        settle()
        assertEquals(1, logout.sent.size)
        start()
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    @Test
    fun aNoteThatWasNotWrittenIsTriedAgainBeforeTheRequest() = onPhone {
        signIn()
        logout.answer = { awaitCancellation() }
        timeStands = true
        preferences.failing = 1
        scope.launch { runCatching { auth.signOut() } }
        settle()
        assertEquals(1, logout.sent.size)
        start()
        assertNull(store.session.value)
    }

    /** What waited from an earlier session, and a row of the last version, are the author's as well. */
    @Test
    fun theNextProcessErasesAllThatTheAuthorHadNotSent() = onPhone {
        signIn(bob, token(bob))
        messages.send(channel, "of Bob")
        serverEndsTheSession()
        signIn(accessToken = token(ME))
        messages.send(channel, "older")
        serverEndsTheSession()
        profileFailure = IOException("offline")
        signIn(accessToken = token(ME))
        messages.send(channel, "without an id")
        db.openHelper.writableDatabase.execSQL("UPDATE messages SET signInId = NULL")
        messages.send(channel, "mine")
        assertEquals(listOf("older"), waiting())
        disk(fails = true)
        runCatching { auth.signOut() }
        disk(fails = false)
        start()
        assertEquals(emptyList<String>() to listOf("of Bob"), waiting() to waiting(bob))
        assertEquals(0, rows("messages"))
    }

    /** The start forgets the notes it found, and not the one that came while it was at work. */
    @Test
    fun aSignOutPressedDuringTheStartKeepsItsNote() = onPhone {
        signIn(accessToken = token(ME))
        auth.signOut()
        signIn(accessToken = token(ME))
        start(cleanUp = false)
        val found = store.signedOut.single()
        val ending = checkNotNull(store.session.value).signInId
        atClock = { store.noteSignOut() }
        signIns.change { messages.onStart() }
        assertNull("pressed in the middle of it", atClock)
        assertEquals(listOf(ending), store.signedOut.map { it.id })
        assertTrue(found !in store.signedOut)
        start()
        assertNull("the next process finishes it", store.session.value)
    }

    /** Neither the end of A's session nor B's sign-in reached the disk, and the clean-up of the start has not come yet, or failed. */
    @Test
    fun whatAnotherPersonHasNotSentIsShownToNobodyElse() = onPhone {
        signIn(accessToken = token(ME))
        preferences.fails = true
        serverEndsTheSession()
        signIn(bob, token(bob))
        messages.send(channel, "of Bob")
        assertEquals(listOf("of Bob"), feed().map { it.body })

        start(cleanUp = false)
        assertEquals("$ME", signIns.last?.userId)
        assertEquals(emptyList<String>(), feed().map { it.body })
        assertEquals(emptyList<String>(), messages.observeConfirmed(channel).first().map { it.body })
        messages.drain(channel)
        assertEquals(emptyList<Any>(), server.createRequests)
    }

    /** As the first builds with notes wrote it. */
    @Test
    fun aNoteWithoutAnAuthorStillErasesItsSignIn() = onPhone {
        signIn(accessToken = token(ME))
        messages.send(channel, "mine")
        preferences.file("signed_out").write(checkNotNull(store.session.value).signInId.toByteArray())
        start()
        assertNull(store.session.value)
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    /** The note is still on disk: it was of an earlier sign-in of the same person. */
    @Test
    fun aSignOutCoversNothingWrittenInALaterSignIn() = onPhone {
        signIn(accessToken = token(ME))
        auth.signOut()
        signIn(accessToken = token(ME))
        messages.send(channel, "later")
        serverEndsTheSession()
        start()
        assertEquals(listOf("later"), waiting())
        signIn(accessToken = token(ME))
        assertEquals(failed("later"), unsent())
    }

    /** The profile arrives while the request is out: the token does not say who it is. */
    @Test
    fun nothingComesBackIntoASessionThatIsBeingSignedOut() = onPhone {
        signIn()
        messages.send(channel, "older")
        serverEndsTheSession()
        profileFailure = IOException("offline")
        signIn()
        logout.answer = { awaitCancellation() }
        timeStands = true
        scope.launch { runCatching { auth.signOut() } }
        settle()
        profileFailure = null
        auth.refreshProfile()
        settle()
        assertEquals(emptyList<Any>(), unsent())
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    @Test
    fun whatWasToBeErasedIsNotSent() = failedErase {
        messages.drain(channel)
        assertEquals(emptyList<Any>(), server.createRequests)
        start()
    }

    /** The first user's session was replaced, the next one's ended before anybody knew who it was. */
    @Test
    fun aSignOutOfAnUnknownUserLeavesTheLastOnesMessages() = onPhone {
        signIn()
        start(cleanUp = false)
        messages.send(channel, "of the first")
        profileFailure = IOException("offline")
        signIn(bob)
        serverEndsTheSession()
        auth.signOut()
        assertEquals(listOf("of the first"), waiting())
    }

    @Test
    fun aSignOutThatCouldNotEraseIsNotTakenForAnEndByTheServer() = failedErase { serverEndsTheSession() }

    /** Pressed when the session was over already, before the screen changed. */
    @Test
    fun aMessageSentRightAfterTheEndWaitsToo() = onPhone {
        signIn()
        serverEndsTheSession()
        assertEquals(SendResult.Queued, messages.send(channel, "late"))
        assertEquals(0, rows("messages"))
        assertEquals(listOf("late"), waiting())
        auth.signOut()
        assertEquals(SendResult.SignedOut, messages.send(channel, "later"))
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    /** The next session begins without an end of the last one; the token still tells who writes. */
    @Test
    fun aMessageSentWhileTheSessionIsReplacedStaysItsAuthors() = onPhone {
        for (steps in 0..60) {
            signIn(accessToken = token(ME))
            var sent: SendResult? = null
            var pressedAs: Int? = null
            val first = signIns.current
            user = bob
            coroutineScope {
                var begun = false
                repeat(3) { launch { while (!begun) messages.delete("$ME", "no such message") } }
                launch {
                    auth.beginSession(Tokens(token(bob), "r"))
                    begun = true
                }
                repeat(steps) { yield() }
                pressedAs = signIns.current
                sent = messages.send(channel, "at $steps")
            }
            settle()
            if (pressedAs == first) {
                assertEquals("at $steps", SendResult.Queued, sent)
                assertEquals("at $steps", listOf("at $steps") to emptyList<Any>(), waiting() to unsent())
            } else {
                assertEquals("at $steps", emptyList<String>(), waiting())
            }
            auth.signOut()
            signIn(accessToken = token(ME))
            auth.signOut()
        }
    }

    /** Sent while the session ends, and the only one: the button that is still there erases it as well. */
    @Test
    fun aSignOutRightAfterTheEndErasesAMessageThatCameLate() = onPhone {
        var kept = 0
        for (steps in 0..60) {
            signIn()
            coroutineScope {
                // Something else holds the lock that the end and the message wait for.
                launch { repeat(4) { messages.delete("$ME", "no such message") } }
                launch {
                    repeat(steps) { yield() }
                    messages.send(channel, "late")
                }
                TokenRefresher(store, FakeRefreshApi { throw httpError(401) }).refresh(checkNotNull(store.session.value))
            }
            settle()
            kept += waiting().size
            auth.signOut()
            assertEquals("sent at step $steps", emptyList<String>(), waiting())
        }
        assertTrue("none came late", kept > 0)
    }

    /** The session ends between the press and the sign-out's first turn. */
    @Test
    fun aSignOutPressedInTheMomentOfTheEndErases() = runTest {
        val phone = Phone(this)
        phone.run {
            signIn()
            messages.send(channel, "mine")
            val busy = CompletableDeferred<Unit>()
            launch { signIns.change { busy.await() } }
            runCurrent()
            store.rotate("r", null)
            runCurrent()
            val out = async { auth.signOut() }
            runCurrent()
            busy.complete(Unit)
            assertTrue(out.await())
            settle()
            assertEquals(0, rows("messages") + rows("kept_messages"))
            kill()
            db.close()
        }
    }

    @Test
    fun aSignOutPressedJustBeforeTheEndErases() = runTest {
        val phone = Phone(this)
        phone.run {
            signIn()
            messages.send(channel, "mine")
            val busy = CompletableDeferred<Unit>()
            launch { signIns.change { busy.await() } }
            runCurrent()
            val out = async { auth.signOut() }
            runCurrent()
            store.rotate("r", null)
            runCurrent()
            busy.complete(Unit)
            assertTrue(out.await())
            settle()
            assertEquals(0, rows("messages") + rows("kept_messages"))
            kill()
            db.close()
        }
    }

    /** What notes that the person signed out cannot be taken back: later messages are not covered by it. */
    @Test
    fun aNoteThatCannotBeClearedErasesNoLaterMessage() = onPhone {
        signIn(accessToken = token(ME))
        messages.send(channel, "mine")
        disk(fails = true)
        logout.answer = { awaitCancellation() }
        timeStands = true
        val out = scope.launch { runCatching { auth.signOut() } }
        settle()
        out.cancel()
        disk(fails = false)
        preferences.fails = true
        start()
        if (store.session.value == null) signIn(accessToken = token(ME))
        assertEquals(SendResult.Queued, messages.send(channel, "later"))
        start()
        settle()
        if (store.session.value == null) signIn(accessToken = token(ME))
        assertEquals(listOf("later"), feed().map { it.body })
    }

    /** A row from version 7 does not say which sign-in it is of: the stored one, there was no other. */
    @Test
    fun aMessageFromBeforeTheUpdateGoesWithASignOut() = onPhone {
        signIn()
        messages.send(channel, "old")
        db.openHelper.writableDatabase.execSQL("UPDATE messages SET signInId = NULL")
        auth.signOut()
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    @Test
    fun aMessageFromBeforeTheUpdateGoesWithASignOutOfTheLastProcess() = onPhone {
        signIn()
        messages.send(channel, "old")
        db.openHelper.writableDatabase.execSQL("UPDATE messages SET signInId = NULL")
        start()
        disk(fails = true)
        runCatching { auth.signOut() }
        disk(fails = false)
        start()
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    /** Pressed before the first start could claim it, or after Room failed at that start. */
    @Test
    fun aMessageFromBeforeTheUpdateIsNotSentAfterASignOutWasAskedFor() = onPhone {
        signIn()
        messages.send(channel, "old")
        db.openHelper.writableDatabase.execSQL("UPDATE messages SET signInId = NULL")
        logout.answer = { awaitCancellation() }
        timeStands = true
        scope.launch { runCatching { auth.signOut() } }
        settle()
        messages.drain(channel)
        assertEquals(emptyList<Any>(), server.createRequests)
    }

    /** The queue may run before the first start has claimed it. */
    @Test
    fun aMessageFromBeforeTheUpdateIsSent() = onPhone {
        signIn()
        messages.send(channel, "old")
        db.openHelper.writableDatabase.execSQL("UPDATE messages SET signInId = NULL")
        start(cleanUp = false)
        messages.drain(channel)
        assertEquals(listOf("old"), server.createRequests.map { it.body })
    }

    /** Neither the end of the first session nor the next sign-in reached the disk: the process starts as the first user. */
    private suspend fun Phone.anOldSessionComesBackOver(who: UUID, body: String) {
        signIn(accessToken = token(ME))
        preferences.fails = true
        serverEndsTheSession()
        signIn(who, token(who))
        assertEquals(SendResult.Queued, messages.send(channel, body))
        preferences.fails = false
        user = ME
    }

    @Test
    fun anOldSessionThatComesBackShowsAndSendsNothingOfTheNextUser() = onPhone {
        anOldSessionComesBackOver(bob, "of Bob")
        profileFailure = IOException("offline")
        start()
        messages.drain(channel)
        assertEquals(emptyList<Any>() to listOf("of Bob"), unsent() to waiting(bob))
        profileFailure = null
        auth.refreshProfile()
        settle()
        messages.drain(channel)
        assertEquals(emptyList<Any>() to listOf("of Bob"), unsent() to waiting(bob))
        assertEquals(emptyList<Any>(), server.createRequests)

        auth.signOut()
        signIn(bob, token(bob))
        assertEquals(failed("of Bob"), unsent())
    }

    /** Room failed at that start. */
    @Test
    fun theQueueSendsOnlyWhatIsOfTheCurrentSignIn() = onPhone {
        anOldSessionComesBackOver(bob, "of Bob")
        start(cleanUp = false)
        messages.drain(channel)
        assertEquals(emptyList<Any>(), server.createRequests)
    }

    @Test
    fun whatTheStartCouldNotPutAsideGoesOnceTheProfileIsThere() = onPhone {
        anOldSessionComesBackOver(bob, "of Bob")
        profileFailure = IOException("offline")
        disk(fails = true)
        start()
        assertEquals(1, rows("messages"))
        disk(fails = false)
        profileFailure = null
        auth.refreshProfile()
        settle()
        assertEquals(emptyList<Any>() to listOf("of Bob"), unsent() to waiting(bob))
    }

    @Test
    fun anOldSessionOfTheSameUserThatComesBackShowsTheirMessages() = onPhone {
        anOldSessionComesBackOver(ME, "mine")
        start()
        assertEquals(failed("mine") to emptyList<String>(), unsent() to waiting())
    }

    /** The pair and the message are from the last version: neither has an id. Then a refresh, and one more start. */
    @Test
    fun theOwnMessagesStayInTheQueueAfterAnUpdateAndARefresh() = onPhone {
        signIn(accessToken = token(ME))
        messages.send(channel, "old")
        db.openHelper.writableDatabase.execSQL("UPDATE messages SET signInId = NULL")
        val pair = """{"accessToken":"${token(ME)}","refreshToken":"r"}"""
        preferences.file("tokens").write(FakeCipher().encrypt(pair.toByteArray()))
        start()
        assertEquals("", store.session.value?.signInId)
        messages.send(channel, "new")
        store.rotate("r", Tokens(token(ME), "r2"))
        start()
        assertEquals(listOf("old", "new").map { it to MessageStatus.PENDING }.toSet(), unsent().toSet())
        messages.drain(channel)
        assertEquals(setOf("old", "new"), server.createRequests.map { it.body }.toSet())
    }

    /** The author's messages were given back before this one reached the lock: it joins them. */
    @Test
    fun aMessageThatComesAfterItsAuthorIsBackIsShown() = onPhone {
        timeStands = true
        signIn(accessToken = token(ME))
        atClock = {
            scope.launch {
                serverEndsTheSession()
                signIn(accessToken = token(ME))
            }
            settle()
        }
        assertEquals(SendResult.Queued, messages.send(channel, "late"))
        settle()
        assertEquals(listOf("late" to MessageStatus.FAILED) to emptyList<String>(), unsent() to waiting())
        auth.signOut()
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    /** Two sign-ins passed before it reached the lock: it is not of the last one that ended, nor of this one. */
    @Test
    fun aMessageThatComesInALaterSignInWaitsForItsAuthor() = onPhone {
        timeStands = true
        signIn(accessToken = token(ME))
        atClock = {
            scope.launch {
                serverEndsTheSession()
                signIn(bob, token(bob))
                serverEndsTheSession()
                signIn(bob, token(bob))
            }
            settle()
        }
        assertEquals(SendResult.Queued, messages.send(channel, "late"))
        settle()
        assertEquals(bob.toString(), db.currentUserDao().observe().first()?.id)
        assertEquals(emptyList<Any>() to listOf("late"), unsent() to waiting())
    }

    /** Room failed until now: a message of a sign-in that was signed out of is not taken over by the next one. */
    @Test
    fun whatIsToBeErasedIsNeitherClaimedNorGivenBack() = onPhone {
        val dao = db.messageDao()
        for (next in listOf<suspend () -> Unit>({ dao.keepUnsent(2, setOf(SignOutNote("old", null)), "new") }, { dao.restoreKept("$ME", "new", setOf(SignOutNote("old", null))) })) {
            signIn()
            messages.send(channel, "mine")
            serverEndsTheSession()
            dao.claimKept("$ME", "old")
            next()
            assertEquals(0, rows("messages") + rows("kept_messages"))
        }
    }

    /** A row without an id is older than the note, though the session that ends now is not. */
    @Test
    fun aRowWithoutASignInIsNotTakenForALaterOne() = onPhone {
        signIn()
        messages.send(channel, "old")
        db.openHelper.writableDatabase.execSQL("UPDATE messages SET signInId = NULL")
        val note = SignOutNote("old", "$ME")
        db.messageDao().keepUnsent(2, setOf(note), signInIdAfter(setOf(note)))
        assertEquals(0, rows("messages") + rows("kept_messages"))
    }

    /** The send waits for the lock before the sign-out does. */
    @Test
    fun aMessageSentRightBeforeTheSignOutIsNotPostedMeanwhile() = runTest {
        val phone = Phone(this)
        phone.run {
            for (steps in 0..40) {
                timeStands = false
                logout.answer = {}
                signIn()
                timeStands = true
                val answer = CompletableDeferred<Unit>()
                logout.answer = { answer.await() }
                repeat(3) { launch { repeat(4) { messages.delete("$ME", "no such message") } } }
                launch {
                    repeat(steps) { yield() }
                    messages.send(channel, "late")
                }
                val out = async {
                    repeat(4) { yield() }
                    auth.signOut()
                }
                runCurrent()
                messages.drain(channel)
                assertEquals("sent at step $steps", emptyList<Any>(), server.createRequests)
                answer.complete(Unit)
                out.await()
                assertEquals("sent at step $steps", 0, rows("messages") + rows("kept_messages"))
            }
            kill()
            db.close()
        }
    }

    @Test
    fun theyExpireAtAStartWithoutAProfile() = onPhone {
        signIn()
        messages.send(channel, "old")
        serverEndsTheSession()
        profileFailure = IOException("offline")
        signIn(bob)
        now += MessageRepository.KEPT_FOR_MS
        assertEquals(listOf("old"), waiting())
        start()
        assertEquals(emptyList<String>(), waiting())
    }

    @Test
    fun aMessageDeliveredToAnEmptyChannelIsFound() = onPhone {
        server.server.clear()
        signIn()
        messages.refreshLatest(channel)
        messages.send(channel, "delivered")
        server.lostResponse = true
        messages.drain(channel)
        assertEquals(1, server.server.size)
        serverEndsTheSession()
        server.server += (7L..300L).map { serverMessage(it) }
        signIn()
        messages.refreshLatest(channel)
        settle()
        assertEquals(emptyList<Any>(), unsent())
    }

    @Test
    fun aSignOutCutByTheEndOfTheProcessLeavesNothing() = runTest {
        val phone = Phone(this)
        phone.run {
            signIn()
            messages.send(channel, "mine")
            logout.answer = { awaitCancellation() }
            timeStands = true
            val out = launch { auth.signOut() }
            runCurrent()
            assertEquals("written after the press", SendResult.SignedOut, messages.send(channel, "late"))

            // The next process finishes it, whatever the server has heard.
            start()
            assertNull(store.session.value)
            assertEquals(0, rows("messages") + rows("kept_messages"))
            out.join()
            kill()
            db.close()
        }
    }

    @Test
    fun aSignOutBeforeTheProfileHasComeDeletesWhatWaitedForThisUser() = onPhone {
        signIn()
        messages.send(channel, "mine")
        serverEndsTheSession()
        profileFailure = IOException("offline")
        signIn(accessToken = token(ME))
        assertEquals(listOf("mine"), waiting())

        assertTrue(auth.signOut())

        assertEquals(emptyList<String>(), waiting())
        for (unreadable in listOf("", "a", "a.b", "a.%.c", "a.e30.c", "a.W10.c")) assertNull(unreadable, tokenUserId(unreadable))
    }

    @Test
    fun theyAreDeletedThirtyDaysAfterTheEnd() = onPhone {
        signIn()
        messages.send(channel, "old")
        serverEndsTheSession()
        val end = now

        now = end + MessageRepository.KEPT_FOR_MS - 1
        start()
        assertEquals("the last moment", listOf("old"), waiting())
        now += 1
        signIn(bob)
        assertEquals("whoever is signed in", emptyList<String>(), waiting())
        auth.signOut()

        signIn()
        messages.send(channel, "with somebody else signed in all the time")
        serverEndsTheSession()
        signIn(bob)
        now += MessageRepository.KEPT_FOR_MS
        start()
        assertEquals("at a start while signed in", emptyList<String>(), waiting())
        auth.signOut()

        signIn()
        messages.send(channel, "older")
        serverEndsTheSession()
        now += MessageRepository.KEPT_FOR_MS
        signIn()
        assertEquals("too late for its author too", emptyList<Any>(), unsent())
    }

    @Test
    fun aMessageDeletedBeforeTheEndDoesNotComeBack() = onPhone {
        signIn()
        messages.send(channel, "deleted")
        messages.send(channel, "deleted late")
        val (first, second) = feed()
        messages.delete(first.authorId, first.clientMsgId)
        serverEndsTheSession()
        // Tapped before the end, and only now its turn.
        messages.delete(second.authorId, second.clientMsgId)

        signIn()

        assertEquals(emptyList<Any>(), feed())
    }

    /** The server stored it and the answer was lost; [later] messages came until the author was back. */
    private fun delivered(later: Int, check: suspend Phone.() -> Unit) = onPhone {
        signIn()
        messages.refreshLatest(channel)
        now = feed().last().createdAt + 1
        messages.send(channel, "delivered")
        server.lostResponse = true
        messages.drain(channel)
        assertEquals(6, server.server.size)
        serverEndsTheSession()
        server.server += (7L until 7L + later).map { serverMessage(it) }
        signIn()
        check()
    }

    @Test
    fun aMessageTheServerHasIsNotShownAsUnsent() = delivered(later = 3) {
        messages.refreshLatest(channel)
        assertEquals(emptyList<Any>(), unsent())
        assertEquals(1, feed().count { it.body == "delivered" })
    }

    @Test
    fun neitherIsOneFarAboveTheNewestPage() = delivered(later = 400) {
        messages.refreshLatest(channel)
        settle()
        assertEquals(emptyList<Any>(), unsent())
        assertEquals("the run has no gap", (1L..406L).toList(), feed().map { it.seq })
        assertEquals("sent, in its place", "delivered" to MessageStatus.SENT, feed().single { it.seq == 6L }.run { body to status })
        assertEquals("nothing was sent again", 1, server.createRequests.size)
    }

    @Test
    fun oneRightBeforeTheNewestPageJoinsIt() = delivered(later = 50) {
        messages.refreshLatest(channel)
        settle()
        assertEquals((1L..56L).toList(), feed().map { it.seq })
        assertEquals("delivered" to MessageStatus.SENT, feed().single { it.seq == 6L }.run { body to status })
    }

    /** [count] messages with a lost answer, [apart] from each other. Returns how often a list was asked for. */
    private suspend fun Phone.severalDelivered(count: Int, apart: Int, later: Int): Int {
        signIn()
        messages.refreshLatest(channel)
        repeat(count) {
            now = feed().last().createdAt + 1
            messages.send(channel, "delivered")
            server.lostResponse = true
            messages.drain(channel, last = true)
            val top = server.server.size
            server.server += (top + 1L..top + apart).map { serverMessage(it) }
        }
        serverEndsTheSession()
        val top = server.server.size
        server.server += (top + 1L..top + later).map { serverMessage(it) }
        signIn()
        server.listArgs.clear()
        messages.refreshLatest(channel)
        settle()
        assertEquals(emptyList<Any>(), unsent())
        return server.listArgs.size
    }

    @Test
    fun severalThatAreFoundAreReadUpToOnce() = onPhone {
        assertEquals("the feed, the look, and one page before the feed", 1 + 1 + 1, severalDelivered(count = 6, apart = 2, later = 70))
        assertEquals(6, feed().count { it.body == "delivered" && it.status == MessageStatus.SENT })
        assertEquals("no gap", (1L..feed().last().seq!!).toList(), feed().map { it.seq })
    }

    /** What a page has shown is settled also when the next one cannot be read; what was not looked for is not. */
    @Test
    fun oneThatIsFoundShowsAsSentAlsoWhenALaterPageFails() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        now = feed().last().createdAt + 1
        messages.send(channel, "delivered")
        server.lostResponse = true
        messages.drain(channel, last = true)
        messages.send(channel, "never sent")
        server.createFailure = { IOException("offline") }
        messages.drain(channel)
        serverEndsTheSession()
        server.server += (7L..200L).map { serverMessage(it) }
        now = server.server.last().createdAt.toInstant().toEpochMilli()
        db.openHelper.writableDatabase.execSQL("UPDATE kept_messages SET keptAt = $now")
        signIn()
        server.listFailureFor = { after, _, _ -> IOException("offline").takeIf { after == "105" } }
        messages.refreshLatest(channel)
        settle()
        assertTrue(server.listArgs.any { it.first == "105" })
        assertEquals("delivered" to MessageStatus.SENT, feed().singleOrNull { it.seq == 6L }?.run { body to status })
        assertEquals(failed("never sent"), unsent())
        assertNotNull("still to be looked for", feed().single { it.status == MessageStatus.FAILED }.keptAt)
    }

    /** Somebody scrolls up meanwhile, so a page is not the one before the feed any more and the last one is missing. */
    @Test
    fun oneThatIsNotReachedStaysNotSentUntilTheNextLook() = delivered(later = 500) {
        var scrolled = false
        server.beforeList = { _, before, _ ->
            if (before == "457" && !scrolled) {
                scrolled = true
                messages.loadOlder(channel)
            }
        }
        messages.refreshLatest(channel)
        settle()
        assertTrue(scrolled)
        assertEquals(7L, feed().first().seq)
        assertEquals(failed("delivered"), unsent())
        messages.refreshLatest(channel)
        settle()
        assertEquals("delivered" to MessageStatus.SENT, feed().single { it.seq == 6L }.run { body to status })
        assertEquals(emptyList<Any>(), unsent())
    }

    @Test
    fun severalTooFarBeforeTheFeedAreNotReadForEach() = onPhone {
        assertEquals("the feed and the look", 1 + 1, severalDelivered(count = 6, apart = 2, later = 1000))
        assertEquals("no gap", 50, feed().size)
    }

    /** While the pages up to it are read, one of their messages is edited. */
    @Test
    fun whatChangesMeanwhileIsNotOverwritten() = delivered(later = 400) {
        messages.refreshLatest(channel)
        var asked: String? = null
        server.beforeList = { _, before, _ -> asked = before }
        server.afterList = {
            if (asked == "257") messages.receiveLive(LiveMessageKind.UPDATED, server.server.single { it.seq == "200" }.let { it.copy(body = "edited", version = it.version + 1) })
        }
        settle()
        assertEquals("edited", feed().single { it.seq == 200L }.body)
    }

    @Test
    fun oneDeletedDuringTheLookIsNotBroughtBack() = delivered(later = 400) {
        val row = feed().single { it.status == MessageStatus.FAILED }
        var asked: String? = null
        server.beforeList = { after, _, _ -> asked = after }
        server.afterList = { if (asked != null) messages.delete(row.authorId, row.clientMsgId) }
        messages.refreshLatest(channel)
        settle()
        assertEquals((357L..406L).toList(), feed().map { it.seq })
    }

    @Test
    fun oneDeletedDuringTheLookAtTheEndOfTheFeedIsNotShown() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        now = feed().last().createdAt + 1
        messages.send(channel, "delivered")
        val row = feed().last()
        serverEndsTheSession()
        profileFailure = IOException("offline")
        signIn()
        messages.refreshLatest(channel)
        settle()
        server.server += serverMessage(6, author = ME, body = "delivered", clientMsgId = UUID.fromString(row.clientMsgId))
        server.afterList = { messages.delete(row.authorId, row.clientMsgId) }
        profileFailure = null

        auth.refreshProfile()
        settle()

        assertEquals("until the feed is read again", (1L..5L).toList(), feed().map { it.seq })
    }

    /** Between it and the newest page is more than one look reads: it is in the history, which loads as always. */
    @Test
    fun oneTooFarBeforeTheNewestPageIsFoundByScrollingUp() = delivered(later = 1000) {
        messages.refreshLatest(channel)
        settle()
        assertEquals("the run has no gap", (957L..1006L).toList(), feed().map { it.seq })
        while (feed().first().seq!! > 6) messages.loadOlder(channel)
        assertEquals("delivered" to MessageStatus.SENT, feed().single { it.seq == 6L }.run { body to status })
    }

    @Test
    fun oneThatIsFoundStaysNotSentUntilItsPlaceIsRead() = delivered(later = 400) {
        messages.refreshLatest(channel)
        server.listFailureFor = { _, before, _ -> IOException("offline").takeIf { before == "157" } }
        settle()
        assertEquals(failed("delivered"), unsent())
        server.listFailureFor = null
        messages.refreshLatest(channel)
        settle()
        assertEquals(emptyList<Any>(), unsent())
        assertEquals((1L..406L).toList(), feed().map { it.seq })
    }

    /** Its request was still on the way when the feed was read. */
    @Test
    fun oneThatTheServerStoredAfterTheFeedWasReadIsSentAtOnce() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        now = feed().last().createdAt + 1
        messages.send(channel, "delivered")
        val id = feed().last().clientMsgId
        serverEndsTheSession()
        profileFailure = IOException("offline")
        signIn()
        messages.refreshLatest(channel)
        settle()
        server.server += serverMessage(6)
        server.server += serverMessage(7, author = ME, body = "delivered", clientMsgId = UUID.fromString(id))
        profileFailure = null

        auth.refreshProfile()
        settle()

        assertEquals("delivered" to MessageStatus.SENT, feed().last().run { body to status })
        assertTrue("the one between them is still to come", channel in messages.behind.value)
    }

    /** Never sent before, it gets its place at the first attempt, not when it was put aside. */
    @Test
    fun aLateMessageIsLookedForAfterItsFirstSend() = onPhone {
        timeStands = true
        signIn(accessToken = token(ME))
        messages.refreshLatest(channel)
        now = feed().last().createdAt + 1
        atClock = {
            scope.launch { serverEndsTheSession() }
            settle()
        }
        messages.send(channel, "late")
        signIn(accessToken = token(ME))
        messages.refreshLatest(channel)
        settle()
        assertEquals(failed("late"), unsent())
        assertEquals("there is nothing to look for", emptyList<String>(), server.listArgs.mapNotNull { it.first })

        val row = feed().last()
        messages.retry(row.authorId, row.clientMsgId)
        server.lostResponse = true
        messages.drain(channel)
        assertEquals(6, server.server.size)
        assertEquals("known before the request", 5L, feed().last().writtenAfterSeq)
        serverEndsTheSession()
        server.server += (7L..200L).map { serverMessage(it) }
        signIn(accessToken = token(ME))
        messages.refreshLatest(channel)
        settle()

        assertEquals(emptyList<Any>(), unsent())
        assertEquals(MessageStatus.SENT, feed().single { it.body == "late" }.status)
        assertEquals(1, server.createRequests.size)
    }

    /** Its first request waits for its place to be written; what is pressed meanwhile counts. */
    @Test
    fun oneDeletedOrSignedOutOfRightBeforeItsFirstSendDoesNotGoOut() = onPhone {
        timeStands = true
        for (press in listOf<suspend (MessageEntity) -> Unit>({ messages.delete(it.authorId, it.clientMsgId) }, { store.noteSignOut() })) {
            signIn(accessToken = token(ME))
            messages.send(channel, "to a chat never opened")
            val row = feed().single()
            assertEquals(MessageEntity.NEVER_SENT, row.writtenAfterSeq)
            val free = CompletableDeferred<Unit>()
            val busy = scope.launch { signIns.change { free.await() } }
            runCurrentOf { messages.drain(channel) }
            press(row)
            free.complete(Unit)
            settle()
            assertTrue(busy.isCompleted)
            assertEquals(emptyList<Any>(), server.createRequests)
        }
    }

    /** The server may have it from an attempt nobody knows the place of: a later place would hide that. */
    @Test
    fun theUnknownPlaceOfOneThatMayHaveBeenSentStaysUnknown() = onPhone {
        signIn()
        messages.send(channel, "to a chat never opened")
        now += 1
        messages.send(channel, "of the last version")
        db.openHelper.writableDatabase.execSQL("UPDATE messages SET writtenAfterSeq = NULL WHERE body = 'of the last version'")
        server.createFailure = { IOException("offline") }
        repeat(2) {
            messages.drain(channel)
            messages.drain(channel, last = true)
            val rows = feed().filter { it.status == MessageStatus.FAILED }
            assertEquals(2, rows.size)
            rows.filter { it.body == "of the last version" || it.body == "to a chat never opened" }.forEach {
                assertNull(it.body, it.writtenAfterSeq)
                db.messageDao().noteFirstSend(it.authorId, it.clientMsgId, 5)
                assertNull(db.messageDao().find(it.authorId, it.clientMsgId)?.writtenAfterSeq)
            }
            messages.refreshLatest(channel)
            rows.forEach { row -> messages.retry(row.authorId, row.clientMsgId) }
        }
    }

    @Test
    fun theOwnerMayRetryItFirstAndItIsStoredOnce() = delivered(later = 0) {
        val row = feed().single { it.status == MessageStatus.FAILED }
        messages.retry(row.authorId, row.clientMsgId)
        messages.drain(channel)
        assertEquals(6, server.server.size)
        assertEquals(emptyList<Any>(), unsent())
    }

    @Test
    fun aMessageTheServerDoesNotHaveStaysAndIsLookedForOnce() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        now = feed().last().createdAt + 1
        messages.send(channel, "never sent")
        serverEndsTheSession()
        // More than one look reads, and all of it before the end of that session.
        now += 365L * 24 * 60 * 60_000
        server.server += (6L..800L).map { serverMessage(it).copy(createdAt = serverMessage(6).createdAt) }
        db.openHelper.writableDatabase.execSQL("UPDATE kept_messages SET keptAt = $now")
        signIn()

        fun looks() = server.listArgs.mapNotNull { it.first }
        messages.refreshLatest(channel)
        settle()
        assertEquals(listOf("5", "105", "205", "305", "405"), looks())
        assertEquals(failed("never sent"), unsent())
        messages.refreshLatest(channel)
        settle()
        assertEquals("goes on where it stopped", listOf("505", "605", "705"), looks().drop(5))
        messages.refreshLatest(channel)
        settle()
        assertEquals("known now", 8, looks().size)
        assertEquals(failed("never sent"), unsent())
        assertNull(feed().single { it.status == MessageStatus.FAILED }.keptAt)
    }

    @Test
    fun aFeedOpenedBeforeTheMessagesAreBackLooksForThemToo() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        now = feed().last().createdAt + 1
        messages.send(channel, "delivered")
        server.lostResponse = true
        messages.drain(channel)
        serverEndsTheSession()
        server.server += (7L..200L).map { serverMessage(it) }
        val profile = profileFailure
        profileFailure = IOException("offline")
        signIn()
        messages.refreshLatest(channel)
        settle()
        profileFailure = profile

        auth.refreshProfile()
        settle()

        assertEquals(emptyList<Any>(), unsent())
        assertEquals(0, rows("kept_messages"))
    }

    @Test
    fun aServersCopyThatIsAlreadyHereStays() = onPhone {
        signIn()
        messages.send(channel, "delivered")
        server.lostResponse = true
        messages.drain(channel)
        serverEndsTheSession()
        profileFailure = IOException("offline")
        signIn()
        messages.refreshLatest(channel)
        profileFailure = null

        auth.refreshProfile()
        settle()

        assertNotNull(feed().single { it.body == "delivered" }.seq)
        assertEquals(0, rows("kept_messages"))
    }

    @Test
    fun anAnswerThatComesAfterTheEndSettlesItsMessage() = runTest {
        val phone = Phone(this)
        phone.run {
            signIn()
            messages.send(channel, "delivered")
            val answer = CompletableDeferred<Unit>()
            // The request is out while the session ends; its answer says that the message is stored.
            val slow = async {
                server.createFailure = null
                messages.drain(channel)
            }
            server.beforeAnswer = { answer.await() }
            runCurrent()
            assertEquals(6, server.server.size)
            serverEndsTheSession()
            assertEquals(listOf("delivered"), waiting())
            answer.complete(Unit)
            slow.await()
            assertEquals("nothing of a session that is over is written", listOf("delivered"), waiting())
            signIn()
            messages.refreshLatest(channel)
            settle()
            assertEquals(emptyList<Any>(), unsent())
            assertEquals("delivered" to MessageStatus.SENT, feed().last().run { body to status })
            kill()
            db.close()
        }
    }

    /** It ends neither the pass nor the last try for those behind it. */
    @Test
    fun oneThatMayNotLeaveAnyMoreHoldsUpNoOther() = onPhone {
        signIn()
        for (body in listOf("first", "deleted", "last")) {
            now += 1
            messages.send(channel, body)
        }
        val row = feed().single { it.body == "deleted" }
        server.beforeAnswer = { messages.delete(row.authorId, row.clientMsgId) }
        assertEquals(DrainResult.Done, messages.drain(channel, last = true))
        assertEquals(listOf("first", "last"), server.createRequests.map { it.body })
        assertEquals(emptyList<Any>(), unsent())
    }

    /** By then the message is the new sign-in's, and the old one has nothing to put in its place. */
    @Test
    fun anAnswerThatComesWhenItsAuthorIsBackTakesNothingFromTheFeed() = onPhone {
        signIn()
        messages.refreshLatest(channel)
        now = feed().last().createdAt + 1
        messages.send(channel, "delivered")
        val answer = CompletableDeferred<Unit>()
        server.beforeAnswer = { answer.await() }
        runCurrentOf { messages.drain(channel) }
        assertEquals(6, server.server.size)
        serverEndsTheSession()
        signIn()
        assertEquals(failed("delivered"), unsent())

        answer.complete(Unit)
        settle()
        assertEquals(failed("delivered"), unsent())
        messages.refreshLatest(channel)
        settle()
        assertEquals("delivered" to MessageStatus.SENT, feed().last().run { body to status })
    }

    @Test
    fun twoEndsAtOnceAreOne() = onPhone {
        signIn()
        messages.send(channel, "mine")
        val session = checkNotNull(store.session.value)
        val refresher = TokenRefresher(store, FakeRefreshApi { throw httpError(401) })
        refresher.refresh(session)
        refresher.refresh(session)
        signIns.change { messages.onSignOut() }
        signIns.change { messages.onSignOut() }
        assertEquals(listOf("mine"), waiting())
        signIn()
        assertEquals(failed("mine"), unsent())
    }
}
