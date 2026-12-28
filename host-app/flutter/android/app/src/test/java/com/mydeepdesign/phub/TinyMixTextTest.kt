package com.mydeepdesign.phub

import org.junit.Assert.assertEquals
import org.junit.Test

class TinyMixTextTest {
    @Test fun punctuation() {
        for (mark in listOf("…", "……", "...", "⋯⋯", "——", "—", "--", "；", "：", "、")) {
            assertEquals("等,一下", normalizeTinyMixPunctuation("等${mark}一下"))
        }
        assertEquals("他说,真的?好!", normalizeTinyMixPunctuation("他说：“「《真的》？！」好！！！”"))
        assertEquals("Wi-Fi 3.14, don't. It's ok.",
            normalizeTinyMixPunctuation("Wi-Fi 3.14， don't. It’s 'ok'."))
    }

    @Test fun streaming() {
        fun sentences(tiny: Boolean) = buildList<String> {
            val stream = SpeechSentences(shortChunks = true, tinyMix = tiny)
            stream.append("真的！") { add(it) }
            stream.append("？好；再见。", final = true) { add(it) }
        }
        assertEquals(listOf("真的?", "好，再见。"), sentences(true))
        assertEquals(listOf("真的！", "？", "好；", "再见。"), sentences(false))
    }
}
