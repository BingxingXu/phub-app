package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class GodotTasksTest {
    @Test fun onlySameAccountBuildAndSourceMayResume() {
        val first = GodotIdentity("owner", "owner", "game", "release", "build", false)
        assertEquals(GodotChoice.OPEN, chooseGodotTask(null, first))
        assertEquals(GodotChoice.FOCUS, chooseGodotTask(first, first.copy()))
        for (next in listOf(first.copy(owner = "other"), first.copy(signedIn = null),
            first.copy(signedIn = "other"), first.copy(appId = "other"), first.copy(releaseId = "other"),
            first.copy(buildId = "other"), first.copy(preview = true))) {
            assertEquals(GodotChoice.REPLACE, chooseGodotTask(first, next))
        }
        assertTrue(first.matchesAccount("owner", "owner"))
        assertFalse(first.matchesAccount("owner", null))
        assertFalse(first.matchesAccount("other", "owner"))
    }

    @Test fun ticketIsBoundSingleUseAndExpiresWithoutRelyingOnTimerDelivery() {
        var now = 42L
        val tickets = GodotTickets<String> { now }
        val id = tickets.issue("first")
        assertNull(tickets.take("different"))
        assertEquals("first", tickets.take(id))
        assertNull(tickets.take(id))
        val next = tickets.issue("next")
        now += 30_000
        assertNull(tickets.take(next))
        val last = tickets.issue("last")
        assertNull(tickets.revoke(next))
        assertEquals("last", tickets.revoke(last))
        assertNull(tickets.take(last))
    }
}
