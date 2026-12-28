package com.mydeepdesign.phub

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test

class HostLanguageTest {
    @Test fun followsPrimarySystemLanguageWithEnglishFallback() {
        assertEquals("zh", HostLanguage.resolve("", Locale.TAIWAN).language)
        assertEquals("en", HostLanguage.resolve("", Locale.US).language)
        assertEquals("en", HostLanguage.resolve("", Locale.JAPAN).language)
        assertEquals("en", HostLanguage.resolve("", Locale.ROOT).language)
    }

    @Test fun translationsHaveMatchingKeysAndArguments() {
        fun strings(folder: String): Map<String, List<String>> {
            val xml = File("src/main/res/$folder/host_strings.xml")
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(xml).getElementsByTagName("string")
            val placeholders = Regex("%[0-9]+\\$[sdf]")
            return (0 until nodes.length).associate { index ->
                val node = nodes.item(index)
                node.attributes.getNamedItem("name").nodeValue to
                    placeholders.findAll(node.textContent).map { it.value }.sorted().toList()
            }
        }
        assertEquals(strings("values"), strings("values-zh"))
    }

    @Test fun explicitChoiceOverridesSystem() {
        assertEquals("en", HostLanguage.resolve("en", Locale.CHINA).language)
        assertEquals("zh", HostLanguage.resolve("zh", Locale.US).language)
    }
}
