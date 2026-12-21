package app.mobile

import app.mobile.files.AttachmentDownloader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SanitiseFileNameTest {
    @Test
    fun anOrdinaryNameIsUntouched() {
        assertEquals("report final.pdf", AttachmentDownloader.sanitiseFileName("report final.pdf"))
    }

    @Test
    fun aLongNameKeepsItsExtension() {
        val name = "a".repeat(120) + ".png"
        val clean = AttachmentDownloader.sanitiseFileName(name)
        assertTrue(clean.length <= 80)
        assertTrue(clean.endsWith(".png"))
    }

    @Test
    fun aLongNameWithoutAnExtensionIsSimplyCut() {
        val clean = AttachmentDownloader.sanitiseFileName("a".repeat(120))
        assertEquals(80, clean.length)
    }

    @Test
    fun aShortNameWithADotFarInsideIsNotTreatedAsAnExtension() {
        // The "extension" would be longer than any real one: cutting to it loses most of the name.
        val name = "a".repeat(70) + "." + "b".repeat(40)
        val clean = AttachmentDownloader.sanitiseFileName(name)
        assertEquals(80, clean.length)
    }

    @Test
    fun bidiAndFormatCharactersAreStripped() {
        // The classic rename attack: "pic\u202Egnp.exe" displays as if it ended in ".png".
        val clean = AttachmentDownloader.sanitiseFileName("pic\u202Egnp.exe")
        assertFalse(clean.contains('\u202E'))
        assertEquals("pic_gnp.exe", clean)
        assertEquals("a_b_c", AttachmentDownloader.sanitiseFileName("a\u2066b\uFEFFc"))
    }

    @Test
    fun controlCharactersAndSeparatorsAreStripped() {
        assertEquals("a_b", AttachmentDownloader.sanitiseFileName("a\u0007b"))
        assertEquals("_etc_passwd", AttachmentDownloader.sanitiseFileName("/etc/passwd"))
    }

    @Test
    fun leadingDotsAndBlankNamesFallBack() {
        assertEquals("file.txt", AttachmentDownloader.sanitiseFileName("..file.txt"))
        assertEquals("attachment", AttachmentDownloader.sanitiseFileName("   "))
        assertEquals("attachment", AttachmentDownloader.sanitiseFileName(""))
    }
}
