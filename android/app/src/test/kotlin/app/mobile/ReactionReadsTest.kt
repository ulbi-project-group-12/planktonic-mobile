package app.mobile

import app.mobile.chats.ChannelAsk
import app.mobile.api.models.MessagesList200ResponseMessagesInnerForwarded
import app.mobile.api.models.MessagesList200ResponseMessagesInnerThread
import app.mobile.chats.HistoryWindow
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.ReactionChange
import app.mobile.chats.ReactionCount
import app.mobile.chats.ReactionDoubt
import app.mobile.chats.ReactionLedger
import app.mobile.chats.ReactionToggle
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.Reaction
import app.mobile.data.local.encodeReactions
import app.mobile.data.local.reactions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID

/** Every way to read history against the changes around it (UL-602). */
@OptIn(ExperimentalCoroutinesApi::class)
class ReactionReadsTest {
    /** One way to read, and a message that its page has. Seven to nine are stored, ten was missed. */
    private class Way(val name: String, val seq: Long, val read: suspend ReactionWorld.() -> Unit)

    private val ways = listOf(
        Way("newest", 8) { messages.refreshLatest(channel) },
        Way("catch-up", 10) { messages.catchUp(channel) },
        Way("older", 5) { messages.loadOlder(channel) },
        Way("window around", 8) { messages.readWindowAround(channel, 8, 3) },
        Way("window before", 8) { messages.readWindowBefore(channel, 9, 3) },
        Way("window after", 8) { messages.readWindowAfter(channel, 7, 3) },
        Way("one again", 8) { messages.readAgain(channel, ReactionDoubt("${idOf("message:8")}", 8)) },
    )

    private fun onEachWay(test: suspend ReactionWorld.(Way) -> Unit) = ways.forEach { way ->
        reactionWorld(count = 9, before = { for (seq in 1L..10) { react(BOB, "👍", seq); react(ME, "🎉", seq) } }) {
            // Written with its reactions while the phone was away.
            api.server += serverMessage(10)
            server.react(BOB, "👍", 10)
            try {
                test(way)
            } catch (error: AssertionError) {
                throw AssertionError("${way.name}: ${error.message}", error)
            }
        }
    }

    /** What the page, once stored or shown, leaves of the message. */
    private fun ReactionWorld.assertShown(way: Way, expected: String) {
        testAdvance(1)
        if (feed.items.value!!.none { it.seq == way.seq }) return assertTrue("not in the feed", way.seq == 10L || way.seq == 5L)
        assertEquals(expected, chips(way.seq))
        assertEquals(expected, stored(way.seq))
    }

    @Test
    fun aPageAskedForBeforeAnEventDoesNotBringOldCountsBack() {
        onEachWay { way ->
            val page = holdPages()
            val reading = begin { way.read(this) }
            hear(server.react(BOB, "🔥", way.seq))
            page.complete(Unit)
            reading.await()
            assertShown(way, "👍1 🎉1* 🔥1")
        }
        onEachWay { way ->
            val page = holdPages()
            val reading = begin { way.read(this) }
            hear(server.react(ME, "🎉", way.seq, on = false), server.react(ME, "👍", way.seq))
            page.complete(Unit)
            reading.await()
            assertShown(way, "👍2*")
        }
    }

    @Test
    fun aPageAskedForBeforeATapDoesNotTakeItBack() = onEachWay { way ->
        if (feed.items.value!!.none { it.seq == way.seq }) return@onEachWay
        val page = holdPages()
        val reading = begin { way.read(this) }
        tap("👍", way.seq)
        tap("🎉", way.seq)
        page.complete(Unit)
        reading.await()
        assertShown(way, "👍2*")
    }

    /** It is of after the tap, whose answer has not come. */
    @Test
    fun aPageDuringATapCountsTheReaderOnce() = onEachWay { way ->
        if (feed.items.value!!.none { it.seq == way.seq }) return@onEachWay
        val answer = holdPages()
        server.held = answer
        tap("👍", way.seq)
        api.afterList = null
        way.read(this)
        testAdvance(1)
        assertEquals("👍2* 🎉1*", chips(way.seq))
        answer.complete(Unit)
        assertShown(way, "👍2* 🎉1*")
    }

    /** Missed, so only the page tells of it. */
    @Test
    fun aPageAskedForAfterAnEventIsTaken() = onEachWay { way ->
        hear(server.react(BOB, "🔥", way.seq))
        server.react(BOB, "🔥", way.seq, on = false)
        way.read(this)
        assertShown(way, "👍1 🎉1*")
    }

    @Test
    fun aRefusedPageHidesTheChips() = onEachWay { way ->
        api.listFailure = { httpError(403) }
        runCatching { way.read(this) }
        testAdvance(1)
        assertEquals(listOf("", ""), listOf(chips(8), stored(8)))
        api.listFailure = null
        messages.readAgain(channel, ReactionDoubt("${idOf("message:8")}", 8))
        testAdvance(1)
        assertEquals("👍1 🎉1*", chips(8))
    }

    @Test
    fun anOldRefusedPageHidesTheChipsUntilTheNextOne() = onEachWay { way ->
        val page = holdPages()
        api.afterList = null
        api.beforeList = { _, _, _ -> page.await(); throw httpError(403) }
        val reading = begin { runCatching { way.read(this) } }
        api.beforeList = null
        messages.refreshLatest(channel)
        page.complete(Unit)
        reading.await()
        testAdvance(1)
        assertEquals("", chips(9))
        messages.refreshLatest(channel)
        testAdvance(1)
        assertEquals("👍1 🎉1*", chips(9))
    }

    // MessageRepository: what a stored row keeps.

    /** What every history copy may have beside the text. */
    private fun ReactionWorld.withThread(seq: Int) {
        val thread = MessagesList200ResponseMessagesInnerThread(replyCount = 3, recentReplierIds = emptyList(), lastReplyAt = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z"))
        api.server[seq - 1] = api.server[seq - 1].copy(thread = thread)
    }

    private fun ReactionWorld.row(seq: Long) = dao.messages.value.first { it.seq == seq }

    @Test
    fun anEditEventKeepsTheChipsAndTheThreadLine() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        withThread(3)
        messages.refreshLatest(channel)
        hearEdit(3)
        assertEquals(listOf("new", "👍1", 3), listOf(row(3).body, stored(3), row(3).threadReplyCount))
        assertNotNull(row(3).threadJson)
        assertEquals("👍1", chips(3))
    }

    @Test
    fun aDeleteEventDropsTheChipsAndKeepsTheThreadLine() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        withThread(3)
        messages.refreshLatest(channel)
        hearEdit(3, deleted = true)
        assertEquals(listOf(true, "", 3), listOf(row(3).deleted, stored(3), row(3).threadReplyCount))
        assertNotNull(row(3).threadJson)
    }

    @Test
    fun aHistoryReadWithoutReactionsClearsThem() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        messages.refreshLatest(channel)
        server.react(BOB, "👍", 3, on = false)
        messages.refreshLatest(channel)
        testAdvance(1)
        assertEquals(listOf("", ""), listOf(chips(3), stored(3)))
    }

    /** The page is older than the edit, but its reactions and thread are the last that anybody told. */
    @Test
    fun aPageWithAnOlderTextStillBringsWhatOnlyAPageHas() = reactionWorld {
        server.react(BOB, "👍", 3)
        withThread(3)
        val page = holdPages()
        val reading = begin { messages.refreshLatest(channel) }
        hearEdit(3)
        page.complete(Unit)
        reading.await()
        assertEquals(listOf("new", "👍1", 3), listOf(row(3).body, stored(3), row(3).threadReplyCount))
    }

    /** The answer of an own edit has none of them. */
    @Test
    fun anOwnEditKeepsTheChipsAndTheThreadLine() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        api.server[2] = api.server[2].copy(authorId = ME)
        messages.removeChannels(listOf(channel))
        withThread(3)
        messages.refreshLatest(channel)
        messages.edit("$ME", row(3).clientMsgId, "changed")
        testAdvance(1)
        assertEquals(listOf("changed", "👍1", 3), listOf(row(3).body, stored(3), row(3).threadReplyCount))
        assertEquals("👍1", chips(3))
    }

    @Test
    fun aMessageThatComesNowStartsWithNone() = reactionWorld {
        api.server += serverMessage(4)
        messages.receiveLive(LiveMessageKind.NEW, api.server.last())
        messages.send(channel, "mine")
        messages.drain(channel)
        assertEquals(listOf("[]", "[]"), listOf(row(4).reactionsJson, row(5).reactionsJson))
        hear(server.react(BOB, "👍", 4), server.react(BOB, "🎉", 5))
        assertEquals(listOf("👍1", "🎉1"), listOf(chips(4), chips(5)))
    }

    /** All of it while the first page is on its way: the message is not in it, and counts as checked. */
    @Test
    fun aMessageThatComesAndIsEditedDuringAReadStartsWithNone() = reactionWorld {
        messages.removeChannels(listOf(channel))
        val page = holdPages()
        val reading = begin { messages.refreshLatest(channel) }
        api.server += serverMessage(4)
        messages.receiveLive(LiveMessageKind.NEW, api.server.last())
        hearEdit(4)
        page.complete(Unit)
        reading.await()
        // The channel was closed when it came: it is read once more.
        testAdvance(1)
        assertEquals(listOf("new", "[]"), listOf(row(4).body, row(4).reactionsJson))
        hear(server.react(BOB, "👍", 4))
        assertEquals("👍1", chips(4))
    }

    /** The message itself was lost, so nobody has told of its reactions: it is read, though an event brought it. */
    @Test
    fun aMessageKnownFromItsEditAloneIsRead() {
        for (duringARead in listOf(false, true)) reactionWorld {
            api.server += serverMessage(4)
            server.react(ME, "👍", 4)
            feed.noteVisibleSeqs(setOf(1L, 2L, 3L, 4L))
            val page = if (duringARead) CompletableDeferred<Unit>() else null
            val sent = api.server.removeAt(3)
            if (page != null) api.afterList = { page.await() }
            val reading = begin { if (page != null) messages.refreshLatest(channel) }
            api.server += sent
            api.afterList = null
            hearEdit(4)
            server.react(BOB, "👍", 4)
            page?.complete(Unit)
            reading.await()
            settle()
            assertEquals("during a read: $duringARead", listOf("new", "👍2*"), listOf(item(4).body, chips(4)))
        }
    }

    /** The same during the first read, whose page ends before it. */
    @Test
    fun aMessageKnownFromItsEditAloneIsReadAfterTheFirstPage() = reactionWorld {
        messages.removeChannels(listOf(channel))
        val page = holdPages()
        val reading = begin { messages.refreshLatest(channel) }
        api.afterList = null
        api.server += serverMessage(4)
        server.react(ME, "👍", 4)
        hearEdit(4)
        page.complete(Unit)
        reading.await()
        // The feed, which has nothing of it any more, reads it once more itself.
        feed.noteVisibleSeqs(setOf(1L, 2L, 3L, 4L))
        settle()
        assertEquals("👍1*", chips(4))
    }

    /** An event on a message whose reactions are not known does not make them known. */
    @Test
    fun anEditOfAMessageSentAgainDoesNotCountAsAReadOfIt() = reactionWorld {
        api.lostResponse = true
        messages.send(channel, "mine")
        messages.drain(channel)
        server.react(ME, "👍", 4)
        messages.drain(channel)
        hearEdit(4)
        feed.noteVisibleSeqs(setOf(4L))
        settle()
        assertEquals("👍1*", chips(4))
    }

    // A page that does not reach the stored run, and a message that is stored beyond the gap.

    private suspend fun ReactionWorld.ownBeyondAGap() {
        api.server += (4L..9L).map { serverMessage(it) }
        messages.send(channel, "mine")
        messages.drain(channel)
        withThread(10)
    }

    @Test
    fun aPageThatReplacesTheRunBringsTheExtrasOfANewerCopy() = reactionWorld {
        ownBeyondAGap()
        server.react(BOB, "👍", 10)
        val page = holdPages()
        val reading = begin { messages.refreshLatest(channel) }
        messages.edit("$ME", row(10).clientMsgId, "changed")
        page.complete(Unit)
        reading.await()
        assertTrue("the run was replaced", dao.messages.value.none { it.seq == 1L })
        assertEquals(listOf("changed", "👍1", 3), listOf(row(10).body, stored(10), row(10).threadReplyCount))
    }

    @Test
    fun aPageThatReplacesTheRunDoesNotStoreOldChips() = reactionWorld {
        ownBeyondAGap()
        val page = holdPages()
        val reading = begin { messages.refreshLatest(channel) }
        tap("👍", 10)
        assertEquals("👍1*", stored(10))
        page.complete(Unit)
        reading.await()
        assertTrue("the run was replaced", dao.messages.value.none { it.seq == 1L })
        assertEquals("👍1*", stored(10))
    }

    /** It came after the page, and something else has read it since. */
    @Test
    fun aLiveMessageAfterAPageKeepsWhatAReadBrought() = reactionWorld {
        val page = holdPages()
        val reading = begin { messages.refreshLatest(channel) }
        api.server += serverMessage(4)
        messages.receiveLive(LiveMessageKind.NEW, api.server.last())
        withThread(4)
        api.afterList = null
        messages.readAgain(channel, ReactionDoubt("${idOf("message:4")}", 4))
        assertEquals(3, row(4).threadReplyCount)
        page.complete(Unit)
        reading.await()
        assertEquals(3, row(4).threadReplyCount)
    }

    /** The first request was stored, and the reader reacted on another device before the second. */
    @Test
    fun aMessageSentAgainShowsNoChipsUntilItIsRead() = reactionWorld {
        api.lostResponse = true
        messages.send(channel, "mine")
        messages.drain(channel)
        server.react(ME, "👍", 4)
        messages.drain(channel)
        assertNull(row(4).reactionsJson)
        hear(server.react(BOB, "👍", 4))
        assertEquals("", chips(4))
        feed.noteVisibleSeqs(setOf(4L))
        settle()
        assertEquals("👍2*", chips(4))
    }

    /** The edit was no event of the server, so only the stored row is newer than the page. */
    @Test
    fun aPageOfBeforeAnOwnEditStillBringsWhatOnlyAPageHas() = reactionWorld {
        messages.send(channel, "mine")
        messages.drain(channel)
        server.react(BOB, "👍", 4)
        withThread(4)
        val page = holdPages()
        val reading = begin { messages.refreshLatest(channel) }
        messages.edit("$ME", row(4).clientMsgId, "changed")
        page.complete(Unit)
        reading.await()
        assertEquals(listOf("changed", "👍1", 3), listOf(row(4).body, stored(4), row(4).threadReplyCount))
    }

    @Test
    fun aCountOfZeroIsNoChip() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        api.server[2] = api.server[2].copy(reactions = api.server[2].reactions!!.map { it.copy(count = 0) })
        messages.refreshLatest(channel)
        testAdvance(1)
        assertEquals("", chips(3))
    }

    @Test
    fun aForwardedMessageKeepsItsQuoteWithEveryCopy() = reactionWorld {
        val live = serverMessage(4).copy(forwarded = FORWARDED)
        api.server += live
        messages.receiveLive(LiveMessageKind.NEW, live)
        assertNotNull(row(4).forwardedJson)
    }

    // The feed.

    @Test
    fun aReReadAfterReconnectBringsNewChips() = reactionWorld(before = { react(ME, "👍", 2) }) {
        feed.noteVisibleSeqs(setOf(1L, 2L, 3L))
        server.react(BOB, "👍", 2)
        server.react(BOB, "🎉", 3)
        reconnect()
        settle()
        assertEquals(listOf("👍2*", "🎉1"), listOf(chips(2), chips(3)))
    }

    /** A window is not in Room: only the ledger and the page tell of its chips. */
    @Test
    fun aJumpShowsTheChipsOfItsWindowAndFollowsThem() = reactionWorld(count = 200, before = { react(ME, "👍", 10); react(BOB, "👍", 10) }) {
        feed.jumpTo(10)
        settle()
        assertTrue(dao.messages.value.none { it.seq == 10L })
        assertEquals("👍2*", chips(10))
        hear(server.react(BOB, "🎉", 10))
        assertEquals("👍2* 🎉1", chips(10))
        hearEdit(10)
        assertEquals(listOf("new", "👍2* 🎉1"), listOf(item(10).body, chips(10)))
        tap("🎉", 10)
        settle()
        assertEquals("👍2* 🎉2*", chips(10))
        server.losesAnswer = true
        server.react(BOB, "👍", 10, on = false)
        tap("🎉", 10)
        settle()
        assertEquals("read again", "👍1* 🎉1", chips(10))
    }

    /** Nothing was heard of either change, so only the row of the window can bring them. */
    @Test
    fun aWindowGetsTheMessageThatIsReadAgain() = reactionWorld(count = 200) {
        feed.jumpTo(10)
        settle()
        api.server[9] = api.server[9].copy(body = "changed", version = 2, editedAt = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z"))
        server.losesAnswer = true
        tap("👍", 10)
        testAdvance(1)
        assertEquals(listOf("changed", "👍1*"), listOf(item(10).body, chips(10)))
    }

    @Test
    fun aWindowThatIsReadAgainAfterAReconnectGetsNewChips() = reactionWorld(count = 200) {
        feed.jumpTo(10)
        settle()
        feed.noteVisibleSeqs(setOf(10L))
        server.react(BOB, "👍", 10)
        reconnect()
        settle()
        assertTrue(dao.messages.value.none { it.seq == 10L })
        assertEquals("👍1", chips(10))
    }

    /** An edit was heard while the page was out: its text wins, and the rest is still the last that anybody told. */
    @Test
    fun aWindowKeepsTheNewerTextAndTakesTheRestOfAnOlderCopy() {
        val shown = reactionRow().copy(body = "new", version = 2, reactionsJson = "[]")
        val read = reactionRow().copy(body = "old", reactionsJson = encodeReactions(listOf(Reaction("👍", 1, mine = true))), threadJson = "{}", threadReplyCount = 2, tasksJson = "[1]")
        fun after(row: MessageEntity) = HistoryWindow(1, listOf(row), hasMoreBefore = false, hasMoreAfter = false).replaceChanged(read, isRead = true).messages.single()

        val kept = after(shown)
        assertEquals(listOf("new", 2, "👍1*", 2, "[1]"), listOf(kept.body, kept.version, kept.reactions().text(), kept.threadReplyCount, kept.tasksJson))
        // Any other copy brings a text and nothing else.
        val edited = HistoryWindow(1, listOf(read), hasMoreBefore = false, hasMoreAfter = false).replaceChanged(reactionRow().copy(body = "new", version = 2)).messages.single()
        assertEquals(listOf("new", "👍1*", 2, "[1]"), listOf(edited.body, edited.reactions().text(), edited.threadReplyCount, edited.tasksJson))
        val deleted = after(shown.copy(body = "", deleted = true, reactionsJson = null))
        assertEquals(listOf("", true, null, 2), listOf(deleted.body, deleted.deleted, deleted.reactionsJson, deleted.threadReplyCount))
    }

    // Two pages on their way, and nothing else was heard.

    /** The answer that comes last was asked for first. */
    @Test
    fun theOlderOfTwoPagesDoesNotBringOldChipsBack() = onEachWay { way ->
        val old = holdPages()
        val reading = begin { way.read(this) }
        api.afterList = null
        server.react(ME, "👍", way.seq)
        way.read(this)
        old.complete(Unit)
        reading.await()
        testAdvance(1)
        if (feed.items.value!!.none { it.seq == way.seq }) return@onEachWay
        assertEquals("👍2* 🎉1*", chips(way.seq))
        // A window's page is not stored.
        if (!way.name.startsWith("window")) assertEquals("👍2* 🎉1*", stored(way.seq))
    }

    /** What the caller puts into its window is right by itself, however little is remembered later. */
    @Test
    fun theOlderOfTwoWindowPagesHasTheNewerChips() = reactionWorld(count = 9) {
        val old = holdPages()
        val reading = begin { messages.readWindowAround(channel, 8, 3) }
        api.afterList = null
        server.react(ME, "👍", 8)
        messages.readWindowAround(channel, 8, 3)
        old.complete(Unit)
        assertEquals("👍1*", reading.await().messages.first { it.seq == 8L }.reactions().text())
    }

    /** The page of before the refusal comes when a later one has shown the channel again. */
    @Test
    fun aPageOfBeforeARefusalDoesNotBringOldChipsBack() = onEachWay { way ->
        val old = holdPages()
        val reading = begin { way.read(this) }
        api.afterList = null
        messages.noteRefused(channel, ChannelAsk.Page)
        server.react(ME, "👍", way.seq)
        way.read(this)
        old.complete(Unit)
        reading.await()
        assertShown(way, "👍2* 🎉1*")
    }

    @Test
    fun onlyTheLatestReadsAreRemembered() {
        val ledger = ReactionLedger(limit = 10)
        val none = ledgerRow("m0")
        repeat(30) { ledger.take("$CHANNEL", listOf(ledgerRow("m$it", Reaction("👍", 1, mine = true))), ledger.asking().also(ledger::answered)) }
        assertEquals("", ledger.over(none).reactions().text())
        assertEquals("👍1*", ledger.over(ledgerRow("m29")).reactions().text())
        // Not while a page is out that would win then.
        val old = ledger.asking()
        repeat(30) { ledger.take("$CHANNEL", listOf(ledgerRow("n$it", Reaction("👍", 1, mine = true))), ledger.asking().also(ledger::answered)) }
        ledger.take("$CHANNEL", listOf(ledgerRow("n0")), old)
        assertEquals("👍1*", ledger.over(ledgerRow("n0")).reactions().text())
    }

    /** Its answer needs what the tap was over. */
    @Test
    fun aTappedMessageIsRememberedWhateverIsReadMeanwhile() {
        val ledger = ReactionLedger(limit = 10)
        val row = ledgerRow("m", Reaction("👍", 1, mine = false))
        ledger.take(row.channelId, listOf(row), ledger.asking().also(ledger::answered))
        val sent = ledger.sent(row, "🎉")
        repeat(30) { ledger.take(row.channelId, listOf(ledgerRow("m$it")), ledger.asking().also(ledger::answered)) }
        ledger.land(sent, listOf(Reaction("👍", 1, mine = false), Reaction("🎉", 1, mine = true)))
        assertEquals("👍1 🎉1*", ledger.shown(row).text())
    }

    // Room after a refusal: a new process has nothing else.

    @Test
    fun aClearThatFailedIsRepeatedWithTheNextRefusalOrWrite() {
        for (next in listOf<suspend ReactionWorld.() -> Unit>({ runCatching { messages.refreshLatest(channel) } }, { hear(server.react(BOB, "🎉", 2)) })) {
            reactionWorld(before = { react(BOB, "👍", 3) }) {
                assertEquals("👍1", stored(3))
                feed.noteHidden()
                api.listFailure = { httpError(403) }
                dao.reactionsFailure = IOException("disk full")
                runCatching { messages.refreshLatest(channel) }
                assertEquals("👍1", stored(3))
                dao.reactionsFailure = null
                next()
                assertNull(row(3).reactionsJson)
            }
        }
    }

    /** The channel answers again before Room was cleared, with a page that has only some of the messages. */
    @Test
    fun aPartialPageAfterARefusalLeavesNoOldChipsOfTheOthers() = reactionWorld(count = 9, before = { react(BOB, "👍", 9); react(BOB, "👍", 4) }) {
        messages.loadOlder(channel)
        assertEquals(listOf("👍1", "👍1"), listOf(stored(4), stored(9)))
        // On screen the feed would read all its rows again.
        feed.noteHidden()
        dao.reactionsFailure = IOException("disk full")
        messages.noteRefused(channel, ChannelAsk.Page)
        server.react(BOB, "🎉", 9)
        dao.reactionsFailure = null
        messages.readWindowAround(channel, 9, 3)
        assertNull(row(4).reactionsJson)
        assertEquals("👍1 🎉1", stored(9))
    }

    /** Known only from an event: whose the chips are comes with the page. */
    @Test
    fun anEventForAMessageThatIsNotHeldWaitsForItsPage() = reactionWorld(count = 9, before = { react(ME, "👍", 5) }) {
        hear(server.react(BOB, "👍", 5))
        messages.loadOlder(channel)
        testAdvance(1)
        assertEquals("👍2*", chips(5))
    }

    @Test
    fun anEventIsStoredWithTheNextWriteWhenRoomFails() = reactionWorld {
        dao.reactionsFailure = IOException("disk full")
        hear(server.react(BOB, "👍", 3))
        assertEquals(listOf("👍1", ""), listOf(chips(3), stored(3)))
        dao.reactionsFailure = null
        messages.saveReactions()
        assertEquals("👍1", stored(3))
    }

    /** Also with a page that does not have the message. */
    @Test
    fun anEventThatRoomDidNotTakeIsStoredWithTheNextPage() = reactionWorld(count = 9) {
        dao.reactionsFailure = IOException("disk full")
        hear(server.react(BOB, "👍", 9))
        dao.reactionsFailure = null
        messages.loadOlder(channel)
        assertEquals("👍1", stored(9))
    }

    // The bound of the ledger.

    private fun ledgerRow(id: String, vararg chips: Reaction) = reactionRow().copy(id = id, reactionsJson = encodeReactions(chips.toList()))

    private fun ReactionLedger.event(id: String) = apply(ReactionChange("$CHANNEL", id, "$BOB", "👍", true, listOf(ReactionCount("👍", 1))), "$ME")

    private fun ReactionLedger.save() = unsaved().forEach { (id, at) -> saved(id, at) }

    /** A page still out from before the change would win over what was forgotten. */
    @Test
    fun theOverflowForgetsNothingThatAnOlderPageMayUndo() {
        val ledger = ReactionLedger(limit = 10)
        val askedAt = ledger.asking()
        repeat(12) { ledger.event("m$it") }
        ledger.save()
        ledger.forgetSurplus()
        ledger.take("$CHANNEL", listOf(ledgerRow("m0")), askedAt)
        ledger.answered(askedAt)
        assertEquals("👍1", ledger.over(ledgerRow("m0")).reactions().text())
        ledger.save()
        ledger.forgetSurplus()
        assertEquals("loaded", "👍1", ledger.over(ledgerRow("m0")).reactions().text())
        assertEquals("the oldest", "", ledger.over(ledgerRow("m1")).reactions().text())
        assertEquals("the latest", "👍1", ledger.over(ledgerRow("m11")).reactions().text())
    }

    /** Room does not have a window's rows, and their `mine` is of the page: only the ledger knows of a later tap. */
    @Test
    fun theOverflowForgetsNothingThatIsOnScreen() {
        val ledger = ReactionLedger(limit = 10)
        val row = ledgerRow("window", Reaction("👍", 1, mine = true))
        ledger.shown(row)
        ledger.apply(ReactionChange("$CHANNEL", "window", "$ME", "👍", false, emptyList()), "$ME")
        repeat(30) { ledger.event("m$it"); ledger.save(); ledger.forgetSurplus() }
        ledger.event("window")
        assertEquals("👍1", ledger.shown(row).text())
        assertEquals("", ledger.over(ledgerRow("m0")).reactions().text())
    }

    /** A refusal counts from when it is heard, also of a page that was asked for before another one was answered. */
    @Test
    fun aRefusalCountsAfterAReadAndAnOverflow() {
        val ledger = ReactionLedger(limit = 10)
        val row = ledgerRow("m", Reaction("👍", 1, mine = true))
        val askedAt = ledger.asking()
        ledger.answered(ledger.asking())
        repeat(30) { ledger.event("m$it") }
        ledger.save()
        ledger.forgetSurplus()
        assertTrue(ledger.refuse("$CHANNEL", ChannelAsk.Page))
        ledger.answered(askedAt)
        assertEquals("", ledger.shown(row).text())
        ledger.event("m")
        assertEquals("", ledger.shown(row).text())
    }

    // What came after the end of a tap, or a page around it.

    private fun ReactionLedger.sent(row: MessageEntity, emoji: String): ReactionToggle {
        tap(row.channelId, row.id!!, 1, shown(row), emoji, signIn = 1)
        return next(row.channelId)!!.also { sending(it) }
    }

    private fun event(actor: UUID, emoji: String, on: Boolean, vararg counts: ReactionCount) = ReactionChange("$CHANNEL", "m", "$actor", emoji, on, counts.toList())

    @Test
    fun aDroppedTapIsNotSentAndItsEndChangesNothing() {
        val ledger = ReactionLedger()
        val row = ledgerRow("m", Reaction("👍", 1, mine = false))
        val waiting = ledger.run { tap(row.channelId, "m", 1, shown(row), "🎉", signIn = 1); next(row.channelId)!! }
        ledger.forget(listOf(row.channelId))
        assertNull(ledger.sending(waiting))
        for (end in listOf<ReactionLedger.(ReactionToggle) -> Unit>({ land(it, listOf(Reaction("🎉", 1, mine = true))) }, { assertFalse(fail(it, unclear = true)) })) {
            ledger.take(row.channelId, listOf(row), ledger.asking())
            val sent = ledger.sent(row, "🎉")
            ledger.forget(listOf(row.channelId))
            ledger.take(row.channelId, listOf(row), ledger.asking())
            ledger.apply(event(BOB, "👍", true, ReactionCount("👍", 2)), "$ME")
            ledger.end(sent)
            assertEquals("👍2", ledger.shown(row).text())
            assertNull(ledger.nextDoubt(row.channelId))
        }
    }

    /** The page has the reader in the count already, and the event's count was kept off the chip that is out. */
    @Test
    fun aPageOfBeforeAnEventDuringATapCountsTheReaderOnce() {
        val ledger = ReactionLedger()
        val row = ledgerRow("m", Reaction("👍", 1, mine = false))
        ledger.sent(row, "👍")
        val askedAt = ledger.asking()
        ledger.apply(event(BOB, "🔥", true, ReactionCount("👍", 2), ReactionCount("🔥", 1)), "$ME")
        ledger.take(row.channelId, listOf(ledgerRow("m", Reaction("👍", 2, mine = true))), askedAt)
        assertEquals("👍2* 🔥1", ledger.shown(row).text())
    }

    /** The own event of the change was lost, and the last page of before it had other marks. */
    @Test
    fun aPageOfBeforeAnEventStillTellsTheMarks() {
        val ledger = ReactionLedger()
        val row = ledgerRow("m", Reaction("👍", 1, mine = false))
        ledger.event("m")
        ledger.take(row.channelId, listOf(row), ledger.asking())
        val askedAt = ledger.asking()
        ledger.apply(event(BOB, "🔥", true, ReactionCount("👍", 2), ReactionCount("🔥", 1)), "$ME")
        ledger.take(row.channelId, listOf(ledgerRow("m", Reaction("👍", 2, mine = true))), askedAt)
        assertEquals("👍2* 🔥1", ledger.shown(row).text())
    }

    /** Taken back on another device: the same count as in the answer, and yet not the same. */
    @Test
    fun theOwnEventOfTheOppositeIsNotTheAnswer() {
        val ledger = ReactionLedger()
        val row = ledgerRow("m")
        val sent = ledger.sent(row, "👍")
        ledger.apply(event(ME, "👍", false, ReactionCount("👍", 1)), "$ME")
        ledger.land(sent, listOf(Reaction("👍", 1, mine = true)))
        assertNotNull(ledger.nextDoubt(row.channelId))
    }

    /** Each new one makes the rows be read again, which would be refused again. */
    @Test
    fun aRefusalCountsOnceUntilARead() {
        val ledger = ReactionLedger()
        assertTrue(ledger.refuse("$CHANNEL", ChannelAsk.Page))
        assertFalse(ledger.refuse("$CHANNEL", ChannelAsk.Page))
        ledger.take("$CHANNEL", emptyList(), ledger.asking())
        assertTrue(ledger.refuse("$CHANNEL", ChannelAsk.Page))
    }

    @Test
    fun aChangeDuringAWriteIsStillToBeStored() {
        val ledger = ReactionLedger()
        ledger.event("m")
        val written = ledger.unsaved().getValue("m")
        ledger.event("m")
        ledger.saved("m", written)
        assertEquals(setOf("m"), ledger.unsaved().keys)
    }

    /** The page may be of before the tap. */
    @Test
    fun aPageAskedForBeforeTheDoubtDoesNotSettleIt() {
        val ledger = ReactionLedger()
        val row = ledgerRow("m", Reaction("👍", 1, mine = false))
        val old = ledger.asking()
        ledger.fail(ledger.sent(row, "👍"), unclear = true)
        ledger.take(row.channelId, listOf(row), old)
        assertNotNull(ledger.nextDoubt(row.channelId))
        ledger.take(row.channelId, listOf(row), ledger.asking())
        assertNull(ledger.nextDoubt(row.channelId))
    }

    /** The answer of the next tap may tell enough. */
    @Test
    fun nothingIsReadAgainWhileATapOfTheMessageWaits() {
        val ledger = ReactionLedger()
        val row = ledgerRow("m", Reaction("👍", 1, mine = false))
        val lost = ledger.sent(row, "👍")
        ledger.tap(row.channelId, "m", 1, ledger.shown(row), "🎉", signIn = 1)
        ledger.fail(lost, unclear = true)
        assertNull(ledger.nextDoubt(row.channelId))
        val next = ledger.next(row.channelId)!!
        ledger.sending(next)
        ledger.land(next, listOf(Reaction("👍", 2, mine = true), Reaction("🎉", 1, mine = true)))
        assertNull(ledger.nextDoubt(row.channelId))
        assertEquals("👍2* 🎉1*", ledger.shown(row).text())
    }

    /** A cleared column says nothing, also after a restart: counts alone would show the reader's chip without the mark. */
    @Test
    fun anEventForARowWithoutKnownChipsShowsNoneUntilARead() {
        val ledger = ReactionLedger()
        val unknown = reactionRow()
        ledger.apply(event(BOB, "👍", true, ReactionCount("👍", 2)), "$ME")
        assertNull(ledger.over(unknown).reactionsJson)
        assertEquals("👍2", ledger.over(ledgerRow("m")).reactions().text())
        // What a tap adds is known, and nothing else.
        assertTrue(ledger.run { tap(unknown.channelId, "m", 1, null, "👍", signIn = 1); next(unknown.channelId)!! }.on)
        assertEquals("👍1*", ledger.shown(unknown).text())
        val toggle = ledger.next(unknown.channelId)!!
        ledger.sending(toggle)
        ledger.fail(toggle, unclear = false)
        assertEquals("", ledger.shown(unknown).text())
        ledger.take(unknown.channelId, listOf(ledgerRow("m", Reaction("👍", 2, mine = true))), ledger.asking())
        assertEquals("👍2*", ledger.shown(unknown).text())
    }

    /** Whether the reader is in the new counts is not known: a chip without the mark would put what is there already. */
    @Test
    fun anEventAfterALostAnswerShowsNoChipsUntilARead() {
        val ledger = ReactionLedger()
        val row = ledgerRow("m", Reaction("👍", 1, mine = false))
        val old = ledger.asking()
        ledger.fail(ledger.sent(row, "👍"), unclear = true)
        assertEquals("nothing new was heard", "👍1", ledger.shown(row).text())
        ledger.apply(event(BOB, "🔥", true, ReactionCount("👍", 2), ReactionCount("🔥", 1)), "$ME")
        assertEquals("", ledger.shown(row).text())
        ledger.take(row.channelId, listOf(ledgerRow("m", Reaction("👍", 1, mine = false))), old)
        assertEquals("a page of before the tap", "", ledger.shown(row).text())
        ledger.take(row.channelId, listOf(ledgerRow("m", Reaction("👍", 2, mine = true), Reaction("🔥", 1, mine = false))), ledger.asking())
        assertEquals("👍2* 🔥1", ledger.shown(row).text())
    }

    /** What is not shown cannot be meant to be taken back. The answer tells the rest. */
    @Test
    fun aTapWhileNothingIsShownPuts() {
        val ledger = ReactionLedger()
        val row = ledgerRow("m", Reaction("🎉", 1, mine = true))
        ledger.fail(ledger.sent(row, "👍"), unclear = true)
        ledger.apply(event(BOB, "🔥", true, ReactionCount("🎉", 1), ReactionCount("👍", 1), ReactionCount("🔥", 1)), "$ME")
        val again = ledger.sent(row, "🎉")
        assertTrue(again.on)
        assertEquals("🎉1*", ledger.shown(row).text())
        ledger.land(again, listOf(Reaction("🎉", 1, mine = true), Reaction("👍", 1, mine = true), Reaction("🔥", 1, mine = false)))
        assertEquals("🎉1* 👍1* 🔥1", ledger.shown(row).text())
    }

    /** Its own event answers for the request. */
    @Test
    fun theOwnEventOfALostAnswerTellsTheMark() {
        val ledger = ReactionLedger()
        val row = ledgerRow("m", Reaction("👍", 1, mine = false))
        ledger.fail(ledger.sent(row, "👍"), unclear = true)
        ledger.apply(event(BOB, "🔥", true, ReactionCount("👍", 2), ReactionCount("🔥", 1)), "$ME")
        ledger.apply(event(ME, "👍", true, ReactionCount("👍", 2), ReactionCount("🔥", 1)), "$ME")
        assertEquals("👍2* 🔥1", ledger.shown(row).text())
    }

    /** The answer has every chip, so the row counts as read. */
    @Test
    fun anAnswerAfterTheReturnIntoAChannelShowsTheChips() {
        val ledger = ReactionLedger()
        val row = ledgerRow("m", Reaction("👍", 2, mine = true))
        ledger.refuse(row.channelId, ChannelAsk.Page)
        ledger.take(row.channelId, emptyList(), ledger.asking())
        val put = ledger.sent(row, "🎉")
        ledger.land(put, listOf(Reaction("👍", 2, mine = true), Reaction("🎉", 1, mine = true)))
        assertEquals("👍2* 🎉1*", ledger.shown(row).text())
    }

    @Test
    fun theOverflowForgetsNothingThatIsStillNeeded() {
        val ledger = ReactionLedger(limit = 10)
        ledger.tap("$CHANNEL", "tapped", 1, listOf(Reaction("🎉", 2, mine = false)), "👍", signIn = 1)
        ledger.event("unsaved")
        val kept = ledger.unsaved()
        repeat(12) { ledger.event("m$it") }
        (ledger.unsaved() - kept.keys).forEach { (id, at) -> ledger.saved(id, at) }
        ledger.forgetSurplus()
        assertEquals("🎉2 👍1*", ledger.shown(ledgerRow("tapped")).text())
        assertEquals(1, ledger.over(ledgerRow("unsaved")).reactions().size)
        assertEquals(0, ledger.over(ledgerRow("m0")).reactions().size)
    }

    /** One that is kept over a sign-out is not a server's copy, whatever its columns say. */
    @Test
    fun aRestoredKeptRowHasNoChips() {
        val row = ledgerRow("m", Reaction("👍", 1, mine = true))
        assertEquals("👍1*", ReactionLedger().shown(row).text())
        for (status in MessageStatus.entries - MessageStatus.SENT) assertEquals("", ReactionLedger().shown(row.copy(status = status)).text())
    }

    /** A page of the last account that comes now says whose the chips were then. */
    @Test
    fun aPageOfBeforeTheEndTellsNothing() {
        val ledger = ReactionLedger()
        val askedAt = ledger.asking()
        ledger.clear()
        ledger.event("m")
        ledger.take("$CHANNEL", listOf(ledgerRow("m", Reaction("👍", 1, mine = true))), askedAt)
        assertEquals("👍1", ledger.over(ledgerRow("m")).reactions().text())
    }

    private companion object {
        val FORWARDED: MessagesList200ResponseMessagesInnerForwarded = MessagesList200ResponseMessagesInnerForwarded(
            body = "quoted", channelId = idOf("other"), createdAt = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z"), messageId = idOf("m"),
        )
    }
}
