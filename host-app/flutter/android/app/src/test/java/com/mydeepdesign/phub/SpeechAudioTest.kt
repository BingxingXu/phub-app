package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class SpeechAudioTest {
    @Test fun retiredVoiceMigratesWithoutReplacingTinyMix() {
        assertSame(VoiceStyle.NEUTTS, VoiceStyle.from("MALE"))
        assertSame(VoiceStyle.TINY_MALE, VoiceStyle.from("TINY_MALE"))
        assertFalse(VoiceStyle.entries.any { it.name == "MALE" })
    }

    @Test fun ltvoxRenderedFramesAndLanguage() {
        val ids = byteArrayOf(1,4,25,25,47,37,0,(128+14).toByte(),(128+38).toByte())
        val audio = SpeechAudio(FloatArray(1800){.1f},16000,ltVoxPhones(ids,1800))
        assertEquals(8,audio.phones.size)
        assertEquals(0f,audio.mouthAt(399).open)
        assertEquals(.95f,audio.mouthAt(400).open)
        assertEquals(.95f,audio.mouthAt(799).open)
        assertTrue(audio.mouthAt(800).form < 0)
        assertTrue(audio.mouthAt(1000).form > 0)
        assertEquals(MouthPose.rest,audio.mouthAt(1200))
        assertEquals(MouthPose.rest,audio.mouthAt(1400))
        assertTrue(audio.mouthAt(1600).form > 0)
        assertEquals(MouthPose.rest,audio.mouthAt(1800))
    }

    @Test fun missingIncompleteAndInvalidTimingUsePcm() {
        val samples = FloatArray(800) { if (it < 400) .04f else 0f }
        val cue = TimedPhone(10,100,"b",MouthPose.rest)
        val audio = SpeechAudio(samples,16000,listOf(cue))
        assertEquals(.468f,audio.mouthAt(0).open,.0001f)
        assertEquals(0f,audio.mouthAt(10).open)
        assertEquals(0f,audio.mouthAt(400).open)
        assertTrue(ltVoxPhones(byteArrayOf(5),samples.size).isEmpty())
        for (bad in listOf(emptyList(),listOf(cue,cue),listOf(cue.copy(end=900)),
            listOf(cue.copy(pose=MouthPose(Float.NaN))))) {
            assertTrue(SpeechAudio(samples,16000,bad).mouthAt(10).open > 0)
        }
    }
}
