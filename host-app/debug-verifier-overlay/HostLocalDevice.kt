package __PACKAGE__

import java.util.UUID

internal fun localBleDevice(devices: List<HostDevice>, addresses: Map<String, String>,
                            address: String, name: String): HostDevice {
    require(address.isNotBlank() && name.trim().length in 1..80)
    return devices.firstOrNull { addresses[it.id].equals(address, ignoreCase = true) }
        ?: HostDevice(UUID.randomUUID().toString(), name.trim(), "ble")
}
