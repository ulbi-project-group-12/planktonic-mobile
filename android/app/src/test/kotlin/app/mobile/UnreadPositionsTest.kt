package app.mobile

import app.mobile.chats.SeqAuthorship
import app.mobile.chats.UnreadAboveCounter
import app.mobile.chats.ChannelReadPosition
import app.mobile.chats.firstUnreadInLoaded
import app.mobile.chats.firstUnreadPosition
import app.mobile.chats.firstUnreadTarget
import app.mobile.chats.newDividerSeq
import app.mobile.chats.qualifiesForReading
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
    fun theFirstUnreadIsTheFirstForeignPositionNotPointerPlusOne() {
        val rows = rows(1L..5L, own = setOf(2, 3))

        assertEquals(4L, firstUnreadInLoaded(rows, lastReadSeq = 1, currentUserId = me))
    }

    @Test
    fun aHolePreventsProofOfTheFirstUnread() {
        val rows = listOf(row(1), row(2), row(4), row(5))

        assertNull(firstUnreadInLoaded(rows, lastReadSeq = 2, currentUserId = me))
    }

    @Test
    fun theOpeningWindowChoiceNeverUsesTheCountAsADistance() {
        val unread = ChannelReadPosition(100, 4, 0)

        assertEquals(101L, firstUnreadTarget(unread, rows(150L..160L), me))
        assertNull(firstUnreadTarget(unread, rows(99L..110L, own = setOf(101, 102)), me))
        assertNull(firstUnreadTarget(ChannelReadPosition(100, 0, 0), rows(101L..110L), me))
    }

    @Test
    fun theFirstUnreadActionFallsBackToTheEarliestPossiblePosition() {
        val unread = ChannelReadPosition(200, 10, 0)

        assertEquals(210L, firstUnreadPosition(unread, rows(199L..220L, own = (201L..209L).toSet()), me))
        assertEquals(201L, firstUnreadPosition(unread, rows(210L..220L), me))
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
    fun halfARowOrHalfTheViewportCountsButTheCoveredStripDoesNot() {
        assertTrue(qualifiesForReading(rowTop = 0, rowBottom = 100, viewportTop = 0, viewportBottom = 200))
        assertTrue(qualifiesForReading(rowTop = -50, rowBottom = 50, viewportTop = 0, viewportBottom = 200))
        assertTrue(qualifiesForReading(rowTop = 0, rowBottom = 500, viewportTop = 0, viewportBottom = 100))
        assertFalse(qualifiesForReading(rowTop = 0, rowBottom = 100, viewportTop = 0, viewportBottom = 200, coveredTop = 51))
        assertFalse(qualifiesForReading(rowTop = 0, rowBottom = 0, viewportTop = 0, viewportBottom = 200))
    }
}
