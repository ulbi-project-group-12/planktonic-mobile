package app.mobile

import app.mobile.auth.AppDestination
import app.mobile.auth.EmailLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class EmailLinkTest {
    private val host = "app.example.com"

    @Test
    fun theTokenComesFromTheFragmentOfTheSignInLink() {
        assertEquals(LINK_TOKEN, EmailLink.tokenFrom("https://app.example.com/login/link#$LINK_TOKEN", host))
        assertEquals(LINK_TOKEN, EmailLink.tokenFrom("HTTPS://APP.example.com:443/login/link#$LINK_TOKEN", host))
    }

    @Test
    fun anythingElseIsNotASignInLink() {
        for (link in listOf(
            null,
            "",
            "http://app.example.com/login/link#$LINK_TOKEN",
            "https://evil.example.org/login/link#$LINK_TOKEN",
            "https://app.example.com.evil.org/login/link#$LINK_TOKEN",
            "https://app.example.com:8443/login/link#$LINK_TOKEN",
            "https://app.example.com/login/link/#$LINK_TOKEN",
            "https://app.example.com/login/linked#$LINK_TOKEN",
            "https://app.example.com/verify-email#$LINK_TOKEN",
            "https://app.example.com/login/link",
            "https://app.example.com/login/link?token=$LINK_TOKEN",
            "https://app.example.com/login/link#short",
            "https://app.example.com/login/link#${LINK_TOKEN}x",
            "https://app.example.com/login/link#${LINK_TOKEN.dropLast(1)}%2F",
            "not a url",
        )) {
            assertNull(link, EmailLink.tokenFrom(link, host))
        }
        assertNull(EmailLink.tokenFrom("https://app.example.com/login/link#$LINK_TOKEN", null))
    }

    @Test
    fun theHostOfTheBaseUrl() {
        assertEquals("app.example.com", EmailLink.hostOf("https://App.Example.com"))
        assertNull(EmailLink.hostOf("not a url"))
    }

    @Test
    fun theCodeIsSixDigits() {
        assertTrue(EmailLink.isCode("012345"))
        assertTrue(EmailLink.isCode(" 012345 "))
        assertFalse(EmailLink.isCode("12345"))
        assertFalse(EmailLink.isCode("1234567"))
        assertFalse(EmailLink.isCode("12a456"))
    }

    @Test
    fun nextBecomesADestination() {
        assertEquals(AppDestination.Invite("abc"), AppDestination.parse("/invite/abc"))
        assertEquals(AppDestination.Invite("a b+c"), AppDestination.parse("/invite/a%20b+c"))
        assertEquals(AppDestination.ChannelInvite("team", "c1", "i1"), AppDestination.parse("/channel-invite/team/c1/i1"))
        assertEquals(AppDestination.Workspace("team"), AppDestination.parse("/workspaces/team/projects/APP"))
        assertEquals(AppDestination.Invite("abc"), AppDestination.parse("/invite/abc?x=1#y"))
        for (next in listOf(
            null,
            "",
            "/",
            "/settings",
            "//evil.example.org/invite/abc",
            "/\\evil.example.org",
            "https://evil.example.org/invite/abc",
            "/invite/",
            "/invite/abc/extra",
            "/invite/..",
            "/invite/%zz",
            "/invite/a b",
        )) {
            assertEquals(next, AppDestination.Home, AppDestination.parse(next))
        }
    }

    @Test
    fun theManifestRoutesOnlyTheVerifiedPathsHere() {
        // Unit tests run with the module directory (android/app) as the working directory.
        val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml"))
        val android = "http://schemas.android.com/apk/res/android"
        val filters = document.getElementsByTagName("intent-filter")
        // Web links only: the OAuth redirect's custom-scheme filter (UL-514) is not an App Link.
        val linkFilters = (0 until filters.length).map { filters.item(it) as org.w3c.dom.Element }
            .filter { filter ->
                val data = filter.getElementsByTagName("data")
                (0 until data.length).any { (data.item(it) as org.w3c.dom.Element).getAttributeNS(android, "scheme") in setOf("http", "https") }
            }
        assertEquals(1, linkFilters.size)
        val filter = linkFilters.single()
        assertEquals("true", filter.getAttributeNS(android, "autoVerify"))
        val data = filter.getElementsByTagName("data")
        val attributes = (0 until data.length).flatMap { i ->
            val element = data.item(i) as org.w3c.dom.Element
            listOf("scheme", "host", "path", "pathPrefix", "pathPattern")
                .mapNotNull { name -> element.getAttributeNS(android, name).takeIf(String::isNotEmpty)?.let { name to it } }
        }.toSet()
        val expected = setOf(
            "scheme" to "https", "host" to "\${appLinkHost}",
            "path" to EmailLink.PATH, "path" to EmailLink.RESET_PATH, "pathPrefix" to "/channel-invite/",
        )
        assertEquals(expected, attributes)
        val activity = filter.parentNode as org.w3c.dom.Element
        assertEquals("singleTask", activity.getAttributeNS(android, "launchMode"))
    }
}
