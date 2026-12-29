package app.mobile

import androidx.lifecycle.SavedStateHandle
import app.mobile.auth.SecretFile
import app.mobile.chats.ThreadRemovals
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.SavedTexts
import app.mobile.ui.feed.ThreadComposer
import app.mobile.ui.feed.ThreadComposers
import app.mobile.ui.feed.ThreadTextsViewModel
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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

    /** The reply is in memory only: its draft goes first, or it would be back over a reply that the server has (UL-612). */
    @Test
    fun theDraftOfAReplyGoesBeforeItsRequest() = threadWorld {
        val composer = shown().composer.value!!
        composer.draft.set(ComposerText("hello"))
        settle()
        assertEquals(listOf(rootId to "hello"), base.dao.drafts.value.map { it.slot to it.text })
        val names = composers.items.value.getValue(base.channel).drafts
        assertEquals("one name for the leave and for the disk", base.dao.drafts.value.map { it.id }.toSet(), names)
        val gate = CompletableDeferred<Unit>()
        api.heldWrite = gate
        assertTrue(composer.send(composer.draft.take()))
        now()
        assertEquals(1, api.created.size)
        assertTrue(base.dao.drafts.value.isEmpty())
        gate.complete(Unit)
        settle()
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

    /** Unsent replies do not outlive the process, and the text of an edit does: it stays saved until the server has the new reply. */
    @Test
    fun anEditSentAsANewReplyIsSavedUntilTheServerHasIt() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.ui.value.replies.last())
        model.setEditText(ComposerText("new"))
        hear(serverReply(4, author = ME, version = 2, deleted = true))
        api.writes += FakeThreadsApi.Write(java.io.IOException("offline"), isDone = true)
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
        model.sendEditAsNew(ComposerText("new"))
        now()
        assertEquals(1, saved.keys().size)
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
