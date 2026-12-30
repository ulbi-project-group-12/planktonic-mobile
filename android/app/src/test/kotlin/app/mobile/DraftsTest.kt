package app.mobile

import androidx.compose.ui.text.TextRange
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DraftLedger
import app.mobile.chats.GroupMembership
import app.mobile.chats.MentionPick
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendResult
import app.mobile.chats.ThreadRepository
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.ReplyFailure
import app.mobile.push.PushRegistrar
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.Drafts
import app.mobile.ui.feed.ThreadComposers
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random

/** The draft of a field from its first letter to the message, over the ends of processes and sign-ins (UL-612). */
@OptIn(ExperimentalCoroutinesApi::class)
class DraftsTest {
    private val channel = "$CHANNEL"
    private val root = "${idOf("message:1")}"
    private var dao = FakeMessageDao()
    private val ann = listOf(MentionPick("Ann", "0190a6f2-7c4e-7a10-8b2a-0123456789ab"))

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** What the disk has of [person], by channel and slot. */
    private fun stored(person: String = "$ME") = dao.drafts.value.filter { it.authorId == person }.associate { (if (it.slot.isEmpty()) "" else "reply: ") + it.channelId to it.text }

    private val processes = mutableListOf<Process>()

    private inner class Process(val test: TestScope) {
        init {
            processes += this
        }

        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val messages = MessageRepository(dao, SessionApi(FakeMessagesApi()), SessionApi(FakeWorkspaceApi()), users, FakeSendScheduler(), { now }, tokens.signIns)
        val drafts = Drafts(messages, tokens.signIns, { now }, scope)
        val field get() = drafts.field(channel)
        val reply get() = drafts.field(channel, root)

        fun type(text: String, picks: List<MentionPick> = emptyList()) = field.set(ComposerText(text, picks))

        /** As the feed does it. False: refused, and the text is back. */
        suspend fun send(): Boolean {
            val pressed = messages.press(channel)
            val text = field.take()
            val draft = drafts.claim(channel)
            val isStored = try {
                messages.send(channel, text.body, pressed = pressed, draft = draft) == SendResult.Queued
            } catch (_: IOException) {
                false
            }
            draft?.let { drafts.settle(it, isStored) }
            if (!isStored) field.giveBack(text)
            return isStored
        }

        fun end() = scope.cancel()
    }

    private var now = 1_765_000_000_000L
    private val tokens = MemoryTokenStore()
    private val users = FakeCurrentUserDao()

    private fun drafts(test: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        signIn("$ME")
        try {
            test()
        } finally {
            // Or a write that is still refused would be repeated for ever.
            processes.forEach { it.end() }
        }
    }

    private fun signIn(person: String) {
        tokens.save(Tokens("of $person", "of $person"))
        tokens.noteUser(person)
        users.user.value = CurrentUserEntity(person, "me@example.com", "Me", true, null, "UTC")
    }

    private suspend fun Process.signOut() {
        tokens.noteSignOut()
        messages.onSignOutAsked()
        endSession()
    }

    private suspend fun Process.endSession() = tokens.signIns.change {
        tokens.save(null)
        messages.onSignOut()
    }

    private fun TestScope.process() = Process(this).also { runCurrent() }

    private fun TestScope.later(ms: Long = 1_000) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun bodies() = dao.messages.value.map { it.body }

    @Test
    fun aDraftOutlivesTheProcessWithItsPicks() = drafts {
        val first = process()
        first.type("@Ann hello", ann)
        first.reply.set(ComposerText("in the thread"))
        later(999)
        assertTrue("not with every letter", stored().isEmpty())
        later(1)
        assertEquals(mapOf(channel to "@Ann hello", "reply: $channel" to "in the thread"), stored())
        first.end()

        val next = process()
        assertEquals("<@${ann.single().userId}> hello", next.field.draft.body)
        assertEquals("the caret is at the end", TextRange(10), next.field.draft.value.selection)
        assertEquals("in the thread", next.reply.draft.text)
        assertEquals("", next.drafts.field("$ADA").draft.text)
    }

    @Test
    fun aMovedCaretIsNoWrite() = drafts {
        val first = process()
        first.type("hello")
        later()
        val writes = dao.draftWrites
        first.field.set(first.field.draft.typed(first.field.draft.value.copy(selection = TextRange(1))))
        later(5_000)
        assertEquals(writes, dao.draftWrites)
    }

    @Test
    fun itIsWrittenAtOnceWhenTheAppGoes() = drafts {
        val first = process()
        first.type("hello")
        first.drafts.flush()
        runCurrent()
        assertEquals("hello", stored()[channel])
    }

    /** As the process of the app tells it, see `MobileApplication`. */
    @Test
    fun theAppThatLeavesTheScreenWritesItsDrafts() = drafts {
        val first = process()
        val app = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val push = PushRegistrar(FakePushTokenSource(), SessionApi(FakePushDevicesApi()), tokens.signIns, MemoryPushState(), "1", first.scope)
        app.lifecycle.addObserver(AppVisibility(push, first.drafts))
        app.lifecycle.currentState = Lifecycle.State.STARTED
        first.type("hello")
        runCurrent()
        assertTrue(stored().isEmpty())
        app.lifecycle.currentState = Lifecycle.State.CREATED
        runCurrent()
        assertEquals("hello", stored()[channel])
    }

    @Test
    fun anEmptiedFieldStaysEmpty() = drafts {
        val first = process()
        first.type("hello")
        later()
        first.type("  ")
        later()
        assertTrue(stored().isEmpty())
    }

    /** One id from the first letter until the field is empty. Over a process it stays with the text, which may have gone out with it. */
    @Test
    fun aDraftKeepsItsIdUntilTheFieldIsEmpty() = drafts {
        fun id() = dao.drafts.value.single().id
        val first = process()
        first.type("a")
        later()
        val id = id()
        first.type("a!")
        first.type("a")
        later()
        assertEquals(id, id())
        assertEquals("the server takes no other key for a reply", 7, java.util.UUID.fromString(id).version())
        first.end()
        val next = process()
        assertEquals(id, next.drafts.idOf(channel, ""))
        next.type("ab")
        later()
        val changed = id()
        assertNotEquals(id, changed)
        next.type("abc")
        later()
        assertEquals(changed, id())
        next.type("")
        next.type("c")
        later()
        assertNotEquals(id, id())
    }

    // Read late.

    /** Whether the write of what was typed comes before the read or after it. */
    @Test
    fun whatIsTypedBeforeTheDiskIsReadWins() = drafts {
        for (readsFirst in listOf(false, true)) for ((typed, left) in listOf("new" to "new", "" to null, null to "old")) {
            dao.drafts.value = listOf(DraftEntity("$ME", channel, "", "d", "earlier", "old"))
            dao.draftFailure = IOException("busy")
            val next = process()
            assertEquals("", next.field.draft.text)
            typed?.let {
                next.type("x")
                next.type(it)
            }
            dao.draftFailure = null
            if (readsFirst) next.messages.readDrafts()
            later(10_000)
            assertEquals("typed $typed, $readsFirst", left.orEmpty(), next.field.draft.text)
            assertEquals("typed $typed, $readsFirst", left, stored()[channel])
            next.end()
        }
    }

    /** A message of files only, sent from the blank field. */
    @Test
    fun aSendFromAnUntouchedFieldLeavesTheUnreadDraft() = drafts {
        dao.drafts.value = listOf(DraftEntity("$ME", channel, "", "d", "earlier", "old"))
        dao.draftFailure = IOException("busy")
        val next = process()
        next.field.take()
        assertNull(next.drafts.claim(channel))
        dao.draftFailure = null
        later(10_000)
        assertEquals("old", next.field.draft.text)
    }

    @Test
    fun aMessageSentBeforeTheDiskIsReadTakesWhatItReplaced() = drafts {
        dao.drafts.value = listOf(DraftEntity("$ME", channel, "", "d", "earlier", "old"))
        dao.draftFailure = IOException("busy")
        val next = process()
        next.type("new")
        dao.draftFailure = null
        assertTrue(next.send())
        later(10_000)
        assertEquals("", next.field.draft.text)
        assertTrue(stored().isEmpty())
    }

    /** The mentions are lost and the text is not. */
    @Test
    fun aDamagedListOfPicksCostsOnlyTheMentions() = drafts {
        dao.drafts.value = listOf(DraftEntity("$ME", channel, "", "d", "earlier", "@Ann hi", picksJson = "{"))
        assertEquals("@Ann hi", process().field.draft.body)
    }

    // Sending.

    @Test
    fun aSentDraftGoesWithItsMessage() = drafts {
        val first = process()
        first.type("hello")
        later()
        assertTrue(first.send())
        assertEquals("before anything else is written", emptyMap<String, String>(), stored())
        first.end()
        assertEquals("", process().field.draft.text)
        assertEquals(listOf("hello"), bodies())
    }

    /** Emptied and written anew within the second: the disk still has the draft before it. */
    @Test
    fun aMessageTakesAnOlderDraftThatTheDiskStillHas() = drafts {
        val first = process()
        first.type("old")
        later()
        first.type("")
        first.type("new")
        assertTrue(first.send())
        assertTrue(stored().isEmpty())
    }

    /** The process may end between the press and Room: one of the two is there. */
    @Test
    fun untilTheMessageIsStoredTheDraftIs() = drafts {
        val first = process()
        first.type("hello")
        later()
        val pressed = first.messages.press(channel)
        val text = first.field.take()
        val draft = first.drafts.claim(channel)!!
        first.type("next")
        later(5_000)
        assertEquals("nothing is written over it", "hello", stored()[channel])
        assertEquals(SendResult.Queued, first.messages.send(channel, text.body, pressed = pressed, draft = draft))
        first.drafts.settle(draft, stored = true)
        later()
        assertEquals("next", stored()[channel])
        assertEquals(listOf("hello"), bodies())
    }

    @Test
    fun aRefusedSendGivesTheDraftBackAlsoWithoutAScreen() = drafts {
        val first = process()
        first.type("hello")
        later()
        dao.upsertFailure = IOException("full")
        assertTrue(!first.send())
        first.type(first.field.draft.text + " again")
        later()
        assertEquals("hello again", stored()[channel])
        dao.upsertFailure = null
        assertTrue(first.send())
        assertTrue(stored().isEmpty())
    }

    /** The first is refused, the second is stored: the disk keeps the first until the field is written again. */
    @Test
    fun aSecondMessageLeavesTheDraftOfTheFirst() = drafts {
        val first = process()
        first.type("one")
        later()
        first.field.take()
        val one = first.drafts.claim(channel)!!
        first.type("two")
        assertTrue(first.send())
        assertEquals("one", stored()[channel])
        first.drafts.settle(one, stored = false)
        first.type("one")
        later()
        assertEquals("one", stored()[channel])
    }

    @Test
    fun aRefusalAloneErasesNothing() = drafts {
        val first = process()
        first.type("one")
        later()
        first.field.take()
        val one = first.drafts.claim(channel)!!
        first.drafts.settle(one, stored = false)
        first.drafts.flush()
        later()
        assertEquals("one", stored()[channel])
    }

    /** Text that Send refused at once is a draft again, and the next message of files only has nothing to do with it. */
    @Test
    fun whatWasTakenAndGivenBackGoesWithNoLaterMessage() = drafts {
        val first = process()
        first.type("one")
        first.field.giveBack(first.field.take())
        first.type("")
        first.field.take()
        assertNull(first.drafts.claim(channel))
    }

    @Test
    fun aMessageSentRightAfterTheDiskIsReadTakesTheStoredDraftToo() = drafts {
        dao.drafts.value = listOf(DraftEntity("$ME", channel, "", "d", "earlier", "old"))
        dao.draftFailure = IOException("busy")
        val next = process()
        next.type("new")
        dao.draftFailure = null
        next.messages.readDrafts()
        assertTrue(next.send())
        assertTrue(stored().isEmpty())
    }

    @Test
    fun whatIsTypedDuringAWriteIsWrittenNext() = drafts {
        val first = process()
        first.type("a")
        dao.onDraftWrite = {
            dao.onDraftWrite = {}
            first.type("ab")
        }
        later()
        assertEquals("a", stored()[channel])
        later()
        assertEquals("ab", stored()[channel])
    }

    // Replies: their rows, see also [ThreadTextsTest].

    private fun Process.sendReply(text: String): String {
        reply.set(ComposerText(text))
        reply.take()
        return drafts.reply(tokens.signIns.last!!, channel, root, text)
    }

    @Test
    fun aReplyConfirmedDuringItsWriteGoesFromTheDisk() = drafts {
        val first = process()
        val id = first.sendReply("one")
        dao.onDraftWrite = {
            dao.onDraftWrite = {}
            first.drafts.replyIsOver(channel, root, id)
        }
        later(5_000)
        assertTrue(dao.drafts.value.isEmpty())
    }

    @Test
    fun aReadGivesNoReplyBackThatIsOver() = drafts {
        dao.draftFailure = IOException("busy")
        val first = process()
        val id = first.sendReply("one")
        dao.draftFailure = null
        first.drafts.writeNow()
        assertEquals(id, dao.drafts.value.single().id)
        first.drafts.replyIsOver(channel, root, id)
        first.messages.readDrafts()
        assertEquals(emptyList<DraftEntity>(), first.drafts.restoredReplies.value!!.rows)
    }

    /** Written late, a reply still takes the place of its own draft and not of the next one. */
    @Test
    fun aReplyWrittenLateLeavesWhatWasTypedSince() = drafts {
        val first = process()
        first.reply.set(ComposerText("one"))
        later()
        dao.draftFailure = IOException("full")
        first.sendReply("one")
        first.reply.set(ComposerText("next"))
        later()
        dao.draftFailure = null
        later(120_000)
        assertEquals(mapOf("one" to true, "next" to false), dao.drafts.value.associate { it.text to (it.sentAt != null) })
    }

    /** The clock may be set back between two replies, and the process may end between them. */
    @Test
    fun theOrderOfRepliesDoesNotHangOnTheClock() = drafts {
        var process = process()
        for (text in listOf("one", "two", "three")) {
            process.sendReply(text)
            process.drafts.writeNow()
            now -= 3_600_000
            if (text == "two") {
                process.end()
                process = process()
            }
        }
        process.end()
        assertEquals(listOf("one", "two", "three"), process().drafts.restoredReplies.value!!.rows.map { it.text })
    }

    /** What became of a reply is written beside the next text of the field, also when the reply itself was not on the disk yet. */
    @Test
    fun theMarkOfAReplyLeavesWhatWasTypedSince() = drafts {
        for (isLate in listOf(false, true)) {
            dao.drafts.value = emptyList()
            val first = process()
            first.reply.set(ComposerText("one"))
            later()
            if (isLate) dao.draftFailure = IOException("full")
            val id = first.sendReply("one")
            first.drafts.writeNow()
            first.reply.set(ComposerText("next"))
            later()
            first.drafts.noteReplies(mapOf(id to ReplyFailure.REFUSED))
            runCurrent()
            dao.draftFailure = null
            later(120_000)
            assertEquals("late $isLate", mapOf("one" to ReplyFailure.REFUSED, "next" to null), dao.drafts.value.associate { it.text to it.failure })
            first.end()
        }
    }

    /** The mark comes while the reply is being written, together with the next text of the field: its own write is a later one. */
    @Test
    fun aMarkDuringTheFirstWriteLeavesWhatIsWrittenWithIt() = drafts {
        val first = process()
        first.reply.set(ComposerText("one"))
        later()
        val id = first.sendReply("one")
        first.reply.set(ComposerText("next"))
        dao.onDraftWrite = {
            dao.onDraftWrite = {}
            first.drafts.noteReplies(mapOf(id to ReplyFailure.STOPPED))
        }
        later(120_000)
        assertEquals(mapOf("one" to ReplyFailure.STOPPED, "next" to null), dao.drafts.value.associate { it.text to it.failure })
        first.end()
        assertEquals("next", process().reply.draft.text)
    }

    /** The clock was set back, and the disk is read after the send, whether or not it has the new replies by then. */
    @Test
    fun repliesSentBeforeTheDiskIsReadComeAfterWhatItHad() = drafts {
        for (isWritten in listOf(true, false)) {
            dao.drafts.value = listOf(DraftEntity("$ME", channel, root, "stored", tokens.signIns.currentId!!, "stored", sentAt = now + 3_600_000))
            dao.draftFailure = IOException("busy")
            val first = process()
            first.reply.set(ComposerText("one"))
            first.sendReply("one")
            first.sendReply("two")
            first.reply.set(ComposerText("next"))
            if (isWritten) {
                dao.draftFailure = null
                first.drafts.writeNow()
                assertNull(first.drafts.restoredReplies.value)
            } else {
                dao.onDraftWrite = { if (first.drafts.restoredReplies.value == null) throw IOException("full") }
            }
            dao.draftFailure = null
            later(2_000)
            assertEquals("at once, written $isWritten", listOf("stored", "one", "two"), dao.drafts.value.filter { it.sentAt != null }.sortedBy { it.sentAt }.map { it.text })
            assertEquals("written $isWritten", if (isWritten) listOf("stored", "one", "two") else listOf("stored"), first.drafts.restoredReplies.value!!.rows.map { it.text })
            first.drafts.replyAsNew(tokens.signIns.last!!, channel, root, "three", "three")
            later(5_000)
            first.end()
            val next = process()
            assertEquals("written $isWritten", listOf("stored", "one", "two", "three"), next.drafts.restoredReplies.value!!.rows.map { it.text })
            assertEquals("written $isWritten", "next", next.reply.draft.text)
            next.end()
            dao.onDraftWrite = {}
        }
    }

    /** With one write the reply takes the place of what the disk had of its field, also when its failure is known by then. */
    @Test
    fun aReplyWrittenLateWithItsMarkLeavesNoOlderDraft() = drafts {
        process().apply { reply.set(ComposerText("old")) }
        later()
        processes.single().end()
        val next = process()
        next.reply.set(ComposerText("new"))
        dao.draftFailure = IOException("full")
        val id = next.sendReply("new")
        next.drafts.noteReplies(mapOf(id to ReplyFailure.REFUSED))
        runCurrent()
        dao.draftFailure = null
        // The disk is full again right after it, and the process ends.
        dao.onDraftWrite = { if (dao.drafts.value.any { it.sentAt != null }) dao.draftFailure = IOException("full") }
        later(60_000)
        assertEquals(mapOf("new" to ReplyFailure.REFUSED), dao.drafts.value.associate { it.text to it.failure })
        next.end()
        dao.onDraftWrite = {}
        dao.draftFailure = null
        assertEquals("", process().reply.draft.text)
    }

    /** An edit sent as a new reply has its own key: what was just taken from the field keeps the one the disk knows. */
    @Test
    fun aReplyFromElsewhereLeavesTheKeyOfTheField() = drafts {
        val process = process()
        process.reply.set(ComposerText("one"))
        later()
        val key = dao.drafts.value.single().id
        process.reply.take()
        process.drafts.replyAsNew(tokens.signIns.last!!, channel, root, "edit", "edit")
        assertEquals(key, process.drafts.reply(tokens.signIns.last!!, channel, root, "one"))
    }

    /** A failure that is told late brings nothing back: the reply is over, or went with its channel. */
    @Test
    fun aLateMarkBringsNoReplyBack() = drafts {
        for (end in listOf("over", "removed")) {
            val first = process()
            val id = first.sendReply("one")
            runCurrent()
            assertEquals(1, dao.drafts.value.size)
            if (end == "over") first.drafts.replyIsOver(channel, root, id) else first.messages.removeChannels(listOf(channel))
            first.drafts.noteReplies(mapOf(id to ReplyFailure.STOPPED))
            later(120_000)
            assertTrue(end, dao.drafts.value.isEmpty())
            first.end()
        }
    }

    /** An older text of an ended session does not take the place of what the same person typed since. */
    @Test
    fun whatAnEndedSessionLeftGoesBeforeWhatIsNewer() = drafts {
        val first = process()
        first.type("older")
        dao.draftFailure = IOException("full")
        later()
        runCatching { first.endSession() }
        signIn("$ME")
        runCurrent()
        first.type("newer")
        later()
        dao.draftFailure = null
        first.messages.storeDrafts()
        assertEquals("newer", stored()[channel])
        later(120_000)
        assertEquals("newer", stored()[channel])
        assertEquals("newer", first.field.draft.text)
    }

    @Test
    fun repliesComeBackInTheOrderSent() = drafts {
        dao.drafts.value = listOf(3L, 1, 2).map { DraftEntity("$ME", channel, root, "r$it", "earlier", "text", sentAt = it) }
        assertEquals(listOf("r1", "r2", "r3"), process().drafts.restoredReplies.value!!.rows.map { it.id })
    }

    /** A loss that names only the other text leaves the reply that is still to be written. */
    @Test
    fun aLossLeavesAReplyThatItDoesNotName() = drafts {
        val first = process()
        first.sendReply("one")
        first.messages.drafts.noteRemoved(channel, "$ME", setOf("other"))
        later()
        assertEquals("one", dao.drafts.value.single().text)
    }

    /** The disk cannot be read for the next person yet, and the last one's replies were. */
    @Test
    fun theNextAccountGetsNoReplyOfTheLastOne() = drafts {
        dao.drafts.value = listOf(DraftEntity("$ME", channel, root, "r", "earlier", "private", sentAt = 1))
        val first = process()
        dao.draftFailure = IOException("busy")
        tokens.save(null)
        signIn("$ADA")
        val rooms = Rooms(first)
        runCurrent()
        assertTrue(rooms.composers.items.value.isEmpty())
    }

    /** The next person signs in and types while the last write of the one before is on its way. */
    @Test
    fun aWriteOfThePreviousAccountSaysNothingOfTheNext() = drafts {
        val first = process()
        first.type("private")
        dao.onDraftWrite = {
            dao.onDraftWrite = {}
            tokens.save(null)
            signIn("$ADA")
            first.type("of Ada")
        }
        later(5_000)
        assertEquals("of Ada", stored("$ADA")[channel])
        assertEquals("private", stored()[channel])
    }

    /** The profile is not known yet: nothing can be written, and nothing keeps trying. */
    @Test
    fun aDraftTypedBeforeTheProfileIsWrittenOnceItIsKnown() = drafts {
        tokens.save(null)
        tokens.save(Tokens("new", "new"))
        val first = process()
        first.type("early")
        later(5_000)
        assertTrue(stored().isEmpty() && !first.messages.drafts.isBehind)
        tokens.noteUser("$ME")
        later()
        assertEquals("early", stored()[channel])
    }

    /** Its last letters were not written yet when a loss took it. */
    @Test
    fun aDraftThatALossTookIsNotWrittenAgain() = drafts {
        val first = process()
        first.type("old")
        later()
        first.type("old, and more")
        first.messages.leaveChannel(channel, closesChat = { false }) { there, delete ->
            delete(there)
            true
        }
        later(5_000)
        assertTrue(stored().isEmpty())
        assertTrue(first.messages.drafts.names.value.byChannel.isEmpty())
    }

    /** The message is not stored yet, and the field is blank again: the row is all there is of the text. */
    @Test
    fun aSessionThatEndsDuringASendKeepsTheRow() = drafts {
        val first = process()
        first.type("one")
        later()
        val pressed = first.messages.press(channel)
        val text = first.field.take()
        val draft = first.drafts.claim(channel)!!
        first.type("x")
        first.type("")
        first.endSession()
        assertEquals("one", stored()[channel])
        first.messages.send(channel, text.body, pressed = pressed, draft = draft)
        assertTrue(stored().isEmpty())
        assertEquals("one", dao.kept.value.single().body)
    }

    /** A read that comes late changes neither the text nor the caret. */
    @Test
    fun theCaretStaysWhenTheDiskIsRead() = drafts {
        dao.draftFailure = IOException("busy")
        val next = process()
        next.type("new")
        next.field.set(next.field.draft.typed(next.field.draft.value.copy(selection = TextRange(1))))
        dao.draftFailure = null
        later(10_000)
        assertEquals(TextRange(1), next.field.draft.value.selection)
    }

    @Test
    fun fastTypingIsWrittenOnceASecond() = drafts {
        val first = process()
        repeat(20) {
            first.type("letter $it")
            later(100)
        }
        later(5_000)
        assertEquals(2, dao.draftWrites)
        assertEquals("letter 19", stored()[channel])
    }

    /** As before the request of a reply. The device refuses: it is tried again. */
    @Test
    fun aDraftTakenWithoutAMessageGoesEvenWhenTheFirstTryFails() = drafts {
        val first = process()
        first.reply.set(ComposerText("reply"))
        later()
        first.reply.take()
        dao.draftFailure = IOException("busy")
        first.drafts.writeNow()
        dao.draftFailure = null
        later(10_000)
        assertTrue(stored().isEmpty())
    }

    /** Asked for before anything heard of the end of the session. */
    @Test
    fun aFieldIsBlankAsSoonAsTheSessionIsOver() = drafts {
        val first = process()
        first.type("private")
        tokens.save(null)
        signIn("$ADA")
        assertEquals("", first.field.draft.text)
    }

    /** The session ended after the press, and the same person is back before the message is stored. */
    @Test
    fun aMessageOfASessionThatEndedTakesItsDraftForWhoeverIsBack() = drafts {
        val first = process()
        first.type("one")
        later()
        val pressed = first.messages.press(channel)
        val text = first.field.take()
        val draft = first.drafts.claim(channel)!!
        first.endSession()
        signIn("$ME")
        first.messages.send(channel, text.body, pressed = pressed, draft = draft)
        assertEquals(listOf("one"), bodies())
        assertTrue(stored().isEmpty())
    }

    /** The disk refused the last letters at the end of the session, and the same person is back in this process. */
    @Test
    fun whatTheEndOfASessionCouldNotWriteIsBackWithThePerson() = drafts {
        val first = process()
        first.type("private")
        dao.draftFailure = IOException("full")
        runCatching { first.endSession() }
        dao.draftFailure = null
        signIn("$ME")
        runCurrent()
        assertEquals("private", first.field.draft.text)
        later()
        assertEquals("private", stored()[channel])
    }

    /** Not read yet, so only the disk can name it. */
    @Test
    fun aLossNamesAStoredDraftThatWasNotRead() = drafts {
        dao.drafts.value = listOf(DraftEntity("$ME", channel, "", "d", tokens.signIns.currentId!!, "old"))
        dao.draftFailure = IOException("busy")
        val next = process()
        dao.draftFailure = null
        next.messages.leaveChannel(channel, closesChat = { false }) { there, delete ->
            assertEquals(setOf("d"), there)
            delete(there)
            true
        }
        later(10_000)
        assertEquals("", next.field.draft.text)
        assertTrue(stored().isEmpty())
    }

    // A disk that refuses.

    @Test
    fun aRefusedWriteIsRepeatedMoreAndMoreSeldom() = drafts {
        val first = process()
        first.type("hello")
        dao.draftFailure = IOException("full")
        var tries = 0
        dao.onDraftWrite = { tries += 1 }
        for (pause in listOf(1_000L, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000)) {
            val before = tries
            later(pause - 1)
            assertEquals("not before $pause", before, tries)
            later(1)
            assertEquals("after $pause", before + 1, tries)
        }
        dao.draftFailure = null
        later(60_000)
        assertEquals("hello", stored()[channel])
        val writes = tries
        later(600_000)
        assertEquals(writes, tries)
    }

    @Test
    fun theRepetitionEndsWithTheSignIn() = drafts {
        val first = process()
        first.type("hello")
        dao.draftFailure = IOException("full")
        later()
        var tries = 0
        tokens.noteSignOut()
        tokens.save(null)
        runCatching { first.messages.onSignOut() }
        dao.onDraftWrite = { tries += 1 }
        later(600_000)
        assertEquals(0, tries)
        dao.draftFailure = null
        signIn("$ME")
        later()
        assertTrue(stored().isEmpty())
    }

    /** One paste may be of any length, and Android could not read such a row. */
    @Test
    fun aHugeTextStaysInMemoryOnly() = drafts {
        val first = process()
        first.type("before")
        later()
        val huge = "x".repeat(DraftLedger.MAX_STORED + 1)
        first.type(huge)
        later()
        assertEquals("before", stored()[channel])
        assertEquals(huge, first.field.draft.text)
        first.type("after")
        later()
        assertEquals("after", stored()[channel])
        first.type(huge)
        first.endSession()
        assertEquals("after", stored()[channel])
    }

    // Whose it is.

    @Test
    fun theNextAccountSeesAnEmptyFieldAndErasesNothing() = drafts {
        val first = process()
        first.type("private")
        later(500)
        first.endSession()
        assertEquals("written with the end of the session", "private", stored()[channel])
        signIn("$ADA")
        runCurrent()
        assertEquals("", first.field.draft.text)
        first.type("of Ada")
        later()
        first.end()
        val next = process()
        assertEquals("of Ada", next.field.draft.text)
        next.signOut()
        assertEquals(mapOf(channel to "private"), stored())
        assertTrue(stored("$ADA").isEmpty())
        signIn("$ME")
        later()
        assertEquals("private", next.field.draft.text)
    }

    @Test
    fun aLateDraftWriteOfThePreviousAccountIsDropped() = drafts {
        val first = process()
        first.type("private")
        tokens.noteSignOut()
        later()
        assertTrue("not even before the session has ended", dao.drafts.value.isEmpty())
        first.type("more")
        first.endSession()
        signIn("$ADA")
        later(600_000)
        assertTrue(dao.drafts.value.isEmpty())
    }

    /** Room refuses at each step of the sign-out: what is left is not shown, and goes at the next start. */
    @Test
    fun aSignOutThatCouldNotEraseIsFinishedBeforeAnyRead() = drafts {
        val first = process()
        first.type("private")
        later()
        dao.draftFailure = IOException("full")
        tokens.noteSignOut()
        runCatching { first.messages.onSignOutAsked() }
        tokens.save(null)
        runCatching { first.messages.onSignOut() }
        assertEquals("private", stored()[channel])
        signIn("$ME")
        first.end()
        dao.draftFailure = null
        val next = process()
        assertEquals("", next.field.draft.text)
        assertTrue(stored().isEmpty())
    }

    @Test
    fun aKeptDraftWaitsThirtyDays() = drafts {
        for ((days, isThere) in listOf(29L to true, 30L to false)) {
            val first = process()
            first.type("private")
            later()
            // However old it is by then.
            now += 100 * DAY_MS
            first.messages.onStart()
            assertEquals("private", stored()[channel])
            first.endSession()
            first.end()
            now += days * DAY_MS
            Process(this).also { it.messages.onStart() }.end()
            assertEquals("$days days", isThere, stored().isNotEmpty())
            signIn("$ME")
        }
    }

    /** The disk refused at the end of the session and after it: tried again without anyone signed in, and with somebody else. */
    @Test
    fun whatAnEndedSessionLeftIsWrittenLater() = drafts {
        for (next in listOf("nobody", "Ada", "flush")) {
            val first = process()
            first.type("private")
            first.reply.set(ComposerText("in the thread"))
            val reply = first.sendReply("sent")
            dao.draftFailure = IOException("full")
            later()
            runCatching { first.endSession() }
            if (next == "Ada") signIn("$ADA")
            later(20_000)
            val before = stored()
            dao.draftFailure = null
            if (next == "flush") first.drafts.flush() else later(120_000)
            runCurrent()
            assertEquals(next, emptyMap<String, String>(), before)
            assertEquals(next, setOf("private", "sent"), dao.drafts.value.mapTo(mutableSetOf()) { it.text })
            assertTrue(next, dao.drafts.value.all { it.authorId == "$ME" && it.keptAt != null } && dao.drafts.value.any { it.id == reply })
            assertEquals(next, "" to "", first.field.draft.text to first.reply.draft.text)
            val writes = dao.draftWrites
            later(600_000)
            assertEquals("$next: once", writes, dao.draftWrites)
            first.end()
            dao.drafts.value = emptyList()
            signIn("$ME")
        }
    }

    /** What was typed beside a message on its way waits for that, and is due once the session is over. */
    @Test
    fun whatWasTypedDuringASendIsWrittenAfterTheSessionToo() = drafts {
        val first = process()
        first.type("one")
        later()
        first.field.take()
        first.drafts.claim(channel)!!
        first.type("two")
        later(5_000)
        dao.draftFailure = IOException("full")
        runCatching { first.endSession() }
        later()
        dao.draftFailure = null
        later(120_000)
        assertTrue("two" in dao.drafts.value.map { it.text })
    }

    /** They wait for the disk when the same person is back and signs out. */
    @Test
    fun aSignOutDropsWhatAnEndedSessionLeft() = drafts {
        val first = process()
        first.type("private")
        dao.draftFailure = IOException("full")
        runCatching { first.endSession() }
        signIn("$ME")
        later()
        tokens.noteSignOut()
        runCatching { first.endSession() }
        later()
        dao.draftFailure = null
        later(120_000)
        assertTrue(dao.drafts.value.isEmpty())
        signIn("$ME")
        later(120_000)
        assertEquals("", first.field.draft.text)
        assertTrue(dao.drafts.value.isEmpty())
    }

    // The channel goes.

    private inner class Rooms(process: Process) {
        private val conversations =
            ConversationRepository(FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(FakeWorkspaceApi()), users, SessionApi(FakeReadStateApi()), tokens.signIns)
        private val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(FakeWorkspaceApi()), SessionApi(FakeInviteApi()), tokens.signIns,
        )
        private val threads = ThreadRepository(process.messages, conversations, SessionApi(FakeThreadsApi(FakeMessagesApi())), tokens.signIns, process.scope)
        val composers = ThreadComposers(threads, process.messages, conversations, tokens.signIns, { 1L }, process.scope, drafts = process.drafts)
        val sync = RealtimeSync(process.messages, conversations, workspaces, tokens.signIns, process.scope, threadWork = composers)
    }

    @Test
    fun aRemovedChannelTakesItsDraftsAndTheOnesInItsThreads() = drafts {
        val first = process()
        first.type("here")
        first.reply.set(ComposerText("in the thread"))
        first.drafts.field("$ADA").set(ComposerText("elsewhere"))
        later()
        first.type("here, and more")
        first.messages.removeChannels(listOf(channel))
        later(5_000)
        assertEquals(mapOf("$ADA" to "elsewhere"), stored())
        assertEquals("the open chat keeps it", "here, and more", first.field.draft.text)
        first.type("since")
        later()
        assertEquals("since", stored()[channel])
    }

    /**
     * The server ended the session and the same person is back, but Room does not give their drafts back yet. A loss of the
     * channel in between takes them all the same, on the disk or still unwritten.
     */
    @Test
    fun aLossBeforeTheReadAfterAnEndedSessionTakesTheDrafts() = drafts {
        for (isLeave in listOf(true, false)) for (isWritten in listOf(true, false)) {
            val case = "leave $isLeave, written $isWritten"
            val first = process()
            first.type("one")
            first.reply.set(ComposerText("in the thread"))
            first.drafts.field("$ADA").set(ComposerText("elsewhere"))
            if (isWritten) later()
            dao.draftFailure = IOException("busy")
            runCatching { first.endSession() }
            signIn("$ME")
            later()
            assertEquals("$case: not read", "", first.field.draft.text)

            dao.draftFailure = null
            var there = emptySet<String>()
            if (isLeave) {
                first.messages.leaveChannel(channel) { names, delete ->
                    there = names
                    delete(null)
                    true
                }
                assertEquals("$case: a refusal can name them", 2, there.size)
            } else {
                first.messages.removeChannels(listOf(channel))
            }
            later(120_000)
            assertEquals(case, mapOf("$ADA" to "elsewhere"), stored())
            assertEquals(case, "", first.field.draft.text)
            first.end()
            dao.drafts.value = emptyList()
        }
    }

    @Test
    fun aLossOfTheNextAccountLeavesTheDrafts() = drafts {
        val first = process()
        first.type("mine")
        dao.draftFailure = IOException("busy")
        runCatching { first.endSession() }
        signIn("$ADA")
        first.messages.removeChannels(listOf(channel))
        dao.draftFailure = null
        later(120_000)
        assertEquals("mine", stored()[channel])
    }

    @Test
    fun aRemovalThatRoomRefusesTakesNothing() = drafts {
        val first = process()
        first.type("here")
        later()
        dao.deleteChannelFailure = IOException("full")
        runCatching { first.messages.removeChannels(listOf(channel)) }
        later()
        first.end()
        assertEquals("here", process().field.draft.text)
    }

    /** The list row is the last of the transaction. */
    @Test
    fun aLossThatRoomRefusesAtItsEndTakesNothing() = drafts {
        val rows = FakeConversationDao().apply { beforeDelete = { throw IOException("full") } }
        dao = FakeMessageDao(rows)
        val first = process()
        first.type("here")
        first.reply.set(ComposerText("in the thread"))
        later()
        runCatching {
            first.messages.leaveChannel(channel, closesChat = { false }) { there, delete ->
                delete(there)
                true
            }
        }.also { assertTrue(it.isFailure) }
        assertEquals(2, stored().size)
        assertEquals("here", first.field.draft.text)
    }

    /** The message that waits for its author and its draft are one step, also in these tests. */
    @Test
    fun aKeptMessageWhoseDraftStaysIsNotStored() = drafts {
        val first = process()
        first.type("one")
        later()
        val pressed = first.messages.press(channel)
        val text = first.field.take()
        val draft = first.drafts.claim(channel)!!
        first.endSession()
        dao.draftFailure = IOException("full")
        assertTrue(runCatching { first.messages.send(channel, text.body, pressed = pressed, draft = draft) }.isFailure)
        assertTrue(dao.kept.value.isEmpty())
        assertEquals("one", stored()[channel])
    }

    /** The read may come before the clean-up, and Room may refuse that. */
    @Test
    fun aReadGivesNothingBackThatIsTooOld() = drafts {
        dao.drafts.value = listOf(DraftEntity("$ME", channel, "", "d", "earlier", "old", keptAt = now - 30 * DAY_MS))
        val first = process()
        assertEquals("", first.field.draft.text)
        assertTrue(stored().isEmpty())
    }

    /** A loss found by asking takes what was there then, named from the disk too. */
    @Test
    fun aLossTakesWhatWasThereAndNotWhatIsWrittenSince() = drafts {
        val first = process()
        first.type("old")
        first.reply.set(ComposerText("old reply"))
        later()
        val names = mutableSetOf<String>()
        first.messages.leaveChannel(channel, closesChat = { false }) { there, delete ->
            names += there
            first.type("")
            first.type("newer")
            delete(there)
            true
        }
        assertEquals(2, names.size)
        later()
        assertEquals(mapOf(channel to "newer"), stored())
    }

    /** The chat may stay open, and an open thread decides for itself. */
    @Test
    fun aRemovalEmptiesOnlyTheThreadsOfItsChannelThatAreNotOpen() = drafts {
        val first = process()
        val rooms = Rooms(first)
        first.type("here")
        first.reply.set(ComposerText("in the thread"))
        val elsewhere = first.drafts.field("$ADA", root).also { it.set(ComposerText("elsewhere")) }
        rooms.composers.removeChannel(channel, null)
        assertEquals(listOf("here", "", "elsewhere"), listOf(first.field, first.reply, elsewhere).map { it.draft.text })

        rooms.composers.open(channel, root)!!.draft.set(ComposerText("open"))
        first.messages.drafts.noteRemoved(channel, "$ME", only = null)
        rooms.composers.removeChannel(channel, setOf("other"))
        assertEquals("open", first.reply.draft.text)
    }

    @Test
    fun aConfirmedLeaveEmptiesTheField() = drafts {
        val first = process()
        first.type("here")
        later()
        val rooms = Rooms(first)
        val result = rooms.sync.removeMembership(channel, RealtimeSync.RemovalCause.CONFIRMED_LEAVE) { true }
        later(5_000)
        assertEquals(RealtimeSync.RemovalResult.CHAT_CLOSES, result)
        assertEquals("", first.field.draft.text)
        assertTrue(stored().isEmpty())
    }

    /** Without its thread being opened in this process, and before a leave is asked for. */
    @Test
    fun theQuestionOfALeaveNamesAStoredDraft() = drafts {
        process().run {
            reply.set(ComposerText("in the thread"))
            later()
            end()
        }
        dao.draftFailure = IOException("busy")
        val next = process()
        val rooms = Rooms(next)
        val membership = GroupMembership(SessionApi(FakeChannelsApi()), SessionApi(FakeChannelsApi()), rooms.sync, next.messages, tokens.signIns, EmptyCoroutineContext)
        assertNull("not known is not none", membership.observeUnsent(channel).first())
        dao.draftFailure = null
        later(10_000)
        val unsent = membership.observeUnsent(channel).first()!!
        assertTrue(unsent.texts)
        assertEquals(dao.drafts.value.mapTo(mutableSetOf()) { it.id }, unsent.names)
        assertTrue("and no other channel's", !membership.observeUnsent("$ADA").first()!!.texts)
        assertTrue("nothing is written in this process", rooms.composers.items.value.isEmpty())
        assertEquals("but if no list has the channel, the server is asked", setOf(channel), next.messages.storedChannels())
    }

    // Any order.

    /** After every step, a new process has what the person last typed and did not send, and each text is there once. */
    @Test
    fun anyOrderKeepsTheRules() {
        for (seed in 1..150) drafts {
            val random = Random(seed)
            dao.drafts.value = emptyList()
            dao.messages.value = emptyList()
            dao.kept.value = emptyList()
            dao.draftFailure = null
            dao.upsertFailure = null
            var process = process()
            var typed = ""
            var written = ""
            var count = 0
            val sent = mutableListOf<String>()
            val log = mutableListOf<String>()
            suspend fun settle() {
                dao.draftFailure = null
                later(120_000)
                written = typed
            }
            repeat(25) {
                val step = random.nextInt(9)
                log += "$step"
                when (step) {
                    0, 1 -> {
                        typed = "text ${++count}"
                        process.type(typed)
                    }
                    2 -> {
                        typed = ""
                        process.type("")
                    }
                    3 -> if (typed.isNotEmpty()) {
                        dao.upsertFailure = if (random.nextInt(3) == 0) IOException("full") else null
                        if (process.send()) {
                            sent += typed
                            typed = ""
                        }
                        dao.upsertFailure = null
                    }
                    4 -> dao.draftFailure = if (dao.draftFailure == null) IOException("full") else null
                    5 -> settle()
                    6 -> {
                        process.end()
                        val disk = stored()[channel]
                        assertTrue("seed $seed, $log: a sent text came back: $disk", disk !in sent)
                        dao.draftFailure = null
                        process = process()
                        later(120_000)
                        if (written == typed && typed.isNotEmpty()) assertEquals("seed $seed, $log", typed, process.field.draft.text)
                        typed = process.field.draft.text
                    }
                    7 -> {
                        // The session ends and the same person is back, or somebody else was in between. The disk may refuse the end.
                        val isRefused = random.nextBoolean()
                        if (isRefused) dao.draftFailure = IOException("full") else settle()
                        runCatching { process.endSession() }
                        if (isRefused) {
                            later(5_000)
                            dao.draftFailure = null
                            later(120_000)
                            assertEquals("seed $seed, $log", typed, stored()[channel].orEmpty())
                            written = typed
                        }
                        if (random.nextBoolean()) {
                            signIn("$ADA")
                            later()
                            assertEquals("seed $seed, $log", "", process.field.draft.text)
                            process.type("of Ada")
                            process.signOut()
                        }
                        signIn("$ME")
                        later(10)
                        process.messages.onSignedIn("$ME")
                    }
                    8 -> if (random.nextInt(4) == 0) {
                        settle()
                        process.signOut()
                        typed = ""
                        signIn("$ME")
                        later(10)
                    }
                }
                if (typed != written) written = "\u0000"
                assertEquals("seed $seed, $log", typed, process.field.draft.text)
                assertEquals("seed $seed, $log: each once", bodies().distinct(), bodies())
                assertTrue("seed $seed, $log", stored("$ADA").isEmpty())
            }
            settle()
            assertEquals("seed $seed, $log", typed, stored()[channel].orEmpty())
            process.end()
        }
    }

    private companion object {
        const val DAY_MS = 24 * 60 * 60_000L
    }
}
