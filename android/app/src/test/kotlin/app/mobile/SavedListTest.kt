package app.mobile

import app.mobile.chats.ChannelAsk
import app.mobile.api.models.MessagesList200ResponseMessagesInnerForwarded
import app.mobile.chats.SavedNotice.Kind
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.previewBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import java.io.IOException
import java.util.UUID
import kotlin.random.Random

/** The "Saved" list of the workspace (UL-606). The rules are those of `SavedMessagesLiveTests.swift`. */
class SavedListTest {
    private fun SavedWorld.saves(vararg seqs: Long) = seqs.forEach { server.set(it, on = true) }

    private fun limited(millis: Long) = httpError(429, """{"retryAfterMs":$millis}""")

    @Test
    fun theListHasTheNewestSaveFirstWithItsConversation() = savedWorld {
        saves(1, 101, 3)
        val next = hold()
        openList()
        assertNull(rows())
        assertTrue(list!!.loading)
        answer(next)
        assertEquals(listOf(3L, 101L, 1L), rows())
        assertFalse(list!!.loading || list!!.failed || list!!.hasOlder)
        val (channel, direct) = list!!.entries!!
        assertEquals("general" to ConversationKind.CHANNEL, channel.channelName to channel.kind)
        assertEquals(null to ConversationKind.DIRECT, direct.channelName to direct.kind)
        // Opened twice while it is read.
        repeat(2) { openList() }
        answerAll()
        assertEquals(2, server.count("list"))
    }

    @Test
    fun aForwardedMessageKeepsTheTextOfTheOriginalAfterAnEdit() = savedWorld {
        val row = server.row(1)
        server.messages[0] = row.copy(body = "", forwarded = MessagesList200ResponseMessagesInnerForwarded(body = "original", channelId = DM, createdAt = row.createdAt, messageId = idOf("original")))
        saves(1)
        openList()
        // An event says nothing of the original.
        hearAgain(server.row(1).copy(version = 2, forwarded = null))
        assertEquals("original", list!!.entries!!.single().message.previewBody())
    }

    @Test
    fun olderPagesAreAddedOnce() = savedWorld {
        server.pageSize = 2
        saves(1, 2, 3, 4, 101)
        openList()
        assertEquals(listOf(101L, 4L), rows())
        assertTrue(list!!.hasOlder)
        val next = hold()
        repeat(2) { saved.loadOlder() }
        now()
        assertTrue(list!!.loadingOlder)
        assertFalse(list!!.loading)
        answer(next)
        assertEquals(listOf(101L, 4L, 3L, 2L), rows())
        assertEquals(next + 1, server.asked.size)
        server.holds = false
        // Its rows stay when one fails, and it can be asked for again.
        server.failures += IOException()
        saved.loadOlder()
        now()
        assertTrue(list!!.olderFailed)
        assertFalse(list!!.failed)
        saved.loadOlder()
        now()
        assertEquals(listOf(101L, 4L, 3L, 2L, 1L), rows())
        assertFalse(list!!.hasOlder || list!!.olderFailed)
        val asked = server.asked.size
        saved.loadOlder()
        now()
        assertEquals(asked, server.asked.size)
    }

    /** UL-1122: an older page confirms nothing, and its failure is no word on the rows either. */
    @Test
    fun anOlderPageThatFailsWithoutAConnectionTakesNothing() = savedWorld {
        server.pageSize = 2
        saves(1, 2, 3)
        openList()
        disconnect()
        server.failures += IOException()
        saved.loadOlder()
        now()
        assertTrue(list!!.olderFailed)
        assertEquals(listOf(3L, 2L), rows())
    }

    /** UL-1122: nothing is on its way while the server wants to rest. */
    @Test
    fun aListThatIsHiddenDuringAPauseSaysThatItFailed() = savedWorld {
        saves(1)
        openList()
        disconnect()
        server.writes += limited(20_000) to false
        set(2, on = true)
        connect()
        later(1_999)
        assertEquals(listOf(1L), rows())
        later(1)
        assertEquals(listOf(null, true, false), list!!.let { listOf(it.entries, it.failed, it.loading) })
        later(20_000)
        assertEquals(listOf(1L), rows())
    }

    @Test
    fun aReconnectReadsTheSamePageSpan() = savedWorld {
        server.pageSize = 2
        saves(1, 2, 3, 4, 101)
        openList()
        saved.loadOlder()
        now()
        disconnect()
        saves(102)
        val next = hold()
        connect()
        assertEquals(listOf(101L, 4L, 3L, 2L), rows())
        // "Show older" waits for it.
        saved.loadOlder()
        now()
        assertTrue(list!!.loadingOlder)
        answer(next)
        assertEquals(listOf(101L, 4L, 3L, 2L), rows())
        answer(next + 1)
        assertEquals(listOf(102L, 101L, 4L, 3L), rows())
        answer(next + 2)
        assertEquals(listOf(102L, 101L, 4L, 3L, 2L, 1L), rows())
        assertEquals(listOf("list", "list older", "list older"), server.names().drop(next))
        // Without the screen nothing is read.
        saved.closeList()
        disconnect()
        connect()
        assertEquals(next + 3, server.asked.size)
    }

    /** What was asked for on the connection before may lack what happened since. */
    @Test
    fun aReconnectDoesNotWaitForTheReadBeforeIt() = savedWorld {
        saves(1)
        for (failure in listOf(null, IOException())) {
            failure?.let { server.failures += it }
            val next = hold()
            openList()
            disconnect()
            server.set(2, on = failure == null)
            connect()
            assertEquals(next + 2, server.asked.size)
            answer(next)
            assertFalse(list!!.failed)
            assertTrue(list!!.loading)
            answer(next + 1)
            assertEquals(if (failure == null) listOf(2L, 1L) else listOf(1L), rows())
        }
    }

    @Test
    fun aFailedReloadKeepsTheRowsAndTheNextOneReadsTheWholeSpan() = savedWorld {
        server.pageSize = 2
        saves(1, 2, 3, 4)
        openList()
        saved.loadOlder()
        now()
        server.failures += httpError(503)
        openList()
        assertEquals(listOf(4L, 3L, 2L, 1L), rows())
        assertTrue(list!!.failed)
        later(3_600_000)
        val asked = server.asked.size
        openList()
        assertEquals(listOf("list", "list older"), server.names().drop(asked))
        assertFalse(list!!.failed)
    }

    @Test
    fun aWorkspaceThatIsRefusedShowsNothing() = savedWorld {
        saves(1)
        openList()
        server.failures += httpError(404, """{"code":"workspace.not_found"}""")
        openList()
        assertNull(rows())
        assertTrue(list!!.failed)
        openList()
        assertEquals(listOf(1L), rows())
    }

    @Test
    fun aRecoveredServerIsAskedOnceMore() = savedWorld {
        saves(1)
        server.failures += httpError(503)
        openList()
        saved.recovered("team")
        now()
        assertEquals(listOf(1L), rows())
        server.failures += httpError(503)
        val next = hold()
        openList()
        saved.recovered("team")
        server.holds = false
        answer(next)
        assertFalse(list!!.failed)
        assertEquals(4, server.count("list"))
    }

    @Test
    fun aPauseHoldsBackTheConnectionAndNotTheReader() = savedWorld {
        saves(1)
        openList()
        server.failures += limited(20_000)
        openList()
        assertTrue(list!!.failed)
        disconnect()
        connect()
        assertEquals(2, server.count("list"))
        openList()
        assertEquals(3, server.count("list"))
        assertFalse(list!!.failed)
        later(3_600_000)
        assertEquals(3, server.count("list"))
        // Asked for behind an older page that gets one.
        server.pageSize = 1
        saves(2)
        openList()
        server.failures += limited(20_000)
        val next = hold()
        saved.loadOlder()
        now()
        openList()
        server.holds = false
        answer(next)
        assertEquals("list", server.names().last())
        assertEquals(listOf(2L), rows())
    }

    // Removing.

    @Test
    fun aRowStaysUntilTheServerHasRemovedIt() = savedWorld {
        saves(1, 2)
        openList()
        open()
        val next = hold()
        set(1, on = false, fromList = true)
        assertEquals(listOf(2L, 1L), rows())
        assertEquals(listOf(false, true), list!!.entries!!.map { it.isRemoving })
        assertEquals(false, mark(1))
        answer(next)
        assertEquals(listOf(2L), rows())
        answerAll()
        assertEquals(listOf(2L), rows())
        server.writes += httpError(400) to false
        set(2, on = false, fromList = true)
        assertEquals(listOf(2L), rows())
        assertEquals(listOf(false), list!!.entries!!.map { it.isRemoving })
        assertEquals(listOf(Kind.REMOVE_FAILED), notices)
    }

    @Test
    fun aLostRemovalKeepsTheRowUntilARead() = savedWorld {
        saves(1, 2)
        openList()
        server.writes += IOException() to true
        val next = hold()
        set(1, on = false, fromList = true)
        answer(next)
        assertEquals(listOf(2L, 1L), rows())
        assertEquals(listOf(false, true), list!!.entries!!.map { it.isRemoving })
        answer(next + 1)
        assertEquals(listOf(2L), rows())
        server.holds = false
        server.writes += IOException() to true
        server.failures += IOException()
        set(2, on = false, fromList = true)
        // Not known: the row is still there, and can be pressed again.
        assertEquals(listOf(2L), rows())
        assertEquals(listOf(false), list!!.entries!!.map { it.isRemoving })
        assertEquals(listOf(Kind.UNCLEAR), notices)
        openList()
        assertEquals(emptyList<Long>(), rows())
    }

    @Test
    fun aRemovalIsNotUndoneByAReadThatStartedBeforeIt() = savedWorld {
        saves(1, 2)
        openList()
        val next = hold()
        openList()
        set(1, on = false, fromList = true)
        answer(next + 1)
        assertEquals(listOf(2L), rows())
        answer(next)
        assertEquals(listOf(2L), rows())
        // Nor by a page that was asked for while it was out.
        server.isSlow = true
        set(2, on = false)
        openList()
        answer(next + 2)
        answer(next + 3)
        assertEquals(emptyList<Long>(), rows())
    }

    @Test
    fun aRemovalIsUndoneByOneThatStartedAfter() = savedWorld {
        saves(1, 2)
        openList()
        set(1, on = false, fromList = true)
        assertEquals(listOf(2L), rows())
        // Saved again on another device.
        server.set(1, on = true)
        openList()
        assertEquals(listOf(1L, 2L), rows())
        assertEquals(true, mark(1))
    }

    @Test
    fun theFeedAndTheListKnowTheSame() = savedWorld {
        saves(1)
        openList()
        assertEquals(true, mark(1))
        assertNull(mark(2))
        open()
        set(1, on = false)
        assertEquals(emptyList<Long>(), rows())
        // Removed on another device, heard of by the channel's read alone.
        saves(2)
        openList()
        server.set(2, on = false)
        disconnect()
        saved.closeList()
        connect()
        // Nobody looks at the rows, and nothing confirms them (UL-1122).
        assertNull(rows())
        openList()
        assertEquals(emptyList<Long>(), rows())
    }

    // What happens to the messages.

    @Test
    fun aLiveEditReplacesTheSavedCopyByVersion() = savedWorld {
        saves(1, 2)
        openList()
        val old = server.row(1)
        somebodyEdits(1, "new")
        assertEquals(listOf("m2", "new"), bodies())
        hearAgain(old)
        assertEquals(listOf("m2", "new"), bodies())
        // An edit during a read is over its answer, also of a page that is not here yet.
        server.pageSize = 1
        openList()
        val next = hold()
        saved.loadOlder()
        now()
        somebodyEdits(1, "newer")
        answer(next)
        assertEquals(listOf("m2", "newer"), bodies())
    }

    @Test
    fun aDeletedMessageBecomesATombstone() = savedWorld {
        saves(1, 2)
        openList()
        val next = hold()
        openList()
        val old = server.row(1)
        somebodyDeletes(1)
        assertEquals(listOf("m2", "–"), bodies())
        answer(next)
        hearAgain(old)
        assertEquals(listOf("m2", "–"), bodies())
        server.holds = false
        set(1, on = false, fromList = true)
        assertEquals(listOf("m2"), bodies())
    }

    // The channel is lost.

    @Test
    fun aLostChannelsEntriesGoAndAnOlderAnswerDoesNotBringThemBack() = savedWorld {
        saves(1, 101)
        openList()
        val next = hold()
        openList()
        set(1, on = false, fromList = true)
        repeat(2) { remove() }
        assertEquals(listOf(101L), rows())
        answer(next)
        answer(next + 1)
        assertEquals(listOf(101L), rows())
        assertEquals(emptyList<Kind>(), notices)
        // Back in the channel: what was saved is there again.
        server.holds = false
        server.set(2, on = true)
        server.readable += CHANNEL
        channelsApi.directMessages = { listOf(directMessage("Ada").copy(channelId = CHANNEL)) }
        val lists = server.count("list")
        repeat(2) { conversations.refresh("team") }
        now()
        assertEquals(listOf(2L, 101L), rows())
        assertEquals(lists + 1, server.count("list"))
    }

    @Test
    fun aRefusedChannelsEntriesHideUntilAListAskedLaterHasThem() = savedWorld {
        saves(1, 101)
        openList()
        val next = hold()
        openList()
        messages.noteRefused(channel, ChannelAsk.Page)
        now()
        assertEquals(listOf(101L), rows())
        answer(next)
        assertEquals(listOf(101L), rows())
        assertEquals(next + 1, server.asked.size)
        // It can be read again: the list is asked for once.
        server.holds = false
        messages.refreshLatest(channel)
        now()
        assertEquals(listOf(101L, 1L), rows())
        assertEquals(next + 2, server.asked.size)
        repeat(3) { messages.refreshLatest(channel); now() }
        assertEquals(next + 2, server.asked.size)
        // Not before it can be read, and once also when that read fails.
        messages.noteRefused(channel, ChannelAsk.Page)
        now()
        saved.close(channel)
        now()
        assertEquals(next + 2, server.asked.size)
        server.failures += IOException()
        repeat(3) { messages.refreshLatest(channel); now() }
        assertEquals(listOf(101L), rows())
        assertEquals(next + 3, server.asked.size)
    }

    /** The server may list what it lets nobody read yet: only a read of the messages opens a channel. */
    @Test
    fun aListAskedAfterARefusalDoesNotShowTheRowsOfAClosedChannel() = savedWorld {
        saves(1, 101)
        // No newer refusal, after which the list would be asked for again.
        api.accessAnswer = { IOException("offline") }
        messages.noteRefused(channel, ChannelAsk.Page)
        openList()
        assertEquals(listOf(101L), rows())
        assertTrue(list!!.hidesClosed)
        val asked = server.asked.size
        messages.refreshLatest(channel)
        now()
        assertEquals(listOf(101L, 1L), rows())
        assertFalse(list!!.hidesClosed)
        assertEquals("they were kept", asked, server.asked.size)
    }

    /** The feed's own reads go through, and the ledger knows it. */
    @Test
    fun aRefusalOfTheSavesAloneHidesTheRowsUntilTheListIsReadAgain() = savedWorld {
        saves(1, 101)
        openList()
        val next = hold()
        server.failures += httpError(403)
        open()
        messages.refreshLatest(channel)
        now()
        answer(next)
        assertFalse(messages.reactions.isRefused(channel))
        assertEquals(listOf(101L), rows())
        saved.close(channel)
        answerAll()
        assertEquals(listOf(101L, 1L), rows())
    }

    // A save while the list is open.

    @Test
    fun aSaveThatSettlesWithTheListOpenShowsThere() = savedWorld {
        saves(1)
        server.isSlow = true
        val next = hold()
        set(2, on = true)
        openList()
        answer(next + 1)
        assertEquals(listOf(1L), rows())
        answer(next)
        assertEquals(listOf("save 2", "list", "list"), server.names().drop(next))
        answer(next + 2)
        assertEquals(listOf(2L, 1L), rows())
        // What the list did not have to learn is not asked for.
        set(1, on = false)
        answerAll()
        assertEquals(listOf(2L), rows())
        assertEquals(next + 4, server.asked.size)
    }

    /** Only the end of a row of presses asks, and what settles during a read asks once more for all. */
    @Test
    fun manySavesAskForOneMoreList() = savedWorld {
        openList()
        val next = hold()
        openList()
        listOf(1L, 2L, 3L).forEach { set(it, on = true) }
        set(3, on = false)
        set(3, on = true)
        (1..3).forEach { answer(next + it) }
        assertEquals(1, server.names().drop(next).count { it == "list" })
        answerAll()
        assertEquals(listOf(3L, 2L, 1L), rows())
        assertEquals(2, server.names().drop(next).count { it == "list" })
        // A save that is taken back at once is no news for the list.
        hold()
        set(4, on = true)
        set(4, on = false)
        answerAll()
        assertEquals(listOf("save 4", "remove 4"), server.names().takeLast(2))
    }

    /** The remove that followed a save was turned down: the message is saved, and the list has not heard of it. */
    @Test
    fun aSaveBeforeARefusedRemovalShowsToo() = savedWorld {
        openList()
        hold()
        set(2, on = true)
        set(2, on = false)
        server.writes += httpError(400) to false
        answerAll()
        assertEquals(listOf(Kind.REMOVE_FAILED), notices)
        assertEquals(listOf(2L), rows())
    }

    @Test
    fun aLostSaveThatALaterReadConfirmsShowsInTheList() = savedWorld {
        openList()
        server.writes += IOException() to true
        val next = hold()
        set(2, on = true)
        answer(next)
        assertEquals(listOf("save 2", "ids general"), server.names().drop(next))
        answerAll()
        assertEquals(listOf(2L), rows())
        assertEquals(emptyList<Kind>(), notices)
        // Lost and not done: the list lacks nothing.
        server.writes += IOException() to false
        val lists = server.count("list")
        set(1, on = true)
        assertEquals(lists, server.count("list"))
        assertEquals(listOf(Kind.SAVE_FAILED), notices)
        // Lost again, and pressed again before anything was read: the new request may find it done.
        server.writes += listOf(IOException() to true, httpError(400) to false)
        hold()
        set(3, on = true)
        answer(server.asked.lastIndex)
        set(3, on = true)
        answerAll()
        assertEquals(server.all(), rows())
    }

    @Test
    fun aPauseHoldsTheListAfterASave() = savedWorld {
        openList()
        server.writes += limited(20_000) to false
        set(1, on = true)
        val before = server.count("list")
        set(2, on = true)
        assertEquals(before, server.count("list"))
        later(20_000)
        assertEquals(before + 1, server.count("list"))
        assertEquals(listOf(2L), rows())
    }

    /** The read that is out may lack the save, also when nobody saw the list as it settled. */
    @Test
    fun aListThatWasAwayWhenTheSaveSettledHasItToo() = savedWorld {
        server.isSlow = true
        val next = hold()
        openList()
        set(2, on = true)
        saved.closeList()
        answer(next + 1)
        openList()
        answerAll()
        assertEquals(listOf(2L), rows())
        // Closed: nothing is asked for.
        saved.closeList()
        val asked = server.asked.size
        set(3, on = true)
        assertEquals(asked + 1, server.asked.size)
    }

    // Another person, another workspace.

    /** An older page of the workspace before is not followed by one of the next. */
    @Test
    fun whatWaitsInAWorkspaceEndsWithIt() = savedWorld {
        server.pageSize = 1
        saves(1, 2, 3)
        openList()
        val next = hold()
        openList()
        saved.loadOlder()
        workspaces.switchTo("other")
        now()
        answer(next)
        answer(next + 1)
        assertEquals(listOf(3L), rows())
        assertEquals(next + 2, server.asked.size)
    }

    @Test
    fun aLateAnswerOfAnotherWorkspaceOrAccountIsDropped() = savedWorld {
        saves(1)
        val next = hold()
        openList()
        workspaces.switchTo("other")
        now()
        assertEquals("other", list!!.slug)
        answer(next)
        assertNull(rows())
        // The screen follows the workspace.
        answer(next + 1)
        assertEquals(listOf(1L), rows())
        saved.openList("other")
        now()
        signOut()
        assertNull(list)
        signIn("next")
        answer(next + 2)
        assertNull(rows())
    }

    @Test
    fun aListAnsweredDuringTheSignOutIsNotShown() = savedWorld {
        saves(1)
        tokens.signIns.change {
            saved.onSignOut()
            openList()
            assertEquals(listOf("list"), server.names())
            assertNull(rows())
            tokens.save(null)
        }
        now()
        assertNull(list)
    }

    // What the list says of the marks.

    @Test
    fun aWholeListTellsWhatWasRemovedElsewhere() = savedWorld {
        saves(1, 2)
        open()
        openList()
        server.set(1, on = false)
        openList()
        assertEquals(listOf(2L), rows())
        assertEquals(listOf(false, true, false, false), marks())
        server.set(2, on = false)
        openList()
        assertEquals(emptyList<Long>(), rows())
        assertEquals(listOf(false, false, false, false), marks())
    }

    @Test
    fun aListWithMorePagesTellsNothingOfWhatItLacks() = savedWorld {
        saves(1, 2)
        server.pageSize = 2
        open()
        openList()
        server.set(3, on = true)
        server.set(4, on = true)
        openList()
        assertEquals(listOf(4L, 3L), rows())
        assertTrue(list!!.hasOlder)
        assertEquals(listOf(true, true, true, true), marks())
    }

    /** Removed and saved again elsewhere: the row said so, also when newer saves push it off the page that is read. */
    @Test
    fun aRowOfANewerListOutlivesItsPage() {
        // Whether an older list, or the feed, had said that it is not saved.
        for (isListed in listOf(true, false)) savedWorld {
            server.pageSize = 2
            if (isListed) saves(1)
            open()
            openList()
            server.set(1, on = false)
            openList()
            assertEquals("listed $isListed", false, mark(1))
            server.set(1, on = true)
            openList()
            assertEquals(listOf(1L), rows())
            assertEquals(true, mark(1))
            server.set(2, on = true)
            server.set(3, on = true)
            openList()
            assertEquals(listOf(3L, 2L), rows())
            assertEquals("listed $isListed", listOf(true, true, true, false), marks())
            // A later word still counts.
            set(1, on = false)
            assertEquals(false, mark(1))
        }
    }

    /** The list was asked for before the save: it does not have it, and says nothing against it. */
    @Test
    fun aSaveOutOrDoneSinceTheListWasAskedForStays() {
        for (isAnswered in listOf(true, false)) savedWorld {
            saves(1)
            open()
            openList()
            server.set(1, on = false)
            val next = hold()
            openList()
            set(1, on = true)
            assertEquals(listOf("list", "save 1"), server.names().drop(next))
            if (isAnswered) answer(next + 1)
            answer(next)
            assertEquals(true, mark(1))
            answerAll()
            assertEquals(true, mark(1))
            assertEquals(listOf(1L), rows())
        }
    }

    @Test
    fun theLaterAskedOfListAndFeedTells() = savedWorld {
        saves(1)
        open()
        openList()
        server.set(1, on = false)
        val next = hold()
        openList()
        server.set(1, on = true)
        saved.close(channel)
        open()
        assertEquals(listOf("list", "ids general"), server.names().drop(next))
        answer(next + 1)
        answer(next)
        assertEquals(true, mark(1))
    }

    /** The server sent the row, only this app cannot show it. */
    @Test
    fun aRowThatCannotBeShownIsNotRemoved() = savedWorld {
        saves(101)
        open(DM)
        openList()
        server.isOddlyNumbered = true
        openList()
        assertEquals(emptyList<Long>(), rows())
        assertEquals(true, mark(101))
    }

    /** The server leaves out the rows of a channel that it refuses, saved or not. */
    @Test
    fun aListWithoutARefusedChannelTellsNothingOfIt() = savedWorld {
        saves(1)
        open()
        openList()
        api.listFailure = { noChannel() }
        server.readable -= CHANNEL
        saved.close(channel)
        open()
        assertNull(mark(1))
        openList()
        assertEquals(emptyList<Long>(), rows())
        assertNull(mark(1))
    }

    // Any order.

    /** Nothing but presses: the open list ends as the server's by itself, without a reconnect. */
    @Test
    fun anOpenListEndsAtTheServersByItself() {
        for (seed in 1..400) {
            val random = Random(seed * 7919)
            savedWorld {
                val log = mutableListOf<String>()
                server.pageSize = 3
                saves(1, 101)
                open()
                open(DM)
                openList()
                server.holds = true
                val all = listOf(1L, 2L, 3L, 101L, 102L)
                fun out() = server.asked.indices.filter { !server.asked[it].gate.isCompleted }
                repeat(30) {
                    server.isSlow = random.nextBoolean()
                    when (random.nextInt(11)) {
                        in 0..3 -> {
                            val seq = all.random(random)
                            val on = random.nextBoolean()
                            log += "set $seq $on"
                            set(seq, on, fromList = random.nextBoolean())
                        }
                        in 4..7 -> out().randomOrNull(random)?.let { index ->
                            log += "answer $index ${server.asked[index].name}"
                            answer(index)
                        }
                        8 -> { log += "list"; openList() }
                        9 -> { log += "close"; saved.closeList(); now() }
                        10 -> { log += "switch"; workspaces.switchTo(listOf("other", "team").random(random)); now() }
                    }
                }
                workspaces.switchTo("team")
                openList()
                while (out().isNotEmpty()) answer(out().random(random))
                val text = "seed $seed: $log"
                assertEquals(text, server.all().take(rows()!!.size), rows())
                assertTrue(text, list!!.hasOlder || rows() == server.all())
                assertEquals(text, all.map { it in server.all() }, all.map { mark(it) })
                assertTrue(text, list!!.entries!!.none { it.isRemoving })
                assertTrue(text, server.asked.size < 200)
            }
        }
    }

    @Test
    fun anyOrderEndsAtTheServersList() {
        for (seed in 1..400) {
            val random = Random(seed)
            savedWorld {
                val log = mutableListOf<String>()
                fun text() = "seed $seed: $log"
                saves(1, 2, 101)
                server.pageSize = 2
                server.holds = true
                val all = listOf(1L, 2L, 3L, 4L, 101L, 102L)
                // By channel, the number of the first request after its last loss.
                val lostAt = mutableMapOf<UUID, Int>()
                val landed = mutableSetOf<Int>()
                // A press after the loss shows, as every wish does.
                val pressed = mutableSetOf<Long>()
                var quietUntil = 0L
                var isUp = true
                fun out() = server.asked.indices.filter { !server.asked[it].gate.isCompleted }
                fun reads(name: String) = server.names().count { it.startsWith(name) }
                fun channelOf(seq: Long) = if (seq > 100) DM else CHANNEL
                fun check() {
                    for ((lost, since) in lostAt) {
                        val isRead = landed.any { it >= since }
                        if (!isRead) assertTrue(text(), rows().orEmpty().none { channelOf(it) == lost })
                        if (!isRead) assertTrue(text(), all.none { channelOf(it) == lost && it !in pressed && mark(it) == true })
                    }
                    assertEquals(text(), rows().orEmpty().distinct(), rows().orEmpty())
                }
                fun receive(index: Int) {
                    val request = server.asked[index]
                    log += "answer $index ${request.name}"
                    if (request.failure == null) landed += index
                    answer(index)
                    if ((request.failure as? HttpException)?.code() == 429) quietUntil = maxOf(quietUntil, test.testScheduler.currentTime + 60_000)
                }
                repeat(35) {
                    server.isSlow = random.nextBoolean()
                    val seq = all.random(random)
                    // A list that the reader has asked for waits for the read before it, and for no pause.
                    val kinds = if (list?.loading == true) listOf("ids") else listOf("ids", "list")
                    val asked = kinds.map(::reads)
                    var isPressed = false
                    val wasQuiet = test.testScheduler.currentTime < quietUntil
                    when (random.nextInt(18)) {
                        0 -> { log += "open"; open(channelOf(seq)) }
                        1 -> { log += "close"; saved.close("${channelOf(seq)}"); now() }
                        2 -> { log += "list"; isPressed = true; openList() }
                        3 -> { log += "older"; isPressed = true; saved.loadOlder(); now() }
                        4 -> { log += "elsewhere $seq"; server.set(seq, random.nextBoolean()) }
                        5, 6, 7 -> {
                            val on = random.nextBoolean()
                            log += "set $seq $on"
                            server.writes.clear()
                            when (random.nextInt(6)) {
                                0 -> server.writes += IOException() to random.nextBoolean()
                                1 -> server.writes += limited(60_000) to false
                                2 -> server.writes += httpError(400) to false
                                3 -> server.writes += noMessage() to false
                            }
                            pressed += seq
                            set(seq, on, fromList = random.nextBoolean())
                        }
                        8, 9, 10, 11 -> out().randomOrNull(random)?.let { index -> isPressed = true; receive(index) }
                        12 -> { log += "fails"; server.failures += listOf(IOException(), httpError(503), limited(60_000)).random(random) }
                        13 -> if (isUp) { log += "edit $seq"; if (server.row(seq).deletedAt == null) if (random.nextInt(4) == 0) somebodyDeletes(seq) else somebodyEdits(seq, "v$it") }
                        14 -> { log += "reconnect"; disconnect(); connect() }
                        15 -> if (random.nextInt(3) == 0) {
                            log += "removed ${channelOf(seq)}"
                            remove(channelOf(seq))
                            pressed.removeAll { channelOf(it) == channelOf(seq) }
                            lostAt[channelOf(seq)] = server.asked.size
                            server.readable += channelOf(seq)
                        }
                        16 -> { log += "waits"; isPressed = true; later(random.nextLong(1, 40) * 1_000) }
                        17 -> { log += "recovered"; saved.recovered("team"); now() }
                    }
                    if (wasQuiet && !isPressed) assertEquals(text(), asked, kinds.map(::reads))
                    check()
                }
                log += "end"
                server.failures.clear()
                server.writes.clear()
                while (out().isNotEmpty()) {
                    receive(out().random(random))
                    check()
                }
                later(100_000)
                answerAll()
                open()
                open(DM)
                openList()
                // The list of chats names what the reader is in again, and that is asked about.
                workspaceApi.projects = { listOf(project("CORE")) }
                channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL), channel("direct").copy(id = DM)) }
                disconnect()
                connect()
                later(1_000)
                assertEquals(text(), emptySet<String>(), messages.closedChannels.ids.value)
                while (list!!.hasOlder) {
                    saved.loadOlder()
                    now()
                }
                assertEquals(text(), server.all(), rows())
                assertEquals(text(), server.all().map { server.row(it) }.map { if (it.deletedAt == null) it.body else "–" }, bodies())
                assertEquals(text(), all.map { it in server.all() }, all.map { mark(it) })
                assertTrue(text(), list!!.entries!!.none { it.isRemoving })
                assertFalse(text(), list!!.loading || list!!.failed)
            }
        }
    }
}
