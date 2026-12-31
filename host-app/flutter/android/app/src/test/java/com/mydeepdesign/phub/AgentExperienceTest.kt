package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class AgentExperienceTest {
    @Test fun ownerCheckedOnEveryAttempt() {
        checkExperienceOwner("a","a")
        for (changed in listOf("b",null)) assertThrows(HostChatCancelledException::class.java) {
            checkExperienceOwner("a",changed)
        }
    }
    @Test fun characterLimitAndScope() {
        assertTrue(validExperience("🔑".repeat(120)))
        assertFalse(validExperience("🔑".repeat(121)))
        assertFalse(validExperience("   "))
        assertEquals(emptyList<String>(),experiencePayload("miniapp",listOf("private")))
        assertEquals(listOf("3","2","1","0"),experiencePayload("home",listOf("3","2","1","0")))
    }
}
