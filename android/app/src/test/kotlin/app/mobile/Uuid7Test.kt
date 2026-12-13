package app.mobile

import app.mobile.chats.Uuid7
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Uuid7Test {
    @Test
    fun itIsAVersion7RfcUuidThatStartsWithTheTime() {
        val now = 0x0193_5A2B_3C4DL
        val id = Uuid7.generate(now)

        assertEquals(7, id.version())
        assertEquals(2, id.variant())
        assertEquals(now, id.mostSignificantBits ushr 16)
        // The shape the server's zod `uuidv7()` accepts, lowercase like `.toLowerCase()` there.
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$").matches(id.toString()))
    }

    @Test
    fun laterIdsSortAfterEarlierOnesAndTwoIdsDiffer() {
        val earlier = Uuid7.generate(1_000L)
        val later = Uuid7.generate(2_000L)

        assertTrue(earlier.toString() < later.toString())
        assertNotEquals(Uuid7.generate(1_000L), Uuid7.generate(1_000L))
    }
}
