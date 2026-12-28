package __PACKAGE__

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal enum class HostBleState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    FAILED,
}

internal data class HostBleDevice(
    val address: String,
    val name: String?,
    val rssi: Int,
    /** Advertised service UUIDs; only a hint until [GattIdentitySpec.identify] runs. */
    val serviceUuids: List<String> = emptyList(),
)

/** Preserve first discovery order for one scan, including at the display limit. */
internal class BleScanResults {
    private val devices = linkedMapOf<String, HostBleDevice>()

    @Synchronized
    fun record(device: HostBleDevice, advertisedName: String? = null): HostBleDevice {
        // Android's cached name and individual advertising packets may be shortened or absent.
        val name = listOfNotNull(advertisedName, device.name, devices[device.address]?.name)
            .map { it.trim() }.filter { it.isNotEmpty() }.maxByOrNull { it.length }
        val updated = device.copy(name = name)
        devices[device.address] = updated
        return updated
    }

    @Synchronized fun snapshot(limit: Int) = devices.values.take(limit)
    @Synchronized fun clear() = devices.clear()
}

private val BLUETOOTH_ADDRESS = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")

internal fun isBluetoothAddress(value: String): Boolean =
    BLUETOOTH_ADDRESS.matches(value)

/**
 * Thin wrapper around the platform BLE scanner and GATT client. Connection state comes only
 * from BluetoothGatt callbacks, never from the account inventory. The MAC address is used
 * for local Bluetooth calls and encrypted local storage; it is never sent to WorkBench.
 */
internal class HostBleManager(context: Context) {
    interface Listener {
        fun onScanStateChanged(scanning: Boolean) {}
        fun onScanResults(results: List<HostBleDevice>) {}
        fun onConnectionStateChanged(address: String, state: HostBleState) {}
        fun onBluetoothStateChanged(enabled: Boolean) {}
        fun onScanFailed(message: String) {}
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val results = BleScanResults()
    private val failures = ConcurrentHashMap<String, String>()
    private val lastPublish = AtomicLong(0L)
    private val publishScheduled = AtomicBoolean(false)
    private val broker = HostBleBroker.get(appContext)
    private var scanner: BluetoothLeScanner? = null

    @Volatile
    private var scanning = false

    @Volatile
    var listener: Listener? = null

    val supported: Boolean get() = adapter != null
    val enabled: Boolean
        get() = try {
            adapter?.isEnabled == true
        } catch (_: SecurityException) {
            false
        }
    val isScanning: Boolean get() = scanning


    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun missingPermissions(context: Context): List<String> =
        requiredPermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }

    fun hasPermissions(context: Context): Boolean = missingPermissions(context).isEmpty()

    fun stateFor(address: String): HostBleState = broker.stateFor(address, OWNER)

    /** Last local connect/ownership failure for the device page, if any. */
    fun lastFailure(address: String): String? = failures[address]

    @SuppressLint("MissingPermission")
    fun startScan(): Boolean {
        if (scanning) return true
        val adapter = adapter ?: return false
        if (!enabled || missingPermissions(appContext).isNotEmpty()) return false
        val scanner = try {
            adapter.bluetoothLeScanner
        } catch (_: SecurityException) {
            null
        } ?: return false
        this.scanner = scanner
        results.clear()
        scanning = true
        listener?.onScanResults(emptyList())
        listener?.onScanStateChanged(true)
        main.postDelayed(scanTimeout, SCAN_TIMEOUT_MS)
        return try {
            scanner.startScan(
                null,
                ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build(),
                scanCallback,
            )
            true
        } catch (_: Exception) {
            scanning = false
            main.removeCallbacks(scanTimeout)
            listener?.onScanStateChanged(false)
            false
        }
    }

    fun stopScan() {
        val wasScanning = scanning
        scanning = false
        main.removeCallbacks(scanTimeout)
        main.removeCallbacks(publishRunnable)
        publishScheduled.set(false)
        val active = scanner
        scanner = null
        if (active != null) {
            try {
                active.stopScan(scanCallback)
            } catch (_: Exception) {
                // Bluetooth may already be off.
            }
        }
        if (wasScanning) listener?.onScanStateChanged(false)
    }

    @SuppressLint("MissingPermission")
    fun connect(address: String) {
        if (!isBluetoothAddress(address)) return
        if (adapter == null) return
        if (!enabled || missingPermissions(appContext).isNotEmpty()) return
        failures.remove(address)
        when (val result = broker.connect(address, OWNER)) {
            is BrokerConnectResult.Connected -> Unit
            is BrokerConnectResult.Busy -> fail(address, result.message)
            is BrokerConnectResult.Unavailable -> fail(address, result.message)
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect(address: String) {
        if (!isBluetoothAddress(address)) return
        failures.remove(address)
        if (!broker.release(address, OWNER)) {
            listener?.onConnectionStateChanged(address, HostBleState.DISCONNECTED)
        }
    }

    fun disconnectAll() {
        failures.clear()
        broker.releaseAll(OWNER)
    }

    fun close() {
        listener = null
        stopScan()
        broker.removeObserver(observer)
        broker.releaseAll(OWNER)
        runCatching { appContext.unregisterReceiver(receiver) }
        main.removeCallbacksAndMessages(null)
    }

    private fun fail(address: String, message: String) {
        failures[address] = message
        main.post { listener?.onConnectionStateChanged(address, HostBleState.FAILED) }
    }

    private fun publishResults() {
        listener?.onScanResults(results.snapshot(MAX_RESULTS))
    }

    private fun schedulePublish() {
        val now = SystemClock.uptimeMillis()
        val last = lastPublish.get()
        if (now - last >= PUBLISH_INTERVAL_MS) {
            lastPublish.set(now)
            main.post { publishResults() }
            return
        }
        if (publishScheduled.compareAndSet(false, true)) {
            main.postDelayed(publishRunnable, PUBLISH_INTERVAL_MS)
        }
    }

    private val publishRunnable = Runnable {
        publishScheduled.set(false)
        lastPublish.set(SystemClock.uptimeMillis())
        publishResults()
    }

    private val scanTimeout = Runnable {
        stopScan()
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            if (!scanning) return
            result?.let(::record)
        }

        override fun onBatchScanResults(batch: MutableList<ScanResult>?) {
            if (!scanning) return
            batch?.forEach(::record)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            main.removeCallbacks(scanTimeout)
            main.post {
                listener?.onScanStateChanged(false)
                listener?.onScanFailed(scanFailureMessage(errorCode))
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun record(result: ScanResult) {
        val device = result.device
        val address = try {
            device.address
        } catch (_: SecurityException) {
            return
        }
        if (!isBluetoothAddress(address)) return
        val name = try {
            device.name
        } catch (_: SecurityException) {
            null
        }
        val serviceUuids = try {
            result.scanRecord?.serviceUuids?.map { it.toString() }.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        }
        val found = results.record(
            HostBleDevice(address, name, result.rssi, serviceUuids),
            result.scanRecord?.deviceName,
        )
        broker.recordScan(
            BleScanMetadata(
                address = found.address,
                name = found.name,
                rssi = found.rssi,
                serviceUuids = found.serviceUuids,
            ),
        )
        schedulePublish()
    }

    private val observer = object : HostBleBroker.Observer {
        override fun onConnectionStateChanged(
            address: String,
            owner: String,
            state: HostBleState,
            reason: String?,
        ) {
            if (owner != OWNER) return
            if (state == HostBleState.CONNECTED || state == HostBleState.DISCONNECTED) {
                failures.remove(address)
            }
            main.post { listener?.onConnectionStateChanged(address, state) }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_OFF -> {
                    stopScan()
                    broker.onBluetoothOff()
                    listener?.onBluetoothStateChanged(false)
                }

                BluetoothAdapter.STATE_ON -> listener?.onBluetoothStateChanged(true)
            }
        }
    }
    init {
        broker.addObserver(observer)
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appContext.registerReceiver(receiver, filter)
            }
        } catch (_: Exception) {
            // The app still works without adapter state broadcasts; scans simply fail.
        }
    }

    private fun scanFailureMessage(errorCode: Int): String = when (errorCode) {
        ScanCallback.SCAN_FAILED_ALREADY_STARTED -> tr(R.string.device_bluetooth_scan_already_in_progress)
        ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> tr(R.string.device_scan_initialization_failed_restart_bluetooth_and_try)
        ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> tr(R.string.device_bluetooth_scan_failed_try_again_later)
        ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> tr(R.string.device_bluetooth_le_scanning_unsupported)
        ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES -> tr(R.string.device_insufficient_bluetooth_scan_resources_retry_later)
        else -> tr(R.string.device_bluetooth_scan_failed_try_again_later)
    }

    companion object {
        private const val SCAN_TIMEOUT_MS = 20_000L
        private const val PUBLISH_INTERVAL_MS = 350L
        private const val MAX_RESULTS = 40
        private const val OWNER = "host:debug-device-page"

        // Mirrors the native device page. No scan, listener or new GATT session.
        fun connectionSnapshot(context: Context, address: String): HostBleState =
            HostBleBroker.get(context).stateFor(address, OWNER)
    }
}

/**
 * Encrypted local device inventory. Keep the original storage partitions, IDs and
 * address keys so upgrades preserve pairings and service references.
 */
internal class HostDeviceAddressStore(context: Context) {
    private val secure = HostSecureStore(
        context,
        prefsName = "workbench_host_devices",
        alias = "workbench_host_devices_key",
    )
    private val metadata = HostSecureStore(
        context,
        prefsName = "workbench_host_device_metadata",
        alias = "workbench_host_device_metadata_key",
    )

    @Synchronized
    fun read(userId: String): Map<String, String> {
        val user = readAll().optJSONObject(userId) ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        val keys = user.keys()
        while (keys.hasNext()) {
            val deviceId = keys.next()
            val address = user.optString(deviceId)
            if (deviceId.isNotBlank() && isBluetoothAddress(address)) {
                result[deviceId] = address
            }
        }
        return result
    }

    /**
     * Local inventory for [userId]. It contains only opaque device IDs
     * and display names. If no authoritative inventory has ever been cached, locally known
     * address-only entries are shown under a generic name; the MAC is never exposed here.
     */
    @Synchronized
    fun cachedDevices(userId: String): List<HostDevice> {
        if (userId.isBlank()) return emptyList()
        val all = readAllMetadata()
        val cached = all.optJSONArray(userId)
        if (cached != null) {
            val result = ArrayList<HostDevice>(cached.length())
            val seen = LinkedHashSet<String>()
            for (index in 0 until cached.length()) {
                val item = cached.optJSONObject(index) ?: continue
                val deviceId = item.optString("id")
                if (deviceId.isBlank() || !seen.add(deviceId)) continue
                val name = item.optString("name").trim().ifEmpty { GENERIC_DEVICE_NAME }
                result += HostDevice(id = deviceId, name = name, transport = "ble")
            }
            return result
        }
        return read(userId).keys.map { deviceId ->
            HostDevice(id = deviceId, name = GENERIC_DEVICE_NAME, transport = "ble")
        }
    }

    /**
     * Records the authoritative device inventory for [userId]. An empty list is meaningful:
     * it deliberately excludes devices that only have a leftover local address.
     */
    @Synchronized
    fun cacheDevices(userId: String, devices: List<HostDevice>) {
        if (userId.isBlank()) return
        val serialized = JSONArray()
        val seen = HashSet<String>()
        for (device in devices) {
            if (device.id.isBlank() || !seen.add(device.id)) continue
            serialized.put(
                JSONObject()
                    .put("id", device.id)
                    .put("name", device.name.trim().ifEmpty { GENERIC_DEVICE_NAME })
                    .put("transport", "ble"),
            )
        }
        val all = readAllMetadata()
        if (all.optJSONArray(userId)?.toString() == serialized.toString()) return
        all.put(userId, serialized)
        writeAllMetadata(all)
    }

    @Synchronized
    fun put(userId: String, deviceId: String, address: String) {
        if (userId.isBlank() || deviceId.isBlank() || !isBluetoothAddress(address)) return
        val all = readAll()
        val user = all.optJSONObject(userId) ?: JSONObject()
        user.put(deviceId, address)
        all.put(userId, user)
        writeAll(all)
    }

    @Synchronized
    fun remove(userId: String, deviceId: String) {
        val all = readAll()
        val user = all.optJSONObject(userId) ?: return
        user.remove(deviceId)
        if (user.length() == 0) all.remove(userId) else all.put(userId, user)
        writeAll(all)
    }

    private fun readAll(): JSONObject {
        val raw = secure.read() ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            secure.clear()
            JSONObject()
        }
    }

    private fun writeAll(all: JSONObject) {
        secure.write(all.toString())
    }

    private fun readAllMetadata(): JSONObject {
        val raw = metadata.read() ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            metadata.clear()
            JSONObject()
        }
    }

    private fun writeAllMetadata(all: JSONObject) {
        metadata.write(all.toString())
    }

    private companion object {
        val GENERIC_DEVICE_NAME get() = tr(R.string.device_bluetooth_device)
    }
}
