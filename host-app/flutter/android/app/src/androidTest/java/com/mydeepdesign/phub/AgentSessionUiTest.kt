package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class AgentSessionUiTest {
    @Test fun previewAndLegacyCannotOverrideAuthorization() {
        assertEquals("unavailable",agentAdmission(false,true,false,false))
        assertEquals("busy",agentAdmission(true,true,true,false))
        assertEquals("busy",agentAdmission(true,true,false,true))
        assertEquals("closed",agentAdmission(true,false,false,false))
        assertNull(agentAdmission(true,true,false,false))
    }

    @Test fun refusalAndLateConfirmation() {
        val gate = AgentPrompt<Boolean>()
        gate.close()
        gate.choose(true)
        var calls=0
        val result = runCatching { if (gate.await()) calls++ }
        assertEquals("cancelled",agentErrorCode(result.exceptionOrNull()!!))
        assertEquals(0,calls)
        val accepted = AgentPrompt<Boolean>()
        accepted.choose(true)
        accepted.close()
        if (accepted.await()) calls++
        assertEquals(1,calls)
    }
}
