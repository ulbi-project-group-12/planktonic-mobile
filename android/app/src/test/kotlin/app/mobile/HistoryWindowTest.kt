package app.mobile

import app.mobile.chats.HistoryWindow
import app.mobile.chats.SeqRange
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryWindowTest {
    private fun row(seq: Long, body: String = "m$seq", version: Int = 1, deleted: Boolean = false) = MessageEntity(
        authorId = "ada",
        clientMsgId = "client-$seq",
        channelId = CHANNEL.toString(),
        id = "message-$seq",
        seq = seq,
        body = body,
        createdAt = seq,
        editedAt = null,
        deleted = deleted,
        deletedByModerator = false,
        version = version,
        status = MessageStatus.SENT,
    )

    private fun window(seqs: LongRange, hasMoreAfter: Boolean = true) = HistoryWindow(
        targetSeq = seqs.first,
        messages = seqs.map(::row),
        hasMoreBefore = true,
        hasMoreAfter = hasMoreAfter,
    )

    @Test
    fun pagesMergeBySeqWithoutDuplicatesAndAnOlderCopyDoesNotGoBack() {
        val edited = row(12, body = "edited", version = 2)
        val window = window(10L..12L).merged(listOf(row(13), edited, row(11)))

        assertEquals((10L..13L).toList(), window.messages.map { it.seq })
        assertEquals("edited", window.messages.single { it.seq == 12L }.body)

        val stale = window.merged(listOf(row(12, body = "old")))
        assertEquals("edited", stale.messages.single { it.seq == 12L }.body)
    }

    @Test
    fun liveArrivalsWaitBelowWithoutMovingBackwards() {
        val window = window(10L..12L)

        val counted = window.noteArrival(15)
        assertEquals(15L, counted.highestArrivalSeq)
        assertEquals(12L, counted.endSeq)

        assertEquals(counted, counted.noteArrival(14))
        assertEquals(counted, counted.noteArrival(15))
    }

    @Test
    fun editsAndDeletionsChangeOnlyShownMessages() {
        val window = window(10L..12L)
        val edited = row(11, body = "edited", version = 2)
        val changed = window.replaceChanged(edited)
        assertEquals("edited", changed.messages.single { it.seq == 11L }.body)

        val outside = changed.replaceChanged(row(30, body = "outside", version = 2))
        assertFalse(outside.messages.any { it.seq == 30L })

        val deleted = changed.replaceChanged(edited.copy(body = "", version = 3, deleted = true))
        assertTrue(deleted.messages.single { it.seq == 11L }.deleted)
    }

    @Test
    fun aRefusedDeletionRollsBackAcrossTheOptimisticTombstone() {
        val before = row(11)
        val window = window(10L..12L).replaceLocal(before.copy(body = "", deleted = true))

        val rolledBack = window.rolledBack(before)

        assertFalse(rolledBack.messages.single { it.seq == 11L }.deleted)
        assertEquals("m11", rolledBack.messages.single { it.seq == 11L }.body)
    }

    @Test
    fun aRefusedChangeDoesNotRollBackOverANewerLiveCopy() {
        val before = row(11)
        val newerLive = row(11, body = "live", version = 2)
        val window = window(10L..12L)
            .replaceLocal(before.copy(body = "mine"))
            .replaceChanged(newerLive)

        val rolledBack = window.rolledBack(before)

        assertEquals("live", rolledBack.messages.single { it.seq == 11L }.body)
        assertEquals(2, rolledBack.messages.single { it.seq == 11L }.version)
    }

    @Test
    fun theWindowTouchesOnlyAnOverlappingOrAdjacentRun() {
        val window = window(10L..12L)

        assertTrue(window.touches(SeqRange(13, 20)))
        assertTrue(window.touches(SeqRange(1, 10)))
        assertTrue(window.touches(SeqRange(11, 20)))
        assertFalse(window.touches(SeqRange(14, 20)))
        assertFalse(window.touches(null))
    }

    @Test
    fun theDividerNeedsTheBoundaryOrAKnownOlderMessage() {
        val window = window(10L..12L)
        assertEquals(HistoryWindow.keyOf(row(11)), window.dividerKey(11))
        assertEquals(HistoryWindow.keyOf(row(10)), window.dividerKey(10))

        val atPageEdge = window(10L..12L).copy(hasMoreBefore = true)
        assertNull(atPageEdge.dividerKey(9))
        assertEquals(HistoryWindow.keyOf(row(10)), atPageEdge.copy(hasMoreBefore = false).dividerKey(9))
    }
}
