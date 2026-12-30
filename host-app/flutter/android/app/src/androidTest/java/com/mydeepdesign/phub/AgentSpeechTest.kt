package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AgentSpeechTest {
    @Test fun committedLinesOnly() {
        val events = JSONArray()
            .put(JSONObject().put("observation","private").put("choice","unrevealed"))
            .put(JSONObject().put("line","公开证词").put("extra","private"))
            .put(JSONObject().put("line","X".repeat(201)))
            .put(JSONObject().put("line",JSONObject().put("private","hidden")))
        assertEquals(listOf("公开证词"), publicAgentLines(events))
    }

    @Test fun skippingSpeechDoesNotAdvanceOrDiscardNextLine() {
        verifySkip(VoiceStyle.NEUTTS)
    }

    @Test fun bundledSpeechSupportsSkipping() {
        verifySkip(VoiceStyle.LTVOX)
    }

    private fun verifySkip(mode: VoiceStyle) {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext
        assumeTrue(mode.pack.installed(app))
        val speech = AgentSpeech(app,VoiceChoice(mode))
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val played = AtomicInteger()
        val errors = AtomicInteger()
        val ledger = AgentLedger(JSONObject())
        ledger.beginTurn("speech",0,listOf("A"),"digest")
        ledger.stage("A",JSONObject().put("actionId","private-marker"))
        val events = JSONArray()
            .put(JSONObject().put("line","请先听我说完，随后再决定下一步应该前往哪个大厅。"))
            .put(JSONObject().put("line","第二条公开台词。"))
        ledger.commit(ledger.proposal()!!.getString("proposalId"),0,events)
        val before = ledger.data.toString()
        try {
            instrument.runOnMainSync {
                speech.onStarted = { if (played.incrementAndGet()==1) first.countDown() else second.countDown() }
                speech.onError = { errors.incrementAndGet() }
                speech.read(ledger.publicSteps().getJSONArray(0))
            }
            assertTrue("first line never started",first.await(30,TimeUnit.SECONDS))
            instrument.runOnMainSync {
                assertTrue(speech.busy)
                speech.speed = 1.5f
                speech.skip()
            }
            assertTrue("next line never started",second.await(30,TimeUnit.SECONDS))
            instrument.runOnMainSync {
                speech.stop()
                assertFalse(speech.busy)
            }
            assertEquals(2,played.get())
            assertEquals(0,errors.get())
            assertEquals(1,ledger.revision)
            assertEquals(before,ledger.data.toString())
        } finally { instrument.runOnMainSync { speech.close() } }
    }
}
