package app.mobile

import androidx.lifecycle.SavedStateHandle
import app.mobile.auth.SecretFile
import app.mobile.auth.SessionApi
import app.mobile.chats.MessageRepository
import app.mobile.chats.ThreadRemovals
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.ReplyFailure
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.SavedTexts
import app.mobile.ui.feed.ThreadComposer
import app.mobile.ui.feed.ThreadComposers
import app.mobile.ui.feed.ThreadTextsViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.random.Random

/** What of the writing in threads comes back after the end of the process (UL-989). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class ThreadTextsTest {
    private val saved = SavedStateHandle()

    /** What the next process gets. */
    private fun copy() = SavedStateHandle(saved.keys().associateWith { saved.get<String>(it) })

    private fun ThreadWorld.ownReply(): FeedItem {
        api.put(serverReply(4, author = ME, body = "old"))
        return shown().ui.value.replies.last()
    }

    private fun ThreadWorld.edit(composer: ThreadComposer, text: String, reply: FeedItem? = null) {
        if (composer.editing.value == null) composer.editor.start(base.channel, reply ?: ownReply(), 4)
        composer.editor.setText(ComposerText(text))
        now()
    }

    @Test
    fun editsComeBackToTheSignInThatWroteThem() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.ui.value.replies.last())
        model.setEditText(ComposerText("newer"))
        now()
        val names = composers.items.value
        val state = copy()
        assertEquals(1, state.keys().size)
        composers.onSignOut()
        now()
        assertTrue("nothing is kept of a sign-in that is over", saved.keys().isEmpty())

        // As the next process, with nothing of it opened.
        ThreadTextsViewModel(composers, SavedTexts(), state)
        assertEquals(names, composers.items.value)
        now()
        assertEquals(1, state.keys().size)
        val again = shown()
        assertEquals("newer", again.ui.value.editing?.text)

        val other = SavedStateHandle(state.keys().associateWith { state.get<String>(it) })
        base.tokens.signIns.change {
            composers.onSignOut()
            base.tokens.save(app.mobile.auth.Tokens("access 2", "refresh 2"))
        }
        ThreadTextsViewModel(composers, SavedTexts(), other)
        now()
        assertTrue(composers.items.value.isEmpty() && other.keys().isEmpty())
    }

    private var process: CoroutineScope? = null

    /** The process ends without a word, and the next one has what is on the disk. Its composers. */
    private fun ThreadWorld.nextProcess(refuses: Boolean = false, removals: ThreadRemovals = ThreadRemovals()): ThreadComposers {
        process?.cancel()
        base.dao.draftFailure = IOException("busy").takeIf { refuses }
        val scope = CoroutineScope(SupervisorJob() + base.scope.coroutineContext.minusKey(Job)).also { process = it }
        val messages = MessageRepository(base.dao, SessionApi(base.api), SessionApi(base.workspaceApi), FakeCurrentUserDao(), FakeSendScheduler(), base.clock { 2L }, base.tokens.signIns)
        nextMessages = messages
        return ThreadComposers(threads, messages, base.conversations, base.tokens.signIns, base.clock { 2L }, scope, removals).also { now() }
    }

    private lateinit var nextMessages: MessageRepository

    @Suppress("UnusedReceiverParameter")
    private fun ThreadComposers.messages() = nextMessages

    private fun ThreadWorld.rows() = base.dao.drafts.value

    /** The same text goes out with the key of its row, which stays until the answer (UL-612). */
    @Test
    fun aReplyIsOnTheDiskUntilTheServerHasIt() = threadWorld {
        val composer = shown().composer.value!!
        composer.draft.set(ComposerText("hello"))
        settle()
        assertEquals(listOf(rootId to "hello"), rows().map { it.slot to it.text })
        val names = composers.items.value.getValue(base.channel).drafts
        assertEquals("one name for the leave and for the disk", rows().map { it.id }.toSet(), names)
        val gate = CompletableDeferred<Unit>()
        api.heldWrite = gate
        assertTrue(composer.send(composer.draft.take()))
        now()
        assertEquals(listOf("hello" to names.single()), api.created)
        assertEquals("marked before the request", names.single(), rows().single { it.sentAt != null }.id)
        composer.draft.set(ComposerText("next"))
        settle()
        assertEquals("beside what is typed since", setOf("hello", "next"), rows().map { it.text }.toSet())
        gate.complete(Unit)
        settle()
        assertEquals(listOf("next"), rows().map { it.text })
    }

    @Test
    fun failedRepliesOfAnEndedProcessGoWithTheNextOne() = threadWorld {
        val composer = shown().composer.value!!
        api.writes += FakeThreadsApi.Write(IOException("offline"))
        composer.draft.set(ComposerText("one"))
        composer.send(composer.draft.take())
        settle()
        api.writes += FakeThreadsApi.Write(IOException("offline"))
        composer.draft.set(ComposerText("two"))
        composer.send(composer.draft.take())
        settle()
        val key = api.created.first().second
        api.created.clear()

        val next = nextProcess()
        assertEquals("known without its thread", 2, next.items.value.getValue(base.channel).unsent.size)
        val again = next.open(base.channel, rootId)!!
        settle()
        assertEquals(listOf("one", "two"), again.written.value.unsent.map { it.body })
        assertEquals("", again.draft.draft.text)
        again.draft.set(ComposerText("three"))
        again.send(again.draft.take())
        settle()
        assertEquals("in the order written", listOf("one", "two", "three"), api.created.map { it.first })
        assertEquals("the same reply to the server", "one" to key, api.created.first())
        assertTrue(rows().isEmpty())
    }

    /** The answer was lost with the process: a read of the thread brings the copy. */
    @Test
    fun aReplyThatTheServerHasIsNotThereTwice() = threadWorld {
        val composer = shown().composer.value!!
        api.heldWrite = CompletableDeferred()
        composer.draft.set(ComposerText("hello"))
        composer.send(composer.draft.take())
        now()

        val next = nextProcess()
        assertEquals(1, next.items.value.getValue(base.channel).unsent.size)
        threads.open(base.channel, rootId)!!.reload()
        settle()
        assertTrue(next.items.value.isEmpty() && rows().isEmpty())
        assertEquals(1, api.replies.getValue(1).count { it.body == "hello" })
    }

    /** The mark could not be written. The draft that is back has the key of the reply for as long as nobody changes it. */
    @Test
    fun onAFullDiskTheReplyGoesOutAndIsNoSecondOneAfterwards() = threadWorld {
        for (then in listOf("sent again", "changed", "read")) {
            val composer = nextProcess().open(base.channel, rootId)!!
            composer.draft.set(ComposerText("hello $then"))
            settle()
            base.dao.draftFailure = IOException("full")
            api.created.clear()
            val gate = CompletableDeferred<Unit>()
            api.heldWrite = gate
            composer.send(composer.draft.take())
            now()
            val key = api.created.single().second
            assertEquals("the draft is all the disk has", listOf<Long?>(null), rows().map { it.sentAt })

            val next = nextProcess()
            api.heldWrite = null
            val again = next.open(base.channel, rootId)!!
            assertEquals("hello $then", again.draft.draft.text)
            fun copies() = api.replies.getValue(1).count { it.body.startsWith("hello $then") }
            when (then) {
                "sent again" -> {
                    again.send(again.draft.take())
                    settle()
                    assertEquals(key, api.created.last().second)
                    assertEquals(1, copies())
                }
                "changed" -> {
                    again.draft.set(ComposerText("hello $then, and more"))
                    again.send(again.draft.take())
                    settle()
                    assertNotEquals("another text is another reply", key, api.created.last().second)
                    assertEquals(2, copies())
                }
                "read" -> {
                    threads.open(base.channel, rootId)!!.reload()
                    settle()
                    assertEquals("", again.draft.draft.text)
                    assertEquals(1, copies())
                }
            }
            settle()
            assertTrue(then, rows().isEmpty())
        }
    }

    /** Whatever happens, the server has each text once at most, and no text that was sent is lost unless the user deletes it or the disk refused it from the first letter. */
    @Test
    fun repliesInAnyOrderAreNeitherLostNorDoubled() {
        for (seed in 1..60) threadWorld {
            val random = Random(seed)
            var composer = nextProcess().open(base.channel, rootId)!!
            var count = 0
            val sent = mutableSetOf<String>()
            val log = mutableListOf<String>()
            fun texts() = composer.written.value.unsent.map { it.body } + composer.draft.draft.text
            fun onServer() = api.replies.getValue(1).map { it.body }
            repeat(20) {
                val step = random.nextInt(8)
                log += "$step"
                when (step) {
                    0, 1 -> {
                        // What no disk ever took cannot outlive the process.
                        base.dao.draftFailure = null
                        // Not over a text that came back: that would be the user's own choice.
                        if (composer.draft.draft.text.isEmpty()) composer.draft.set(ComposerText("text ${++count}"))
                        if (random.nextBoolean()) settle()
                    }
                    2, 3 -> if (composer.draft.draft.text.isNotEmpty()) {
                        when (random.nextInt(4)) {
                            0 -> api.writes += FakeThreadsApi.Write(IOException("offline"))
                            1 -> api.writes += FakeThreadsApi.Write(IOException("answer lost"), isDone = true)
                            2 -> {
                                settle()
                                base.dao.draftFailure = IOException("full")
                            }
                        }
                        val text = composer.draft.draft.text
                        if (composer.send(composer.draft.take())) sent += text
                        now()
                        api.writes.clear()
                    }
                    4 -> composer.written.value.unsent.randomOrNull(random)?.let {
                        composer.retry(it.clientMsgId)
                        now()
                    }
                    5 -> composer.written.value.unsent.randomOrNull(random)?.let {
                        base.dao.draftFailure = null
                        composer.discard(it.clientMsgId)
                        sent -= it.body
                        settle()
                    }
                    6 -> composer = nextProcess().open(base.channel, rootId)!!
                    7 -> {
                        base.dao.draftFailure = null
                        threads.open(base.channel, rootId)!!.reload()
                        settle()
                    }
                }
                assertEquals("seed $seed, $log", onServer().distinct(), onServer())
                val lost = sent - texts().toSet() - onServer().toSet()
                assertTrue("seed $seed, $log: lost $lost", lost.isEmpty())
            }
            // Or the write that is refused would be repeated for ever.
            base.dao.draftFailure = null
            settle()
        }
    }

    /** The disk was read after the reply went out, and had it by then. */
    @Test
    fun aReplySentBeforeTheDiskIsReadIsThereOnce() = threadWorld {
        val next = nextProcess(refuses = true)
        val composer = next.open(base.channel, rootId)!!
        composer.draft.set(ComposerText("hello"))
        base.dao.draftFailure = null
        api.heldWrite = CompletableDeferred()
        composer.send(composer.draft.take())
        settle()
        assertEquals(listOf("hello"), composer.written.value.unsent.map { it.body })
        assertEquals(MessageStatus.PENDING, composer.written.value.unsent.single().status)
    }

    @Test
    fun aRemovalAndASignOutTakeUnconfirmedRepliesFromTheDisk() = threadWorld {
        for (end in listOf("removed", "signed out")) {
            val composer = composers.open(base.channel, rootId)!!
            api.writes += FakeThreadsApi.Write(IOException("offline"))
            composer.draft.set(ComposerText("hello"))
            composer.send(composer.draft.take())
            settle()
            assertEquals(1, rows().size)
            if (end == "removed") {
                composers.removeChannel(base.channel, null)
                base.messages.removeChannels(listOf(base.channel))
            } else {
                base.tokens.noteSignOut()
                base.messages.onSignOutAsked()
                composers.onSignOutAsked()
            }
            settle()
            assertTrue(end, rows().isEmpty())
        }
    }

    /** The disk refused the mark, and the channel goes before the next try. */
    @Test
    fun aReplyOfARemovedChannelIsNotWrittenAfterwards() = threadWorld {
        val composer = composers.open(base.channel, rootId)!!
        api.heldWrite = CompletableDeferred()
        base.dao.draftFailure = IOException("full")
        composer.draft.set(ComposerText("hello"))
        composer.send(composer.draft.take())
        now()
        base.dao.draftFailure = null
        base.messages.removeChannels(listOf(base.channel))
        settle()
        assertTrue(rows().isEmpty())
    }

    @Test
    fun aReplyOfASessionThatEndedIsBackWithThePerson() = threadWorld {
        val composer = composers.open(base.channel, rootId)!!
        api.heldWrite = CompletableDeferred()
        base.dao.draftFailure = IOException("busy")
        composer.draft.set(ComposerText("hello"))
        composer.send(composer.draft.take())
        now()
        base.dao.draftFailure = null
        base.tokens.signIns.change {
            base.tokens.save(null)
            composers.onSignOut()
            base.messages.onSignOut()
        }
        now()
        assertTrue(rows().single().let { it.keptAt != null && it.sentAt != null })
        base.tokens.save(app.mobile.auth.Tokens("access 2", "refresh 2"))
        base.tokens.noteUser("$ME")
        now()
        assertEquals(listOf("hello"), composers.open(base.channel, rootId)!!.written.value.unsent.map { it.body })
    }

    @Test
    fun aClosedThreadWritesItsDraftAtOnce() = threadWorld {
        val model = shown()
        model.composer.value!!.draft.set(ComposerText("hello"))
        model.noteHidden(keeps = false)
        now()
        assertEquals(listOf("hello"), rows().map { it.text })
    }

    /** A version from before the table had the draft there. */
    @Test
    fun aCopyWithADraftIsOnlyDropped() = threadWorld {
        val old = """{"signIn":"${base.tokens.signIns.currentId}","channelId":"${base.channel}","rootId":"$rootId","draft":{"text":"old","picks":[],"start":1,"end":1},"draftName":"n"}"""
        val state = SavedStateHandle(mapOf("thread:$rootId" to old))
        val next = nextProcess()
        ThreadTextsViewModel(next, SavedTexts(), state)
        settle()
        assertTrue(state.keys().isEmpty() && rows().isEmpty())
        assertEquals("", next.open(base.channel, rootId)!!.draft.draft.text)
    }

    /** The disk may be read before the shell restores its state, or after it. */
    @Test
    fun aReplyAndAnEditOfAnotherOneBothComeBack() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        edit(composers.open(base.channel, rootId)!!, "edit")
        val state = saved.keys().associateWith { saved.get<String>(it) }
        val row = DraftEntity("$ME", base.channel, rootId, "0190a6f2-7c4e-7a10-8b2a-0123456789ab", base.tokens.signIns.currentId!!, "reply", sentAt = 1, failure = ReplyFailure.STOPPED)
        for (since in listOf("disk first", "disk last", "a new reply", "a retry")) {
            base.dao.drafts.value = listOf(row)
            val next = nextProcess(refuses = since == "disk last")
            if (since == "a new reply") {
                api.writes += FakeThreadsApi.Write(IOException("offline"))
                val composer = next.open(base.channel, rootId)!!
                composer.draft.set(ComposerText("newer"))
                composer.send(composer.draft.take())
            }
            if (since == "a retry") {
                api.writes += FakeThreadsApi.Write(IOException("offline"))
                next.open(base.channel, rootId)!!.retry(row.id)
            }
            now()
            val nextState = SavedStateHandle(state)
            ThreadTextsViewModel(next, SavedTexts(), nextState)
            base.dao.draftFailure = null
            settle()
            val composer = next.open(base.channel, rootId)!!
            val isNewer = since.startsWith("a ")
            assertEquals(since, "edit".takeUnless { isNewer }, composer.editing.value?.text)
            assertEquals(since, if (isNewer) 0 else 1, nextState.keys().size)
            assertEquals(since, listOfNotNull("reply", "newer".takeIf { since == "a new reply" }), composer.written.value.unsent.map { it.body })
        }
    }

    /** Its text is the reply that is back already, in either order. */
    @Test
    fun anEditWhoseNewReplyIsBackIsOver() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.ui.value.replies.last())
        model.setEditText(ComposerText("new"))
        hear(serverReply(4, author = ME, version = 2, deleted = true))
        api.writes += FakeThreadsApi.Write(IOException("offline"))
        base.dao.draftFailure = IOException("full")
        model.sendEditAsNew(ComposerText("new"))
        now()
        base.dao.draftFailure = null
        val state = saved.keys().associateWith { saved.get<String>(it) }
        assertEquals(1, state.size)
        val key = api.created.single().second
        // One that was changed since is another text.
        val changed = state.mapValues { it.value!!.replace(""""version":1,"text":"new"""", """"version":1,"text":"newer"""") }
        assertNotEquals(state, changed)
        for (isChanged in listOf(false, true)) for (refuses in listOf(false, true)) {
            base.dao.drafts.value = listOf(DraftEntity("$ME", base.channel, rootId, key, base.tokens.signIns.currentId!!, "new", sentAt = 1))
            val next = nextProcess(refuses)
            ThreadTextsViewModel(next, SavedTexts(), SavedStateHandle(if (isChanged) changed else state))
            base.dao.draftFailure = null
            settle()
            val composer = next.open(base.channel, rootId)!!
            assertEquals("late $refuses", "newer".takeIf { isChanged }, composer.editing.value?.text)
            assertEquals(listOf("new"), composer.written.value.unsent.map { it.body })
        }
    }

    /** Its composer went with the session, and nobody opened it since: only the field has the text. */
    @Test
    fun aRemovalEmptiesTheFieldOfAThreadThatIsNotOpened() = threadWorld {
        for (how in listOf("event", "named", "not named")) {
            composers.open(base.channel, rootId)!!.also { it.draft.set(ComposerText("hello")) }.let(composers::close)
            settle()
            base.tokens.signIns.change {
                base.tokens.save(null)
                composers.onSignOut()
                base.messages.onSignOut()
            }
            base.tokens.save(app.mobile.auth.Tokens("access $how", "refresh $how"))
            base.tokens.noteUser("$ME")
            settle()
            assertTrue(composers.items.value.isEmpty())
            val name = rows().single().id
            when (how) {
                "event" -> {
                    composers.removeChannel(base.channel, null)
                    base.messages.removeChannels(listOf(base.channel))
                }
                else -> {
                    // As `RealtimeSync` does it: the rows first.
                    val only = setOf(if (how == "named") name else "other")
                    base.messages.leaveChannel(base.channel, closesChat = { false }) { _, delete -> delete(only).let { true } }
                    composers.removeChannel(base.channel, only)
                }
            }
            settle()
            val left = listOfNotNull("hello".takeIf { how == "not named" })
            assertEquals(how, left.firstOrNull().orEmpty(), composers.open(base.channel, rootId)!!.draft.draft.text)
            assertEquals(how, left, rows().map { it.text })
        }
    }

    /** The disk could not be read until the thread was: also when that is closed again, and when the reply is deleted by then. */
    @Test
    fun aReplyThatAReadBroughtBeforeTheDiskIsNotUnsent() = threadWorld {
        for (isMarked in listOf(true, false)) for (isDeleted in listOf(true, false)) for (isWrittenIn in listOf(true, false)) {
            val case = "marked $isMarked, deleted $isDeleted, written in $isWrittenIn"
            base.dao.drafts.value = emptyList()
            val first = nextProcess().open(base.channel, rootId)!!
            first.draft.set(ComposerText(case))
            settle()
            if (!isMarked) base.dao.draftFailure = IOException("full")
            api.heldWrite = CompletableDeferred()
            first.send(first.draft.take())
            now()
            api.heldWrite = null
            val hasMark = rows().single().sentAt != null
            base.dao.draftFailure = null
            assertEquals(case, isMarked, hasMark)

            val next = nextProcess(refuses = true)
            if (isWrittenIn) next.open(base.channel, rootId)
            if (isDeleted) api.replies.getValue(1).run { set(lastIndex, last().copy(body = "", deletedAt = last().createdAt)) }
            threads.open(base.channel, rootId)!!.also { settle() }.let(threads::close)
            val before = rows().size
            base.dao.draftFailure = null
            assertEquals(case, 1, before)
            settle()
            assertTrue(case, next.items.value.isEmpty() && rows().isEmpty())
            val composer = next.open(base.channel, rootId)!!
            assertEquals(case, "" to emptyList<Any>(), composer.draft.draft.text to composer.written.value.unsent)
        }
    }

    @Test
    fun theSameKeyOfSomebodyElseIsAnotherReply() = threadWorld {
        val key = "0190a6f2-7c4e-7a10-8b2a-0123456789ab"
        base.dao.drafts.value = listOf(DraftEntity("$ME", base.channel, rootId, key, base.tokens.signIns.currentId!!, "mine", sentAt = 1))
        val next = nextProcess(refuses = true)
        api.put(serverReply(4, ADA).copy(clientMsgId = java.util.UUID.fromString(key)))
        threads.open(base.channel, rootId)
        settle()
        base.dao.draftFailure = null
        settle()
        assertEquals(listOf("mine"), next.open(base.channel, rootId)!!.written.value.unsent.map { it.body })
    }

    /** A session that the server ends keeps the draft for its author; a sign-out does not. */
    @Test
    fun theDraftOfAThreadOutlivesASessionThatEnded() = threadWorld {
        composers.open(base.channel, rootId)!!.draft.set(ComposerText("hello"))
        settle()
        base.tokens.signIns.change {
            base.tokens.save(null)
            composers.onSignOut()
            base.messages.onSignOut()
        }
        settle()
        assertEquals(listOf("hello"), base.dao.drafts.value.map { it.text })
        assertTrue(composers.items.value.isEmpty())
        base.tokens.save(app.mobile.auth.Tokens("access 2", "refresh 2"))
        base.tokens.noteUser("$ME")
        settle()
        val composer = composers.open(base.channel, rootId)!!
        assertEquals("hello", composer.draft.draft.text)
        composers.removeChannel(base.channel, base.dao.drafts.value.mapTo(mutableSetOf()) { it.id })
        assertEquals("a loss that names it takes it, though nobody typed since", "", composer.draft.draft.text)
        composer.draft.set(ComposerText("again"))
        settle()
        assertEquals(listOf("again"), base.dao.drafts.value.map { it.text })
        base.tokens.noteSignOut()
        base.messages.onSignOutAsked()
        composers.onSignOutAsked()
        settle()
        assertTrue(base.dao.drafts.value.isEmpty())
    }

    @Test
    fun whatIsWrittenSinceStays() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        val composer = composers.open(base.channel, rootId)!!
        edit(composer, "before")
        val state = copy()
        edit(composer, "since")
        ThreadTextsViewModel(composers, SavedTexts(), state)
        assertEquals("since", composer.editing.value?.text)
    }

    /** The next process, with what is on the disk. */
    private fun ThreadWorld.next(disk: MemorySecretFile) =
        ThreadComposers(threads, base.messages, base.conversations, base.tokens.signIns, { 1L }, base.scope, ThreadRemovals(disk))

    /** What the shell of this process restores of [state]. */
    private fun ThreadComposers.restored(state: SavedStateHandle): String? {
        ThreadTextsViewModel(this, SavedTexts(), state)
        return texts.value.values.singleOrNull()?.edit?.text
    }

    /**
     * A removal takes the texts of before it from every older copy: the shell came later than the removal, or the process
     * ended when the removal was done and no new copy was saved. Without a word of the user's return: that changes nothing.
     */
    @Test
    fun textsFromBeforeARemovalDoNotComeBack() {
        for (isEnded in listOf(false, true)) threadWorld {
            val disk = MemorySecretFile()
            val first = next(disk)
            ThreadTextsViewModel(first, SavedTexts(), saved)
            val composer = first.open(base.channel, rootId)!!
            edit(composer, "before")
            val state = copy()
            if (isEnded) first.removeChannel(base.channel) else next(disk).removeChannel(base.channel)
            assertNull("ended $isEnded", next(disk).restored(state))
            if (!isEnded) return@threadWorld
            edit(composer, "after")
            assertEquals("after", next(disk).restored(copy()))
        }
    }

    /** One that names what it takes leaves the rest. */
    @Test
    fun aRemovalTakesWhatItNamesFromAnOlderCopy() = threadWorld {
        val disk = MemorySecretFile()
        val first = next(disk)
        ThreadTextsViewModel(first, SavedTexts(), saved)
        val composer = first.open(base.channel, rootId)!!
        composer.draft.set(ComposerText("draft"))
        edit(composer, "edit")
        val names = first.items.value.getValue(base.channel)
        next(disk).removeChannel(base.channel, names.drafts)
        assertEquals("edit", next(disk).restored(copy()))
        next(disk).removeChannel(base.channel.uppercase(), names.edits)
        assertNull(next(disk).restored(copy()))
        // The write of this removal fails: the copy counts one more than the disk.
        first.removeChannel(base.channel)
        edit(composer, "on a full disk")
        assertEquals("on a full disk", next(MemorySecretFile()).restored(copy()))
    }

    @Test
    fun everyRemovalCountsForItsChannel() {
        val disk = MemorySecretFile()
        val other = "$ADA"
        val removals = ThreadRemovals(disk)
        removals.note(other, null)
        repeat(2) { removals.note("$CHANNEL", null) }
        val next = ThreadRemovals(disk)
        assertEquals(1 to 2, next.count(other) to next.count("$CHANNEL"))
        assertTrue(next.took("$CHANNEL", 1, "draft") && !next.took("$CHANNEL", 2, "draft"))
    }

    /** The process may end in between: the texts would be gone here and come back from the saved copy. */
    @Test
    fun aRemovalIsOnTheDiskBeforeTheTextsGo() = threadWorld {
        val there = mutableListOf<Boolean>()
        lateinit var first: ThreadComposers
        val disk = object : SecretFile {
            override fun read(): ByteArray? = null

            override fun write(bytes: ByteArray?): Boolean = there.add(first.items.value.isNotEmpty())
        }
        first = ThreadComposers(threads, base.messages, base.conversations, base.tokens.signIns, { 1L }, base.scope, ThreadRemovals(disk))
        first.open(base.channel, rootId)!!.draft.set(ComposerText("draft"))
        first.removeChannel(base.channel)
        assertEquals(listOf(true), there)
        assertTrue(first.items.value.isEmpty())
    }

    /** The removals of a sign-in end with it. */
    @Test
    fun aSignOutForgetsTheRemovals() = threadWorld {
        val disk = MemorySecretFile()
        next(disk).removeChannel(base.channel)
        assertTrue(disk.bytes != null)
        next(disk).onSignOut()
        assertNull(disk.bytes)
    }

    /** They were written before the channel was lost, whatever delayed them, and whether or not the user is back. */
    @Test
    fun aRemovalBeforeTheShellIsThereTakesTheSavedTexts() {
        for (isBack in listOf(false, true)) threadWorld {
            ThreadTextsViewModel(composers, SavedTexts(), saved)
            edit(composers.open(base.channel, rootId)!!, "before")
            val state = copy()
            // The next process: its shell waits behind another screen.
            val next = ThreadComposers(threads, base.messages, base.conversations, base.tokens.signIns, { 1L }, base.scope)
            base.messages.removeChannels(listOf(base.channel))
            next.removeChannel(base.channel)
            if (isBack) {
                base.list()
                base.comeBack()
            }
            ThreadTextsViewModel(next, SavedTexts(), state)
            now()
            assertTrue(next.items.value.isEmpty() && state.keys().isEmpty())
        }
    }

    /** The shell is made anew in the same process. */
    @Test
    fun aTextWrittenAfterTheReturnStays() = threadWorld {
        val reply = ownReply()
        base.messages.removeChannels(listOf(base.channel))
        composers.removeChannel(base.channel)
        base.comeBack()
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        val composer = composers.open(base.channel, rootId)!!
        edit(composer, "after", reply)
        val state = copy()
        composer.editor.close()
        ThreadTextsViewModel(composers, SavedTexts(), state)
        assertEquals("after", composer.editing.value?.text)
    }

    /** The disk refuses the new reply, and the text of an edit is in the saved state: it stays there until the server has the reply. */
    @Test
    fun anEditSentAsANewReplyIsSavedUntilTheServerHasIt() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.ui.value.replies.last())
        model.setEditText(ComposerText("new"))
        hear(serverReply(4, author = ME, version = 2, deleted = true))
        api.writes += FakeThreadsApi.Write(java.io.IOException("offline"), isDone = true)
        base.dao.draftFailure = IOException("full")
        model.sendEditAsNew(ComposerText("new"))
        now()
        assertNull(model.ui.value.editing)
        val state = copy()
        val disk = MemorySecretFile()
        next(disk).removeChannel(base.channel, composers.items.value.getValue(base.channel).unsent)
        assertNull("a removal that names the reply takes the edit", next(disk).restored(copy()))
        assertEquals(1, state.keys().size)

        // The process ends without an answer.
        composers.onSignOut()
        base.dao.draftFailure = null
        ThreadTextsViewModel(composers, SavedTexts(), state)
        val again = shown()
        val edit = again.ui.value.editing!!
        assertEquals("new" to app.mobile.ui.feed.EditProblem.GONE, edit.text to edit.problem)
        again.sendEditAsNew(ComposerText("new"))
        now()
        assertEquals("the same key both times", 1, api.created.map { it.second }.distinct().size)
        assertEquals("one reply", 1, api.replies.getValue(1).count { it.body == "new" })
        assertTrue("nothing is saved any more", composers.texts.value.isEmpty() && state.keys().isEmpty())
    }

    @Test
    fun anEditSentAsANewReplyThatIsGivenUpIsNotSavedAnyMore() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.ui.value.replies.last())
        model.setEditText(ComposerText("new"))
        hear(serverReply(4, author = ME, version = 2, deleted = true))
        api.writes += FakeThreadsApi.Write(httpError(403, """{"code":"message.send_forbidden"}"""))
        base.dao.draftFailure = IOException("full")
        model.sendEditAsNew(ComposerText("new"))
        now()
        base.dao.draftFailure = null
        assertEquals(1, saved.keys().size)
        settle()
        assertTrue("the disk has it now", saved.keys().isEmpty())
        base.dao.drafts.value = emptyList()
        model.delete(model.ui.value.written.single())
        now()
        assertTrue(saved.keys().isEmpty())
    }

    @Test
    fun theyShareTheRoomOfAllTexts() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        val composer = composers.open(base.channel, rootId)!!
        edit(composer, "x".repeat(SavedTexts.MAX_LENGTH))
        assertTrue("in memory only", saved.keys().isEmpty())
        edit(composer, "short")
        assertEquals(1, saved.keys().size)
        composer.editor.close()
        now()
        assertTrue(saved.keys().isEmpty())
    }

    @Test
    fun aBrokenCopyIsDropped() = threadWorld {
        saved["thread:x"] = "{"
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        assertNull(saved.get<String>("thread:x"))
    }
}
