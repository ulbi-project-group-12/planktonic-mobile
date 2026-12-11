package app.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * ru and en hold the same strings with the same placeholders (lint's MissingTranslation catches a
 * missing key, not a dropped `%1$s`), and neither spells the product name: app_name comes from the
 * build.
 */
class LocalizationTest {
    private fun strings(dir: String): Map<String, String> {
        // Unit tests run with the module directory (apps/android/app) as the working directory.
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/$dir/strings.xml"))
        val nodes = document.getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val node = nodes.item(i)
            node.attributes.getNamedItem("name").nodeValue to node.textContent
        }
    }

    private fun placeholders(text: String) = Regex("""%\d+\$[sd]""").findAll(text).map { it.value }.sorted().toList()

    @Test
    fun russianMatchesEnglishKeyForKeyAndPlaceholderForPlaceholder() {
        val en = strings("values")
        val ru = strings("values-ru")
        assertEquals(en.keys, ru.keys)
        for ((key, text) in en) assertEquals(key, placeholders(text), placeholders(ru.getValue(key)))
        assertTrue("app_name comes from the build, not a resource file", "app_name" !in en)
    }
}
