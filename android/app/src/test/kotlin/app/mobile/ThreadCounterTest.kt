package app.mobile

import app.mobile.chats.LiveMessageKind
import app.mobile.chats.ThreadSummaries
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.ThreadSummary
import app.mobile.data.local.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The line under a message (UL-600): whoever writes the row, its count never goes back. */
class ThreadCounterTest {
    /** The server's copy says [count] again, as a page that was asked for before the last reply. */
    private fun ThreadWorld.saysStill(count: Int?, seq: Long = 1) {
        val index = base.api.server.indexOfFirst { it.seq == "$seq" }
        base.api.server[index] = base.api.server[index].copy(thread = count?.let { summaryOf(it) })
    }

    @Test
    fun theLineHasTheLastRepliersAndTheTime() = threadWorld {
        base.dao.upsertMembers(listOf(app.mobile.data.local.MemberEntity("team", "$ADA", "Ada Lovelace")))
        hear(serverReply(4), count = null)
        assertEquals("only a new reply counts", 3, counter())
        threads.apply(app.mobile.chats.ThreadChange(serverReply(4), summaryOf(4, ADA, BOB, ME, idOf("user:Zoe"))))
        now()
        val line = base.item(1).thread!!
        assertEquals(listOf(4, listOf("Ada Lovelace", null, null)), listOf(line.replyCount, line.repliers))
        assertEquals(java.time.Instant.parse("2026-12-01T10:04:00Z").toEpochMilli(), line.lastReplyAt)
        assertNull(base.item(2).thread)
    }

    /** Each of them reads Room's row and writes it: without the summaries that this process has heard. */
    @Test
    fun aStoredPageNeverLowersTheReplyCount() = threadWorld(messages = 6) {
        val writers = mapOf<String, suspend () -> Unit>(
            "newest page" to { base.messages.refreshLatest(base.channel) },
            "older page" to { base.messages.loadOlder(base.channel) },
            "catch-up" to { base.messages.catchUp(base.channel) },
            "read again" to { base.messages.readAgain(base.channel, app.mobile.chats.ReactionDoubt("${idOf("message:4")}", 4)) },
            "window that joins" to {
                val page = base.messages.readWindowAround(base.channel, 4, 6)
                base.messages.joinWindow(base.channel, page.messages, page.hasMoreBefore)
            },
            "re-read of the screen" to {
                val page = base.messages.readWindowAround(base.channel, 4, 6)
                base.messages.storeReread(base.channel, page.messages, base.messages.removals(base.channel))
            },
        )
        base.messages.loadOlder(base.channel)
        for ((name, write) in writers) {
            hear(serverReply(5, root = 4), count = 5)
            assertEquals(5, row(4).threadReplyCount)
            base.messages.threads.clear()
            saysStill(3, seq = 4)
            write()
            now()
            assertEquals(name, 5, row(4).threadReplyCount)
            assertEquals(name, 5, row(4).thread()?.replyCount)
        }
    }

    /** A newest page that does not reach the stored run replaces it. */
    @Test
    fun aRunThatIsReplacedKeepsTheGreaterCount() = threadWorld(messages = 6) {
        hear(serverReply(5, root = 6), count = 5)
        base.messages.threads.clear()
        base.dao.messages.value = base.dao.messages.value.filter { it.seq == 6L }.map { it.copy(seq = 60) }
        base.api.server.replaceAll { if (it.seq == "6") it.copy(seq = "60") else it }
        base.api.server += listOf(serverMessage(61), serverMessage(62))
        base.dao.history.value = emptyMap()
        base.dao.messages.value = base.dao.messages.value.map { it.copy(seq = 70) }
        saysStill(2, seq = 60)
        base.messages.refreshLatest(base.channel)
        now()
        assertEquals(5, row(60).threadReplyCount)
    }

    @Test
    fun aLiveEditWithoutASummaryKeepsIt() = threadWorld {
        base.hearEdit(1)
        assertEquals(listOf("new", 3), listOf(base.item(1).body, counter()))
        base.hearEdit(1, deleted = true)
        assertEquals(listOf(true, 3), listOf(base.item(1).deleted, counter()))
        assertTrue("its thread still opens", base.item(1).hasThread)
    }

    /** An edited copy is the newer text, and still has the older thread. */
    @Test
    fun aNewerTextWithAnOlderThreadKeepsTheGreaterCount() = threadWorld {
        hear(serverReply(4), count = 4)
        base.messages.threads.clear()
        base.api.server[0] = base.api.server[0].copy(body = "new", version = 2, thread = summaryOf(2))
        base.messages.refreshLatest(base.channel)
        now()
        assertEquals(listOf("new", 4), listOf(base.item(1).body, counter()))
    }

    @Test
    fun repliesInAnyOrderCountOnce() = threadWorld {
        for (count in listOf(5, 4, 5, 3)) hear(serverReply(count), count = count)
        assertEquals(5, counter())
        assertEquals(5, row().threadReplyCount)
    }

    @Test
    fun aSummaryBeforeItsMessageWaitsForIt() = threadWorld(messages = 7) {
        assertTrue(base.dao.messages.value.none { it.seq == 2L })
        hear(serverReply(6, root = 2), count = 6)
        saysStill(4, seq = 2)
        base.messages.loadOlder(base.channel)
        now()
        assertEquals(6, counter(2))
        assertEquals(6, row(2).threadReplyCount)
    }

    /** UL-602 left this without a test: nothing drew the rest of a copy that the window reads. */
    @Test
    fun aDetachedWindowTakesTheThreadOfItsReadsAndNeverALowerOne() = threadWorld(messages = 200) {
        base.feed.jumpTo(10)
        settle()
        assertTrue(base.feed.windowActive.value)
        assertNull(counter(10))

        // Read again: Room has none of it. Only a read copy has the thread and the tasks.
        saysStill(3, seq = 10)
        val tasks = listOf(app.mobile.api.models.MessagesList200ResponseMessagesInnerTasksInner(key = "UL-1", projectKey = "UL", status = "todo", title = "Task"))
        val at = base.api.server.indexOfFirst { it.seq == "10" }
        base.api.server[at] = base.api.server[at].copy(tasks = tasks)
        base.messages.readAgain(base.channel, app.mobile.chats.ReactionDoubt("${idOf("message:10")}", 10))
        now()
        assertEquals(3, counter(10))

        hear(serverReply(5, root = 10), count = 5)
        assertEquals(5, counter(10))
        base.messages.readAgain(base.channel, app.mobile.chats.ReactionDoubt("${idOf("message:10")}", 10))
        now()
        assertEquals("the older page", 5, counter(10))
        base.hearEdit(10)
        assertEquals(listOf("new", 5), listOf(base.item(10).body, counter(10)))
    }

    @Test
    fun aWindowMergesPagesWithoutLoweringACount() {
        val row = reactionRow()
        fun with(count: Int, version: Int = 1) = row.copy(version = version, threadReplyCount = count, threadJson = "$count")
        val window = app.mobile.chats.HistoryWindow(1, listOf(with(3)), hasMoreBefore = false, hasMoreAfter = true)
        fun counts(of: app.mobile.chats.HistoryWindow) = of.messages.map { Triple(it.version, it.threadReplyCount, it.threadJson) }
        assertEquals(listOf(Triple(1, 3, "3")), counts(window.merged(listOf(with(2)))))
        assertEquals(listOf(Triple(1, 4, "4")), counts(window.merged(listOf(with(4)))))
        assertEquals(listOf(Triple(2, 3, "3")), counts(window.merged(listOf(with(2, version = 2)))))
        assertEquals("an older text, a newer thread", listOf(Triple(1, 5, "5")), counts(window.merged(listOf(with(5, version = 0)))))
        assertEquals(listOf(Triple(1, 3, "3")), counts(window.replaceChanged(with(2), isRead = true)))
    }

    /** A reply is no message of the channel. */
    @Test
    fun aReplyChangesNoRowOfTheFeed() = threadWorld {
        val before = base.feed.items.value!!.map { it.key to it.body }
        val newest = base.feed.newBelowCount.value
        replied(4, author = BOB)
        assertEquals(before, base.feed.items.value!!.map { it.key to it.body })
        assertEquals(newest, base.feed.newBelowCount.value)
        assertEquals(3, base.dao.messages.value.size)
    }

    @Test
    fun whenRoomFailsTheLineShowsAllTheSame() = threadWorld {
        base.dao.threadFailure = IOException("disk")
        hear(serverReply(4), count = 4)
        assertEquals(listOf(4, 3), listOf(counter(), row().threadReplyCount))
        base.dao.threadFailure = null
        base.hearEdit(1)
        assertEquals("with the next write of the row", 4, row().threadReplyCount)
    }

    @Test
    fun whatRoomHasNotTakenOutlivesManyOtherThreads() = threadWorld {
        base.dao.threadFailure = IOException("disk")
        hear(serverReply(4), count = 4)
        base.dao.threadFailure = null
        // Room has this one, and this one it may not get: its message is refused.
        hear(serverReply(6, root = 2), count = 6)
        base.messages.refuseThread(base.channel, "${idOf("message:3")}")
        hear(serverReply(7, root = 3), count = 7)
        repeat(1_100) { base.messages.noteThread(base.channel, "other-$it", summaryOf(1)) }
        now()
        assertEquals(listOf(4, 3), listOf(counter(), row().threadReplyCount))
        assertEquals("only Room remembers it", listOf(0, 6), listOf(base.messages.threads.over(row(2).copy(threadReplyCount = 0)).threadReplyCount, counter(2)))
        assertNull(counter(3))
        base.messages.threads.read(listOf("${idOf("message:3")}"), askedAt = Long.MAX_VALUE)
        now()
        assertEquals(7, counter(3))
    }

    /** A page that the thread reads has a newer summary than the feed. */
    @Test
    fun openingAThreadBringsItsLineUpToDate() = threadWorld {
        (4..6).forEach { replied(it, heard = false) }
        open()
        assertEquals(listOf(6, 6), listOf(counter(), row().threadReplyCount))
    }

    @Test
    fun theLedgerOfReactionsStillForgetsAfterReads() = threadWorld {
        open()
        base.messages.refreshLatest(base.channel)
        val at = base.messages.reactions.asking()
        base.messages.reactions.answered(at)
        // With a read that never ended nothing could be forgotten, see `forgetSurplus`.
        val ledger = base.messages.reactions
        repeat(1_300) { n -> ledger.apply(app.mobile.chats.ReactionChange(base.channel, "other-$n", "$BOB", "👍", true, listOf(app.mobile.chats.ReactionCount("👍", 1))), "$ME") }
        ledger.unsaved().forEach { (id, moment) -> ledger.saved(id, moment) }
        ledger.forgetSurplus()
        assertNull("the oldest is forgotten", ledger.over(reactionRow().copy(id = "other-0", channelId = base.channel, reactionsJson = null)).reactionsJson)
        assertEquals("[]", ledger.over(reactionRow().copy(id = "other-0", channelId = base.channel, reactionsJson = "[]")).reactionsJson)
        assertTrue(ledger.over(reactionRow().copy(id = "other-1299", channelId = base.channel, reactionsJson = "[]")).reactionsJson!!.contains("👍"))
    }

    // ThreadSummaries by itself.

    private fun known(count: Int, id: String = "m"): MessageEntity = reactionRow().copy(id = id, threadReplyCount = count, threadJson = "$count")

    private fun ThreadSummaries.counts(vararg ids: String) = ids.map { over(reactionRow().copy(id = it)).threadReplyCount }

    @Test
    fun onlyTheLatestSummariesAreRemembered() {
        val summaries = ThreadSummaries(limit = 2) { _, _ -> false }
        fun store(count: Int, id: String) {
            summaries.note(known(count, id))
            summaries.stored(id)
        }
        store(1, "a")
        store(1, "b")
        store(2, "a")
        store(1, "c")
        assertEquals(listOf(2, 0, 1), summaries.counts("a", "b", "c"))
        // Heard again: Room has not got that one yet.
        summaries.note(known(3, "a"))
        store(1, "d")
        assertEquals(listOf(3, 0, 1), summaries.counts("a", "c", "d"))
    }

    @Test
    fun evenThoseThatRoomHasNotAreNotRememberedWithoutEnd() {
        val summaries = ThreadSummaries(limit = 2) { _, _ -> false }
        for (id in listOf("a", "b", "c", "d")) summaries.note(known(1, id))
        assertEquals(listOf(1, 1, 1, 1), summaries.counts("a", "b", "c", "d"))
        summaries.note(known(1, "e"))
        assertEquals(listOf(0, 1, 1, 1, 1), summaries.counts("a", "b", "c", "d", "e"))
    }

    @Test
    fun theGreatestSummaryIsRememberedInAnyOrder() {
        val summaries = ThreadSummaries { _, _ -> false }
        for (count in listOf(5, 4)) summaries.note(known(count))
        assertEquals(5, summaries.over(known(3)).threadReplyCount)
    }

    @Test
    fun aRefusedThreadShowsAfterAReadAskedForLater() {
        val summaries = ThreadSummaries { _, _ -> false }
        summaries.refuse("${CHANNEL}", "m", at = 5)
        summaries.read(listOf("m"), askedAt = 4)
        assertEquals(0, summaries.over(known(3)).threadReplyCount)
        summaries.read(listOf("other"), askedAt = 6)
        assertEquals(0, summaries.over(known(3)).threadReplyCount)
        summaries.read(listOf("m"), askedAt = 6)
        assertEquals(3, summaries.over(known(3)).threadReplyCount)
    }

    @Test
    fun aSummaryThatCannotBeReadShowsNoLine() {
        assertNull(known(3).thread())
        assertNull(reactionRow().thread())
        val wire = """{"lastReplyAt":"2026-12-01T10:00:00Z","recentReplierIds":["$ADA"],"replyCount":2}"""
        val row = reactionRow().copy(threadJson = wire, threadReplyCount = 2)
        assertEquals(ThreadSummary(2, java.time.Instant.parse("2026-12-01T10:00:00Z").toEpochMilli(), listOf("$ADA")), row.thread())
    }

    @Test
    fun theUserOfAnotherSignInSeesNoneOfIt() = threadWorld {
        hear(serverReply(9, root = 2), count = 9)
        base.signOut()
        assertEquals(0, base.messages.threads.over(reactionRow().copy(id = "${idOf("message:2")}", channelId = base.channel)).threadReplyCount)
        assertEquals(LiveMessageKind.entries.size, 3)
    }
}
