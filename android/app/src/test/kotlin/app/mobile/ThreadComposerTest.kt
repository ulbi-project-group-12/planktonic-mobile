package app.mobile

import app.mobile.chats.peekCode
import app.mobile.chats.ChannelClosure
import app.mobile.chats.ChannelAsk
import app.mobile.auth.SessionApi
import app.mobile.chats.GroupMembership
import app.mobile.chats.ThreadFailure
import app.mobile.chats.of
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.thread
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.EditProblem
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.ThreadComposer
import app.mobile.ui.feed.ThreadViewModel
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Replies written, edited and deleted in a thread (UL-989). */
class ThreadComposerTest {
    /** All of the thread in order: `mine…` is on its way, `mine!` was not sent, `–` is deleted. */
    private fun ThreadViewModel.lines() = (ui.value.replies + ui.value.written).map {
        (if (it.deleted) "–" else it.body) + when (it.status) {
            MessageStatus.SENT -> ""
            MessageStatus.FAILED -> "!"
            else -> "…"
        }
    }

    private fun ThreadViewModel.own() = lines().filterNot { it.startsWith("reply ") }

    private fun ThreadViewModel.item(body: String): FeedItem = (ui.value.replies + ui.value.written).last { it.body == body }

    private fun ThreadWorld.send(model: ThreadViewModel, vararg bodies: String) = bodies.forEach {
        assertTrue(model.send(ComposerText(it)))
        now()
    }

    private fun ThreadWorld.retry(model: ThreadViewModel, body: String) {
        model.retry(model.item(body))
        now()
    }

    private fun ThreadWorld.delete(model: ThreadViewModel, body: String) {
        model.delete(model.item(body))
        now()
    }

    /** Opens the edit of [body] and saves [text]. */
    private fun ThreadWorld.edit(model: ThreadViewModel, body: String, text: String) {
        model.startEdit(model.item(body))
        model.setEditText(ComposerText(text))
        assertTrue(model.saveEdit(ComposerText(text)))
        now()
    }

    private fun ThreadWorld.holdWrites() = kotlinx.coroutines.CompletableDeferred<Unit>().also { api.heldWrite = it }

    private fun ThreadWorld.releaseWrites(gate: kotlinx.coroutines.CompletableDeferred<Unit>) {
        api.heldWrite = null
        gate.complete(Unit)
        now()
    }

    private fun ThreadWorld.fail(error: Throwable, isDone: Boolean = false) {
        api.writes += FakeThreadsApi.Write(error, isDone)
    }

    private fun ThreadWorld.passWrite() {
        api.writes += FakeThreadsApi.Write(null)
    }

    private fun offline() = IOException("offline")

    private fun forbidden() = httpError(403, """{"code":"message.forbidden"}""")

    /** What the server has as the newest reply. */
    private fun ThreadWorld.stored(n: Int) = api.replies.getValue(1).first { it.threadSeq == n }

    private suspend fun ThreadWorld.removed() {
        base.messages.removeChannels(listOf(base.channel))
        composers.removeChannel(base.channel)
        now()
    }

    // Sending.

    @Test
    fun aReplyShowsAtOnceAndGoesOutOnce() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        send(model, "one", "two")
        assertEquals(listOf("one…", "two…"), model.own())
        assertEquals("one at a time", listOf("one"), api.created.map { it.first })
        assertTrue("the end is followed", model.ui.value.following)
        val key = model.item("one").key
        releaseWrites(gate)
        assertEquals(listOf("one", "two"), model.own())
        assertEquals("the same row", key, model.item("one").key)
        assertEquals(listOf("one", "two"), api.created.map { it.first })
        assertEquals(2, api.created.map { it.second }.distinct().size)
        assertTrue(composers.items.value.isEmpty())
    }

    @Test
    fun nothingEmptyOrTooLongIsSent() = threadWorld {
        val model = shown()
        assertFalse(model.send(ComposerText("  ")))
        assertFalse(model.send(ComposerText("x".repeat(100_000))))
        now()
        assertTrue(api.created.isEmpty() && model.own().isEmpty())
    }

    @Test
    fun theLiveEventAndTheAnswerMakeOneRow() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        send(model, "mine")
        hear(stored(4), count = 4)
        assertEquals("the event came first", listOf("mine"), model.own())
        releaseWrites(gate)
        hear(stored(4), count = 4)
        assertEquals(listOf("mine"), model.own())
        assertEquals(4, model.ui.value.replyCount)
    }

    @Test
    fun theCopyOfALostAnswerTakesTheFailedRow() {
        for (way in listOf("event", "read")) threadWorld {
            val model = shown()
            fail(offline(), isDone = true)
            send(model, "mine")
            assertEquals(listOf("mine!"), model.own())
            if (way == "event") hear(stored(4), count = 4) else reconnect()
            settle()
            assertEquals(way, listOf("mine"), model.own())
            assertTrue(composers.items.value.isEmpty())
        }
    }

    @Test
    fun aRetryAfterALostAnswerSendsTheSameKey() = threadWorld {
        val model = shown()
        fail(httpError(502), isDone = true)
        send(model, "mine")
        fail(offline())
        retry(model, "mine")
        assertEquals(listOf("mine!"), model.own())
        settle()
        assertEquals("nothing goes again by itself", 2, api.created.size)
        retry(model, "mine")
        assertEquals(listOf("mine"), model.own())
        assertEquals(1, api.created.map { it.second }.distinct().size)
        assertEquals(4, api.replies.getValue(1).size)
    }

    @Test
    fun aFailureOfAReplyThatHasComeStopsNothing() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        fail(offline(), isDone = true)
        send(model, "one", "two")
        hear(stored(4), count = 4)
        releaseWrites(gate)
        assertEquals(listOf("one", "two"), model.own())
    }

    /** The event comes on another thread: the open thread has the reply before the main thread hears of it. */
    @Test
    fun theMomentBetweenTheEventAndItsRow() = threadWorld {
        val model = shown()
        val composer = model.composer.value!!
        threads.onStored = { _, _, replies -> replies.forEach(composer::hear) }
        val gate = holdWrites()
        fail(offline(), isDone = true)
        send(model, "one", "two")
        hear(stored(4), count = 4)
        assertEquals("two rows with one key end the app", listOf("one", "two…"), model.own())
        releaseWrites(gate)
        assertEquals("its failure stops nothing", listOf("one", "two"), model.own())
    }

    @Test
    fun aDiscardedReplyThatWasStoredAfterAllShows() = threadWorld {
        val model = shown()
        fail(offline(), isDone = true)
        send(model, "mine")
        delete(model, "mine")
        settle()
        assertEquals(listOf("mine"), model.own())
        val asked = api.asked.size
        fail(httpError(400))
        send(model, "no")
        delete(model, "no")
        settle()
        assertEquals("the server said that it does not have it", asked, api.asked.size)
        assertEquals(listOf("mine"), model.own())
    }

    @Test
    fun aRefusedThreadShowsNothingUntilARead() {
        for (error in listOf(httpError(403), httpError(403, """{"code":"channel.forbidden"}"""), noMessage(), noChannel())) threadWorld {
            val model = shown()
            val isOfMessage = error.code() == 404 && error.peekCode() == "message.not_found"
            api.failure = ::noChannel
            fail(error)
            send(model, "mine")
            assertEquals("told for what names it elsewhere", isOfMessage, base.messages.plaques.missingAt(rootId) > 0)
            assertEquals(ChannelClosure.REFUSED, model.ui.value.closure)
            assertEquals(listOf(null, 0, 0), listOf(model.ui.value.root, model.lines().size, model.ui.value.replyCount))
            assertEquals("what was written waits", listOf("mine"), composers.open(base.channel, rootId)!!.written.value.unsent.map { it.body })
            api.failure = null
            base.messages.refreshLatest(base.channel)
            settle()
            assertEquals(replyBodies(1..3) + "mine!", model.lines())
        }
    }

    @Test
    fun aReadFromBeforeTheRefusalProvesNothing() = threadWorld {
        val model = shown()
        val gate = hold()
        reconnect()
        api.held = null
        api.failure = ::noChannel
        fail(noChannel())
        send(model, "mine")
        gate.complete(Unit)
        now()
        assertNull("asked before it", model.ui.value.root)
        settle()
        assertEquals(ChannelClosure.REFUSED, model.ui.value.closure)
    }

    @Test
    fun aRefusedReplyStaysWithItsTextAndTheNextGoesOn() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        fail(forbidden())
        send(model, "no", "yes")
        releaseWrites(gate)
        assertEquals("the thread stays", listOf("yes", "no!"), model.own())
        assertEquals("and is not read again", 1, api.asked.size)
        fail(offline())
        send(model, "later")
        assertEquals(listOf("no", "yes", "later"), api.created.map { it.first })
        retry(model, "later")
        assertEquals("the refused one waits for its own press", listOf("no", "yes", "later", "later"), api.created.map { it.first })
        retry(model, "no")
        assertEquals(listOf("yes", "later", "no"), model.own())
    }

    @Test
    fun aReusedKeyFailsForGood() = threadWorld {
        val model = shown()
        fail(httpError(409))
        send(model, "mine")
        val row = model.item("mine")
        assertEquals(listOf(false, true, true), listOf(row.canRetry, row.canDelete, row.isFinal))
        model.retry(row.copy(isFinal = false))
        now()
        assertEquals(1, api.created.size)
        delete(model, "mine")
        assertTrue(model.own().isEmpty())
    }

    @Test
    fun afterAFailureThoseBehindDoNotOvertake() {
        for (error in listOf(offline(), httpError(429, """{"code":"rate_limited","retryAfterMs":30000}"""), httpError(500), httpError(401), httpError(408), bareError(403), bareError(404))) threadWorld {
            val model = shown()
            val gate = holdWrites()
            fail(error)
            send(model, "one", "two")
            releaseWrites(gate)
            settle()
            assertEquals(listOf("one!", "two!"), model.own())
            assertEquals("$error: one request", 1, api.created.size)
        }
    }

    @Test
    fun aRetryOfTheLaterOneTakesTheEarlierAlong() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        fail(offline())
        send(model, "one", "two")
        releaseWrites(gate)
        retry(model, "two")
        assertEquals(listOf("one", "two"), model.own())
        assertEquals(listOf("one", "one", "two"), api.created.map { it.first })
    }

    @Test
    fun aNewReplyDoesNotOvertakeTheFailedOnes() = threadWorld {
        val model = shown()
        fail(offline())
        send(model, "one")
        send(model, "two")
        assertEquals(listOf("one", "two"), model.own())
    }

    @Test
    fun anOwnReplyPastTheLoadedPagesIsReadUpTo() = threadWorld(count = 120) {
        val model = shown()
        val gate = hold()
        send(model, "mine")
        assertEquals("it does not wait for the pages", replyBodies(1..50) + "mine", model.lines())
        assertTrue(model.ui.value.loadingMore)
        edit(model, "mine", "better")
        assertEquals(listOf("better"), model.own())
        release(gate)
        settle()
        assertEquals(replyBodies(1..120) + "better", model.lines())
        delete(model, "better")
        assertEquals(replyBodies(1..120) + "–", model.lines())
    }

    /** Before the create's answer, and for good when that is lost. */
    @Test
    fun theEventOfAnOwnReplyPastTheLoadedPagesKeepsItOnScreen() {
        for (isLost in listOf(false, true)) threadWorld(count = 120) {
            val model = shown()
            val pages = hold()
            val gate = holdWrites()
            if (isLost) fail(offline(), isDone = true)
            send(model, "mine")
            hear(stored(121), count = 121)
            assertEquals("the event", replyBodies(1..50) + "mine", model.lines())
            assertTrue(model.ui.value.loadingMore)
            releaseWrites(gate)
            assertEquals("the answer", replyBodies(1..50) + "mine", model.lines())
            assertTrue(composers.items.value.isEmpty())
            release(pages)
            settle()
            assertEquals(replyBodies(1..120) + "mine", model.lines())
        }
    }

    /** The create fails before the main thread has heard of the event. */
    @Test
    fun aFailureAfterTheEventKeepsTheReplyPastTheLoadedPages() = threadWorld(count = 120) {
        val model = shown()
        val composer = model.composer.value!!
        threads.onStored = { _, _, replies -> replies.forEach(composer::hear) }
        val pages = hold()
        val gate = holdWrites()
        fail(offline(), isDone = true)
        send(model, "mine")
        hear(stored(121), count = 121)
        releaseWrites(gate)
        assertEquals(replyBodies(1..50) + "mine", model.lines())
        release(pages)
    }

    /** No loop: the reader asks again. */
    @Test
    fun aFailureOnTheWayToTheOwnReplyWaitsForTheReader() = threadWorld(count = 120) {
        val model = shown()
        api.failures += httpError(500)
        send(model, "mine")
        settle()
        assertEquals(replyBodies(1..50) + "mine", model.lines())
        assertTrue(model.ui.value.moreFailed)
        assertEquals(2, api.asked.size)
        model.goToEnd()
        settle()
        assertEquals(replyBodies(1..120) + "mine", model.lines())
    }

    @Test
    fun anOwnReplyFarAheadIsNoNews() = threadWorld(count = 120) {
        val model = shown()
        val pages = hold()
        val gate = holdWrites()
        send(model, "mine")
        model.noteMoved(atEnd = false, back = true)
        releaseWrites(gate)
        assertEquals(listOf(false, 0), listOf(model.ui.value.following, model.ui.value.newCount))
        release(pages)
    }

    /** The reader's own page is one page, also with an own reply further on. */
    @Test
    fun loadMoreAfterAFailureOnTheWayStaysOnePage() = threadWorld(count = 320) {
        val model = shown()
        api.failures += httpError(500)
        send(model, "mine")
        settle()
        model.loadMore()
        settle()
        assertTrue("${model.ui.value.replies.size}", model.ui.value.replies.size in 51..200)
        assertEquals("mine", model.lines().last())
    }

    /** Nobody told of the ones between: more than a catch-up reads. */
    @Test
    fun theThreadIsReadUpToAnOwnReplyFarAhead() = threadWorld {
        val model = shown()
        for (n in 4..900) api.put(serverReply(n))
        send(model, "mine")
        settle()
        assertEquals(replyBodies(1..900) + "mine", model.lines())
        assertFalse(model.ui.value.hasMore)
    }

    @Test
    fun theOwnReplyJoinsOnceThoseBeforeItAreRead() = threadWorld {
        val model = shown()
        for (n in 4..5) replied(n, heard = false)
        val gate = hold()
        send(model, "mine")
        assertEquals(replyBodies(1..3) + "mine", model.lines())
        hear(serverReply(4))
        hear(serverReply(5))
        assertEquals(replyBodies(1..3) + "mine", model.lines())
        release(gate)
        settle()
        assertEquals(replyBodies(1..5) + "mine", model.lines())
        assertTrue(model.ui.value.written.isEmpty())
    }

    @Test
    fun anAnswerAfterTheThreadWasRefusedShowsNothing() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        send(model, "mine")
        api.failure = ::noChannel
        reconnect()
        assertEquals(ChannelClosure.REFUSED, model.ui.value.closure)
        releaseWrites(gate)
        assertNull(threads.reply(rootId, "${stored(4).id}"))
        assertTrue(model.lines().isEmpty())
    }

    // Where it is kept.

    @Test
    fun whatIsWrittenOutlivesTheOpenThread() = threadWorld {
        val model = shown()
        fail(offline())
        send(model, "mine")
        model.composer.value!!.draft.set(ComposerText("draft"))
        api.put(serverReply(4, author = ME, body = "old"))
        reconnect()
        model.startEdit(model.item("old"))
        model.setEditText(ComposerText("newer"))
        model.noteHidden(keeps = false)
        now()
        assertNull(model.composer.value)
        base.workspaces.refresh()
        base.workspaces.switchTo("other")
        settle()
        assertEquals("nothing is sent", 1, api.created.size)
        base.workspaces.switchTo("team")

        val again = shown()
        assertEquals(listOf("old", "mine!"), again.own())
        assertEquals("draft", again.composer.value!!.draft.draft.text)
        assertEquals("newer", again.ui.value.editing?.text)
        assertEquals(3, composers.items.value.getValue(base.channel).names.size)
        val other = shown("${idOf("message:2")}")
        assertTrue("each thread has its own", other.own().isEmpty() && other.composer.value!!.draft.draft.text.isEmpty())
    }

    @Test
    fun aReplyGoesOutWithItsThreadClosed() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        send(model, "one", "two")
        model.noteHidden(keeps = false)
        now()
        releaseWrites(gate)
        assertEquals(listOf("one", "two"), api.created.map { it.first })
        assertTrue(composers.items.value.isEmpty())
        assertEquals(5, counter())
    }

    @Test
    fun anArchivedChannelTakesNothing() = threadWorld {
        val model = shown()
        fail(offline())
        send(model, "mine")
        base.list(archived = true)
        now()
        assertTrue(model.ui.value.archived)
        val row = model.item("mine")
        assertEquals(listOf(false, true), listOf(row.canRetry, row.canDelete))
        assertFalse(model.send(ComposerText("more")))
        model.retry(row.copy(archived = false))
        now()
        assertEquals(1, api.created.size)
        delete(model, "mine")
        assertTrue(model.own().isEmpty())
    }

    @Test
    fun anArchiveStopsTheQueue() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        send(model, "one", "two")
        base.list(archived = true)
        releaseWrites(gate)
        assertEquals(listOf("one", "two!"), model.own())
        assertEquals(1, api.created.size)
    }

    @Test
    fun aChannelOutOfTheListsSendsNothing() = threadWorld {
        val model = shown()
        base.conversationDao.rows.value = emptyList()
        now()
        send(model, "mine")
        assertEquals(listOf("mine!"), model.own())
        assertTrue(api.created.isEmpty())
    }

    @Test
    fun aRemovalTakesEverything() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.item("old"))
        model.setEditText(ComposerText("newer"))
        model.cancelEdit()
        val gate = holdWrites()
        send(model, "one", "two")
        model.composer.value!!.draft.set(ComposerText("draft"))
        val kept = model.composer.value!!
        removed()
        assertTrue(composers.items.value.isEmpty() && composers.texts.value.isEmpty())
        assertEquals("", kept.draft.draft.text)
        releaseWrites(gate)
        settle()
        assertEquals("the second is not sent", listOf("one"), api.created.map { it.first })
        assertTrue(kept.written.value.unsent.isEmpty() && model.own().isEmpty())
        assertNull("the late answer is not kept for a return either", threads.reply(rootId, "${stored(5).id}"))
    }

    /** The thread shows nothing of a closed channel, says that what is written is kept, and is there again with it (UL-1055). */
    @Test
    fun aClosedChannelHidesTheThreadAndKeepsWhatIsWritten() = threadWorld {
        val model = shown()
        fail(offline())
        send(model, "not sent")
        base.messages.noteRefused(base.channel, ChannelAsk.Page)
        now()
        val ui = model.ui.value
        assertEquals(app.mobile.chats.ChannelClosure.REFUSED, ui.closure)
        assertTrue(ui.keepsText)
        assertTrue(ui.root == null && ui.replies.isEmpty() && ui.written.isEmpty() && ui.memberNames.isEmpty())
        base.messages.refreshLatest(base.channel)
        settle()
        assertEquals(app.mobile.chats.ChannelClosure.OPEN, model.ui.value.closure)
        assertEquals(replyBodies(1..3) + "not sent!", model.lines())
    }

    /** Room could not say which channels a refused workspace has, so this one is not closed yet (UL-1100). */
    @Test
    fun aReplyIsHeldInARefusedWorkspace() = threadWorld {
        val model = shown()
        base.messages.reactions.refuseWorkspace("team", emptyList())
        assertFalse(base.channel in base.messages.closedChannels)
        send(model, "mine")
        now()
        assertEquals(emptyList<String>(), api.created.map { it.first })
        assertTrue(base.channel in base.messages.closedChannels)
    }

    /** A reply and a saved edit that go with the channel are told; what was only typed is not, nor anything after a leave (UL-1055). */
    @Test
    fun aLossTellsWhatWasJustSent() = threadWorld {
        val model = shown()
        fail(offline())
        send(model, "not sent")
        val told = { base.messages.lostTexts.all.value.map { it.text } }
        composers.removeChannel(base.channel, emptySet())
        assertEquals("nothing went", emptyList<String>(), told())
        composers.removeChannel(base.channel, composers.of(base.channel).names)
        now()
        assertEquals(listOf("not sent"), told())
        base.messages.lostTexts.end()
        api.put(serverReply(6, author = ME, body = "old"))
        reconnect()
        model.startEdit(model.item("old"))
        model.setEditText(ComposerText("typed"))
        composers.removeChannel(base.channel, composers.of(base.channel).names)
        now()
        assertEquals("only typed", emptyList<String>(), told())
        fail(offline())
        edit(model, "old", "newer")
        composers.removeChannel(base.channel, composers.of(base.channel).names)
        now()
        assertEquals(listOf("newer"), told())
        base.messages.lostTexts.end()
        fail(offline())
        send(model, "left")
        base.messages.lostTexts.noteLeave(base.channel)
        base.messages.lostTexts.noteLeaveAnswer(base.channel, isLeft = true)
        composers.removeChannel(base.channel)
        now()
        assertEquals(emptyList<String>(), told())
    }

    /** The 204 takes what was written while the request was out, and only that is told (UL-1055). */
    @Test
    fun aReplySentWhileTheLeaveIsOutIsTold() {
        for (event in listOf("before the 204", "after the 204", "never")) for (isEdit in listOf(false, true)) threadWorld {
            api.put(serverReply(6, author = ME, body = "old"))
            reconnect()
            val model = shown()
            fail(offline())
            send(model, "before the leave")
            val sync = RealtimeSync(base.messages, base.conversations, base.workspaces, base.tokens.signIns, base.scope, threadWork = composers)
            suspend fun removed() {
                sync.onEvent("channel:removed", buildJsonObject { put("channelIds", JsonArray(listOf(JsonPrimitive(base.channel)))) })
                now()
            }
            val channels = FakeChannelsApi().apply {
                byId = { throw noChannel() }
                leave = {
                    fail(offline())
                    if (isEdit) edit(model, "old", "during it") else send(model, "during it")
                    if (event == "before the 204") removed()
                }
            }
            GroupMembership(SessionApi(channels), SessionApi(channels), sync, base.messages, base.tokens.signIns, EmptyCoroutineContext).leave("team", base.channel)
            now()
            if (event == "after the 204") removed()
            assertTrue(composers.of(base.channel).names.isEmpty())
            assertEquals("event $event, edit: $isEdit", listOf("during it"), base.messages.lostTexts.all.value.map { it.text })
        }
    }

    /** What is known of a reply that goes, and the server's copy closes the word (UL-1055). */
    @Test
    fun aReplyThatMayBeThereIsToldSo() = threadWorld {
        val model = shown()
        val told = { base.messages.lostTexts.all.value.map { it.text to it.mayBeSent } }
        api.writes += FakeThreadsApi.Write(java.io.IOException("reset"), isDone = true)
        send(model, "stored")
        composers.removeChannel(base.channel, null)
        now()
        assertEquals(listOf("stored" to true), told())
        api.writes += FakeThreadsApi.Write(httpError(400))
        send(model, "refused")
        composers.removeChannel(base.channel, null)
        now()
        assertEquals(listOf("stored" to true, "refused" to false), told())
        reconnect()
        assertEquals(listOf("refused" to false), told())
    }

    @Test
    fun aReplyOnItsWayMayBeThere() = threadWorld {
        val model = shown()
        val gate = CompletableDeferred<Unit>()
        api.heldWrite = gate
        send(model, "on its way")
        send(model, "behind it")
        composers.removeChannel(base.channel, null)
        now()
        assertEquals(listOf("on its way" to true, "behind it" to false), base.messages.lostTexts.all.value.map { it.text to it.mayBeSent })
        gate.complete(Unit)
        settle()
        assertEquals(listOf("behind it"), base.messages.lostTexts.all.value.map { it.text })
    }

    /** The channel goes while the request is out, and the server's clear no comes after that; of an earlier try it says nothing. */
    @Test
    fun aReplyThatIsRefusedAfterTheLossWasNotSent() {
        for (isEdit in listOf(false, true)) for (isTriedBefore in listOf(false, true)) threadWorld {
            api.put(serverReply(6, author = ME, body = "old"))
            reconnect()
            val model = shown()
            fun first() = if (isEdit) edit(model, "old", "late") else send(model, "late")
            if (isTriedBefore) {
                api.writes += FakeThreadsApi.Write(java.io.IOException("reset"))
                first()
                settle()
            }
            val gate = CompletableDeferred<Unit>()
            api.heldWrite = gate
            api.writes += FakeThreadsApi.Write(httpError(400))
            if (!isTriedBefore) first() else if (isEdit) model.saveEdit(ComposerText("late")) else retry(model, "late")
            now()
            composers.removeChannel(base.channel, null)
            now()
            val told = { base.messages.lostTexts.all.value.map { it.text to it.mayBeSent } }
            assertEquals(listOf("late" to true), told())
            gate.complete(Unit)
            settle()
            assertEquals("edit: $isEdit, tried before: $isTriedBefore", listOf("late" to isTriedBefore), told())
        }
    }

    /** A page of the thread from before the save is no word that the server has it. */
    @Test
    fun anOldPageDoesNotCloseAReplysEdit() = threadWorld {
        val own = serverReply(6, author = ME, body = "newer").copy(version = 2)
        api.put(own)
        reconnect()
        val model = shown()
        api.writes += FakeThreadsApi.Write(java.io.IOException("reset"))
        edit(model, "newer", "mine")
        settle()
        threads.onStored(base.channel, "${own.parentId}", listOf(app.mobile.chats.ThreadReply.of(own.copy(body = "mine", version = 1))))
        composers.removeChannel(base.channel, null)
        now()
        assertEquals(listOf("mine"), base.messages.lostTexts.all.value.map { it.text })
    }

    @Test
    fun aReplysEditThatIsTakenAfterAllIsNotTold() = threadWorld {
        api.put(serverReply(6, author = ME, body = "old"))
        reconnect()
        val model = shown()
        val gate = CompletableDeferred<Unit>()
        api.heldWrite = gate
        edit(model, "old", "newer")
        composers.removeChannel(base.channel, null)
        now()
        assertEquals(listOf("newer" to true), base.messages.lostTexts.all.value.map { it.text to it.mayBeSent })
        gate.complete(Unit)
        settle()
        assertEquals("newer", api.replies[1]!!.last().body)
        assertEquals(emptyList<String>(), base.messages.lostTexts.all.value.map { it.text })
    }

    /** Room fails over the change of the account: the names of the last one do not stay for the next. */
    @Test
    fun theNamesOfTheLastAccountGoWithIt() = threadWorld {
        base.dao.members.value = listOf(app.mobile.data.local.MemberEntity("team", "$ADA", "Ada Lovelace"))
        val model = shown()
        assertEquals("Ada Lovelace", model.ui.value.memberNames["$ADA"])
        base.dao.membersFailure = java.io.IOException("Room")
        base.dao.members.value = listOf(app.mobile.data.local.MemberEntity("team", "$ADA", "Ada"))
        settle()
        assertEquals("they stay while Room fails", "Ada Lovelace", model.ui.value.memberNames["$ADA"])
        base.tokens.signIns.change { base.tokens.save(app.mobile.auth.Tokens("next", "next")) }
        settle()
        val names = model.ui.value.memberNames
        // Or Room would be asked again for ever at the end of the test.
        base.dao.membersFailure = null
        settle()
        assertEquals(emptyMap<String, String>(), names)
    }

    /** The user is in the channel again, and the answer is of before. */
    @Test
    fun anAnswerFromBeforeARemovalSaysNothingAfterTheReturn() {
        for (error in listOf(null, noChannel())) threadWorld {
            val model = shown()
            val gate = holdWrites()
            error?.let { fail(it) }
            send(model, "one")
            removed()
            api.replies.getValue(1).removeAll { it.threadSeq == 4 }
            base.messages.refreshLatest(base.channel)
            model.reload()
            settle()
            val asked = api.asked.size
            releaseWrites(gate)
            if (error != null) {
                // Its refusal counts from now on, for one read.
                assertEquals(ChannelClosure.REFUSED, model.ui.value.closure)
                base.messages.refreshLatest(base.channel)
                settle()
            } else {
                assertEquals("the thread is not read again for it", asked, api.asked.size)
            }
            assertEquals(replyBodies(1..3), model.lines())
        }
    }

    /** The same for what was changed: the reply is on screen as the thread was read after the return. */
    @Test
    fun aChangeFromBeforeARemovalSaysNothingAfterTheReturn() {
        for (way in listOf("edit", "deletion", "refused deletion", "read")) threadWorld {
            val old = serverReply(4, author = ME, body = "old")
            api.put(old)
            val model = shown()
            var gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            if (way == "read") {
                fail(httpError(409))
                api.failures += offline()
                edit(model, "old", "new")
                api.put(old.copy(body = "elsewhere", version = 2))
                gate = hold()
                model.readLatestText()
                now()
                api.held = null
            } else {
                gate = holdWrites()
                if (way == "refused deletion") fail(forbidden())
                if (way == "edit") edit(model, "old", "new") else delete(model, "old")
            }
            removed()
            api.put(old)
            base.messages.refreshLatest(base.channel)
            model.reload()
            settle()
            assertEquals(way, listOf("old"), model.own())
            val second = holdWrites()
            if (way != "read") {
                delete(model, "old")
                assertEquals(listOf("–"), model.own())
            }
            api.heldWrite = null
            gate.complete(Unit)
            now()
            assertEquals("$way: below it the reply is as it was read", "old", threads.reply(rootId, "${old.id}")?.body)
            assertEquals("$way: the later deletion still shows", listOf(if (way == "read") "old" else "–"), model.own())
            assertNull(way, model.ui.value.notice)
            second.complete(Unit)
            now()
        }
    }

    /** The row on screen may be older than the archive. */
    @Test
    fun noChangeIsSentToAnArchivedChannel() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        base.list(archived = true)
        now()
        model.composer.value!!.delete("${stored(4).id}", 4, byModerator = false)
        now()
        assertTrue(api.changed.isEmpty())
        assertEquals(listOf("old"), model.own())
        assertEquals(FeedNotice.UNAVAILABLE, model.ui.value.notice)
    }

    /** The shell has not closed the chat yet. */
    @Test
    fun afterALeaveNothingIsSent() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        send(model, "one", "two")
        val composer = model.composer.value!!
        base.messages.leaveChannel(base.channel) { _, delete ->
            delete(null)
            true
        }
        base.list()
        assertFalse(composer.send(ComposerText("three")))
        releaseWrites(gate)
        assertEquals(listOf("one"), api.created.map { it.first })
    }

    /** Sent after the removal was counted, and before what is written went. */
    @Test
    fun aReplySentWhileEverythingGoesIsNotShown() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        send(model, "one")
        composers.removeChannel(base.channel)
        releaseWrites(gate)
        assertTrue(model.own().isEmpty())
    }

    @Test
    fun aThreadWithNothingWrittenIsNotKept() = threadWorld {
        val first = composers.open(base.channel, rootId)!!
        assertTrue(composers.open(base.channel, rootId) === first)
        composers.close(first)
        assertTrue("another screen has it", composers.open(base.channel, rootId) === first)
        repeat(2) { composers.close(first) }
        val next = composers.open(base.channel, rootId)!!
        assertTrue(next !== first)
        // Also before the sign-out has come here.
        base.tokens.signIns.change { base.tokens.save(app.mobile.auth.Tokens("access 2", "refresh 2")) }
        assertTrue(composers.open(base.channel, rootId) !== next)
    }

    /** What it names goes, and what came since stays. */
    @Test
    fun aRemovalOfSomeTakesNoMore() = threadWorld {
        val model = shown()
        fail(offline())
        send(model, "one")
        model.composer.value!!.draft.set(ComposerText("draft"))
        val named = composers.items.value.getValue(base.channel).names
        fail(offline())
        send(model, "two")
        composers.removeChannel(base.channel, named.filterTo(mutableSetOf()) { it == api.created.first().second })
        now()
        assertEquals(listOf("two!"), model.own())
        assertEquals("draft", model.composer.value!!.draft.draft.text)
        composers.removeChannel(base.channel.uppercase(), named)
        now()
        assertEquals("", model.composer.value!!.draft.draft.text)

        api.put(serverReply(6, author = ME, body = "old"))
        reconnect()
        model.startEdit(model.item("old"))
        val edit = composers.items.value.getValue(base.channel).edits
        composers.removeChannel(base.channel, named)
        assertNotNull(model.ui.value.editing)
        composers.removeChannel(base.channel, edit)
        now()
        assertNull(model.ui.value.editing)
        assertEquals(listOf("two!"), model.own().filter { it.endsWith("!") })
    }

    @Test
    fun everythingWrittenCountsForTheMembership() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        fun counts(what: String, action: () -> Unit) {
            val before = base.messages.writings(base.channel)
            action()
            now()
            assertTrue(what, base.messages.writings(base.channel) > before)
        }
        fail(offline())
        counts("a reply") { send(model, "mine") }
        fail(offline())
        counts("a retry") { retry(model, "mine") }
        counts("a discard") { delete(model, "mine") }
        counts("typing") { model.noteDraft() }
        counts("an edit") { model.startEdit(model.item("old")) }
        counts("its text") { model.setEditText(ComposerText("newer")) }
        counts("its save") { model.saveEdit(ComposerText("newer")) }
        counts("a deletion") { delete(model, "newer") }
    }

    @Test
    fun aSignOutTakesEverything() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        send(model, "one", "two")
        model.composer.value!!.draft.set(ComposerText("draft"))
        val old: ThreadComposer = model.composer.value!!
        composers.onSignOutAsked()
        now()
        assertEquals("the request ends too", 1, api.givenUp)
        assertTrue(composers.items.value.isEmpty() && composers.texts.value.isEmpty())
        assertTrue(old.written.value.unsent.isEmpty())
        base.tokens.signIns.change {
            threads.onSignOut()
            composers.onSignOut()
            base.messages.onSignOut()
            base.tokens.save(app.mobile.auth.Tokens("access 2", "refresh 2"))
        }
        releaseWrites(gate)
        settle()
        assertEquals("the second is not sent", listOf("one"), api.created.map { it.first })
        assertFalse("nobody writes with the old one", old.send(ComposerText("late")))
        val next = composers.open(base.channel, rootId)!!
        assertTrue(next !== old && next.written.value.unsent.isEmpty() && next.draft.draft.text.isEmpty())
        assertTrue("the late answer is not in the next account", base.dao.messages.value.none { it.threadReplyCount > 0 })
    }

    /** The session ended by itself: the answer of before comes in the next account. */
    @Test
    fun aLateAnswerWritesNothingInTheNextAccount() = threadWorld {
        val model = shown()
        val gate = holdWrites()
        send(model, "one", "two")
        base.tokens.signIns.change {
            threads.onSignOut()
            composers.onSignOut()
            base.messages.onSignOut()
            base.tokens.save(app.mobile.auth.Tokens("access 2", "refresh 2"))
        }
        releaseWrites(gate)
        settle()
        assertEquals(listOf("one"), api.created.map { it.first })
        assertTrue(composers.items.value.isEmpty())
    }

    // The counter.

    @Test
    fun anOwnReplyCountsOnceAndNeverBack() = threadWorld {
        base.open()
        val model = shown()
        val gate = holdWrites()
        send(model, "mine")
        assertEquals(3, counter())
        replied(5)
        releaseWrites(gate)
        assertEquals("a newer count is known", 5, counter())
        send(model, "more")
        assertEquals(6, counter())
        hear(stored(6), count = 6)
        assertEquals(6, counter())
        delete(model, "more")
        assertEquals("a deleted one counts", 6, counter())
    }

    /** Each name once, whoever wrote before. */
    @Test
    fun theAuthorOfAnOwnReplyIsItsLastReplier() = threadWorld {
        base.open()
        val model = shown()
        send(model, "one", "two")
        assertEquals(listOf("$ME", "$ADA"), row().thread()?.repliers)
    }

    @Test
    fun theFirstReplyMakesTheLine() = threadWorld {
        base.open()
        val model = shown("${idOf("message:2")}")
        assertNull(counter(2))
        send(model, "first")
        assertEquals(1, counter(2))
        assertEquals(listOf("first"), model.lines())
    }

    // Edits.

    @Test
    fun anEditShowsAtOnceAndOnce() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        val gate = holdWrites()
        edit(model, "old", "new")
        assertEquals("shown before the answer", listOf("new"), model.own())
        assertTrue(model.ui.value.editing!!.saving)
        releaseWrites(gate)
        assertNull(model.ui.value.editing)
        assertEquals(listOf("new"), model.own())
        val first = stored(4)
        api.put(first.copy(body = "elsewhere", version = 3))
        hear(stored(4))
        hear(first)
        assertEquals("the older event says nothing", listOf("elsewhere"), model.own())
        assertEquals(listOf("edit 4"), api.changed)
    }

    @Test
    fun aNewerCopyShowsOverAnEditOnItsWay() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        val gate = holdWrites()
        fail(offline())
        edit(model, "old", "new")
        assertEquals(listOf("new"), model.own())
        hear(serverReply(4, author = ME, body = "elsewhere", version = 2))
        assertEquals(listOf("elsewhere"), model.own())
        releaseWrites(gate)
        assertEquals(EditProblem.CONFLICT to "elsewhere", model.ui.value.editing?.let { it.problem to it.latest?.body })
    }

    @Test
    fun anEditWithALostAnswerIsFoundOut() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        fail(offline(), isDone = true)
        edit(model, "old", "new")
        assertEquals("the reply is as it was", listOf("old"), model.own())
        assertEquals(EditProblem.OFFLINE, model.ui.value.editing?.problem)
        assertEquals("new", model.ui.value.editing?.text)
        // The version is older than the server's own by now.
        model.saveEdit(ComposerText("new"))
        now()
        assertNull(model.ui.value.editing)
        assertEquals(listOf("new"), model.own())
    }

    @Test
    fun aChangeConfirmedWithItsThreadClosedHasNotFailed() {
        for (deletes in listOf(false, true)) threadWorld {
            api.put(serverReply(4, author = ME, body = "old"))
            val model = shown()
            val composer = composers.open(base.channel, rootId)!!
            val gate = holdWrites()
            fail(offline(), isDone = true)
            if (deletes) delete(model, "old") else edit(model, "old", "new")
            model.noteHidden(keeps = false)
            now()
            hear(stored(4))
            releaseWrites(gate)
            assertNull(composer.editing.value)
            assertNull(composer.written.value.notice)
        }
    }

    @Test
    fun aRefusedChangeHidesTheThread() {
        for (deletes in listOf(false, true)) threadWorld {
            api.put(serverReply(4, author = ME, body = "old"))
            val model = shown()
            api.failure = ::noChannel
            fail(noChannel())
            if (deletes) delete(model, "old") else edit(model, "old", "new")
            assertEquals(listOf(null, 0), listOf(model.ui.value.root, model.lines().size))
            api.failure = null
            base.messages.refreshLatest(base.channel)
            settle()
            assertEquals(listOf("old"), model.own())
            if (!deletes) assertEquals("new", model.ui.value.editing?.text)
        }
    }

    @Test
    fun aForbiddenEditKeepsItsTextAndTheThread() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        fail(forbidden())
        edit(model, "old", "new")
        assertEquals(listOf("old"), model.own())
        assertEquals(EditProblem.FORBIDDEN to "new", model.ui.value.editing?.let { it.problem to it.text })
        fail(httpError(429))
        model.saveEdit(ComposerText("new"))
        settle()
        assertEquals(EditProblem.RATE_LIMITED, model.ui.value.editing?.problem)
        assertEquals("no loop", 2, api.changed.size)
    }

    @Test
    fun anEditOfADeletedReplyBecomesANewOne() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.item("old"))
        api.put(serverReply(4, author = ME, version = 2, deleted = true))
        model.saveEdit(ComposerText("new"))
        now()
        assertEquals(EditProblem.GONE, model.ui.value.editing?.problem)
        assertEquals("the thread stays", replyBodies(1..3) + "–", model.lines())
        assertEquals("only the reply was read", listOf(0, 3), api.asked.map { it.first })
        assertFalse("not while an edit is open", model.send(ComposerText("other")))
        model.sendEditAsNew(ComposerText("new"))
        now()
        assertNull(model.ui.value.editing)
        assertEquals(replyBodies(1..3) + "–" + "new", model.lines())
    }

    @Test
    fun theDeletionOfTheReplyBeingEditedIsHeard() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.item("old"))
        model.setEditText(ComposerText("new"))
        hear(serverReply(4, author = ME, version = 2, deleted = true))
        assertEquals(EditProblem.GONE to "new", model.ui.value.editing?.let { it.problem to it.text })
    }

    /** Something before the api did not find it: the reply is there. */
    @Test
    fun aNotFoundOfALivingReplyIsNotItsEnd() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        fail(noMessage())
        edit(model, "old", "new")
        assertEquals(EditProblem.UNAVAILABLE, model.ui.value.editing?.problem)
        assertNotNull(model.ui.value.root)
        assertEquals("nor that of the thread", 0, base.messages.plaques.missingAt(rootId))
    }

    @Test
    fun aConflictShowsTheNewerTextAndSavesOverIt() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.item("old"))
        api.put(serverReply(4, author = ME, body = "elsewhere", version = 2))
        model.saveEdit(ComposerText("new"))
        now()
        val edit = model.ui.value.editing!!
        assertEquals(EditProblem.CONFLICT to "elsewhere", edit.problem to edit.latest?.body)
        assertEquals(listOf("elsewhere"), model.own())
        model.saveEdit(ComposerText("new"), edit.latest!!.version)
        now()
        assertEquals(listOf("new"), model.own())
        assertEquals(3, stored(4).version)
    }

    // Deletions.

    @Test
    fun aDeletionStaysFinal() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        val before = stored(4)
        val gate = holdWrites()
        delete(model, "old")
        assertEquals("before the answer", listOf("–"), model.own())
        releaseWrites(gate)
        hear(before.copy(version = 2, body = "late"))
        assertEquals(listOf("–"), model.own())
        assertFalse(model.ui.value.replies.last().canDelete)
        assertEquals(listOf("delete 4"), api.changed)
    }

    @Test
    fun aDeletionWithALostAnswerIsFoundOutByTheNextTry() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        fail(offline(), isDone = true)
        delete(model, "old")
        assertEquals(listOf("old"), model.own())
        assertEquals(FeedNotice.OFFLINE, model.ui.value.notice)
        model.consumeNotice()
        // Not found, since it is deleted.
        delete(model, "old")
        assertEquals(listOf("–"), model.own())
        assertNull(model.ui.value.notice)
    }

    @Test
    fun aRefusedDeletionBringsTheRowBack() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        fail(forbidden())
        delete(model, "old")
        assertEquals(listOf("old"), model.own())
        assertEquals(FeedNotice.FORBIDDEN, model.ui.value.notice)
        model.noteHidden(keeps = false)
        now()
        assertEquals("nobody reads it there", FeedNotice.FORBIDDEN, shown().ui.value.notice)
    }

    @Test
    fun aDeletionDoneWithItsThreadClosedKeepsNothing() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        val composer = model.composer.value
        val gate = holdWrites()
        delete(model, "old")
        model.noteHidden(keeps = false)
        now()
        releaseWrites(gate)
        assertTrue(shown().composer.value !== composer)
    }

    /** A composer that is let go leaves nothing with the app, and what it still does goes on to its end. */
    @Test
    fun aComposerThatIsLetGoEndsWithItsWork() = threadWorld {
        fun jobs() = base.scope.coroutineContext[kotlinx.coroutines.Job]!!.children.count()
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        val item = model.ui.value.replies.last()
        model.noteHidden(keeps = false)
        now()
        val before = jobs()
        repeat(3) { composers.close(composers.open(base.channel, rootId)!!) }
        assertEquals(before, jobs())

        api.put(serverReply(4, author = ME, body = "old", version = 2))
        val composer = composers.open(base.channel, rootId)!!
        fail(httpError(409))
        api.failures += offline()
        composer.editor.start(base.channel, item, 4)
        composer.editor.save(ComposerText("new"))
        now()
        val reads = hold()
        composer.editor.readLatest()
        now()
        composer.editor.cancel()
        composers.close(composer)
        assertEquals("the newer text is still read", before + 1, jobs())
        release(reads)
        assertEquals(before, jobs())

        composers.open(base.channel, rootId)
        composers.onSignOut()
        assertEquals(before, jobs())
    }

    /** Else the reply would be back without a word. */
    @Test
    fun aDeletionThatFailsWithItsThreadClosedSaysSo() {
        for ((error, notice) in listOf(offline() to FeedNotice.OFFLINE, forbidden() to FeedNotice.FORBIDDEN)) threadWorld {
            api.put(serverReply(4, author = ME, body = "old"))
            val model = shown()
            val gate = holdWrites()
            fail(error)
            delete(model, "old")
            model.noteHidden(keeps = false)
            now()
            releaseWrites(gate)
            val again = shown()
            assertEquals(listOf("old"), again.own())
            assertEquals(notice, again.ui.value.notice)
            again.consumeNotice()
            again.noteHidden(keeps = false)
            now()
            assertNull("read once", shown().ui.value.notice)
        }
    }

    /** The edit was given up while the newer text was read; that answer is older than the deletion. */
    @Test
    fun anOlderReadTakesNothingFromADeletion() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.item("old"))
        fail(httpError(409))
        api.failures += offline()
        model.saveEdit(ComposerText("new"))
        now()
        assertTrue(model.ui.value.editing!!.latestFailed)
        val gate = hold()
        model.readLatestText()
        now()
        model.cancelEdit()
        api.held = null
        val writes = holdWrites()
        fail(offline(), isDone = true)
        delete(model, "old")
        hear(stored(4))
        gate.complete(Unit)
        now()
        assertEquals(listOf("–"), model.own())
        releaseWrites(writes)
        assertEquals(listOf("–"), model.own())
        assertNull(model.ui.value.notice)
    }

    @Test
    fun theReplyBeingEditedIsNotDeleted() = threadWorld {
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        val row = model.item("old")
        model.startEdit(row)
        model.delete(row)
        now()
        assertTrue(api.changed.isEmpty())
        model.cancelEdit()
        val gate = holdWrites()
        model.delete(row)
        model.delete(row)
        now()
        releaseWrites(gate)
        assertEquals("pressed twice", listOf("delete 4"), api.changed)
    }
}
