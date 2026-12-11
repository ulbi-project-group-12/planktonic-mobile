package app.mobile

import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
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
}
