package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class MiniSlotsTest {
    @Test fun twoSlotsReuseAndRequireChoiceBeforeEviction() {
        val left = MiniSlot(0,"a")
        val right = MiniSlot(1,"b")
        assertEquals(SlotChoice.Launch(0),chooseMiniSlot(emptyList(),"a"))
        assertEquals(SlotChoice.Launch(1),chooseMiniSlot(listOf(left),"b"))
        assertEquals(SlotChoice.Resume(0),chooseMiniSlot(listOf(right,left),"a"))
        assertEquals(SlotChoice.Full,chooseMiniSlot(listOf(left,right),"c"))
        assertEquals(SlotChoice.Launch(0),chooseMiniSlot(listOf(right),"c"))
    }

    @Test fun launchIdentitySeparatesSignedOutDownloadsAndPreviews() {
        fun key(who: String? = "a", preview: Boolean = false) =
            MiniTasks.identity("a",who,"app",preview)
        assertEquals(4,setOf(key(),key(null),key("b"),key(preview=true)).size)
    }

    @Test fun proxyOnlyHandlesHostNamespaces() {
        assertTrue(sharedNamespace("workbench_host_capability_consent"))
        assertTrue(sharedNamespace("game_companion"))
        assertFalse(sharedNamespace("workbench_../x"))
        assertFalse(sharedNamespace("another-sdk"))
    }
}
