package app.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Adaptive by default (UL-536): no orientation lock and no `resizeableActivity=false`. From 600dp
 * Android 16 ignores both, and with target API 37 they cannot be brought back at all, so the app
 * must lay out at any size instead.
 */
class ManifestTest {
    private val android = "http://schemas.android.com/apk/res/android"

    @Test
    fun noActivityLocksOrientationOrSize() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val document = factory.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val nodes = document.getElementsByTagName("application").item(0).let { listOf(it as Element) } +
            (0 until document.getElementsByTagName("activity").length).map { document.getElementsByTagName("activity").item(it) as Element }
        for (node in nodes) {
            assertNull(node.getAttributeNodeNS(android, "screenOrientation"))
            assertNotEquals("false", node.getAttributeNS(android, "resizeableActivity"))
        }
    }

    /** What the built app carries: allowBackup alone does not stop a transfer to a new phone (UL-876). */
    @Test
    fun noDataLeavesTheDeviceInABackupOrATransfer() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val config = Properties().apply {
            load(checkNotNull(ManifestTest::class.java.getResourceAsStream("/com/android/tools/test_config.properties")))
        }
        val merged = factory.newDocumentBuilder().parse(File(config.getProperty("android_merged_manifest")))
        val application = merged.getElementsByTagName("application").item(0) as Element
        assertEquals("false", application.getAttributeNS(android, "allowBackup"))
        assertEquals("false", application.getAttributeNS(android, "fullBackupContent"))
        assertEquals("@xml/data_extraction_rules", application.getAttributeNS(android, "dataExtractionRules"))

        val rules = factory.newDocumentBuilder().parse(File("src/main/res/xml/data_extraction_rules.xml"))
        val domains = listOf("root", "file", "database", "sharedpref", "external").let { it + (it - "external").map { name -> "device_$name" } }
        assertEquals(0, rules.getElementsByTagName("include").length)
        for (section in listOf("cloud-backup", "device-transfer")) {
            val excludes = (rules.getElementsByTagName(section).item(0) as Element).getElementsByTagName("exclude")
            val excluded = (0 until excludes.length).map { excludes.item(it) as Element }.filter { it.getAttribute("path") == "." }
            assertEquals(section, domains.toSet(), excluded.map { it.getAttribute("domain") }.toSet())
        }
    }

    /** Without it Android 11+ hides the browsers a reset link is handed to (UL-819). */
    @Test
    fun everyBrowserIsVisible() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val document = factory.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val intents = (document.getElementsByTagName("queries").item(0) as Element).getElementsByTagName("intent")
        fun Element.values(tag: String, attribute: String) =
            getElementsByTagName(tag).let { nodes -> (0 until nodes.length).map { (nodes.item(it) as Element).getAttributeNS(android, attribute) } }
        assertTrue(
            (0 until intents.length).map { intents.item(it) as Element }.any {
                it.values("action", "name") == listOf("android.intent.action.VIEW") &&
                    it.values("category", "name") == listOf("android.intent.category.BROWSABLE") &&
                    it.values("data", "scheme") == listOf("https")
            },
        )
    }

    /** A path that is missing here opens in the browser, with no error anywhere (UL-813, UL-621). */
    @Test
    fun theLinksOfTheWebAppOpenTheApp() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val filters = factory.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml")).getElementsByTagName("intent-filter")
        val verified = (0 until filters.length).map { filters.item(it) as Element }.single { it.getAttributeNS(android, "autoVerify") == "true" }
        val data = verified.getElementsByTagName("data").let { nodes -> (0 until nodes.length).map { nodes.item(it) as Element } }

        assertTrue("/reset-password" in data.map { it.getAttributeNS(android, "path") })
        assertEquals(listOf("/channel-invite/"), data.map { it.getAttributeNS(android, "pathPrefix") }.filter { it.isNotEmpty() })
    }
}
