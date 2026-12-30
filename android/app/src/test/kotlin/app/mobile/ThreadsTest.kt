package app.mobile

import app.mobile.chats.LiveMessageKind
import app.mobile.chats.OpenThread
import app.mobile.chats.ThreadFailure
import app.mobile.chats.ThreadState
import app.mobile.realtime.ConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** An open thread (UL-600): every event in every state, as in the table of the ticket. */
class ThreadsTest {
    private val OpenThread.now get() = state.value

    // Reading.

    @Test
    fun theThreadIsReadInOrderPageByPage() = threadWorld(count = 120) {
        val thread = open()
        assertEquals(replyBodies(1..50), thread.now.bodies())
        assertEquals("m1", thread.now.root?.body)
        assertTrue(thread.now.hasMore)
        assertEquals(listOf(0 to 50), api.asked)

        thread.loadMore()
        settle()
        thread.loadMore()
        settle()
        assertEquals(replyBodies(1..120), thread.now.bodies())
        assertEquals(false, thread.now.hasMore)
        assertEquals(listOf(0 to 50, 50 to 50, 100 to 50), api.asked)
        thread.loadMore()
        settle()
        assertEquals(3, api.asked.size)
    }

    @Test
    fun theEndIsReadAcrossPages() = threadWorld(count = 270) {
        val thread = open()
        thread.loadToEnd()
        settle()
        assertEquals(replyBodies(1..270), thread.now.bodies())
        assertEquals(listOf(0 to 50, 50 to 100, 150 to 100, 250 to 100), api.asked)
    }

    /** Asking on would never end. */
    @Test
    fun aPageThatBringsNothingEndsTheThread() = threadWorld {
        api.alwaysMore = true
        val thread = open()
        assertTrue(thread.now.hasMore)
        thread.loadMore()
        settle()
        assertEquals(listOf(false, false, 3), listOf(thread.now.hasMore, thread.now.loadingMore, thread.now.replies.size))
        assertEquals(2, api.asked.size)
    }

    @Test
    fun aThreadWithoutRepliesOpensToo() = threadWorld(count = 0) {
        val thread = open()
        assertEquals("m1", thread.now.root?.body)
        assertEquals(emptyList<String>(), thread.now.bodies())
        assertEquals(1, api.asked.size)
    }

    @Test
    fun aFailedOpeningOffersAnotherTry() = threadWorld {
        for (error in listOf(IOException("offline"), httpError(500), httpError(429))) {
            api.asked.clear()
            api.failures += error
            val thread = open()
            assertEquals(ThreadFailure.NOT_LOADED, thread.now.failure)
            assertEquals(1, api.asked.size)
            assertEquals("the feed keeps its line", 3, counter())
            thread.reload()
            settle()
            assertEquals(replyBodies(1..3), thread.now.bodies())
            assertNull(thread.now.failure)
            threads.close(thread)
        }
    }

    @Test
    fun aFailedPageIsAskedForAgainOnlyByTheReader() = threadWorld(count = 60) {
        val thread = open()
        api.failures += httpError(500)
        thread.loadMore()
        settle()
        assertEquals(listOf(true, false), listOf(thread.now.moreFailed, thread.now.loadingMore))
        assertEquals(2, api.asked.size)
        thread.loadMore()
        settle()
        assertEquals(false, thread.now.moreFailed)
        assertEquals(60, thread.now.replies.size)
    }

    // Live replies.

    @Test
    fun aLiveReplyJoinsTheLoadedEndWithoutARead() = threadWorld {
        val thread = open()
        replied(4)
        replied(4)
        assertEquals(replyBodies(1..4), thread.now.bodies())
        assertEquals(1, api.asked.size)
        assertEquals(4, counter())
    }

    @Test
    fun aReplyOfAnotherThreadChangesNothingHere() = threadWorld {
        val thread = open()
        api.put(serverReply(1, root = 2), root = 2)
        hear(serverReply(1, root = 2), count = 1)
        assertEquals(replyBodies(1..3), thread.now.bodies())
        assertEquals(listOf(3, 1, null), listOf(counter(1), counter(2), counter(3)))
    }

    @Test
    fun aLiveReplyWaitsBehindThePagesThatAreNotLoaded() = threadWorld(count = 60) {
        val thread = open()
        replied(61)
        settle()
        assertEquals(replyBodies(1..50), thread.now.bodies())
        assertEquals(61, thread.now.newestKnown)
        assertEquals(1, api.asked.size)
    }

    @Test
    fun aGapIsReadFromTheFirstHoleOnce() = threadWorld {
        val thread = open()
        replied(4, heard = false)
        replied(5, heard = false)
        val gate = hold()
        (6..8).forEach { replied(it) }
        assertEquals(listOf(0 to 50, 3 to 100), api.asked)
        release(gate)
        settle()
        assertEquals(replyBodies(1..8), thread.now.bodies())
        assertTrue(api.asked.toString(), api.asked.size <= 3)
    }

    /** Its edit came first and is not kept: the page that has it failed. */
    @Test
    fun anOldCopyAfterANewerOneWaitsForARead() = threadWorld {
        val thread = open()
        api.put(serverReply(4))
        api.put(serverReply(5, body = "edited", version = 2))
        api.failures += httpError(500)
        hear(serverReply(5, body = "edited", version = 2))
        hear(serverReply(4), count = 4)
        hear(serverReply(5), count = 5)
        assertEquals(replyBodies(1..3), thread.now.bodies())
        settle()
        assertEquals(replyBodies(1..4) + "edited", thread.now.bodies())
    }

    @Test
    fun aGapThatTheServerDoesNotFillIsAskedForOnce() = threadWorld {
        val thread = open()
        hear(serverReply(9), count = 9)
        settle()
        assertEquals(replyBodies(1..3), thread.now.bodies())
        assertEquals(2, api.asked.size)
    }

    @Test
    fun theHigherVersionWinsAndADeletionIsFinal() = threadWorld {
        val thread = open()
        hear(serverReply(1, body = "second", version = 3))
        hear(serverReply(1, body = "first", version = 2))
        hear(serverReply(2, version = 2, deleted = true))
        hear(serverReply(2, body = "back", version = 5))
        assertEquals(listOf("second", "–", "reply 3"), thread.now.bodies())
        assertEquals(3, counter())
    }

    @Test
    fun aReplyDuringTheFirstReadIsNotLost() = threadWorld {
        val gate = hold()
        val thread = open(settles = false)
        replied(4)
        assertTrue(thread.now.loading)
        release(gate)
        settle()
        assertEquals(replyBodies(1..4), thread.now.bodies())
    }

    @Test
    fun aPageThatIsOlderThanAnEventDoesNotBringTheOldTextBack() = threadWorld(count = 60) {
        val gate = hold()
        val thread = open(settles = false)
        hear(serverReply(2, body = "new", version = 2))
        hear(serverReply(3, version = 2, deleted = true))
        release(gate)
        assertEquals(listOf("reply 1", "new", "–"), thread.now.bodies().take(3))

        val next = hold()
        thread.loadMore()
        now()
        hear(serverReply(55, body = "new", version = 2))
        hear(serverReply(1, body = "newer", version = 2))
        release(next)
        assertEquals(listOf("newer", "new"), listOf(thread.now.bodies()[0], thread.now.bodies()[54]))
    }

    @Test
    fun tooManyChangesDuringAReadRepeatIt() = threadWorld {
        val gate = hold()
        val thread = open(settles = false)
        (1..OpenThread.HELD_LIMIT + 1).forEach { hear(serverReply(1000 + it, version = 2)) }
        release(gate)
        assertTrue("that page is not used", thread.now.loading)
        settle()
        assertEquals(replyBodies(1..3), thread.now.bodies())
    }

    // The root.

    private suspend fun ThreadWorld.hearRoot(body: String, version: Int, deleted: Boolean = false) {
        val old = base.api.server[0]
        val now = old.copy(body = if (deleted) "" else body, version = version, deletedAt = old.createdAt.takeIf { deleted }, reactions = null, thread = null, tasks = null)
        base.messages.receiveLive(if (deleted) LiveMessageKind.DELETED else LiveMessageKind.UPDATED, now)
        now()
    }

    @Test
    fun theRootFollowsItsEventsAndKeepsItsThreadWhenDeleted() = threadWorld {
        val thread = open()
        hearRoot("edited", version = 2)
        assertEquals(listOf("edited", 3), listOf(thread.now.root?.body, thread.now.root?.threadReplyCount))
        hearRoot("", version = 3, deleted = true)
        hearRoot("back", version = 4)
        assertEquals(listOf(true, 3), listOf(thread.now.root?.deleted, thread.now.replies.size))
        assertEquals(3, counter())
    }

    @Test
    fun anEditOfTheRootDuringTheFirstReadStays() = threadWorld {
        val gate = hold()
        val thread = open(settles = false)
        hearRoot("edited", version = 2)
        release(gate)
        assertEquals(listOf("edited", 3), listOf(thread.now.root?.body, thread.now.root?.threadReplyCount))
    }

    /** No event of it needs to come: the answer says it. */
    @Test
    fun theReadersOwnEditOfTheRootShowsHere() = threadWorld {
        base.api.server[0] = base.api.server[0].copy(authorId = ME)
        base.messages.refreshLatest(base.channel)
        val thread = open()
        base.messages.edit("$ME", base.api.server[0].clientMsgId.toString(), "mine")
        now()
        assertEquals("mine", thread.now.root?.body)
    }

    // The connection.

    @Test
    fun aReconnectReadsTheThreadAgainAndWhatFollows() = threadWorld {
        val thread = open()
        connection(ConnectionState.RECONNECTING)
        api.put(serverReply(1, body = "edited", version = 2))
        (4..130).forEach { api.put(serverReply(it)) }
        settle()
        assertEquals("nothing is asked without a connection", 1, api.asked.size)
        connection(ConnectionState.SYNCING)
        settle()
        assertEquals("events come from here on", 3, api.asked.size)
        connection(ConnectionState.CONNECTED)
        settle()
        assertEquals(listOf("edited") + replyBodies(2..130), thread.now.bodies())
        assertEquals(listOf(0 to 50, 0 to 100, 100 to 100), api.asked)
        assertEquals(false, thread.now.loadingMore)
    }

    @Test
    fun aReconnectReadsNoFurtherThanTheReaderWas() = threadWorld(count = 300) {
        val thread = open()
        reconnect()
        settle()
        assertEquals(100, thread.now.replies.size)
        assertEquals(listOf(0 to 50, 0 to 100), api.asked)
    }

    @Test
    fun aLongAbsenceIsReadWithinReason() = threadWorld {
        val thread = open()
        connection(ConnectionState.OFFLINE)
        (4..900).forEach { api.put(serverReply(it)) }
        connection(ConnectionState.CONNECTED)
        settle()
        assertEquals(500, thread.now.replies.size)
        assertEquals(listOf(true, false), listOf(thread.now.hasMore, thread.now.loadingMore))
    }

    @Test
    fun manyReconnectsDuringAReadCostOneMore() = threadWorld {
        val thread = open()
        val gate = hold()
        reconnect()
        assertEquals(2, api.asked.size)
        api.put(serverReply(2, body = "edited", version = 2))
        repeat(5) { reconnect() }
        assertEquals(2, api.asked.size)
        release(gate)
        settle()
        assertEquals(3, api.asked.size)
        assertEquals("edited", thread.now.bodies()[1])
    }

    @Test
    fun aFailedCatchUpWaitsLongerEachTimeAndNotLessThanTheServerSays() = threadWorld {
        val thread = open()
        api.failure = { httpError(500) }
        reconnect()
        assertEquals(2, api.asked.size)
        for ((pause, reads) in listOf(999L to 2, 1L to 3, 1_999L to 3, 1L to 4)) {
            base.testAdvance(pause)
            assertEquals(reads, api.asked.size)
        }
        assertEquals("what is here stays", replyBodies(1..3), thread.now.bodies())
        api.failure = { httpError(429, """{"code":"rate_limited","retryAfterMs":30000}""") }
        base.testAdvance(4_000)
        assertEquals(5, api.asked.size)
        base.testAdvance(29_999)
        assertEquals(5, api.asked.size)
        api.failure = null
        base.testAdvance(1)
        assertEquals(6, api.asked.size)
        settle()
        assertEquals(6, api.asked.size)
    }

    @Test
    fun aChangeDuringACatchUpOutlivesItsPage() = threadWorld {
        val thread = open()
        val gate = hold()
        reconnect()
        hear(serverReply(1, body = "new", version = 2))
        hear(serverReply(2, version = 2, deleted = true))
        release(gate)
        assertEquals(listOf("new", "–", "reply 3"), thread.now.bodies())
    }

    @Test
    fun aCatchUpThatFailedWaitsForTheConnection() = threadWorld {
        val thread = open()
        api.failures += httpError(500)
        reconnect()
        connection(ConnectionState.OFFLINE)
        settle()
        assertEquals(2, api.asked.size)
        connection(ConnectionState.CONNECTED)
        settle()
        assertEquals(3, api.asked.size)
        assertEquals(replyBodies(1..3), thread.now.bodies())
    }

    @Test
    fun anOutageIsNoFlood() = threadWorld {
        open()
        api.failure = { IOException("offline") }
        reconnect()
        base.testAdvance(600_000)
        assertTrue(api.asked.size.toString(), api.asked.size in 15..17)
    }

    @Test
    fun aFailedOpeningIsAskedForOnTheNextConnection() = threadWorld {
        connection(ConnectionState.OFFLINE)
        api.failures += IOException("offline")
        val thread = open()
        assertEquals(ThreadFailure.NOT_LOADED, thread.now.failure)
        connection(ConnectionState.CONNECTED)
        settle()
        assertEquals(replyBodies(1..3), thread.now.bodies())
    }

    // Refusals.

    @Test
    fun aMissingMessageHidesItsThreadAndItsLineOnly() = threadWorld {
        api.put(serverReply(1, root = 2), root = 2)
        base.messages.refreshLatest(base.channel)
        val thread = open()
        // The feed asks for the rows at once, which would show the line again.
        val pages = base.holdPages()
        api.failure = ::noMessage
        reconnect()
        assertEquals(ThreadFailure.NOT_AVAILABLE, thread.now.failure)
        assertNull(thread.now.root)
        assertEquals(emptyList<String>(), thread.now.bodies())
        assertEquals(listOf(null, 1), listOf(counter(1), counter(2)))
        assertEquals(listOf(0, null), listOf(row().threadReplyCount, row().threadJson))
        // Still nothing of what is heard before a read.
        hear(serverReply(5), count = 5)
        assertNull(counter())
        assertEquals(false, base.messages.reactions.isRefused(base.channel))

        base.api.afterList = null
        pages.complete(Unit)
        base.messages.refreshLatest(base.channel)
        now()
        assertEquals(5, counter())
        api.failure = null
        reconnect()
        settle()
        assertEquals(replyBodies(1..3), thread.now.bodies())
    }

    @Test
    fun aRefusalOfTheChannelHidesEveryLineUntilItIsRead() = threadWorld {
        for (refusal in listOf(::noChannel, { httpError(403, """{"code":"channel.forbidden"}""") })) {
            api.failure = null
            base.api.listFailure = null
            base.messages.refreshLatest(base.channel)
            val thread = open()
            assertEquals(3, counter())
            api.failure = refusal
            base.api.listFailure = refusal
            reconnect()
            assertEquals(listOf(ThreadFailure.NOT_AVAILABLE, null, null), listOf(thread.now.failure, thread.now.root, counter()))
            assertEquals("not in the next process either", 0, row().threadReplyCount)
            assertTrue(base.messages.reactions.isRefused(base.channel))
            val asked = api.asked.size
            settle()
            assertEquals("nobody asks again by itself", asked, api.asked.size)

            api.failure = null
            base.api.listFailure = null
            base.messages.refreshLatest(base.channel)
            settle()
            assertEquals(3, counter())
            assertEquals(replyBodies(1..3), thread.now.bodies())
            threads.close(thread)
        }
    }

    /** The feed, a jump or a reaction hears it first. */
    @Test
    fun aRefusalThatTheFeedHearsEmptiesTheThread() = threadWorld {
        val thread = open()
        val gate = hold()
        reconnect()
        base.api.listFailure = ::noChannel
        runCatching { base.messages.refreshLatest(base.channel) }
        now()
        assertEquals(listOf(ThreadFailure.NOT_AVAILABLE, null), listOf(thread.now.failure, thread.now.root))
        // Asked for before the refusal.
        release(gate)
        assertNull(thread.now.root)
        hear(serverReply(4), count = 4)
        assertNull(thread.now.root)
        assertNull(counter())

        base.api.listFailure = null
        base.messages.refreshLatest(base.channel)
        settle()
        assertEquals("shown again with the channel", 3, thread.now.replies.size)
    }

    @Test
    fun aRefusalOlderThanAnAccessIsAskedForAgain() = threadWorld {
        for (refusal in listOf(::noMessage, ::noChannel)) {
            api.asked.clear()
            val gate = hold()
            api.failures += refusal()
            val thread = open(settles = false)
            base.comeBack()
            release(gate)
            settle()
            if (base.channel in base.messages.closedChannels) {
                assertEquals("not while the channel is closed", 1, api.asked.size)
                base.messages.refreshLatest(base.channel)
                settle()
            }
            assertEquals(replyBodies(1..3), thread.now.bodies())
            assertEquals(2, api.asked.size)
            assertEquals(3, counter())
            threads.close(thread)
        }
    }

    /** Nothing else asked, so only the thread can tell the feed. */
    @Test
    fun aRefusalOfTheChannelThatOnlyTheThreadHearsReachesTheFeed() = threadWorld {
        base.api.listFailure = ::noChannel
        api.failure = ::noChannel
        val thread = open()
        assertEquals(ThreadFailure.NOT_AVAILABLE, thread.now.failure)
        assertTrue(base.messages.reactions.isRefused(base.channel))
        assertNull(counter())

        // Opened while the channel is refused already.
        val asked = api.asked.size
        val other = open()
        assertNull(other.now.root)
        assertEquals("not asked for", asked, api.asked.size)
        base.api.listFailure = null
        api.failure = null
        base.messages.refreshLatest(base.channel)
        settle()
        assertEquals(listOf(3, 3), listOf(thread.now.replies.size, other.now.replies.size))
        assertEquals(3, counter())
    }

    /** The root had no replies to tell of. The first one comes later. */
    @Test
    fun aReadOfARootWithoutRepliesEndsItsRefusalToo() = threadWorld(count = 0) {
        api.failures += noMessage()
        val thread = open()
        thread.reload()
        settle()
        assertEquals("m1", thread.now.root?.body)
        replied(1)
        assertEquals("no other read", 2, api.asked.size)
        assertEquals(1, counter())
    }

    /** The line goes at once, and the rows are read again, which tells what is there. */
    @Test
    fun aMissingMessageIsLookedForInTheFeed() = threadWorld {
        base.feed.noteVisibleSeqs(setOf(1L, 2L, 3L))
        settle()
        api.failures += noMessage()
        val reads = base.reads
        open()
        assertTrue(base.reads > reads)
        assertEquals(3, counter())
    }

    @Test
    fun aRefusalOlderThanAReplyOrAReconnectIsAskedForAgain() = threadWorld {
        for (news in listOf<suspend () -> Unit>({ replied(4) }, { reconnect() })) {
            val gate = hold()
            api.failures += noMessage()
            val thread = open(settles = false)
            news()
            release(gate)
            settle()
            assertEquals(replyBodies(1..4), thread.now.bodies())
            threads.close(thread)
        }
    }

    @Test
    fun aRefusalInABusyChannelIsNoLoop() = threadWorld {
        api.failure = ::noMessage
        var gate = hold()
        val thread = open(settles = false)
        repeat(20) {
            val next = hold()
            base.comeBack()
            gate.complete(Unit)
            now()
            gate = next
        }
        release(gate)
        settle()
        assertEquals(ThreadFailure.NOT_AVAILABLE, thread.now.failure)
        assertTrue(api.asked.size.toString(), api.asked.size <= OpenThread.OUTDATED_TRIES + 1)
    }

    // The end.

    @Test
    fun aRemovedChannelEmptiesItsThread() = threadWorld {
        val thread = open()
        val gate = hold()
        reconnect()
        base.messages.removeChannels(listOf(base.channel))
        now()
        assertEquals(listOf(ThreadFailure.NOT_AVAILABLE, null), listOf(thread.now.failure, thread.now.root))
        release(gate)
        assertNull(thread.now.root)
    }

    /** The thread was read again after a refusal of the channel, which is still known when the channel goes. */
    @Test
    fun aChannelRemovedAfterARefusalEmptiesItsThread() = threadWorld {
        base.api.listFailure = ::noChannel
        runCatching { base.messages.refreshLatest(base.channel) }
        base.api.listFailure = null
        base.messages.refreshLatest(base.channel)
        val thread = open()
        assertEquals(3, thread.now.replies.size)
        // The removal may be heard before the refusal is forgotten.
        thread.noteChannel(base.messages.reactions.refusedAt(base.channel), removed = true)
        assertEquals(listOf(ThreadFailure.NOT_AVAILABLE, null), listOf(thread.now.failure, thread.now.root))
    }

    @Test
    fun aSignOutEndsTheThread() = threadWorld {
        val thread = open()
        val gate = hold()
        reconnect()
        base.tokens.signIns.change {
            threads.onSignOut()
            base.messages.onSignOut()
            base.tokens.save(null)
        }
        assertNull(thread.now.root)
        assertNull(threads.open(base.channel, rootId))
        release(gate)
        settle()
        assertNull(thread.now.root)
        assertEquals(2, api.asked.size)
        hear(serverReply(4), count = 4)
        assertNull(thread.now.root)
    }

    /** The session ended by itself, or another account signed in: no hook need have run. */
    @Test
    fun anAnswerOfAnotherSignInIsDropped() = threadWorld {
        val gate = hold()
        val thread = open(settles = false)
        base.tokens.save(null)
        base.tokens.save(app.mobile.auth.Tokens("other", "other"))
        release(gate)
        assertEquals(1, api.asked.size)
        hear(serverReply(4), count = 4)
        assertEquals("nothing stays, and nothing comes", ThreadState(failure = ThreadFailure.NOT_AVAILABLE), thread.now)
    }

    @Test
    fun aClosedThreadHearsAndAsksNothing() = threadWorld {
        val gate = hold()
        val thread = open(settles = false)
        threads.close(thread)
        release(gate)
        reconnect()
        hear(serverReply(4), count = 4)
        settle()
        assertTrue(thread.now.loading)
        assertEquals(1, api.asked.size)
        assertEquals("the feed hears it", 4, counter())
    }

    @Test
    fun twoWindowsHaveTheirOwnThreads() = threadWorld {
        val first = open()
        val second = open()
        replied(4)
        threads.close(first)
        replied(5)
        assertEquals(listOf(4, 5), listOf(first.now.replies.size, second.now.replies.size))
    }
}
