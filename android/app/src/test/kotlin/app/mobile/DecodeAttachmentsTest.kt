package app.mobile

import app.mobile.data.local.decodeAttachments
import org.junit.Assert.assertEquals
import org.junit.Test

/** Rows cached before or written by a broken client must not crash the feed: no attachments then. */
class DecodeAttachmentsTest {
    @Test
    fun malformedJsonDecodesToNoAttachments() {
        val malformed = listOf(
            "{",
            "[{}]",
            "null",
            "[1]",
            "\"x\"",
            "[{\"fileId\":\"a\",\"mime\":\"m\",\"name\":\"n\",\"size\":99999999999,\"status\":\"READY\"}]",
        )
        malformed.forEach { assertEquals(emptyList<Any>(), decodeAttachments(it)) }
    }

    @Test
    fun blankAndMissingValuesDecodeToNoAttachments() {
        assertEquals(emptyList<Any>(), decodeAttachments(null))
        assertEquals(emptyList<Any>(), decodeAttachments(""))
    }

    @Test
    fun aValidListDecodes() {
        val rows = decodeAttachments(
            "[{\"fileId\":\"f\",\"mime\":\"image/png\",\"name\":\"p.png\",\"size\":12,\"status\":\"READY\",\"width\":10,\"height\":8}]",
        )
        assertEquals(1, rows.size)
        assertEquals("f", rows.single().fileId)
        assertEquals(10, rows.single().width)
    }
}
