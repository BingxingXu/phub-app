package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class CloudSettingsTest {
    @Test fun catalogSurvivesReopeningAndCanStillBeSelectedOffline() {
        val first = CloudCatalog(listOf("one" to "One", "two" to "模型二"), 1000)
        val restored = CloudCatalog.decode(first.encode())
        assertEquals(first, restored)
        assertTrue(restored.contains("two"))
        assertFalse(restored.contains("unknown"))
        assertEquals(false, restored.snapshot(1001)["cloudRefresh"])
        val expired = restored.snapshot(1000 + 6 * 3600_000L)
        assertEquals(true, expired["cloudRefresh"])
        assertEquals(first.snapshot(1001)["cloudModels"], expired["cloudModels"])
        for (bad in listOf(null, "{", "{}")) {
            assertEquals(true, CloudCatalog.decode(bad).snapshot(1001)["cloudRefresh"])
        }
    }

    @Test fun chatAndSpeechCatalogsAndChoicesAreScoped() {
        val keys = listOf("alice", "bob").flatMap {
            listOf(CloudCatalog.key(it, false), CloudCatalog.key(it, true), cloudVoiceKey(it))
        }
        assertEquals(6, keys.toSet().size)
    }

    @Test fun cloudSpeechGroupsSentencesAndDoesNotSplitEmoji() {
        val chunks = mutableListOf<String>()
        val text = "你好。".repeat(12) + "字".repeat(203) + "😀" + "后半句。"
        SpeechSentences(phub = true).append(text, true, chunks::add)
        assertEquals(2, chunks.size)
        assertTrue(chunks.first().endsWith("😀"))
        assertEquals(text, chunks.joinToString(""))
    }
}
