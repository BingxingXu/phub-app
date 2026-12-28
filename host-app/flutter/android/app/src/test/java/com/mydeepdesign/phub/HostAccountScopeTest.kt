package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class HostAccountScopeTest {
    @Test fun guestCannotReuseHandlesAfterLogin() {
        val guest = HostAccountScope(null)
        assertTrue(guest.accepts(null, "state", null))
        assertFalse(guest.accepts(null, "history", null))
        assertTrue(guest.accepts(null, "history", guest.id))
        assertFalse(guest.accepts("alice", "state", null))
        val loggedIn = HostAccountScope("alice")
        assertFalse(loggedIn.accepts("alice", "send", guest.id))
        assertFalse(loggedIn.accepts("bob", "send", loggedIn.id))
        assertFalse(loggedIn.accepts(null, "send", loggedIn.id))
    }

    @Test fun closeDropsLateCallbacksAndRequiresNewScopeEvenForSameOwner() {
        val first = HostAccountScope("alice")
        first.close()
        assertFalse(first.active)
        assertFalse(first.accepts("alice", "state", null))
        assertFalse(first.accepts("alice", "remove", first.id))
        val next = HostAccountScope("alice")
        assertFalse(next.accepts("alice", "remove", first.id))
        assertTrue(next.accepts("alice", "remove", next.id))
    }
}
