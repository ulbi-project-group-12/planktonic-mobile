package app.mobile

import app.mobile.chats.ChannelAsk
import app.mobile.auth.Tokens
import app.mobile.chats.ReactionNotice
import app.mobile.chats.ReactionRepository
import app.mobile.chats.SendResult
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.FeedNotice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The reader's taps against answers, events, pages and the end of a channel or a session (UL-602). */
@OptIn(ExperimentalCoroutinesApi::class)
class ReactionRepositoryTest {
    private fun hold(world: ReactionWorld) = CompletableDeferred<Unit>().also { world.server.held = it }

    private fun refusal(status: Int, code: String) = httpError(status, """{"code":"$code"}""")

    // Taps.

    @Test
    fun aTapShowsAtOnceAndTheAnswerStays() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val gate = hold(this)
        tap("👍", 3)
        assertEquals("👍2*", chips(3))
        assertEquals("not stored before the server has it", "👍1", stored(3))
        gate.complete(Unit)
        settle()
        assertEquals(listOf("👍2*", "👍2*"), listOf(chips(3), stored(3)))
        assertEquals(listOf("PUT 3 👍"), server.sent)
        assertNull(feed.notice.value)
    }

    @Test
    fun aTapOnOnesOwnTakesItBack() = reactionWorld(before = { react(ME, "👍", 3) }) {
        tap("👍", 3)
        settle()
        assertEquals(listOf("", "DELETE 3 👍"), listOf(chips(3), server.sent.single()))
    }

    @Test
    fun togglesOfOneChannelGoOutInTapOrder() = reactionWorld {
        val gate = hold(this)
        for ((emoji, seq) in listOf("👍" to 3L, "👍" to 3L, "🎉" to 2L)) tap(emoji, seq)
        assertEquals(listOf("", "🎉1*"), listOf(chips(3), chips(2)))
        assertEquals("one at a time", listOf("PUT 3 👍"), server.sent)
        gate.complete(Unit)
        settle()
        assertEquals(listOf("PUT 3 👍", "DELETE 3 👍", "PUT 2 🎉"), server.sent)
        assertEquals(listOf("", "🎉1*"), listOf(chips(3), chips(2)))
    }

    @Test
    fun anAnswerDoesNotWipeALaterQueuedToggle() = reactionWorld {
        val first = hold(this)
        tap("👍", 3)
        tap("🎉", 3)
        val second = hold(this)
        first.complete(Unit)
        settle()
        assertEquals(listOf("PUT 3 👍", "PUT 3 🎉"), server.sent)
        assertEquals("👍1* 🎉1*", chips(3))
        second.complete(Unit)
        settle()
        assertEquals("👍1* 🎉1*", chips(3))
    }

    // Refusals.

    @Test
    fun aRefusedTapIsTakenBackAndNotReadAgain() {
        for (status in listOf(400, 409, 429)) reactionWorld(before = { react(BOB, "👍", 3) }) {
            val before = reads
            server.failures += httpError(status)
            tap("👍", 3)
            settle()
            assertEquals("👍1", chips(3))
            assertEquals(FeedNotice.REACTION_FAILED, feed.notice.value)
            assertEquals(before, reads)
        }
    }

    /** Back to whether the reader had it, not to the chips of the tap: those behind it stay. */
    @Test
    fun aFailedToggleReturnsToWhetherTheReaderHadIt() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val gate = hold(this)
        server.failures += httpError(429)
        tap("👍", 3)
        tap("🎉", 3)
        gate.complete(Unit)
        settle()
        assertEquals("👍1 🎉1*", chips(3))
    }

    @Test
    fun aTapWhoseAnswerIsLostIsReadAgain() = reactionWorld {
        server.losesAnswer = true
        tap("👍", 3)
        assertEquals(FeedNotice.REACTION_FAILED, feed.notice.value)
        settle()
        assertEquals(listOf("👍1*", "👍1*"), listOf(chips(3), stored(3)))
        assertEquals(listOf("PUT 3 👍"), server.sent)
    }

    @Test
    fun aServerErrorIsReadAgainToo() {
        for (error in listOf(httpError(408), httpError(503), bareError(403), bareError(404))) reactionWorld {
            val before = reads
            server.failures += error
            tap("👍", 3)
            settle()
            assertEquals(listOf("", before + 1), listOf(chips(3), reads))
        }
    }

    @Test
    fun theReadAfterALostAnswerIsTriedAgainAndEnds() = reactionWorld {
        server.losesAnswer = true
        api.listFailure = { IOException("offline") }
        val before = reads
        tap("👍", 3)
        testAdvance(1_000)
        assertEquals("", chips(3))
        assertEquals(before + 1, reads)
        api.listFailure = null
        settle()
        assertEquals("👍1*", chips(3))
        assertNull(messages.reactions.nextDoubt(channel))
    }

    @Test
    fun aMessageThatNoPageHasIsAskedForOnce() = reactionWorld {
        val before = reads
        api.server.removeAll { it.seq == "2" }
        server.failures += IOException("lost")
        tap("👍", 2)
        settle()
        assertEquals(before + 1, reads)
        assertNull(messages.reactions.nextDoubt(channel))
    }

    @Test
    fun aForbiddenChannelStopsTheQueueWithOneNotice() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val gate = hold(this)
        server.failures += refusal(403, "message.react_forbidden")
        tap("👍", 3)
        tap("🎉", 2)
        gate.complete(Unit)
        settle()
        assertEquals(listOf("👍1", ""), listOf(chips(3), chips(2)))
        assertEquals(FeedNotice.REACTION_FORBIDDEN, feed.notice.value)
        assertEquals(1, server.sent.size)
        assertFalse(messages.reactions.isRefused(channel))
    }

    @Test
    fun aMissingMessageIsReadAgain() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val at = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z")
        api.server[2] = api.server[2].copy(body = "", version = 2, deletedAt = at, reactions = null)
        server.failures += refusal(404, "message.not_found")
        tap("🎉", 3)
        settle()
        assertTrue(item(3).deleted)
        assertEquals("", chips(3))
        assertEquals(FeedNotice.GONE, feed.notice.value)
    }

    // Events.

    @Test
    fun anEventKeepsMineExceptForTheActorsOwnEmoji() = reactionWorld(before = { react(ME, "👍", 3) }) {
        hear(server.react(BOB, "👍", 3))
        assertEquals("👍2*", chips(3))
        // The reader on another device.
        hear(server.react(ME, "🎉", 3))
        assertEquals("👍2* 🎉1*", chips(3))
        hear(server.react(BOB, "🎉", 3), server.react(ME, "🎉", 3, on = false))
        assertEquals(listOf("👍2* 🎉1", "👍2* 🎉1"), listOf(chips(3), stored(3)))
    }

    /** Its own event says the same as the answer, so nothing is read again. */
    @Test
    fun anEventDoesNotCountTheReadersOwnPutTwice() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val before = reads
        val gate = hold(this)
        tap("👍", 3)
        hear(server.react(ME, "👍", 3))
        assertEquals("👍2*", chips(3))
        gate.complete(Unit)
        settle()
        assertEquals(listOf("👍2*", before), listOf(chips(3), reads))
    }

    @Test
    fun anEventOfOnesOwnWithOtherCountsIsReadAgain() = reactionWorld {
        val gate = hold(this)
        tap("👍", 3)
        server.react(BOB, "👍", 3)
        hear(server.react(ME, "👍", 3))
        gate.complete(Unit)
        settle()
        assertEquals("👍2*", chips(3))
    }

    /** The answer was made before the event's change: writing it all would take 🎉 off again. */
    @Test
    fun anEventDuringAToggleMakesTheLastSettleReadAgain() = reactionWorld {
        val before = reads
        val gate = hold(this)
        tap("👍", 3)
        hear(server.react(BOB, "👍", 3), server.react(BOB, "🎉", 3))
        assertEquals("the emoji that is out keeps its chip", "🎉1 👍1*", chips(3))
        val page = holdPages()
        gate.complete(Unit)
        testAdvance(1)
        assertEquals("no blink before the read", "🎉1 👍1*", chips(3))
        page.complete(Unit)
        settle()
        assertEquals("👍2* 🎉1", chips(3))
        assertEquals(before + 1, reads)
    }

    @Test
    fun aLaterAnswerSettlesWhatAnEarlierOneLeftOpen() = reactionWorld {
        val before = reads
        val gate = hold(this)
        tap("👍", 3)
        tap("🚀", 3)
        hear(server.react(BOB, "🎉", 3))
        gate.complete(Unit)
        settle()
        assertEquals("👍1* 🎉1 🚀1*", chips(3))
        assertEquals(before, reads)
    }

    @Test
    fun aRefusedTapWithAnEventMeanwhileIsReadAgain() = reactionWorld {
        val gate = hold(this)
        server.failures += httpError(429)
        tap("👍", 3)
        hear(server.react(BOB, "👍", 3))
        gate.complete(Unit)
        settle()
        assertEquals("👍1", chips(3))
    }

    @Test
    fun anAnswerDoesNotUndoALaterChangeOfOnesOwn() = reactionWorld(before = { react(BOB, "🎉", 3) }) {
        val page = holdPages()
        val reading = begin { messages.refreshLatest(channel) }
        val gate = hold(this)
        tap("👍", 3)
        hear(server.react(ME, "🎉", 3))
        gate.complete(Unit)
        testAdvance(1)
        assertEquals("🎉2* 👍1*", chips(3))
        page.complete(Unit)
        reading.await()
        settle()
        assertEquals("🎉2* 👍1*", chips(3))
    }

    // Deletions.

    @Test
    fun noChipsOnATombstoneAndWhatWaitsForItIsNotSent() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val gate = hold(this)
        tap("🎉", 2)
        tap("🎉", 3)
        hearEdit(3, deleted = true)
        assertEquals("", chips(3))
        assertFalse(item(3).canReact)
        hear(server.react(BOB, "🔥", 3))
        assertEquals(listOf("", ""), listOf(chips(3), stored(3)))
        gate.complete(Unit)
        settle()
        assertEquals(listOf("PUT 2 🎉"), server.sent)
        assertNull(feed.notice.value)
    }

    @Test
    fun aDeletionDuringATapSaysNothing() = reactionWorld {
        val before = reads
        val gate = hold(this)
        server.failures += refusal(404, "message.not_found")
        tap("👍", 3)
        hearEdit(3, deleted = true)
        gate.complete(Unit)
        settle()
        assertNull(feed.notice.value)
        assertEquals(before, reads)
    }

    @Test
    fun aRefusedDeletionBringsTheChipsBack() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val gate = CompletableDeferred<Unit>()
        api.changeFailure = { gate.await(); httpError(403) }
        val row = dao.messages.value.first { it.seq == 3L }
        val deleting = begin { messages.deleteWindow(row, byModerator = true) }
        testAdvance(1)
        assertEquals(listOf("", false), listOf(chips(3), item(3).canReact))
        gate.complete(Unit)
        deleting.await()
        settle()
        assertEquals(listOf("👍1", true), listOf(chips(3), item(3).canReact))
    }

    // Where nobody can react.

    @Test
    fun anArchivedChannelTakesNoTapAndSendsNoneThatWaited() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val gate = hold(this)
        tap("👍", 3)
        tap("🎉", 3)
        list(archived = true)
        testAdvance(1)
        assertFalse(item(3).canReact)
        tap("🚀", 3)
        gate.complete(Unit)
        settle()
        assertEquals("👍2*", chips(3))
        assertEquals(listOf("PUT 3 👍"), server.sent)
        assertEquals(FeedNotice.REACTION_FORBIDDEN, feed.notice.value)
    }

    /** The channel left the lists: whatever waited hears of it once. */
    @Test
    fun anUnlistedChannelDropsAllThatWaitsWithOneNotice() = reactionWorld {
        val notices = notices()
        val gate = hold(this)
        for (emoji in listOf("👍", "🎉", "🚀")) tap(emoji, 3)
        conversationDao.rows.value = emptyList()
        gate.complete(Unit)
        settle()
        assertEquals(listOf(ReactionNotice.Kind.FORBIDDEN), notices)
        assertEquals(1, server.sent.size)
    }

    /** The reader of the doubt had left it to the tap that waited. */
    @Test
    fun aDroppedTapLeavesNoDoubtBehind() = reactionWorld {
        val first = hold(this)
        tap("👍", 3)
        tap("🎉", 3)
        hear(server.react(BOB, "👍", 3))
        val listing = CompletableDeferred<Unit>()
        conversationDao.beforeObserveChannel = { listing.await() }
        first.complete(Unit)
        testAdvance(1)
        list(archived = true)
        listing.complete(Unit)
        settle()
        assertEquals(listOf("PUT 3 👍"), server.sent)
        assertEquals("👍2*", chips(3))
    }

    /** The screen is behind: it was drawn before the chips were known. */
    @Test
    fun aTapFromAnOlderScreenKeepsWhatIsKnown() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val old = item(3).copy(reactions = emptyList(), knowsReactions = false)
        hear(server.react(BOB, "🔥", 3))
        messages.refreshLatest(channel)
        server.failures += httpError(429)
        feed.react(old, "🎉")
        testAdvance(1)
        assertEquals("👍1 🔥1", chips(3))
        assertTrue(item(3).knowsReactions)
    }

    /** The screen may still have the chips of before. */
    @Test
    fun aTapOnAnOldChipOfAnArchivedChannelIsNotTaken() = reactionWorld {
        val notices = notices()
        val old = item(3)
        list(archived = true)
        testAdvance(1)
        feed.react(old, "👍")
        testAdvance(1)
        assertEquals(emptyList<ReactionNotice.Kind>(), notices)
        assertEquals("", chips(3))
    }

    @Test
    fun nobodyReactsInADirectMessageWhosePeerLeft() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        list(kind = ConversationKind.DIRECT)
        testAdvance(1)
        assertTrue(item(3).canReact)
        list(kind = ConversationKind.DIRECT, active = false)
        testAdvance(1)
        assertEquals(listOf(false, "👍1"), listOf(item(3).canReact, chips(3)))
        tap("👍", 3)
        settle()
        assertEquals(emptyList<String>(), server.sent)
        // A group has no single person who could leave it.
        list(kind = ConversationKind.GROUP, active = false)
        testAdvance(1)
        assertTrue(item(3).canReact)
    }

    @Test
    fun aMessageThatWaitsToBeSentTakesNone() = reactionWorld {
        assertEquals(SendResult.Queued, messages.send(channel, "mine"))
        testAdvance(1)
        val unsent = feed.items.value!!.last()
        assertEquals(MessageStatus.PENDING, unsent.status)
        assertEquals(listOf(false, 0), listOf(unsent.canReact, unsent.reactions.size))
    }

    // Access.

    /** Nothing shows, also from late events and older pages, until a read asked for later succeeds. */
    @Test
    fun aRefusedChannelShowsNothingUntilItIsRead() {
        for ((status, code) in listOf(403 to "channel.forbidden", 404 to "channel.not_found")) reactionWorld(before = { react(BOB, "👍", 3) }) {
            val old = holdPages()
            val reading = begin { messages.refreshLatest(channel) }
            api.afterList = null
            api.listFailure = { refusal(status, code) }
            val gate = hold(this)
            server.failures += refusal(status, code)
            tap("🎉", 3)
            tap("🎉", 2)
            gate.complete(Unit)
            testAdvance(1)
            assertNull(feed.items.value)
            assertEquals("", stored(3))
            assertEquals(FeedNotice.REACTION_FAILED, feed.notice.value)
            hear(server.react(BOB, "🚀", 3))
            assertNull(feed.items.value)
            old.complete(Unit)
            reading.await()
            testAdvance(1)
            assertNull("the page of before the refusal", feed.items.value)
            assertEquals("", stored(3))

            // By then the notice is of the past.
            testAdvance(10_000)
            api.listFailure = null
            messages.refreshLatest(channel)
            testAdvance(1)
            assertEquals(listOf("👍1 🚀1", "👍1 🚀1"), listOf(chips(3), stored(3)))
            assertTrue(item(3).canReact)
            assertNull(feed.notice.value)
            assertEquals("the taps are gone", listOf("PUT 3 🎉"), server.sent)
        }
    }

    /** The page has hidden the chips and dropped the tap: its own refusal is no news. */
    @Test
    fun aTapThatAPageHasRefusedAlreadySaysNothing() = reactionWorld {
        val notices = notices()
        val gate = hold(this)
        server.failures += refusal(403, "channel.forbidden")
        tap("👍", 3)
        api.listFailure = { refusal(403, "channel.forbidden") }
        runCatching { messages.refreshLatest(channel) }
        gate.complete(Unit)
        testAdvance(1)
        assertEquals(emptyList<ReactionNotice.Kind>(), notices)
    }

    /** The reader was let in again while the request was out: it closes the channel all the same, for one read. */
    @Test
    fun aRefusalOfBeforeTheAccessCloses() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val gate = hold(this)
        server.failures += refusal(403, "channel.forbidden")
        tap("🎉", 3)
        comeBack()
        gate.complete(Unit)
        testAdvance(1)
        assertEquals("", chips(3))
        messages.refreshLatest(channel)
        testAdvance(1)
        assertEquals("👍1", chips(3))
    }

    /** All tries of the reader failed: the row is left to the check of what is on screen. */
    @Test
    fun aDoubtThatCouldNotBeReadIsLeftToTheFeed() = reactionWorld {
        feed.noteVisibleSeqs(setOf(1L, 2L, 3L))
        settle()
        server.losesAnswer = true
        api.listFailure = { IOException("offline") }
        tap("👍", 3)
        testAdvance(70_000)
        assertNull(messages.reactions.nextDoubt(channel))
        api.listFailure = null
        settle()
        assertEquals("👍1*", chips(3))
    }

    /** What watches closed channels takes over, and nobody else asks. */
    @Test
    fun aRefusedTapClosesTheChannelAndAsksNothing() = reactionWorld {
        val gate = hold(this)
        server.failures += refusal(403, "channel.forbidden")
        tap("👍", 3)
        feed.noteHidden()
        api.listFailure = { refusal(403, "channel.forbidden") }
        val before = reads
        gate.complete(Unit)
        testAdvance(1)
        assertTrue(channel in messages.closedChannels)
        assertEquals(before, reads)
    }

    /** The newest page lets the reader in again, but does not have this row. */
    @Test
    fun aRowNotReadSinceTheRefusalShowsNothing() = reactionWorld(count = 9, before = { react(ME, "👍", 4) }) {
        messages.loadOlder(channel)
        testAdvance(1)
        assertEquals("👍1*", chips(4))
        // On screen the feed would read all its rows again.
        feed.noteHidden()
        messages.noteRefused(channel, ChannelAsk.Page)
        messages.refreshLatest(channel)
        testAdvance(1)
        assertEquals("", chips(4))
        hear(server.react(BOB, "👍", 4))
        assertEquals("whose they are is not known", "", chips(4))
        // Somebody writes after the return: there is nothing of it to read.
        api.server += serverMessage(10)
        messages.receiveLive(app.mobile.chats.LiveMessageKind.NEW, api.server.last())
        hear(server.react(BOB, "🎉", 10))
        assertEquals("🎉1", chips(10))
        feed.noteShown()
        feed.noteVisibleSeqs(setOf(4L))
        settle()
        assertEquals("👍2*", chips(4))
    }

    /** The channel was read after the request went out: nobody knows which answer was given last, and one more read decides. */
    @Test
    fun aRefusalOlderThanAReadIsDecidedByOneMore() = reactionWorld(before = { react(BOB, "👍", 3) }) {
        val gate = hold(this)
        server.failures += refusal(404, "channel.not_found")
        tap("🎉", 3)
        messages.refreshLatest(channel)
        val before = reads
        gate.complete(Unit)
        testAdvance(1)
        assertEquals("", chips(3))
        assertEquals(before, reads)
        messages.refreshLatest(channel)
        settle()
        assertEquals("👍1", chips(3))
        assertTrue(item(3).canReact)
        assertEquals(FeedNotice.REACTION_FAILED, feed.notice.value)
    }

    // The end.

    @Test
    fun aQueuedToggleIsNeverSentAfterTheChannelIsRemoved() = reactionWorld {
        val gate = hold(this)
        tap("👍", 3)
        tap("🎉", 3)
        messages.removeChannels(listOf(channel))
        conversationDao.rows.value = emptyList()
        gate.complete(Unit)
        settle()
        assertEquals(listOf("PUT 3 👍"), server.sent)
        assertEquals("the late answer stores nothing", emptyList<Any>(), dao.messages.value)
        assertNull(feed.notice.value)
    }

    @Test
    fun aQueuedToggleIsNeverSentAfterSignOut() = reactionWorld {
        val gate = hold(this)
        tap("👍", 3)
        tap("🎉", 3)
        signOut()
        tokens.save(Tokens("other", "other"))
        gate.complete(Unit)
        settle()
        assertEquals(listOf("PUT 3 👍"), server.sent)
        assertNull(messages.reactions.next(channel))
        assertNull(feed.notice.value)
    }

    /** The session has ended, and its clean-up has not run yet. */
    @Test
    fun aTapGoesOutInNoOtherSignIn() = reactionWorld {
        val gate = hold(this)
        tap("👍", 3)
        tap("🎉", 3)
        tokens.save(null)
        tokens.save(Tokens("other", "other"))
        gate.complete(Unit)
        settle()
        assertEquals(listOf("PUT 3 👍"), server.sent)
    }

    /** `mine` is of the reader: nothing of the last one's stays. */
    @Test
    fun theNextAccountSeesItsOwnMine() = reactionWorld(before = { react(ME, "👍", 3) }) {
        hear(server.react(ME, "🎉", 3))
        assertEquals("👍1* 🎉1*", chips(3))
        signOut()
        tokens.save(Tokens("other", "other"))
        // As the server tells the next reader.
        api.server[2] = api.server[2].copy(reactions = api.server[2].reactions!!.map { it.copy(mine = false) })
        messages.refreshLatest(channel)
        testAdvance(1)
        assertEquals(listOf("👍1 🎉1", "👍1 🎉1"), listOf(chips(3), stored(3)))
    }

    /** Neither is an end: the reader tapped it. */
    @Test
    fun leavingTheFeedKeepsWhatWasTapped() = reactionWorld {
        val gate = hold(this)
        tap("👍", 3)
        tap("🎉", 3)
        feed.noteHidden()
        gate.complete(Unit)
        settle()
        assertEquals(listOf("PUT 3 👍", "PUT 3 🎉"), server.sent)
        assertEquals("👍1* 🎉1*", stored(3))
    }

    @Test
    fun aLeaveThatFailedKeepsTheTaps() = reactionWorld {
        val gate = hold(this)
        tap("👍", 3)
        tap("🎉", 3)
        assertFalse(messages.leaveChannel(channel) { _, _ -> false })
        gate.complete(Unit)
        settle()
        assertEquals("👍1* 🎉1*", chips(3))
    }

    // Room.

    @Test
    fun theAnswerStandsWhenRoomFails() = reactionWorld {
        dao.reactionsFailure = IOException("disk full")
        tap("👍", 3)
        settle()
        assertEquals(listOf("👍1*", ""), listOf(chips(3), stored(3)))
        assertNull(feed.notice.value)
        dao.reactionsFailure = null
        hear(server.react(BOB, "🎉", 2))
        assertEquals("with the next write", "👍1*", stored(3))
    }

    @Test
    fun aTapGoesOutWhenRoomCannotSayWhetherTheChannelTakesIt() = reactionWorld {
        tap("👍", 3)
        settle()
        conversationDao.beforeObserveChannel = { throw IOException("Room") }
        tap("👍", 3)
        settle()
        assertEquals(listOf("PUT 3 👍", "DELETE 3 👍"), server.sent)
    }

    @Test
    fun aReadAgainThatRoomCannotStoreIsNotAskedForEver() = reactionWorld {
        assertTrue(ReactionRepository.READ_TRIES > 1)
        val before = reads
        server.losesAnswer = true
        dao.upsertFailure = IOException("disk full")
        tap("👍", 3)
        settle()
        assertEquals("👍1*", chips(3))
        assertEquals(before + 1, reads)
    }
}
