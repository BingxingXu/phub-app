package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class HostInventoryTest {
    @Test fun displayNamesDoNotRevealAddressesPathsOrControlCharacters() {
        for (value in listOf(null, "", "  ", "AA:bb:CC:dd:EE:ff", "Watch AA-BB-CC-DD-EE-FF",
            "AABBCCDDEEFF", "AA BB CC DD EE FF", "https://example.test/?token=abc", "/data/cache",
            "ABC\nXYZ", "abc\u202Edef", "a".repeat(81))) {
            assertEquals("Device", inventoryTitle(value, "Device"))
        }
        assertEquals("手环 Pro 2", inventoryTitle(" 手环 Pro 2 ", "Device"))
        assertEquals("Live2D · Built in", inventoryTitle("Live2D · Built in", "Service"))
    }

    @Test fun installationAloneDoesNotGrantAccess() {
        assertFalse(inventoryEnabled(false, null, "r1"))
        assertFalse(inventoryEnabled(false, "r1", "r1"))
        assertFalse(inventoryEnabled(true, "r2", "r1"))
        assertTrue(inventoryEnabled(true, "r1", "r1"))
        assertTrue(inventoryEnabled(true, null, "r1"))
    }
}
