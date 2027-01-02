package app.mobile

import app.mobile.chats.ChannelAsk
import app.mobile.auth.Tokens
import app.mobile.chats.ForwardKeys
import app.mobile.chats.LiveMessageKind
import app.mobile.data.local.ForwardedOriginal
import app.mobile.ui.feed.ForwardFailure
import app.mobile.ui.feed.ForwardHidden
import app.mobile.ui.feed.ForwardNotice
import app.mobile.ui.feed.ForwardViewModel
import java.io.IOException
import java.net.UnknownHostException
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The "Forward" sheet (UL-608): keys, lost answers, an ambiguous refusal, and what shows of the message meanwhile. */
@OptIn(ExperimentalCoroutinesApi::class)
class ForwardTest {
    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private class World(val test: TestScope, var process: ForwardProcess) {
        val model get() = process.model
        val sheet get() = process.sheet
        val server get() = process.server
        val source = "$CHANNEL"
        val failure get() = sheet?.failure

        fun start(item: app.mobile.ui.feed.FeedItem = feedItem()) {
            model.start(source, item)
            test.runCurrent()
        }

        fun press(target: UUID? = null, note: String? = null) {
            target?.let { model.pick("$it") }
            note?.let(model::updateNote)
            model.submit()
            test.runCurrent()
        }

        fun lose(vararg errors: Throwable = arrayOf(IOException("reset"))) {
            val left = errors.toMutableList()
            server.after = { left.removeFirstOrNull() }
        }

        fun refuse(status: Int, code: String? = null) {
            var once = true
            server.before = { if (once) httpError(status, code?.let { """{"code":"$it"}""" } ?: "{}").also { once = false } else null }
        }

        suspend fun event(seq: Long, change: (app.mobile.api.models.MessagesList200ResponseMessagesInner) -> app.mobile.api.models.MessagesList200ResponseMessagesInner) {
            process.messages.receiveLive(LiveMessageKind.UPDATED, change(serverMessage(seq)))
            test.runCurrent()
        }

        fun offered() = sheet?.targets?.rows.orEmpty().map { it.id }
        fun keys() = server.sent.map { it.key }
    }

    private fun forwardTest(isListed: Boolean = true, before: ForwardProcess.() -> Unit = {}, body: suspend World.() -> Unit) {
        val scheduler = TestCoroutineScheduler()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        runTest(scheduler) {
            val process = ForwardProcess()
            process.messagesApi.seed(3)
            process.before()
            if (isListed) process.arrive()
            runCurrent()
            val world = World(this, process)
            world.body()
            world.process.end()
        }
    }

    private val gone = OffsetDateTime.parse("2026-12-02T10:00:00Z")

    // The request.

    @Test
    fun theRequestCarriesTheTargetTheKeyAndTheNoteAsTyped() = forwardTest {
        start()
        assertEquals("m1", sheet?.preview)
        assertFalse("nothing is picked", sheet!!.canSubmit)
        press(DESIGN, " look ")
        val sent = server.sent.single()
        assertEquals(listOf(CHANNEL, idOf("message:1"), DESIGN, " look "), listOf(sent.source, sent.message, sent.target, sent.note))
        assertEquals(7, sent.key.version())
        assertNull(sheet)
        assertTrue(model.notice.value is ForwardNotice.Forwarded)
        assertTrue("its event brings it", process.messageDao.messages.value.none { it.channelId == "$DESIGN" })
        assertEquals("", process.savedText())
    }

    @Test
    fun aForwardedMessageGoesOnWithItsFirstOriginal() = forwardTest {
        start(feedItem(body = "my note", forwarded = ForwardedOriginal("${idOf("message:9")}", "$SECRET", "the first", 0)))
        assertEquals("the first", sheet?.preview)
        event(1) { it.copy(body = "another note", version = 2, forwarded = app.mobile.api.models.MessagesList200ResponseMessagesInnerForwarded("the first", SECRET, gone, idOf("message:9"))) }
        assertEquals("the first", sheet?.preview)
    }

    @Test
    fun onePressIsOneRequestAndNothingChangesMeanwhile() = forwardTest {
        val answer = CompletableDeferred<Unit>()
        server.after = { answer.await(); null }
        start()
        press(DESIGN, "note")
        assertTrue(sheet!!.sending)
        press(SECRET, "other")
        model.dismiss()
        runNow()
        assertEquals(1, server.sent.size)
        assertEquals("note" to "$DESIGN", sheet?.note to sheet?.picked?.id)
        model.search("sec")
        assertEquals("sec", sheet?.query)
        answer.complete(Unit)
        runNow()
        assertNull(sheet)
    }

    private fun World.runNow() = test.runCurrent()

    @Test
    fun aNoteThatIsTooLongIsNotSent() = forwardTest {
        start()
        press(DESIGN, "x".repeat(ForwardViewModel.NOTE_MAX + 1))
        assertTrue(sheet!!.noteTooLong)
        assertFalse(sheet!!.canSubmit)
        assertEquals(0, server.sent.size)
        press(note = "x".repeat(ForwardViewModel.NOTE_MAX))
        assertEquals(1, server.sent.size)
    }

    // Keys and doubt.

    @Test
    fun aLostAnswerSaysThatTheMessageMayHaveBeenForwardedAndTheSamePairKeepsItsKey() = forwardTest {
        for (error in listOf(IOException("reset"), httpError(500), httpError(502), httpError(408), bareError(403), bareError(404), IllegalStateException("not readable"))) {
            start()
            val before = server.sent.size
            repeat(2) {
                lose(error)
                press(DESIGN, "a")
                assertEquals("$error", ForwardFailure.UNCLEAR, failure)
            }
            press(note = " a\n")
            assertEquals("one key", 1, keys().drop(before).toSet().size)
            assertNull(sheet)
        }
        assertEquals("one copy a sheet", 7, server.copies.size)
    }

    @Test
    fun aPairInDoubtKeepsItsWarningAfterOtherPresses() = forwardTest {
        start()
        lose()
        press(DESIGN)
        // Another target: a forward of its own, which does not end the doubt.
        model.pick("$SECRET")
        assertNull(failure)
        assertTrue("a second copy is possible", sheet!!.otherMayExist)
        lose()
        press()
        assertEquals(ForwardFailure.UNCLEAR, failure)
        model.updateNote("another")
        assertNull(failure)
        model.updateNote(" ")
        assertEquals("spaces are no note", ForwardFailure.UNCLEAR, failure)
        model.pick("$DESIGN")
        assertEquals(ForwardFailure.UNCLEAR, failure)
        press()
        val keys = keys()
        assertEquals(keys[0], keys[2])
        assertNotEquals(keys[0], keys[1])
        assertEquals(2, server.copies.size)
    }

    @Test
    fun onlyAnAnswerGivenAfterTheLookForACopyEndsTheDoubt() {
        val keeps = listOf(400 to "validation.failed", 401 to null, 413 to null, 422 to null, 429 to null, 403 to "something.new", 404 to "something.new", 404 to "channel.not_found")
        val ends = listOf(403 to "message.send_forbidden", 403 to "message.forward_forbidden", 409 to "message.client_msg_id_reused")
        for ((status, code) in keeps + ends) forwardTest {
            start()
            lose()
            press(DESIGN)
            refuse(status, code)
            press()
            assertEquals("$status $code", (status to code) in keeps, failure?.name?.startsWith("UNCLEAR") == true)
        }
    }

    @Test
    fun offlineSaysSoOnlyWhileNoEarlierTryIsInDoubt() = forwardTest {
        start()
        server.before = { UnknownHostException() }
        press(DESIGN)
        assertEquals(ForwardFailure.OFFLINE, failure)
        server.before = { null }
        lose()
        press()
        server.before = { UnknownHostException() }
        press()
        assertEquals(ForwardFailure.UNCLEAR, failure)
        assertEquals(1, keys().toSet().size)
    }

    @Test
    fun theSheetGivesUpAfterThirtySeconds() = forwardTest {
        val answer = CompletableDeferred<Unit>()
        server.after = { answer.await(); null }
        start()
        press(DESIGN)
        test.advanceTimeBy(29_999)
        runNow()
        assertTrue(sheet!!.sending)
        test.advanceTimeBy(2)
        runNow()
        assertEquals(ForwardFailure.UNCLEAR, failure)
        answer.complete(Unit)
        runNow()
        assertNotNull("a late answer changes nothing", sheet)
        press()
        assertEquals(1, keys().toSet().size)
        assertNull(sheet)
    }

    @Test
    fun aForbiddenForwardKeepsTheSheetAndTheNoteAndReadsTheListsAgain() = forwardTest {
        start()
        server.archived += DESIGN
        process.channels = process.channels.map { if (it.id == DESIGN) it.copy(archivedAt = gone) else it }
        press(DESIGN, "kept")
        assertEquals(ForwardFailure.SEND_FORBIDDEN to "kept", failure to sheet?.note)
        assertFalse("$DESIGN" in offered())
        server.closedToPrivate += SECRET
        press(SECRET)
        assertEquals(ForwardFailure.FORWARD_FORBIDDEN to "m1", failure to sheet?.preview)
    }

    @Test
    fun aKeyOfAnotherMessageIsReplaced() = forwardTest {
        start()
        refuse(409, "message.client_msg_id_reused")
        press(DESIGN)
        assertEquals(ForwardFailure.FAILED, failure)
        press()
        assertEquals(2, keys().toSet().size)
        assertNull(sheet)
    }

    @Test
    fun aLimitIsKept() = forwardTest {
        start()
        server.before = { httpError(429, """{"retryAfterMs":4000}""") }
        press(DESIGN)
        assertEquals(ForwardFailure.RATE_LIMITED to false, failure to sheet?.canSubmit)
        press()
        assertEquals(1, server.sent.size)
        server.before = { null }
        test.advanceTimeBy(4_001)
        runNow()
        assertTrue(sheet!!.canSubmit)
        press()
        assertEquals(1, keys().toSet().size)
        assertNull(sheet)
    }

    // What shows of the message.

    @Test
    fun aMissingMessageShowsNothingOfItAndKeepsTheNote() = forwardTest {
        start()
        process.messagesApi.server.removeAll { it.id == idOf("message:1") }
        lose()
        press(DESIGN, "kept")
        assertEquals("the refusal was lost", ForwardFailure.UNCLEAR, failure)
        press()
        assertEquals(listOf(ForwardHidden.MESSAGE, null, "kept", null, false), sheet!!.let { listOf(it.hidden, it.preview, it.note, it.failure, it.canSubmit) })
    }

    @Test
    fun theNextProcessDoesNotShowAMissingMessageThatRoomStillHas() = forwardTest {
        process.messages.refreshLatest(source)
        start()
        refuse(404, "message.not_found")
        press(DESIGN)
        assertTrue("told for what names it elsewhere", process.messages.plaques.missingAt("${idOf("message:1")}") > 0)
        process.end()
        process = process.reborn()
        process.arrive()
        test.advanceUntilIdle()
        assertEquals(ForwardHidden.MESSAGE to null, sheet?.hidden to sheet?.preview)
    }

    @Test
    fun theSheetFollowsEditsAndDeletionsOutsideOfRoom() = forwardTest {
        start()
        event(1) { it.copy(body = "edited", version = 3) }
        assertEquals("edited", sheet?.preview)
        event(1) { it.copy(body = "older", version = 2) }
        assertEquals("edited", sheet?.preview)
        event(2) { it.copy(body = "of another", version = 9) }
        assertEquals("edited", sheet?.preview)
        lose()
        press(DESIGN)
        event(1) { it.copy(body = "", version = 4, deletedAt = gone) }
        assertEquals(ForwardHidden.MESSAGE to null, sheet?.hidden to sheet?.preview)
        assertEquals("it cannot be sent again", ForwardFailure.UNCLEAR_SOURCE_GONE to false, failure to sheet?.canSubmit)
        event(1) { it.copy(body = "back?", version = 9) }
        assertEquals("a deleted message stays deleted", ForwardHidden.MESSAGE, sheet?.hidden)
    }

    @Test
    fun theSheetFollowsTheRowInRoomToo() = forwardTest {
        process.messages.refreshLatest(source)
        start()
        process.messagesApi.server.replaceAll { if (it.id == idOf("message:1")) it.copy(body = "read again", version = 2) else it }
        process.messages.refreshLatest(source)
        runNow()
        assertEquals("read again", sheet?.preview)
    }

    /** A copy from before the deletion may carry its version. */
    @Test
    fun aDeletedRowInRoomIsNotUndoneByACopyOfTheSameVersion() = forwardTest {
        process.messages.refreshLatest(source)
        start()
        process.messageDao.messages.value = process.messageDao.messages.value.map { if (it.seq == 1L) it.copy(deleted = true, body = "", version = 2) else it }
        runNow()
        assertEquals(ForwardHidden.MESSAGE, sheet?.hidden)
        val same = process.messages.entityFromWire(serverMessage(1).copy(body = "back?", version = 2))
        process.messageDao.messages.value = process.messageDao.messages.value.map { if (it.seq == 1L) same else it }
        runNow()
        assertEquals(ForwardHidden.MESSAGE to null, sheet?.hidden to sheet?.preview)
    }

    private suspend fun World.closeAndOpen() {
        process.messages.noteRefused(source, ChannelAsk.Page)
        runNow()
        assertEquals(ForwardHidden.CHANNEL, sheet?.hidden)
        process.messages.askAccess(source)
        runNow()
    }

    @Test
    fun aChannelThatOpensAgainDuringARequestKeepsTheMessageHiddenUntilARead() {
        // The answer of the request, and the reads by the message's id that follow it.
        for ((status, reads) in listOf(500 to 1, 403 to 1, 404 to 1)) forwardTest {
            start()
            val answer = CompletableDeferred<Unit>()
            server.before = {
                answer.await()
                httpError(status, when (status) { 403 -> """{"code":"message.send_forbidden"}"""; 404 -> """{"code":"channel.not_found"}"""; else -> "{}" })
            }
            press(DESIGN)
            closeAndOpen()
            assertEquals(listOf(true, ForwardHidden.UNCONFIRMED, null), sheet!!.let { listOf(it.sending, it.hidden, it.preview) })
            assertEquals("the request is still out", 0, process.messagesApi.aroundIds.size)
            // Deleted meanwhile, which no event has told.
            process.messagesApi.server.replaceAll { if (it.id == idOf("message:1")) it.copy(body = "", version = 2, deletedAt = gone) else it }
            val hold = CompletableDeferred<Unit>()
            process.messagesApi.afterAround = { hold.await() }
            answer.complete(Unit)
            runNow()
            assertEquals("$status", ForwardHidden.UNCONFIRMED to null, sheet?.hidden to sheet?.preview)
            hold.complete(Unit)
            runNow()
            assertEquals("$status", ForwardHidden.MESSAGE, sheet?.hidden)
            assertEquals("$status", reads, process.messagesApi.aroundIds.size)
        }
    }

    @Test
    fun theNextProcessReadsAnUnconfirmedMessageBeforeItShowsWhatRoomHas() = forwardTest {
        process.messages.refreshLatest(source)
        start()
        process.messagesApi.aroundAnswer = { _, _ -> IOException() }
        closeAndOpen()
        assertEquals(ForwardHidden.UNCONFIRMED, sheet?.hidden)
        process.end()
        process.messagesApi.aroundIds.clear()
        val hold = CompletableDeferred<Unit>()
        process.messagesApi.aroundAnswer = { _, _ -> null }
        process.messagesApi.afterAround = { hold.await() }
        process = process.reborn()
        process.arrive()
        test.advanceTimeBy(1_000)
        runNow()
        assertEquals(ForwardHidden.UNCONFIRMED to null, sheet?.hidden to sheet?.preview)
        hold.complete(Unit)
        runNow()
        assertEquals("m1", sheet?.preview)
        assertEquals(1, process.messagesApi.aroundIds.size)
    }

    @Test
    fun aMessageOfAChannelThatWasClosedIsReadByTheNextProcessToo() {
        for (isParked in listOf(false, true)) forwardTest {
            process.messages.refreshLatest(source)
            start()
            if (isParked) process.currentWorkspace.set("other")
            process.messages.noteRefused(source, ChannelAsk.Page)
            runNow()
            if (isParked) {
                process.messages.askAccess(source)
                runNow()
                assertFalse(source in process.messages.closedChannels)
            }
            process.end()
            assertEquals(0, process.messagesApi.aroundIds.size)
            val hold = CompletableDeferred<Unit>()
            process.messagesApi.afterAround = { hold.await() }
            process.currentWorkspace.set("team")
            process = process.reborn()
            process.arrive()
            test.advanceTimeBy(1_000)
            runNow()
            assertEquals("parked $isParked", ForwardHidden.UNCONFIRMED to null, sheet?.hidden to sheet?.preview)
            hold.complete(Unit)
            runNow()
            assertEquals("m1" to 1, sheet?.preview to process.messagesApi.aroundIds.size)
        }
    }

    /** None of the keys may go: the oldest pair could make a second copy after a restart. */
    @Test
    fun withTooManyPairsInDoubtOnlyThoseGoOutAgain() = forwardTest {
        start()
        model.pick("$DESIGN")
        server.after = { IOException("reset") }
        repeat(ForwardKeys.MAX_DOUBTS) { press(note = "note $it") }
        assertEquals(ForwardKeys.MAX_DOUBTS, server.sent.size)
        press(note = "one more")
        assertEquals(listOf(ForwardFailure.TOO_MANY_DOUBTS, false, false), sheet!!.let { listOf(it.failure, it.canSubmit, it.otherMayExist) })
        assertEquals("not sent", ForwardKeys.MAX_DOUBTS, server.sent.size)
        assertTrue("${process.savedText().length}", process.savedText().length < 40 * 180 + 400)
        process.end()
        server.after = { null }
        process = process.reborn()
        process.arrive()
        test.advanceUntilIdle()
        press()
        assertEquals("nor by the next process", ForwardKeys.MAX_DOUBTS, server.sent.size)
        press(note = "note 0")
        assertEquals(keys().first(), keys().last())
        assertEquals(ForwardKeys.MAX_DOUBTS, server.copies.size)
        assertNull(sheet)
    }

    @Test
    fun theSheetCanBeUsedAgainAfterThirtySecondsWhateverRoomDoes() = forwardTest {
        process.messages.refreshLatest(source)
        start()
        process.messagesApi.server.replaceAll { if (it.id == idOf("message:1")) it.copy(body = "edited", version = 2) else it }
        // A write of Room is not given up with its caller.
        process.messageDao.afterUpsert = { kotlinx.coroutines.awaitCancellation() }
        refuse(404, "channel.not_found")
        press(DESIGN)
        assertTrue(sheet!!.sending)
        test.advanceTimeBy(30_001)
        runNow()
        assertFalse(sheet!!.sending)
        model.dismiss()
        assertNull(sheet)
    }

    @Test
    fun aCountThatRoomDoesNotTellHoldsNoSheet() = forwardTest {
        start()
        process.conversations.doubtCount("$SECRET")
        process.conversationDao.beforeRows = { kotlinx.coroutines.awaitCancellation() }
        val settling = test.launch { process.conversations.needsSettling("team") }
        runNow()
        refuse(404, "channel.not_found")
        press(DESIGN)
        assertEquals(false to ForwardFailure.TARGET_GONE, sheet!!.sending to failure)
        settling.cancel()
    }

    @Test
    fun aSheetIsANewerWishThanAnOpeningOnItsWay() = forwardTest {
        val wish = process.openings.ask()
        start()
        process.openings.offer(app.mobile.chats.ChannelOpening("$DESIGN", process.tokens.current.signIn, "team", wish, yields = true))
        assertNull(process.openings.waiting.value)
    }

    @Test
    fun aLimitOfOneAccountIsNotTheNextOnes() = forwardTest {
        start()
        server.before = { httpError(429, """{"retryAfterMs":60000}""") }
        press(DESIGN)
        assertFalse(sheet!!.canSubmit)
        process.signOut()
        process.tokens.save(Tokens("b", "b"))
        process.arrive()
        test.advanceTimeBy(1_000)
        runNow()
        start()
        model.pick("$DESIGN")
        assertTrue(sheet!!.canSubmit)
    }

    @Test
    fun ofTwoLimitsTheLaterOneCounts() = forwardTest {
        val (from, to) = idOf("shop:a") to idOf("shop:b")
        process.channelsApi.channels = { key -> if (key == "WEB") process.channels else listOf(channel("a").copy(id = from), channel("b").copy(id = to)) }
        process.conversations.refresh("other")
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        server.before = { one ->
            if (one.target == DESIGN) { first.await(); httpError(429, """{"retryAfterMs":20000}""") } else { second.await(); httpError(429, """{"retryAfterMs":1000}""") }
        }
        start()
        press(DESIGN)
        process.currentWorkspace.set("other")
        runNow()
        model.start("$from", feedItem(2))
        runNow()
        press(to)
        assertEquals(2, server.sent.size)
        first.complete(Unit)
        second.complete(Unit)
        runNow()
        test.advanceTimeBy(1_001)
        runNow()
        assertFalse(sheet!!.canSubmit)
        test.advanceTimeBy(19_000)
        runNow()
        assertTrue(sheet!!.canSubmit)
    }

    @Test
    fun openOfTheCopyNeitherPullsNorTellsAReaderWhoWentOn() {
        for (isGone in listOf(false, true)) forwardTest {
            start()
            press(DESIGN)
            if (isGone) {
                server.unreadable += DESIGN
                process.conversations.refresh("team")
            }
            val rows = CompletableDeferred<Unit>()
            process.conversationDao.beforeObserve = { rows.await() }
            model.openCopy()
            runNow()
            process.openings.ask()
            rows.complete(Unit)
            runNow()
            assertNull(process.openings.waiting.value)
            assertNull(model.notice.value)
        }
    }

    @Test
    fun aNoteThatCannotBeSentDoesNotPushOutWhatWasTypedElsewhere() = forwardTest {
        val fits = mutableMapOf<Int, Boolean>()
        repeat(12) { process.savedTexts.put(it, it, 4_000) { fit -> fits[it] = fit } }
        start()
        model.updateNote("x".repeat(50_000))
        assertFalse(sheet!!.keptInFull)
        assertEquals(12, fits.values.count { it })
        assertTrue(process.savedText().length < 5_000)
    }

    @Test
    fun aSheetThatWasPutAwayEndsWithTheSignIn() = forwardTest {
        val before = process.conversationDao.rows.subscriptionCount.value
        start()
        model.updateNote("note")
        assertTrue(process.conversationDao.rows.subscriptionCount.value > before)
        process.currentWorkspace.set("other")
        runNow()
        process.signOut()
        runNow()
        assertEquals("nothing follows it any more", before, process.conversationDao.rows.subscriptionCount.value)
        assertEquals("", process.savedText())
    }

    @Test
    fun theNextProcessWipesTheNoteOfAnotherAccount() = forwardTest {
        start()
        model.updateNote("note")
        process.end()
        assertTrue("note" in process.savedText())
        process.tokens.save(null)
        process.tokens.save(Tokens("b", "b"))
        process = process.reborn()
        assertEquals("", process.savedText())
    }

    @Test
    fun aChannelNotFoundThatIsTheTargetKeepsTheMessageAndOffersItAgainWithTheOldKey() = forwardTest {
        start()
        lose()
        press(DESIGN, "note")
        server.unreadable += DESIGN
        val hold = CompletableDeferred<Unit>()
        process.messagesApi.afterAround = { hold.await() }
        press()
        assertEquals("hidden until the source is read", ForwardHidden.UNCONFIRMED to null, sheet?.hidden to sheet?.preview)
        assertTrue(sheet!!.sending)
        // A list that was asked for before the refusal still has the target.
        val stale = CompletableDeferred<Unit>()
        val now = process.channelsApi.channels
        process.channelsApi.channels = { key -> process.channels.takeIf { key == "WEB" }.orEmpty().also { stale.await() } }
        val older = test.launch { process.conversations.refresh("team") }
        runNow()
        process.channelsApi.channels = { throw IOException() }
        hold.complete(Unit)
        runNow()
        assertEquals("m1", sheet?.preview)
        assertEquals(ForwardFailure.UNCLEAR_TARGET_GONE, failure)
        assertFalse("$DESIGN" in offered())
        stale.complete(Unit)
        older.join()
        runNow()
        assertFalse("asked for before", "$DESIGN" in offered())
        assertFalse("the source is not closed for it", source in process.messages.closedChannels)
        // Back in the channel.
        server.unreadable.clear()
        process.channelsApi.channels = now
        assertTrue("it closed for its refusal", "$DESIGN" in process.messages.closedChannels)
        process.messages.refreshLatest("$DESIGN")
        process.conversations.refresh("team")
        runNow()
        assertTrue("$DESIGN" in offered())
        assertEquals(ForwardFailure.UNCLEAR, failure)
        press()
        assertEquals(1, keys().toSet().size)
        assertEquals(1, server.copies.size)
        assertNull(sheet)
    }

    @Test
    fun aRefusedTargetWithoutAnEarlierTryIsNamedSo() = forwardTest {
        start()
        server.unreadable += DESIGN
        press(DESIGN)
        assertEquals(ForwardFailure.TARGET_GONE, failure)
        assertEquals("the lists were read again", null, sheet?.picked)
        model.pick("$ADA_CHAT")
        assertNull(failure)
    }

    @Test
    fun aChannelNotFoundThatIsTheSourceClosesItAndItsTextStaysHiddenUntilALaterRead() = forwardTest {
        start()
        model.updateNote("kept")
        server.unreadable += CHANNEL
        press(DESIGN)
        assertTrue(source in process.messages.closedChannels)
        assertEquals(listOf(ForwardHidden.CHANNEL, null, "kept", null), sheet!!.let { listOf(it.hidden, it.preview, it.note, it.failure) })
        assertEquals(emptyList<String>(), offered())
        assertFalse(sheet!!.canSubmit)
    }

    @Test
    fun tryAgainOfAClosedChannelIsTheSharedQuestionAndTheMessageIsReadOnceItIsOpen() = forwardTest {
        start()
        val asked = mutableListOf<String>()
        val hearing = test.launch { process.messages.closedChannels.presses.collect { asked += it } }
        process.messages.noteRefused(source, ChannelAsk.Page)
        runNow()
        assertEquals(ForwardHidden.CHANNEL to true, sheet?.hidden to sheet?.canCheck)
        model.check()
        runNow()
        assertEquals(listOf(source), asked)
        assertEquals("no question of its own", 0, process.messagesApi.aroundIds.size)
        // It was deleted while the channel was closed.
        process.messagesApi.server.replaceAll { if (it.id == idOf("message:1")) it.copy(body = "", version = 2, deletedAt = gone) else it }
        val hold = CompletableDeferred<Unit>()
        process.messagesApi.afterAround = { hold.await() }
        process.messages.askAccess(source)
        runNow()
        assertEquals(ForwardHidden.UNCONFIRMED to null, sheet?.hidden to sheet?.preview)
        hold.complete(Unit)
        runNow()
        assertEquals(ForwardHidden.MESSAGE, sheet?.hidden)
        assertEquals(1, process.messagesApi.aroundIds.size)
        hearing.cancel()
    }

    @Test
    fun aSourceThatCannotBeAskedStaysHiddenUntilTryAgain() = forwardTest {
        start()
        server.unreadable += DESIGN
        process.messagesApi.aroundAnswer = { _, _ -> IOException() }
        press(DESIGN)
        assertEquals(listOf(ForwardHidden.UNCONFIRMED, ForwardFailure.FAILED, null), sheet!!.let { listOf(it.hidden, it.failure, it.preview) })
        // A copy the server returns for a key it knows proves nothing, and an edit neither.
        event(1) { it.copy(body = "edited", version = 2) }
        assertEquals(ForwardHidden.UNCONFIRMED, sheet?.hidden)
        val hold = CompletableDeferred<Unit>()
        process.messagesApi.aroundAnswer = { _, _ -> null }
        process.messagesApi.afterAround = { hold.await() }
        model.check()
        model.check()
        assertTrue(sheet!!.checking)
        hold.complete(Unit)
        runNow()
        assertEquals(null to "edited", sheet?.hidden to sheet?.preview)
        assertEquals(2, process.messagesApi.aroundIds.size)
    }

    @Test
    fun aRefusalOfTheRightsProvesThatTheSourceCanBeRead() = forwardTest {
        start()
        server.unreadable += DESIGN
        process.messagesApi.aroundAnswer = { _, _ -> IOException() }
        press(DESIGN)
        server.archived += SECRET
        press(SECRET)
        assertEquals(null to ForwardFailure.SEND_FORBIDDEN, sheet?.hidden to failure)
    }

    @Test
    fun aReadAskedForBeforeTheDoubtDoesNotEndIt() = forwardTest {
        start()
        process.messagesApi.aroundAnswer = { _, _ -> IOException() }
        refuse(404, "channel.not_found")
        press(DESIGN)
        assertEquals(ForwardHidden.UNCONFIRMED, sheet?.hidden)
        val older = CompletableDeferred<Unit>()
        process.messagesApi.aroundAnswer = { _, _ -> null }
        process.messagesApi.afterAround = { older.await() }
        model.check()
        runNow()
        process.messagesApi.aroundAnswer = { _, _ -> IOException() }
        process.messagesApi.afterAround = {}
        refuse(404, "channel.not_found")
        press(DESIGN)
        older.complete(Unit)
        runNow()
        assertEquals(ForwardHidden.UNCONFIRMED to null, sheet?.hidden to sheet?.preview)
    }

    @Test
    fun theReadOfTheSourceHasNoTimeOfItsOwn() = forwardTest {
        start()
        server.before = { kotlinx.coroutines.delay(20_000); ForwardServer.noChannel() }
        process.messagesApi.afterAround = { kotlinx.coroutines.awaitCancellation() }
        press(DESIGN)
        test.advanceTimeBy(20_001)
        runNow()
        assertTrue(sheet!!.sending)
        test.advanceTimeBy(10_000)
        runNow()
        assertEquals(listOf(false, ForwardHidden.UNCONFIRMED, ForwardFailure.FAILED), sheet!!.let { listOf(it.sending, it.hidden, it.failure) })
        assertTrue("whose it was is not known", "$DESIGN" in offered())
    }

    @Test
    fun aDoubtfulTargetThatTakesNothingMoreIsNamedSo() = forwardTest {
        start()
        lose()
        press(DESIGN)
        process.channels = process.channels.map { if (it.id == DESIGN) it.copy(archivedAt = gone) else it }
        process.conversations.refresh("team")
        runNow()
        assertEquals(ForwardFailure.UNCLEAR_TARGET_ARCHIVED to false, failure to sheet?.canSubmit)
        lose()
        press(ADA_CHAT)
        process.people = listOf(directMessage("Ada", active = false))
        process.conversations.refresh("team")
        runNow()
        assertEquals(ForwardFailure.UNCLEAR_TARGET_CLOSED, failure)
        process.people = emptyList()
        process.conversations.refresh("team")
        runNow()
        assertEquals(ForwardFailure.UNCLEAR_TARGET_GONE, failure)
        process.messages.noteRefused(source, ChannelAsk.Page)
        runNow()
        assertEquals(ForwardFailure.UNCLEAR_SOURCE_GONE, failure)
    }

    @Test
    fun aTargetWhoseFeedIsClosedIsNotOffered() = forwardTest {
        start()
        assertTrue("$DESIGN" in offered())
        process.messages.noteRefused("$DESIGN", ChannelAsk.Page)
        runNow()
        assertFalse("$DESIGN" in offered())
        assertEquals("m1", sheet?.preview)
    }

    // The sheet and its place.

    @Test
    fun noSheetForAMessageThatCannotBeForwarded() = forwardTest {
        for (item in listOf(feedItem(deleted = true), feedItem(isSettled = false), feedItem().copy(id = null), feedItem().copy(seq = null))) {
            start(item)
            assertNull(sheet)
        }
        start(feedItem().copy(archived = true))
        assertNotNull("an archived channel is no obstacle", sheet)
        start(feedItem(2))
        assertEquals("one at a time", "m1", sheet?.preview)
    }

    @Test
    fun theSheetWaitsHalfASecondForTheListsAndNotForAReaderWhoWentOn() = forwardTest(isListed = false) {
        process.workspaces.refresh()
        val lists = CompletableDeferred<Unit>()
        process.channelsApi.channels = { lists.await(); throw IOException() }
        process.workspaceApi.projects = { lists.await(); throw IOException() }
        val reading = test.launch { runCatching { process.conversations.refresh("team") } }
        start()
        assertNull(sheet)
        model.leave()
        test.advanceTimeBy(501)
        assertNull("the reader went on", sheet)
        start()
        test.advanceTimeBy(501)
        assertNull("loading", sheet!!.targets)
        assertFalse(sheet!!.listsFailed)
        lists.complete(Unit)
        reading.join()
        runNow()
        assertTrue(sheet!!.listsFailed)
        process.channelsApi.channels = { process.channels }
        process.workspaceApi.projects = { process.projectRows }
        model.refreshLists()
        runNow()
        assertEquals(false to true, sheet!!.listsFailed to ("$DESIGN" in offered()))
    }

    /** The places go and come, the note and the choice stay (UL-1122). */
    @Test
    fun aConnectThatCannotReadTheListsHidesThePlacesAndKeepsWhatWasTyped() = forwardTest {
        for (part in listOf("chats", "projects")) {
            start()
            model.pick("$DESIGN")
            model.updateNote("look at this")
            runNow()
            assertTrue(sheet!!.canSubmit)
            process.conversations.connected(test.backgroundScope, "team")
            if (part == "chats") process.channelsApi.directMessages = { throw IOException() } else process.workspaceApi.projects = { throw IOException() }
            runCatching { process.conversations.refresh("team") }
            runNow()
            assertEquals(part, listOf(null, null, true, "look at this", false), sheet!!.run { listOf(targets, picked, listsFailed, note, canSubmit) })
            process.channelsApi.directMessages = { process.people }
            process.workspaceApi.projects = { process.projectRows }
            model.refreshLists()
            runNow()
            assertEquals(part, listOf("$DESIGN", false, "look at this", true), sheet!!.run { listOf(picked?.id, listsFailed, note, canSubmit) })
            model.dismiss()
            runNow()
        }
    }

    @Test
    fun noSheetOpensForAnotherAccount() = forwardTest(isListed = false) {
        process.workspaces.refresh()
        start()
        process.signOut()
        process.tokens.save(Tokens("b", "b"))
        test.advanceUntilIdle()
        assertNull(sheet)
        assertEquals("", process.savedText())
    }

    @Test
    fun anotherWorkspacePutsTheSheetAwayAndItComesBackAsItWas() = forwardTest {
        start()
        lose()
        press(DESIGN, "note")
        val answer = CompletableDeferred<Unit>()
        server.after = { answer.await(); IOException() }
        press()
        process.currentWorkspace.set("other")
        runNow()
        assertNull(sheet)
        assertNull(model.notice.value)
        answer.complete(Unit)
        runNow()
        assertNull(sheet)
        process.currentWorkspace.set("team")
        runNow()
        assertEquals(listOf("note", "$DESIGN", ForwardFailure.UNCLEAR, false), sheet!!.let { listOf(it.note, it.picked?.id, it.failure, it.sending) })
        // One that worked meanwhile says nothing: the reader is elsewhere.
        val done = CompletableDeferred<Unit>()
        server.after = { done.await(); null }
        press()
        process.currentWorkspace.set("other")
        runNow()
        done.complete(Unit)
        runNow()
        assertNull("told elsewhere", model.notice.value)
        process.currentWorkspace.set("team")
        runNow()
        assertNull(sheet)
        assertNull(model.notice.value)
        assertEquals(1, server.copies.size)
    }

    @Test
    fun aLateAnswerAfterASignOutChangesNothing() = forwardTest {
        val answer = CompletableDeferred<Unit>()
        server.after = { answer.await(); null }
        start()
        press(DESIGN, "secret note")
        process.signOut()
        process.tokens.save(Tokens("b", "b"))
        runNow()
        assertNull(sheet)
        assertEquals("", process.savedText())
        answer.complete(Unit)
        test.advanceUntilIdle()
        assertNull(sheet)
        assertNull(model.notice.value)
        assertEquals("", process.savedText())
    }

    @Test
    fun theNoteTheTargetAndTheKeyOutliveTheProcess() = forwardTest {
        process.messages.refreshLatest(source)
        start()
        val answer = CompletableDeferred<Unit>()
        server.after = { answer.await(); null }
        press(DESIGN, "note")
        process.end()
        assertFalse("nothing of the message is saved", "m1" in process.savedText())
        server.after = { null }
        process = process.reborn()
        process.arrive()
        test.advanceUntilIdle()
        assertEquals(listOf("note", "$DESIGN", ForwardFailure.UNCLEAR, "m1"), sheet!!.let { listOf(it.note, it.picked?.id, it.failure, it.preview) })
        assertEquals("Room has the message", 0, process.messagesApi.aroundIds.size)
        press()
        assertEquals(1, keys().toSet().size)
        assertEquals(1, server.copies.size)
    }

    @Test
    fun aMessageThatRoomDoesNotHaveIsReadOnceByTheNextProcess() = forwardTest {
        start()
        model.updateNote("note")
        process.end()
        process.messagesApi.aroundAnswer = { _, _ -> IOException() }
        process = process.reborn()
        process.arrive()
        test.advanceUntilIdle()
        assertEquals(listOf(ForwardHidden.UNCONFIRMED, "note", true), sheet!!.let { listOf(it.hidden, it.note, it.canCheck) })
        assertEquals(1, process.messagesApi.aroundIds.size)
        process.messagesApi.aroundAnswer = { _, _ -> null }
        model.check()
        runNow()
        assertEquals("m1", sheet?.preview)
    }

    @Test
    fun aNoteThatDoesNotFitIsSavedByItsBeginning() = forwardTest {
        start()
        model.updateNote("x".repeat(SAVED_ROOM + 1))
        assertFalse(sheet!!.keptInFull)
        assertEquals(SAVED_ROOM + 1, sheet!!.note.length)
        process.end()
        process = process.reborn()
        process.arrive()
        test.advanceUntilIdle()
        assertEquals(ForwardViewModel.NOTE_MAX to true, sheet!!.note.length to sheet!!.cut)
        model.updateNote("short")
        assertEquals(true to false, sheet!!.keptInFull to sheet!!.cut)
    }

    @Test
    fun aDismissedSheetLeavesNothing() = forwardTest {
        start()
        model.updateNote("note")
        assertTrue("note" in process.savedText())
        model.dismiss()
        assertNull(sheet)
        assertEquals("", process.savedText())
        start()
        assertEquals("", sheet?.note)
    }

    // After it.

    private fun World.taken() = process.openings.waiting.value?.also { process.openings.take(it, process.tokens.current.signIn, "team") }

    @Test
    fun openGoesToTheCopyOrSaysThatItsChannelIsGone() = forwardTest {
        start()
        press(DESIGN)
        val seq = server.copies.values.single().seq.toLong()
        model.openCopy()
        runNow()
        assertEquals("$DESIGN" to seq, taken()?.let { it.channelId to it.seq })
        assertNull(model.notice.value)

        for (lose in listOf<suspend () -> Unit>(
            { process.messages.noteRefused("$SECRET", ChannelAsk.Page) },
            { server.unreadable += SECRET; process.conversations.refresh("team") },
        )) {
            server.unreadable.clear()
            process.messages.askAccess("$SECRET")
            process.conversations.refresh("team")
            start()
            press(SECRET)
            lose()
            model.openCopy()
            runNow()
            assertNull(taken())
            assertTrue(model.notice.value is ForwardNotice.CopyGone)
        }
        process.currentWorkspace.set("other")
        runNow()
        assertNull("of the other workspace", model.notice.value)
    }

    private val original = ForwardedOriginal("${idOf("message:2")}", "$CHANNEL", "m2", 0)

    @Test
    fun theOriginalOpensAtItsMessage() = forwardTest {
        model.openOriginal(original)
        runNow()
        assertEquals("$CHANNEL" to 2L, taken()?.let { it.channelId to it.seq })
        assertNull(model.notice.value)
    }

    @Test
    fun aDeletedOriginalIsGone() = forwardTest {
        process.messagesApi.server.replaceAll { if (it.id == idOf("message:2")) it.copy(body = "", version = 2, deletedAt = gone) else it }
        model.openOriginal(original)
        runNow()
        assertNull(taken())
        assertTrue(model.notice.value is ForwardNotice.OriginalGone)
    }

    @Test
    fun anOriginalThatCannotBeReadOpensNothingAndSaysSo() = forwardTest {
        val cases = listOf<Pair<Throwable, Class<out ForwardNotice>>>(
            httpError(404, """{"code":"message.not_found"}""") to ForwardNotice.OriginalGone::class.java,
            ForwardServer.noChannel() to ForwardNotice.OriginalGone::class.java,
            httpError(403, """{"code":"channel.forbidden"}""") to ForwardNotice.OriginalGone::class.java,
            IOException() to ForwardNotice.OriginalFailed::class.java,
            httpError(500) to ForwardNotice.OriginalFailed::class.java,
        )
        // Of a channel that no list has: its refusal is no news.
        val foreign = original.copy(channelId = "${idOf("foreign")}")
        for ((error, notice) in cases) {
            process.messagesApi.aroundAnswer = { _, _ -> error }
            model.openOriginal(foreign)
            runNow()
            assertNull(taken())
            assertEquals("$error", notice, model.notice.value?.javaClass)
        }
        assertEquals(emptySet<String>(), process.messages.closedChannels.ids.value)
        // One that is listed is closed by it, as by any read.
        process.messagesApi.aroundAnswer = { _, _ -> ForwardServer.noChannel() }
        model.openOriginal(original)
        runNow()
        assertTrue("$CHANNEL" in process.messages.closedChannels)
    }

    @Test
    fun theLastTapWinsAndALateAnswerDoesNotPullTheReader() = forwardTest {
        val first = CompletableDeferred<Unit>()
        process.messagesApi.afterAround = { first.await() }
        model.openOriginal(original)
        runNow()
        process.messagesApi.afterAround = {}
        model.openOriginal(original.copy(messageId = "${idOf("message:3")}"))
        runNow()
        first.complete(Unit)
        runNow()
        assertEquals(3L, taken()?.seq)

        for (goes in listOf<suspend () -> Unit>({ process.openings.ask() }, { process.currentWorkspace.set("other") }, { process.signOut() })) for (error in listOf(null, IOException())) {
            process.currentWorkspace.set("team")
            if (process.tokens.signIns.current == null) return@forwardTest
            runNow()
            val late = CompletableDeferred<Unit>()
            process.messagesApi.aroundAnswer = { _, _ -> error }
            process.messagesApi.afterAround = { late.await() }
            model.openOriginal(original)
            runNow()
            goes()
            runNow()
            late.complete(Unit)
            runNow()
            assertNull(process.openings.waiting.value)
            assertNull(model.notice.value)
        }
    }

    @Test
    fun anOriginalWithoutAnAnswerIsGivenUp() = forwardTest {
        process.messagesApi.afterAround = { kotlinx.coroutines.awaitCancellation() }
        model.openOriginal(original)
        test.advanceTimeBy(30_001)
        runNow()
        assertTrue(model.notice.value is ForwardNotice.OriginalFailed)
    }

    private companion object {
        const val SAVED_ROOM = app.mobile.ui.feed.SavedTexts.MAX_LENGTH
    }
}
