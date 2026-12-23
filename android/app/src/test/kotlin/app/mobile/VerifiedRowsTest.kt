package app.mobile

import app.mobile.chats.SeqRange
import app.mobile.chats.VerifiedRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VerifiedRowsTest {
    private val rows = VerifiedRows().apply { noteConnected(true) }
    private val all = (1L..100L).toList()

    private fun unverified(channel: String = "a", seqs: List<Long> = all) = generateSequence(rows.firstUnverified(channel, seqs)) { last ->
        rows.firstUnverified(channel, seqs.filter { it > last })
    }.toList()

    @Test
    fun rangesMergeWhereverTheyMeet() {
        rows.note("a", SeqRange(10, 20), rows.now)
        rows.note("a", SeqRange(40, 50), rows.now)
        assertEquals(all - (10L..20L) - (40L..50L), unverified())

        // Touches the one and overlaps the other.
        rows.note("a", SeqRange(21, 42), rows.now)
        assertEquals(all - (10L..50L), unverified())

        // Inside, and around.
        rows.note("a", SeqRange(30, 31), rows.now)
        assertEquals(all - (10L..50L), unverified())
        rows.note("a", SeqRange(2, 99), rows.now)
        assertEquals(listOf(1L, 100L), unverified())
    }

    @Test
    fun theOldestUncheckedRowIsNamedWhateverTheOrder() {
        rows.note("A", SeqRange(1, 4), rows.now)

        assertEquals(6L, rows.firstUnverified("a", listOf(9, 3, 6)))
        assertNull(rows.firstUnverified("a", listOf(4, 3)))
        assertNull(rows.firstUnverified("a", emptyList()))
        assertEquals("another channel", 3L, rows.firstUnverified("b", listOf(3)))
    }

    @Test
    fun aDropForgetsEverythingAndAnAnswerFromBeforeItCountsForNothing() {
        val before = rows.now
        rows.note("a", SeqRange(1, 50), before)
        // The same state again is no drop.
        rows.noteConnected(true)
        assertNull(rows.firstUnverified("a", listOf(1)))

        rows.noteConnected(false)
        assertNull("nothing can be checked now", rows.firstUnverified("a", listOf(1)))
        rows.note("a", SeqRange(1, 50), before)
        rows.note("a", SeqRange(1, 50), rows.now)
        rows.noteConnected(true)
        rows.note("a", SeqRange(1, 50), before)
        rows.note("a", SeqRange(1, 50), null)

        assertEquals(1L, rows.firstUnverified("a", listOf(1)))
    }

    @Test
    fun channelsAreForgottenOneByOneOrTogether() {
        for (channel in listOf("a", "b", "c")) rows.note(channel, SeqRange(1, 5), rows.now)

        rows.forget(listOf("A"))
        assertEquals(listOf(1L, null, null), listOf("a", "b", "c").map { rows.firstUnverified(it, listOf(1)) })

        rows.clear()
        assertEquals(listOf(1L, 1L, 1L), listOf("a", "b", "c").map { rows.firstUnverified(it, listOf(1)) })
    }

    @Test
    fun anAnswerAskedForBeforeADoubtCountsForNothing() {
        rows.note("a", SeqRange(1, 5), rows.now)
        val before = rows.now
        rows.doubt("A")

        assertEquals(1L, rows.firstUnverified("a", listOf(1)))
        rows.note("a", SeqRange(1, 5), before)
        assertEquals("asked before it", 1L, rows.firstUnverified("a", listOf(1)))
        rows.note("b", SeqRange(1, 5), before)
        assertNull("another channel", rows.firstUnverified("b", listOf(1)))
        rows.note("a", SeqRange(1, 5), rows.now)
        assertNull("asked after it", rows.firstUnverified("a", listOf(1)))
    }
}
