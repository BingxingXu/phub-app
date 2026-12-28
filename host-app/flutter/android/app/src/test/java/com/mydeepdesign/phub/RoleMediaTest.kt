package com.mydeepdesign.phub

import kotlin.io.encoding.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RoleMediaTest {
    private fun recording(bytes: ByteArray, text: String = "原音试听") =
        JSONObject().put("pcm", Base64.encode(bytes)).put("text", text).toString().toByteArray()

    @Test fun referenceIsOriginalPcmNotSynthesizedSpeech() {
        for (length in listOf(48000, 720000)) {
            val samples = ByteArray(length) { it.toByte() }
            val (text, pcm) = RoleReference.decode(recording(samples))
            assertEquals("原音试听", text)
            assertArrayEquals(samples, pcm)
        }
    }

    @Test fun rejectsTruncationAndMissingTranscript() {
        for (length in listOf(0, 47998, 48001, 720002)) {
            assertTrue(runCatching { RoleReference.decode(recording(ByteArray(length))) }.isFailure)
        }
        assertTrue(runCatching { RoleReference.decode(recording(ByteArray(48000), " ")) }.isFailure)
    }
}
