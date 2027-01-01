package app.mobile

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ChannelAsk
import app.mobile.chats.ChannelClosure
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LostText
import app.mobile.chats.LostTexts
import app.mobile.chats.MentionPick
import app.mobile.chats.MessageRepository
import app.mobile.chats.PendingRemovals
import app.mobile.chats.SendResult
import app.mobile.chats.ThreadRemovals
import app.mobile.chats.ThreadRepository
import app.mobile.data.Clock
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MemberEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.Drafts
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.feed.ThreadComposers
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.random.Random

/** A text that went with a lost channel stays told when the app ends (UL-1103): each [Process] has nothing but the disk of the one before. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LostTextsStoreTest {
    private val channel = "$CHANNEL"
    private val root = "${idOf("message:1")}"
    private val other = "${idOf("channel:other")}"

    // What outlives a process.
    private lateinit var db: AppDatabase
    private val dao get() = db.messageDao()
    private var preferences = FakePreferences()
    private var tokens = signedInStore()
    private val users = FakeCurrentUserDao()
    private val api = FakeMessagesApi().apply { seed(4) }
    private var now = 1_765_000_000_000L
    private val processes = mutableListOf<Process>()

    private inner class Process(val test: TestScope) {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val messages = MessageRepository(
            dao, SessionApi(api), SessionApi(FakeWorkspaceApi()), users, FakeSendScheduler(), { now }, tokens.signIns, pendingRemovals = PendingRemovals(preferences.file("channels")),
        )
        val access = ChannelAccess()
        val conversations = ConversationRepository(FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(FakeWorkspaceApi()), users, SessionApi(FakeReadStateApi()), tokens.signIns, access, closed = messages.closedChannels)
        val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(FakeWorkspaceApi()), SessionApi(FakeInviteApi()), tokens.signIns)
        val drafts = Drafts(messages, tokens.signIns, { now }, scope)
        private val threadsApi = FakeThreadsApi(api)
        private val threads = ThreadRepository(messages, conversations, SessionApi(threadsApi), tokens.signIns, scope)
        val composers = ThreadComposers(threads, messages, conversations, tokens.signIns, { now }, scope, ThreadRemovals(preferences.file("threads")), drafts)
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, threadWork = composers)

        init {
            processes += this
        }

        val told: List<LostText> get() = messages.lostTexts.all.value
        val texts get() = told.map { it.text }

        suspend fun queue(text: String, to: String = channel) = messages.send(to, text)

        suspend fun removed(from: String = channel) =
            sync.onEvent("channel:removed", buildJsonObject { put("channelIds", JsonArray(listOf(JsonPrimitive(from)))) })

        /** The server said so when it was asked, as the worker and the start do it. */
        suspend fun lost(from: String = channel) = sync.removeMembership(from, RealtimeSync.RemovalCause.LOSS) { true }

        fun reply(text: String) = composers.open(channel, root)!!.run {
            draft.set(ComposerText(text))
            assertTrue(send(draft.take()))
        }

        fun end() = scope.cancel()
    }

    /** The one before ends without a word. */
    private fun TestScope.next(): Process {
        processes.lastOrNull()?.end()
        return Process(this).also { later() }
    }

    private fun TestScope.later(ms: Long = 1_500) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun stored(test: suspend TestScope.() -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().setQueryCoroutineContext(dispatcher).build()
        users.user.value = user("$ME")
        // A store keeps a note of each sign-out.
        tokens = signedInStore()
        preferences = FakePreferences()
        processes.clear()
        try {
            test()
        } finally {
            processes.forEach { it.end() }
            runCurrent()
            db.close()
            Dispatchers.resetMain()
        }
    }

    private fun user(id: String) = CurrentUserEntity(id, "me@example.com", "Me", true, null, "UTC")

    private fun signIn(person: String) {
        tokens.save(Tokens("of $person", "refresh of $person"))
        tokens.noteUser(person)
        users.user.value = user(person)
    }

    private suspend fun Process.signOut() {
        tokens.noteSignOut()
        // Whatever Room says, the session goes.
        runCatching { messages.onSignOutAsked() }
        endSession()
    }

    private suspend fun Process.endSession() = tokens.signIns.change {
        tokens.save(null)
        messages.onSignOut()
        composers.onSignOut()
    }

    private suspend fun onDisk(person: String = "$ME") = dao.lost(person).map { it.text }

    /** On the server, and to be edited. */
    private fun own(clientMsgId: String) = FeedItem(
        authorId = "$ME", clientMsgId = clientMsgId, authorName = "Me", body = "old", createdAt = 1, edited = false, deleted = false,
        deletedByModerator = false, status = MessageStatus.SENT, seq = 4, id = "${idOf("message:4")}", saved = false, own = true,
    )

    /** Every such write of the table fails from now on. */
    private fun refuse(event: String = "INSERT", table: String = "lost_texts") = db.openHelper.writableDatabase.execSQL("CREATE TRIGGER refuse BEFORE $event ON $table BEGIN SELECT RAISE(ABORT, 'full'); END")

    private fun accept() = db.openHelper.writableDatabase.execSQL("DROP TRIGGER refuse")

    // Each source.

    /** The process ends with the transaction: nothing else has run. */
    @Test
    fun aQueuedTextIsThereAfterARestart() = stored {
        for (isEvent in listOf(true, false)) {
            dao.upsertMembers(listOf(MemberEntity("team", "$ADA", "Ada Lovelace")))
            val first = next()
            first.queue("ask <@$ADA> first")
            first.queue("second")
            if (isEvent) first.removed() else first.lost()
            assertTrue(dao.unsent().isEmpty())
            val second = next()
            assertEquals("event: $isEvent", listOf("ask @Ada Lovelace first", "second"), second.texts)
            assertEquals(listOf(false, false), second.told.map { it.mayBeSent })
            assertEquals(setOf(channel), second.told.map { it.channelId }.toSet())
            second.messages.lostTexts.close(second.told.map { it.key })
            later()
        }
    }

    /** Nobody has pressed anything in the process that learns of the loss. */
    @Test
    fun aTextQueuedBeforeARestartIsTold() = stored {
        next().run {
            queue("never left")
            api.createFailure = { IOException("offline") }
            queue("elsewhere", to = other)
            messages.drain(other)
        }
        val second = next()
        second.lost()
        assertEquals(listOf("never left" to false), second.told.map { it.text to it.mayBeSent })
        second.removed(other)
        assertEquals(listOf("never left" to false, "elsewhere" to true), next().told.map { it.text to it.mayBeSent })
    }

    @Test
    fun repliesAndDraftsAreTold() = stored {
        for (isRestarted in listOf(true, false)) for (isEvent in listOf(true, false)) {
            val first = next()
            first.drafts.field(channel).set(ComposerText("typed for @Ada", listOf(MentionPick("Ada", "$ADA"))))
            first.reply("a reply")
            first.drafts.field(channel, root).set(ComposerText("half a reply"))
            first.drafts.field(other).set(ComposerText("elsewhere"))
            later()
            val case = "restarted $isRestarted, event $isEvent"
            val second = if (isRestarted) next() else first
            if (isEvent) second.removed() else second.lost()
            val told = setOf(Triple("typed for @Ada", null, false), Triple("half a reply", root, false), Triple("a reply", root, true))
            fun Process.triples() = this.told.map { Triple(it.text, it.rootId, if (it.text == "a reply" && !isRestarted) true else it.mayBeSent) }
            assertEquals(case, 3, second.told.size)
            assertEquals(case, told, second.triples().toSet())
            val third = next()
            assertEquals(case, told, third.triples().toSet())
            assertEquals(case, "", third.drafts.field(channel).draft.text)
            assertEquals(case, "", third.drafts.field(channel, root).draft.text)
            assertEquals(case, "elsewhere", third.drafts.field(other).draft.text)
            assertEquals(case, listOf("elsewhere"), dao.drafts("$ME").map { it.text })
            third.messages.lostTexts.close(third.told.map { it.key })
            later()
        }
    }

    @Test
    fun theFieldWinsOverTheDisk() = stored {
        val first = next()
        first.drafts.field(channel).set(ComposerText("old"))
        first.drafts.field(channel, root).set(ComposerText("old, and then nothing"))
        later()
        first.drafts.field(channel).set(ComposerText("new"))
        first.drafts.field(channel, root).set(ComposerText(""))
        first.removed()
        assertEquals(listOf("new"), first.texts)
        later()
        assertEquals("the field that still shows it is not told twice", listOf("new"), next().texts)
    }

    /** It is in no table, and its composer goes with the channel. */
    @Test
    fun aSavedEditOfAThreadIsTold() = stored {
        val first = next()
        val composer = first.composers.open(channel, root)!!
        val item = own("m")
        composer.editor.start(channel, item, 1)
        composer.editor.save(ComposerText("new words"))
        later(10)
        first.lost()
        val second = next()
        assertEquals(listOf(Triple("new words", root, true)), second.told.map { Triple(it.text, it.rootId, it.isEdit) })
        // The server has it after all.
        second.messages.lostTexts.hear("$ME", "m", "new words", version = item.version + 1)
        later()
        assertEquals(emptyList<String>(), onDisk())
    }

    private fun Process.feed(saved: SavedStateHandle) = FeedViewModel(
        messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, tokens, Clock { now }, savedState = saved,
    ).also { it.open(channel, "visit") }

    /** The saved state has the edit until the loss is told, and not once the user is done with it. */
    @Test
    fun aSavedEditIsThereAfterARestart() = stored {
        for (isClosed in listOf(false, true)) {
            val saved = SavedStateHandle()
            val first = next()
            first.messages.refreshLatest(channel)
            val feed = first.feed(saved)
            later()
            val own = own("own $isClosed")
            api.changeFailure = { IOException("reset") }
            feed.startEdit(own)
            assertTrue(feed.saveEdit(ComposerText("new words")))
            later()
            val state = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) })
            feed.viewModelScope.cancel()

            val second = next()
            val again = second.feed(state)
            later()
            assertEquals("new words", again.editing.value?.text)
            api.listFailure = ::noChannel
            api.accessAnswer = { noChannel() }
            second.messages.noteRefused(channel, ChannelAsk.Press)
            second.removed()
            second.access.noteMissing(listOf(channel))
            later()
            assertEquals(ChannelClosure.LOST, again.closure.value)
            assertEquals(listOf("new words" to true), second.told.map { it.text to it.isEdit })
            assertEquals(listOf("new words"), onDisk())
            if (isClosed) again.closeLost(second.told.map { it.key })
            later()
            assertEquals("the editor", !isClosed, again.editing.value != null)
            again.viewModelScope.cancel()
            assertEquals("closed: $isClosed", if (isClosed) emptyList() else listOf("new words"), next().texts)
            api.listFailure = null
            api.accessAnswer = { null }
            dao.deleteLost("$ME", LostTexts.editKey("$ME", "own $isClosed"))
        }
    }

    @Test
    fun anotherPersonsTextIsNotTold() = stored {
        next().queue("mine")
        // Room could not put it aside yet.
        signIn("$ADA")
        val second = next()
        second.queue("hers")
        second.removed()
        assertEquals(listOf("hers"), second.texts)
        assertEquals(listOf("mine"), dao.kept("$ME").map { it.message.body })
        assertEquals(emptyList<String>(), onDisk())
    }

    // Room.

    @Test
    fun aRefusedDeletionStoresNothing() = stored {
        val first = next()
        first.queue("my text")
        refuse()
        runCatching { first.lost() }.also { assertTrue(it.isFailure) }
        runCatching { first.removed() }.also { assertTrue(it.isFailure) }
        assertEquals(listOf("my text"), dao.unsent().map { it.body })
        assertEquals("nothing is told that may still go out", emptyList<String>(), first.texts)
        accept()
        first.lost()
        assertEquals(listOf("my text"), next().texts)
    }

    /** The event empties the threads also when Room refuses: what was there is told, and written as soon as Room takes it. */
    @Test
    fun whatIsInTheThreadsIsToldAlsoWhenRoomRefuses() = stored {
        val first = next()
        first.reply("a reply")
        first.drafts.field(channel, root).set(ComposerText("half"))
        later()
        refuse()
        runCatching { first.removed() }
        later(5_000)
        assertEquals(setOf("a reply", "half"), first.texts.toSet())
        assertEquals("and its rows wait for it", setOf("a reply", "half"), dao.drafts("$ME").map { it.text }.toSet())
        accept()
        later(120_000)
        assertEquals(setOf("a reply", "half"), onDisk().toSet())
        assertTrue(dao.drafts("$ME").isEmpty())
        assertEquals(setOf("a reply", "half"), next().texts.toSet())
    }

    @Test
    fun aRefusedCloseIsRepeated() = stored {
        val first = next()
        first.queue("my text")
        first.lost()
        refuse("DELETE")
        first.messages.lostTexts.close(first.told.map { it.key })
        later()
        assertEquals(listOf("my text"), onDisk())
        accept()
        later(120_000)
        assertEquals(emptyList<String>(), onDisk())
    }

    // Until when.

    @Test
    fun aClosedTextDoesNotComeBack() = stored {
        val first = next()
        first.queue("one")
        first.queue("two")
        first.lost()
        first.messages.lostTexts.close(listOf(first.told.first().key))
        runCurrent()
        assertEquals("before the next start", listOf("two"), onDisk())
        val second = next()
        assertEquals(listOf("two"), second.texts)
        second.messages.lostTexts.close(listOf(second.told.single().key))
        runCurrent()
        assertEquals(emptyList<String>(), next().texts)
    }

    @Test
    fun aCopyOfTheServerTakesItFromTheDisk() = stored {
        api.lostResponse = true
        val first = next()
        first.queue("stored")
        first.messages.drain(channel)
        first.lost()
        val second = next()
        assertEquals(listOf("stored" to true), second.told.map { it.text to it.mayBeSent })
        second.messages.entityFromWire(api.server.last())
        later()
        assertEquals(emptyList<String>(), second.texts + onDisk())
    }

    @Test
    fun aLateRefusalIsStored() = stored {
        val first = next()
        api.createFailure = { IOException("reset") }
        first.queue("my text")
        first.messages.drain(channel)
        first.lost()
        assertEquals(true, first.told.single().mayBeSent)
        first.messages.lostTexts.refuse(first.told.single().key)
        later()
        assertEquals(false, next().told.single().mayBeSent)
    }

    @Test
    fun aHeldTextIsToldAfterARestart() = stored {
        val first = next()
        first.queue("my text")
        first.messages.lostTexts.noteLeave(channel)
        first.removed()
        later()
        assertEquals(emptyList<String>(), first.texts)
        assertEquals(listOf("my text"), next().texts)
    }

    @Test
    fun aConfirmedLeaveLeavesNothing() {
        for (isEventFirst in listOf(true, false)) for (isRestarted in listOf(true, false)) stored {
            next().run {
                queue("my text")
                drafts.field(channel).set(ComposerText("typed"))
                later()
            }
            val second = if (isRestarted) next() else processes.last()
            second.messages.lostTexts.noteLeave(channel)
            if (isEventFirst) second.removed()
            second.messages.lostTexts.noteLeaveAnswer(channel, isLeft = true)
            if (!isEventFirst) second.sync.removeMembership(channel, RealtimeSync.RemovalCause.CONFIRMED_LEAVE) { true }
            later()
            assertEquals("event first: $isEventFirst, restarted: $isRestarted", emptyList<String>(), second.texts + onDisk())
        }
    }

    /** What is typed once the user is back is no part of a leave of before. */
    @Test
    fun aDraftAfterALeaveIsTold() = stored {
        val first = next()
        first.messages.lostTexts.noteLeave(channel)
        first.messages.lostTexts.noteLeaveAnswer(channel, isLeft = true)
        first.messages.noteWriting(channel)
        first.drafts.field(channel).set(ComposerText("since"))
        first.lost()
        assertEquals(listOf("since"), first.texts)
    }

    @Test
    fun aLossBeforeTheReadKeepsBoth() = stored {
        next().run {
            queue("old")
            lost()
        }
        // The clock was set back.
        now -= 60_000
        refuse("UPDATE")
        val second = next()
        second.queue("new")
        second.lost()
        assertEquals("not read yet", listOf("new"), second.texts)
        accept()
        later(120_000)
        assertEquals(listOf("old", "new"), second.texts)
        assertEquals(listOf("old", "new"), next().texts)
    }

    @Test
    fun theOldestGoFirst() = stored {
        val first = next()
        repeat(LostTexts.MAX_COUNT + 2) {
            now += 1
            first.queue("text $it")
        }
        first.lost()
        later()
        val newest = (2 until LostTexts.MAX_COUNT + 2).map { "text $it" }
        assertEquals(newest, first.texts)
        assertEquals(newest, onDisk())
        val long = "x".repeat(LostTexts.MAX_CHARS - 20)
        first.drafts.field(other).set(ComposerText(long))
        first.lost(other)
        later()
        assertEquals(listOf("text 50", "text 51", long), first.texts.takeLast(3))
        assertEquals("they fit the room of all", 3, onDisk().size)
        assertEquals(3, next().texts.size)
    }

    @Test
    fun aHugeTextStaysInMemory() = stored {
        val first = next()
        first.queue("small")
        val huge = "x".repeat(LostTexts.MAX_CHARS + 1)
        first.drafts.field(channel).set(ComposerText(huge))
        first.lost()
        later(120_000)
        assertEquals(listOf("small", huge), first.texts)
        assertEquals(listOf("small"), next().texts)
    }

    @Test
    fun afterThirtyDaysItGoes() = stored {
        val first = next()
        first.queue("old")
        first.lost()
        now += 29 * DAY_MS
        first.queue("new")
        first.removed()
        later()
        assertEquals(listOf("old", "new"), next().texts)
        now += DAY_MS
        assertEquals(listOf("new"), next().texts)
        assertEquals(listOf("new"), onDisk())
    }

    /** The server lets the reader in again. */
    @Test
    fun nothingIsSentByItself() = stored {
        next().run {
            queue("my text")
            lost()
        }
        val second = next()
        second.messages.refreshLatest(channel)
        second.messages.resumeSending()
        second.messages.drain(channel)
        later(120_000)
        assertEquals(emptyList<String>(), api.createRequests.map { it.body })
        assertEquals(listOf("my text"), second.texts)
    }

    @Test
    fun sentAgainItLeavesTheList() = stored {
        next().run {
            drafts.field(channel).set(ComposerText("typed"))
            drafts.field(channel, root).set(ComposerText("typed"))
            queue("another")
            lost()
        }
        val second = next()
        val feed = second.feed(SavedStateHandle())
        later()
        assertTrue(feed.send(ComposerText("typed")))
        later()
        assertEquals("that of the thread stays", listOf("another" to null, "typed" to root), second.told.map { it.text to it.rootId })
        second.reply("typed")
        later()
        feed.viewModelScope.cancel()
        assertEquals(listOf("another"), onDisk())
    }

    // Whose it is.

    @Test
    fun theOwnSignOutErasesIt() = stored {
        for (isRefused in listOf(false, true)) {
            val first = next()
            first.queue("my text")
            first.lost()
            if (isRefused) refuse("DELETE")
            runCatching { first.signOut() }
            assertEquals(emptyList<String>(), first.texts)
            if (isRefused) {
                assertEquals("Room has refused it", listOf("my text"), onDisk())
                accept()
            }
            signIn("$ME")
            assertEquals("refused: $isRefused", emptyList<String>(), next().texts + onDisk())
        }
    }

    /** What could not be written before the sign-out is not written after it. */
    @Test
    fun nothingIsWrittenAfterTheSignOut() = stored {
        val first = next()
        first.reply("a reply")
        refuse()
        runCatching { first.removed() }
        later()
        assertEquals(listOf("a reply"), first.texts)
        runCatching { first.signOut() }
        accept()
        later(120_000)
        assertEquals(emptyList<String>(), onDisk())
    }

    @Test
    fun anotherPersonSeesNothing() = stored {
        val first = next()
        first.queue("my text")
        first.lost()
        first.endSession()
        signIn("$ADA")
        later()
        assertEquals("in the same process", emptyList<String>(), first.texts)
        val second = next()
        assertEquals(emptyList<String>(), second.texts)
        second.queue("hers")
        second.lost()
        second.signOut()
        assertEquals(emptyList<String>(), onDisk("$ADA"))
        signIn("$ME")
        assertEquals("it waited for its author", listOf("my text"), next().texts)
    }

    @Test
    fun anEndedSessionKeepsIt() = stored {
        for (isWritten in listOf(true, false)) {
            val first = next()
            first.reply("a reply $isWritten")
            if (!isWritten) refuse()
            runCatching { if (isWritten) first.lost() else first.removed() }
            runCatching { first.endSession() }
            assertEquals(emptyList<String>(), first.texts)
            if (!isWritten) accept()
            signIn("$ME")
            later(120_000)
            assertEquals("the same process, written: $isWritten", listOf("a reply $isWritten"), first.texts)
            val second = next()
            assertEquals("the next one, written: $isWritten", listOf("a reply $isWritten"), second.texts)
            // It is of the sign-in of now: its sign-out takes it.
            second.signOut()
            assertEquals(emptyList<String>(), onDisk())
            signIn("$ME")
        }
    }

    /** The ages are looked at when a session starts or ends, also in a process that lives on and for who is away. */
    @Test
    fun theAgeIsThatOfEverybody() = stored {
        val first = next()
        first.queue("mine")
        first.lost()
        later()
        first.endSession()
        signIn("$ADA")
        val second = next()
        second.queue("hers")
        second.lost()
        later()
        now += 30 * DAY_MS
        second.messages.onStart()
        assertEquals("nobody waits for ever", emptyList<String>(), onDisk("$ME") + onDisk("$ADA"))
        assertEquals("nor on the screen", emptyList<String>(), second.texts)
    }

    /** Two tell of the same loss, and the user is quick. */
    @Test
    fun whatIsClosedIsNotToldAgain() = stored {
        val first = next()
        first.reply("a reply")
        later()
        first.messages.removeChannels(listOf(channel))
        assertEquals(listOf("a reply"), first.texts)
        first.messages.lostTexts.close(first.told.map { it.key })
        first.composers.removeChannel(channel)
        later()
        assertEquals(emptyList<String>(), first.texts + onDisk())
    }

    @Test
    fun aCopyHeardBeforeTheReadCounts() = stored {
        api.lostResponse = true
        next().run {
            queue("stored")
            messages.drain(channel)
            lost()
            end()
        }
        val second = Process(this)
        second.messages.entityFromWire(api.server.last())
        later()
        assertEquals(emptyList<String>(), second.texts + onDisk())
    }

    /** The process ends with the transaction: the threads were not emptied yet. */
    @Test
    fun whatIsOnlyInAThreadGoesInWithTheDeletion() = stored {
        for (isEvent in listOf(true, false)) {
            val first = next()
            val composer = first.composers.open(channel, root)!!
            composer.editor.start(channel, own("m $isEvent"), 1)
            composer.editor.save(ComposerText("new words"))
            if (isEvent) first.removed() else first.messages.removeChannels(listOf(channel))
            assertEquals("event: $isEvent", listOf("new words"), onDisk())
            val second = next()
            assertEquals(listOf("new words"), second.texts)
            second.messages.lostTexts.close(second.told.map { it.key })
            later()
        }
    }

    /** The open chat keeps its field, and the same removal may come again. */
    @Test
    fun aFieldThatStillShowsItIsNotToldTwice() = stored {
        val first = next()
        val field = first.drafts.field(channel)
        field.set(ComposerText("typed"))
        first.removed()
        field.set(ComposerText("typed "))
        field.set(ComposerText("typed"))
        first.removed()
        later()
        assertEquals(listOf("typed"), first.texts)
    }

    @Test
    fun aDeletedReplyIsNotTold() = stored {
        val first = next()
        first.reply("a reply")
        later()
        val composer = first.composers.open(channel, root)!!
        refuse("DELETE", "drafts")
        composer.discard(composer.written.value.unsent.single().clientMsgId)
        later(10)
        accept()
        first.removed()
        assertEquals(emptyList<String>(), first.texts)
    }

    /** The server said no to the save, and then the process ended. */
    @Test
    fun aRefusedEditWasNotSent() = stored {
        val saved = SavedStateHandle()
        val first = next()
        first.messages.refreshLatest(channel)
        val feed = first.feed(saved)
        later()
        api.changeFailure = { httpError(400) }
        feed.startEdit(own("own"))
        assertTrue(feed.saveEdit(ComposerText("new words")))
        later()
        val state = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) })
        feed.viewModelScope.cancel()
        val second = next()
        val again = second.feed(state)
        later()
        api.listFailure = ::noChannel
        api.accessAnswer = { noChannel() }
        second.messages.noteRefused(channel, ChannelAsk.Press)
        second.removed()
        second.access.noteMissing(listOf(channel))
        later()
        again.viewModelScope.cancel()
        assertEquals(listOf("new words" to false), second.told.map { it.text to it.mayBeSent })
    }

    /** Room refused the first word of it, so its row is still there when the leave takes the channel. */
    private suspend fun TestScope.toldBeforeALeave(): Process {
        next().run {
            drafts.field(channel, root).set(ComposerText("half a reply"))
            later()
        }
        return next().also {
            refuse()
            runCatching { it.removed() }
            accept()
            assertEquals(listOf("half a reply"), it.texts)
            it.messages.lostTexts.noteBack(channel)
        }
    }

    @Test
    fun toldStaysToldAfterALeave() {
        for (isWritten in listOf(true, false)) for (leaves in 1..2) stored {
            val second = toldBeforeALeave()
            if (isWritten) later(120_000)
            repeat(leaves) {
                second.messages.lostTexts.noteLeave(channel)
                second.removed()
                second.messages.lostTexts.noteLeaveAnswer(channel, isLeft = true)
                assertEquals("written: $isWritten, leave $it", listOf("half a reply"), second.texts)
                second.messages.lostTexts.noteBack(channel)
            }
            later()
            assertEquals(listOf("half a reply"), onDisk())
            assertEquals(listOf("half a reply"), next().texts)
        }
    }

    /** The leave deletes its row: the word goes in with that, or a process that ends then has neither. */
    @Test
    fun aLeaveStoresWhatWasToldBefore() {
        val texts = LostTexts()
        val text = LostText("a", channel, root, 1, "half a reply", isDraft = true)
        texts.add(listOf(text), 5)
        texts.noteLeave(channel)
        assertEquals("no answer yet", texts.all.value, texts.judge(listOf(text), 9))
        texts.noteLeaveAnswer(channel, isLeft = true)
        assertEquals("left", texts.all.value, texts.judge(listOf(text), 9))
        assertEquals("another one is a part of the leave", emptyList<LostText>(), texts.judge(listOf(text.copy(key = "b", text = "more")), 9))
    }

    /** Send was pressed while the removal had the lock, and the process ends before the send goes on. */
    @Test
    fun aDraftOnItsWayIsTold() {
        for (isClaimed in listOf(true, false)) stored {
            val first = next()
            first.drafts.field(channel).set(ComposerText("typed"))
            later()
            first.drafts.field(channel).take()
            if (isClaimed) first.drafts.claim(channel)
            first.messages.removeChannels(listOf(channel))
            assertEquals("claimed: $isClaimed", listOf("typed"), next().texts)
        }
    }

    /** The field had more than the disk, or the disk nothing yet: told is what Send was pressed on. */
    @Test
    fun aWaitingSendIsToldAsItWasPressed() {
        for (isOnDisk in listOf(true, false)) for (isClaimed in listOf(true, false)) for (isNamed in listOf(true, false)) stored {
            val first = next()
            val field = first.drafts.field(channel)
            if (isOnDisk) {
                field.set(ComposerText("old"))
                later()
            }
            field.set(ComposerText("new"))
            field.take()
            if (isClaimed) first.drafts.claim(channel)
            if (isNamed) {
                first.messages.leaveChannel(channel, closesChat = { false }) { names, delete ->
                    delete(names)
                    true
                }
            } else {
                first.messages.removeChannels(listOf(channel))
            }
            assertEquals("on disk: $isOnDisk, claimed: $isClaimed, named: $isNamed", listOf("new"), next().texts)
        }
    }

    /** The queue has it, and the field has not heard of that yet. */
    @Test
    fun aSendThatIsStoredIsToldOnce() = stored {
        val first = next()
        val field = first.drafts.field(channel)
        field.set(ComposerText("new"))
        field.take()
        val draft = first.drafts.claim(channel)!!
        first.messages.send(channel, "new", draft = draft)
        first.messages.removeChannels(listOf(channel))
        assertEquals("in that very step", listOf("new"), onDisk())
        first.removed()
        first.drafts.settle(draft, stored = true)
        later()
        assertEquals(listOf("new"), first.texts)
        assertEquals(listOf("new"), next().texts)
    }

    /** A page of the start has the saved text, before the list was read. */
    @Test
    fun anEditHeardBeforeTheReadIsNotTold() {
        for ((heard, version) in listOf("new words" to 2, "new words" to 1, "other words" to 2)) stored {
            next().run {
                val composer = composers.open(channel, root)!!
                composer.editor.start(channel, own("m"), 1)
                composer.editor.save(ComposerText("new words"))
                removed()
            }
            later()
            processes.last().end()
            val second = Process(this)
            second.messages.lostTexts.hear("$ME", "m", heard, version)
            later()
            val isTold = if (heard == "new words" && version == 2) emptyList() else listOf("new words")
            assertEquals("$heard, $version", isTold, second.texts)
            assertEquals("$heard, $version: the disk", isTold, onDisk())
        }
    }

    /** What Save was pressed on, and not what the field had when the process ended. */
    @Test
    fun aRestartKeepsWhatWasSaved() {
        for (isRefused in listOf(true, false)) for (since in listOf("typed since", "")) for (isHeard in listOf(false, true)) stored {
            if (isRefused && isHeard) return@stored
            val saved = SavedStateHandle()
            if (api.server.size == 4) api.server += serverMessage(5, author = ME, body = "mine")
            val first = next()
            first.messages.refreshLatest(channel)
            val feed = first.feed(saved)
            later()
            api.changeFailure = { if (isRefused) httpError(400) else IOException("reset") }
            val mine = api.server.last()
            feed.startEdit(own("${mine.clientMsgId}").copy(id = "${mine.id}", seq = 5))
            assertTrue(feed.saveEdit(ComposerText("saved")))
            later()
            feed.setEditText(ComposerText(since))
            later()
            val state = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) })
            feed.viewModelScope.cancel()
            processes.last().end()
            val second = Process(this)
            if (isHeard) second.messages.entityFromWire(api.server.last().copy(body = "saved", version = 2)).let { dao.upsert(listOf(it)) }
            val again = second.feed(state)
            later()
            api.listFailure = ::noChannel
            api.accessAnswer = { noChannel() }
            second.messages.noteRefused(channel, ChannelAsk.Press)
            second.removed()
            second.access.noteMissing(listOf(channel))
            later()
            again.viewModelScope.cancel()
            api.listFailure = null
            api.accessAnswer = { null }
            val told = if (isHeard) emptyList() else listOf("saved" to !isRefused)
            assertEquals("refused: $isRefused, since: '$since', heard: $isHeard", told, second.told.map { it.text to it.mayBeSent })
        }
    }

    private suspend fun Process.noteLost(feed: FeedViewModel) {
        api.listFailure = ::noChannel
        api.accessAnswer = { noChannel() }
        messages.noteRefused(channel, ChannelAsk.Press)
        removed()
        access.noteMissing(listOf(channel))
        test.later()
        assertEquals(ChannelClosure.LOST, feed.closure.value)
    }

    /**
     * Back in the channel, the old edit is in the editor and the list has its text. Closed there, it is not told again, and what is
     * typed since stays in the editor. When Save is pressed on that, it is told, and closed in its turn.
     */
    @Test
    fun whatIsTypedAfterTheWordIsClosedStays() {
        for (since in listOf(null, "typed since", "new words", "saved since")) for (isRestarted in listOf(false, true)) stored {
            val isSaved = since == "new words" || since == "saved since"
            val case = "since: $since, restarted: $isRestarted"
            fun SavedStateHandle.copy() = SavedStateHandle(keys().associateWith { get<Any>(it) })
            api.listFailure = null
            api.accessAnswer = { null }
            api.changeFailure = { IOException("reset") }
            var state = SavedStateHandle()
            var process = next()
            process.messages.refreshLatest(channel)
            var feed = process.feed(state)
            later()
            feed.startEdit(own("own"))
            assertTrue(feed.saveEdit(ComposerText("new words")))
            later()
            process.messages.tellLost(listOf(feed.editing.value!!.lost(tokens.signIns.current!!, null)))
            later()
            suspend fun restart() {
                state = state.copy()
                feed.viewModelScope.cancel()
                process = next()
                feed = process.feed(state)
                later()
            }
            restart()
            assertEquals(case, listOf("new words"), process.texts)
            feed.closeLost(process.told.map { it.key })
            later()
            since?.let { if (isSaved) assertTrue(feed.saveEdit(ComposerText(it))) else feed.setEditText(ComposerText(it)) }
            later()
            if (isRestarted) restart()
            process.noteLost(feed)
            assertEquals(case, if (isSaved) listOf(since) else emptyList(), process.texts + onDisk().filter { it !in process.texts })
            // After a restart nobody knows any more that it was closed: then the editor has it still, and it is not told.
            if (!isSaved && (since != null || !isRestarted)) assertEquals(case, since, feed.editing.value?.text)
            if (isSaved) {
                feed.closeLost(process.told.map { it.key })
                later()
                assertEquals(case, null, feed.editing.value)
                restart()
                assertEquals(case, emptyList<String>(), process.texts + onDisk())
            }
            feed.viewModelScope.cancel()
        }
    }

    /**
     * The server turns out to have the text of an earlier edit in the very moment in which another edit of that message begins: the feed goes by the
     * list of now, and the new edit is not taken for one whose word the user has closed (UL-1110).
     */
    @Test
    fun aWordThatGoesWhileAnEditBeginsWasNotClosedByTheUser() = stored {
        val process = next()
        process.messages.refreshLatest(channel)
        val feed = process.feed(SavedStateHandle())
        later()
        val save = LostText.Save("new words", "new words", 1)
        val key = LostTexts.editKey("$ME", "own")
        val lostTexts = process.messages.lostTexts
        lostTexts.press(key, save)
        process.messages.tellLost(listOf(LostText(key, channel, null, tokens.signIns.current!!, "new words", isEdit = true, save = save, authorId = "$ME")))
        process.noteLost(feed)
        assertEquals(listOf("new words"), process.texts)
        // In the middle of what the feed does about the edit.
        process.scope.launch(Dispatchers.Unconfined) {
            lostTexts.changes.drop(1).first()
            lostTexts.hear("$ME", "own", "new words", 2)
        }
        feed.startEdit(own("own"))
        later()
        assertEquals(emptyList<String>(), process.texts)
        assertEquals("old", feed.editing.value?.text)
        feed.viewModelScope.cancel()
    }

    /** Nothing says that it is the same. */
    @Test
    fun otherFilesCloseNoWord() {
        val texts = LostTexts()
        texts.add(listOf(LostText("a", channel, null, 1, "", hasFiles = true)), 5)
        texts.noteSentAgain(channel, null, "")
        assertEquals(listOf("a"), texts.all.value.map { it.key })
    }

    /** The list has it from the disk, and is closed before the feed knows what became of its channel. */
    @Test
    fun anEditClosedBeforeTheLossIsKnownStaysClosed() = stored {
        val saved = SavedStateHandle()
        val first = next()
        first.messages.refreshLatest(channel)
        val feed = first.feed(saved)
        later()
        api.changeFailure = { IOException("reset") }
        feed.startEdit(own("own"))
        assertTrue(feed.saveEdit(ComposerText("new words")))
        later()
        val state = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) })
        first.messages.tellLost(listOf(feed.editing.value!!.lost(tokens.signIns.current!!, null)))
        later()
        assertEquals(listOf("new words"), onDisk())
        feed.viewModelScope.cancel()
        val second = next()
        val again = second.feed(state)
        later()
        assertEquals(listOf("new words"), second.texts)
        again.closeLost(second.told.map { it.key })
        later()
        assertEquals("the channel may be open", "new words", again.editing.value?.text)
        api.listFailure = ::noChannel
        api.accessAnswer = { noChannel() }
        second.messages.noteRefused(channel, ChannelAsk.Press)
        second.removed()
        second.access.noteMissing(listOf(channel))
        later()
        assertEquals(ChannelClosure.LOST, again.closure.value)
        assertEquals(null, again.editing.value)
        again.viewModelScope.cancel()
        assertEquals(emptyList<String>(), second.texts + onDisk())
    }

    // Any order.

    /**
     * Whatever happens, each text is in one place: still to be sent or in its field, or told, or gone because the user, the server or a
     * sign-out is done with it. The disk has the same, so the next process does too.
     */
    @Test
    fun anyOrderKeepsTheRules() {
        for (seed in 1..ORDERS) stored { anyOrder(seed) }
    }

    private suspend fun TestScope.anyOrder(seed: Int) {
        val random = Random(seed)
        val channels = listOf(channel, other)
        val waiting = mutableListOf<Pair<String, String>>()
        val typed = mutableMapOf<Pair<String, String>, String>()
        val told = mutableListOf<String>()
        var count = 0
        val log = mutableListOf<String>()
        var process = next()

        /** Of [id], in the order it is told. */
        fun goes(id: String): List<String> = (waiting.filter { it.first == id }.map { it.second } + typed.filterKeys { it.first == id }.values).also {
            waiting.removeAll { it.first == id }
            typed.keys.removeAll { it.first == id }
        }
        repeat(25) {
            val id = channels.random(random)
            val step = random.nextInt(13)
            log += "$step"
            when (step) {
                0, 1 -> "text ${++count}".let {
                    process.queue(it, to = id)
                    waiting += id to it
                }
                2, 3 -> "text ${++count}".let {
                    val slot = if (random.nextBoolean()) "" else if (id == channel) root else "${idOf("message:2")}"
                    process.drafts.field(id, slot).set(ComposerText(it))
                    typed[id to slot] = it
                    if (random.nextBoolean()) later()
                }
                4 -> {
                    process.removed(id)
                    told += goes(id)
                }
                5 -> {
                    process.messages.leaveChannel(id, closesChat = { false }) { _, delete ->
                        delete(null)
                        true
                    }
                    process.composers.removeChannel(id)
                    told += goes(id)
                }
                6 -> {
                    later()
                    refuse()
                    val isRefused = runCatching { process.messages.removeChannels(listOf(id)) }.isFailure
                    accept()
                    val isAny = waiting.any { it.first == id } || typed.keys.any { it.first == id }
                    assertEquals("seed $seed, $log: all or nothing", isAny, isRefused)
                }
                7, 8 -> process.told.randomOrNull(random)?.let { text ->
                    val isRefused = random.nextInt(3) == 0
                    later()
                    if (isRefused) refuse("DELETE")
                    if (random.nextBoolean()) process.messages.lostTexts.close(listOf(text.key)) else process.messages.lostTexts.hear("$ME", text.key, text.text, 1)
                    later(10)
                    if (isRefused && random.nextBoolean()) {
                        // Ended before it could be written: it is there again.
                        process.end()
                        accept()
                        process = next()
                    } else {
                        if (isRefused) accept()
                        later(120_000)
                        told -= text.text
                    }
                }
                9 -> {
                    later()
                    process = next()
                }
                10, 11 -> {
                    process.endSession()
                    if (step == 11) {
                        signIn("$ADA")
                        later()
                        process.queue("hers", to = id)
                        process.removed(id)
                        assertEquals("seed $seed, $log", listOf("hers"), process.texts)
                        process.signOut()
                        later()
                    }
                    signIn("$ME")
                    later()
                    process.messages.onSignedIn("$ME")
                }
                12 -> if (random.nextInt(3) == 0) {
                    process.signOut()
                    listOf(waiting, told).forEach { it.clear() }
                    typed.clear()
                    signIn("$ME")
                    later()
                }
            }
            val case = "seed $seed, $log"
            assertEquals(case, told.sorted(), process.texts.sorted())
            assertEquals(case, waiting.map { it.second }.sorted(), dao.unsent().map { it.body }.sorted())
            later(120_000)
            assertEquals("$case: the disk", process.texts, onDisk())
            assertEquals("$case: the fields", typed.values.sorted(), dao.drafts("$ME").map { it.text }.sorted())
            assertEquals(case, process.told.map { it.lostAt }.distinct().sorted(), process.told.map { it.lostAt })
            assertEquals(case, emptyList<String>(), onDisk("$ADA"))
        }
    }

    /** With replies, leaves and both ways of a loss: nothing vanishes, nothing that is done with comes back, nothing is there twice. */
    @Test
    fun anyOrderOfLeavesKeepsWhatWasTold() {
        for (seed in 1..ORDERS) stored { anyLeaves(seed) }
    }

    private suspend fun TestScope.anyLeaves(seed: Int) {
        val random = Random(seed)
        val alive = mutableSetOf<String>()
        val done = mutableSetOf<String>()
        val place = mutableMapOf<String, String>()
        val log = mutableListOf<String>()
        val roots = mapOf(channel to root, other to "${idOf("message:2")}")
        var count = 0
        var process = next()
        api.changeFailure = { IOException("reset") }

        fun new(id: String) = "text ${++count}".also {
            alive += it
            place[it] = id
        }
        repeat(30) {
            val id = listOf(channel, other).random(random)
            val step = random.nextInt(18)
            log += "$step"
            when (step) {
                0, 1 -> process.queue(new(id), to = id)
                2 -> {
                    process.composers.open(id, roots.getValue(id))!!.run {
                        alive -= draft.draft.text
                        draft.set(ComposerText(new(id)))
                        assertTrue(send(draft.take()))
                    }
                    later()
                }
                3, 4 -> {
                    val field = process.drafts.field(id, if (random.nextBoolean()) "" else roots.getValue(id))
                    alive -= field.draft.text
                    field.set(ComposerText(new(id)))
                    later()
                }
                5 -> process.removed(id)
                6 -> process.lost(id)
                7 -> {
                    val isLeft = random.nextBoolean()
                    val isEventFirst = random.nextBoolean()
                    val there = alive.filter { place[it] == id && it !in process.texts }
                    val lost = process.messages.lostTexts
                    lost.noteLeave(id)
                    if (isEventFirst) process.removed(id)
                    if (random.nextInt(4) == 0) {
                        if (random.nextBoolean()) later()
                        process = next()
                    } else {
                        lost.noteLeaveAnswer(id, isLeft)
                        if (isLeft) {
                            if (!isEventFirst) {
                                process.messages.leaveChannel(id, closesChat = { false }) { _, delete ->
                                    delete(null)
                                    true
                                }
                                process.composers.removeChannel(id)
                            }
                            alive -= there.toSet()
                            done += there
                            lost.noteBack(id)
                        }
                    }
                }
                8 -> {
                    refuse()
                    runCatching { process.removed(id) }
                    if (random.nextBoolean()) later(5_000)
                    accept()
                }
                9 -> process.told.randomOrNull(random)?.let {
                    process.messages.lostTexts.close(listOf(it.key))
                    later(10)
                    alive -= it.text
                    done += it.text
                }
                10 -> process = next()
                11, 12 -> {
                    process.endSession()
                    signIn("$ME")
                    later()
                    process.messages.onSignedIn("$ME")
                }
                // Send is pressed, and a removal may have the lock before it, or come before the field hears of it.
                14, 15 -> {
                    val field = process.drafts.field(id)
                    alive -= field.draft.text
                    if (random.nextBoolean()) {
                        field.set(ComposerText("older"))
                        later()
                    }
                    val text = new(id)
                    field.set(ComposerText(text))
                    val pressed = process.messages.press(id)
                    field.take()
                    val draft = process.drafts.claim(id)!!
                    val isLost = random.nextBoolean()
                    if (isLost) process.messages.removeChannels(listOf(id))
                    if (isLost && random.nextBoolean()) {
                        process = next()
                    } else {
                        val isQueued = process.messages.send(id, text, pressed = pressed, draft = draft) == SendResult.Queued
                        assertEquals("seed $seed, $log", !isLost, isQueued)
                        if (random.nextBoolean()) process.messages.removeChannels(listOf(id))
                        process.drafts.settle(draft, stored = isQueued)
                    }
                }
                // Saved without an answer, then the field is changed, emptied or left, and the channel goes.
                16 -> {
                    val text = new(id)
                    process.composers.open(id, roots.getValue(id))!!.editor.run {
                        start(id, own("edit $text"), 1)
                        save(ComposerText(text))
                        if (random.nextBoolean()) later(10)
                        listOf("", "$text and more", null).random(random)?.let { setText(ComposerText(it)) }
                    }
                    process.removed(id)
                }
                // The server has one, and says so before or after the list is read.
                17 -> process.told.filter { it.isEdit }.randomOrNull(random)?.let {
                    later()
                    if (random.nextBoolean()) {
                        process.end()
                        process = Process(this)
                    }
                    process.messages.lostTexts.hear("$ME", it.key.substringAfterLast(':'), it.text, it.save!!.version + 1)
                    alive -= it.text
                    done += it.text
                }
                13 -> if (random.nextInt(4) == 0) {
                    process.signOut()
                    done += alive
                    alive.clear()
                    signIn("$ME")
                }
            }
            later(120_000)
            val case = "seed $seed, $log"
            val everywhere = process.texts + dao.unsent().map { it.body } + dao.drafts("$ME").map { it.text } + dao.kept("$ME").map { it.message.body }
            assertEquals("$case: vanished", emptySet<String>(), alive - everywhere.toSet())
            assertEquals("$case: came back", emptySet<String>(), done intersect process.texts.toSet())
            assertEquals("$case: twice", process.texts.distinct(), process.texts)
            assertEquals("$case: the disk", process.texts, onDisk())
        }
    }

    private companion object {
        /** More of them: `LOST_ORDERS=10000`. */
        val ORDERS = System.getenv("LOST_ORDERS")?.toInt() ?: 60
        const val DAY_MS = 24 * 60 * 60_000L
    }
}
