package com.mydeepdesign.phub

import org.junit.Assert.*
import org.junit.Test

class LocalDeviceTest {
    private val address = "AA:BB:CC:DD:EE:FF"

    @Test fun rescanPreservesExistingIdentityNameAndServiceBinding() {
        val original = HostDevice("2a322449-9d1a-4875-a768-11b4cd956526", "原设备", "ble")
        val binding = DeviceServiceBinding(original.id, "retired", serviceName = "SKG")
        val saved = localBleDevice(listOf(original), mapOf(original.id to address), address.lowercase(), "新名称")
        assertSame(original, saved)
        assertEquals(binding.deviceId, saved.id)
    }

    @Test fun newPairingDoesNotMergeDevicesByNameOrUseTheMacAsId() {
        val first = localBleDevice(emptyList(), emptyMap(), address, "  BLE  ")
        val next = localBleDevice(listOf(first), mapOf(first.id to address), "AA:BB:CC:DD:EE:01", "BLE")
        assertNotEquals(first.id, next.id)
        assertNotEquals(address, first.id)
        assertEquals("BLE", first.name)
        assertEquals("ble", first.transport)
        assertThrows(IllegalArgumentException::class.java) { localBleDevice(emptyList(), emptyMap(), address, " ") }
    }
}
