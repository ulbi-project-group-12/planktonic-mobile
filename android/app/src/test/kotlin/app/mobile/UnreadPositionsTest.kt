package app.mobile

import app.mobile.chats.SeqAuthorship
import app.mobile.chats.UnreadAboveCounter
import app.mobile.chats.ChannelReadPosition
import app.mobile.chats.firstUnreadPosition
import app.mobile.chats.newDividerSeq
import app.mobile.chats.qualifiesForReading
import app.mobile.chats.unreadBarLimit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure unread-window, unread-above, divider and visibility decisions (UL-789). */
class UnreadPositionsTest {
    private val me = "me"
    private fun row(seq: Long, author: String = "ada") = SeqAuthorship(seq, author)
    private fun rows(range: LongRange, own: Set<Long> = emptySet()) =
        range.map { row(it, if (it in own) me else "ada") }

    @Test
    fun theFirstUnreadIsTheFirstPositionNotProvenToBeOwn() {
        val unread = ChannelReadPosition(200, 10, 0)

        assertEquals(210L, firstUnreadPosition(unread, rows(199L..220L, own = (201L..209L).toSet()), me))
        // Loaded rows that start later do not stand in for it, and neither does one above a hole.
        assertEquals(201L, firstUnreadPosition(unread, rows(210L..220L), me))
        assertEquals(203L, firstUnreadPosition(unread, listOf(row(201, me), row(202, me), row(204)), me))
        assertNull(firstUnreadPosition(ChannelReadPosition(200, 0, 0), rows(201L..210L), me))
    }

    @Test
    fun theCountAboveIsExactWhenEveryPositionIsLoaded() {
        val unread = ChannelReadPosition(200, 60, 0)
        val counter = UnreadAboveCounter(unread, rows(201L..260L), me, liveReachesEnd = true)

        assertEquals(44, counter.count(firstVisibleSeq = 245, readThroughSeq = 200))
    }

    @Test
    fun aHoleKeepsTheCountConservativeAndNeverTooLow() {
        val unread = ChannelReadPosition(200, 60, 0)
        val rows = rows(211L..260L)
        val counter = UnreadAboveCounter(unread, rows, me, liveReachesEnd = true)

        // 245..260 are 16 foreign positions below the screen; 60-16 proves the skipped 44.
        assertEquals(44, counter.count(firstVisibleSeq = 245, readThroughSeq = 200))
    }

    @Test
    fun withoutTheLiveEndAHoleKeepsTheWholeServerCount() {
        val unread = ChannelReadPosition(200, 60, 0)
        val counter = UnreadAboveCounter(unread, rows(211L..244L), me, liveReachesEnd = false)

        assertEquals(60, counter.count(firstVisibleSeq = 245, readThroughSeq = 200))
    }

    @Test
    fun thereIsNoCountAtOrBeforeTheFirstUnread() {
        val unread = ChannelReadPosition(200, 60, 0)
        val counter = UnreadAboveCounter(unread, rows(201L..260L), me, liveReachesEnd = true)

        assertEquals(0, counter.count(firstVisibleSeq = 201, readThroughSeq = 200))
        assertEquals(0, counter.count(firstVisibleSeq = null, readThroughSeq = 200))
    }

    @Test
    fun theDividerAdvancesOnlyAcrossContiguousOwnRows() {
        assertEquals(4L, newDividerSeq(rows(1L..5L, own = setOf(2, 3)), firstUnreadSeq = 2, hasOlder = false, currentUserId = me))
        // A gap stops the proof at the earliest position rather than visually skipping what may hide in it.
        assertEquals(2L, newDividerSeq(listOf(row(2, me), row(4, me), row(5)), firstUnreadSeq = 2, hasOlder = false, currentUserId = me))
        assertNull(newDividerSeq(rows(3L..5L), firstUnreadSeq = 2, hasOlder = true, currentUserId = me))
    }

    @Test
    fun halfARowOrHalfTheViewportCountsButTheStripUnderTheBarDoesNot() {
        assertTrue(qualifiesForReading(rowStart = 0, rowEnd = 100, viewportStart = 0, viewportEnd = 200))
        assertTrue(qualifiesForReading(rowStart = -50, rowEnd = 50, viewportStart = 0, viewportEnd = 200))
        assertTrue(qualifiesForReading(rowStart = 0, rowEnd = 500, viewportStart = 0, viewportEnd = 100))
        assertFalse(qualifiesForReading(rowStart = 100, rowEnd = 200, viewportStart = 0, viewportEnd = 200, coveredEnd = 51))
        assertTrue(qualifiesForReading(rowStart = 0, rowEnd = 100, viewportStart = 0, viewportEnd = 200, coveredEnd = 51))
        // The bar hides a part of a tall row; it does not make less of it enough.
        assertFalse(qualifiesForReading(rowStart = -60, rowEnd = 40, viewportStart = 0, viewportEnd = 100))
        assertFalse(qualifiesForReading(rowStart = -60, rowEnd = 40, viewportStart = 0, viewportEnd = 100, coveredEnd = 30))
        assertTrue(qualifiesForReading(rowStart = -100, rowEnd = 200, viewportStart = 0, viewportEnd = 100, coveredEnd = 60))
        assertFalse(qualifiesForReading(rowStart = 0, rowEnd = 0, viewportStart = 0, viewportEnd = 200))
    }

    @Test
    fun lessThanALineOfTextIsNotRead() {
        // The bar leaves a strip of 10 in a very low list, and a line needs 24.
        assertFalse(qualifiesForReading(rowStart = -100, rowEnd = 200, viewportStart = 0, viewportEnd = 100, coveredEnd = 90, line = 24))
        assertTrue(qualifiesForReading(rowStart = -100, rowEnd = 200, viewportStart = 0, viewportEnd = 100, coveredEnd = 76, line = 24))
        // Nothing lower than a line could ever be read otherwise.
        assertTrue(qualifiesForReading(rowStart = 0, rowEnd = 10, viewportStart = 0, viewportEnd = 100, line = 24))
        assertTrue(qualifiesForReading(rowStart = -100, rowEnd = 200, viewportStart = 0, viewportEnd = 20, line = 24))
    }

    @Test
    fun aBarWithLessThanALineForItselfIsNone() {
        assertEquals(0, unreadBarLimit(viewport = 47, line = 24))
        assertEquals(24, unreadBarLimit(viewport = 48, line = 24))
        assertEquals(0, unreadBarLimit(viewport = -16, line = 24))
    }

    @Test
    fun theHighestBarStillLeavesEveryRowAPlaceWhereItIsRead() {
        for (viewport in 1..300) for (line in listOf(1, 20, 60, 150)) {
            val covered = unreadBarLimit(viewport, line)
            for (row in 1..400) {
                val readable = (-row..viewport).any { qualifiesForReading(it, it + row, 0, viewport, covered, line) }
                assertTrue("a row of $row in $viewport with a line of $line", readable)
            }
        }
    }
}
