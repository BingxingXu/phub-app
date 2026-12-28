package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class BleScanResultsTest {
    @Test fun signalChangesAndNewArrivalsNeverDisplaceExistingRows() {
        val results = BleScanResults()
        val first = HostBleDevice("a", "耳机", -60)
        val second = HostBleDevice("b", "耳机", -80)
        results.record(first)
        results.record(second)
        results.record(second.copy(rssi = -40))
        results.record(HostBleDevice("c", null, -30))
        assertEquals(listOf(first, second.copy(rssi = -40)), results.snapshot(2))
        results.clear()
        results.record(second)
        assertEquals(listOf(second), results.snapshot(2))
    }

    @Test fun fullNameSurvivesShortOrMissingAdvertisementsUntilRescan() {
        val results = BleScanResults()
        val device = HostBleDevice("a", "NGML", -70)
        val full = "NGML/bC1bmueim+jRpWRlbcwg"
        results.record(device, "  $full ")
        results.record(device, "NGML")
        results.record(device.copy(name = null, rssi = -50))
        assertEquals(device.copy(name = full, rssi = -50), results.snapshot(1).single())
        results.clear()
        results.record(device.copy(name = null), " ")
        assertNull(results.snapshot(1).single().name)
    }
}
