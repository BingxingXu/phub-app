package com.mydeepdesign.phub

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Map only capabilities issued by this engine to account-local records. */
internal class FlutterManagement(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val inventory: BusinessInventory,
    private val current: () -> Boolean,
    private val auth: HostAuthClient?,
) : DefaultLifecycleObserver {
    private val account = owner.local
    private val services = FlutterDeviceServices(activity, account, inventory, ::requireOwner)
    private val catalog = FlutterDeviceCatalog(activity, owner, inventory, auth, ::requireOwner)
    private val addresses by lazy { HostDeviceAddressStore(activity) }
    private val manualOwner = java.util.UUID.randomUUID().toString()
    private val found = linkedMapOf<String, HostBleDevice>()
    private val bluetooth = lazy {
        HostBleManager(activity).apply {
            listener = object : HostBleManager.Listener {
                override fun onScanResults(results: List<HostBleDevice>) {
                    found.clear()
                    for (device in results) found[inventory.handle("scan", device.address)] = device
                }
            }
        }
    }
    private val ble get() = bluetooth.value
    init { activity.lifecycle.addObserver(this) }

    private fun requireOwner() {
        if (!current() || HostOwner.read(activity) != owner) throw BusinessFailure("account_changed")
    }

    private fun authorize() {
        // Flutter requests permissions. Keep the native guard against revocation.
        if (!ble.hasPermissions(activity)) throw BusinessFailure("permission_denied")
        if (!ble.enabled) throw BusinessFailure("bluetooth_off")
    }

    override fun onStop(owner: LifecycleOwner) {
        if (bluetooth.isInitialized()) ble.stopScan()
        services.cancelProbe()
        catalog.close()
    }
    fun dispose() {
        activity.lifecycle.removeObserver(this)
        services.cancelProbe()
        catalog.close()
        HostBleBroker.get(activity).releaseManual(manualOwner)
        if (bluetooth.isInitialized()) ble.close()
        found.clear()
    }

    suspend fun call(args: Map<*, *>): Map<String, Any?> {
        requireOwner()
        val id = args["id"] as? String
        val action = args["action"] as? String ?: "list"
        return when (args["page"]) {
            "serviceCatalog" -> catalog.call(action, id, args["version"] as? String)
            "services" -> withContext(Dispatchers.IO) {
                if (action == "detail") {
                    val detail = inventory.serviceDetail(id)
                    requireOwner()
                    return@withContext detail
                }
                if (action == "enable" || action == "disable") {
                    val broker = HostServiceBroker.get(activity)
                    val record = broker.installer.inventory(account).singleOrNull {
                        inventory.handle("service", it.first.installationId) == id
                    }?.first ?: throw BusinessFailure("unavailable")
                    require(record.accountId == account && record.deviceProfileFile.isNotEmpty())
                    val enabled = action == "enable"
                    if (!enabled && broker.runningForHost(account, record.serviceId)) throw BusinessFailure("busy")
                    if (enabled) {
                        val dep = ServiceDependency(record.serviceId, record.version, record.apiVersion,
                            emptyList(), emptyList(), HostServiceDependencies.EMPTY_DIGEST)
                        val verified = broker.installer.verifyInstalled(account, dep, record.releaseId, requireOpenPolicy = false)
                        require(verified.installationId == record.installationId)
                        requireBleDeviceProfile(verified.profile)
                        HostXor8FrameGate(verified.profile, verified.profileJson)
                    }
                    requireOwner()
                    broker.installer.setDeviceEnabled(account, record.serviceId, enabled)
                    if (!enabled) broker.closeService(account, record.serviceId, "device service disabled")
                    return@withContext mapOf("items" to inventory.services())
                }
                if (action == "uninstall") {
                    val installer = HostServiceBroker.get(activity).installer
                    val record = installer.inventory(account).singleOrNull {
                        inventory.handle("service", it.first.installationId) == id
                    }?.first ?: throw BusinessFailure("unavailable")
                    require(record.serviceId !in setOf(HostAvatarService.ID, VideoService.ID) && record.accountId == account)
                    requireOwner()
                    services.uninstall(record.serviceId)
                } else require(action == "list")
                mapOf("items" to inventory.services(),
                    "catalog" to (auth != null && owner.signedIn != null && hostClientConfig.releaseOrigin != null))
            }
            "devices" -> {
                var message: String? = null
                when(action) {
                    "radioPlatform" -> return mapOf("sdk" to android.os.Build.VERSION.SDK_INT)
                    "radioRecords" -> {
                        val peers = (args["unnamed"] as? List<*>)?.filterIsInstance<String>().orEmpty()
                        val names = mutableMapOf<String, String>()
                        if (peers.isNotEmpty()) {
                            val adapter = activity.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
                            for (address in peers.take(200)) {
                                // Read only names already cached by Android. Never connect to identify a row.
                                val name = runCatching { adapter?.getRemoteDevice(address)?.name }.getOrNull()
                                if (!name.isNullOrBlank()) names[address] = name
                            }
                        }
                        return mapOf("items" to inventory.devices(management = true), "names" to names)
                    }
                    "reserve", "release" -> {
                        val address = args["radio"] as? String ?: throw BusinessFailure("invalid")
                        val radio = HostBleBroker.get(activity)
                        if (action == "reserve") {
                            require(addresses.read(account).values.any { it.equals(address, ignoreCase = true) })
                            if (!radio.reserveManual(address, manualOwner)) throw BusinessFailure("busy")
                        } else radio.releaseManual(manualOwner, address)
                        return emptyMap()
                    }
                    "scan" -> {
                        authorize()
                        if (!ble.startScan()) throw BusinessFailure("unavailable")
                    }
                    "stop" -> if (bluetooth.isInitialized()) ble.stopScan()
                    "list" -> Unit
                    "detail" -> return services.detail(id)
                    "probe" -> {
                        val candidate = if (args["nearby"] == true) {
                            val address = args["radio"] as? String
                            if (address != null && android.bluetooth.BluetoothAdapter.checkBluetoothAddress(address))
                                HostBleDevice(address, (args["label"] as? String)?.take(80), 0)
                            else found[id] ?: throw BusinessFailure("unavailable")
                        } else null
                        authorize()
                        ble.stopScan()
                        return services.probe(id, candidate)
                    }
                    "cancelProbe" -> { services.cancelProbe(); return emptyMap() }
                    "bind" -> {
                        authorize()
                        services.bind(args)
                        found.clear()
                    }
                    "stopDevice", "revoke" -> {
                        val lease = if (action == "revoke") args["lease"] as? String
                            ?: throw BusinessFailure("invalid") else null
                        val status = services.stop(id, lease)
                        return services.detail(id) + ("message" to status)
                    }
                    "connect", "disconnect", "unbind" -> {
                        if (action != "unbind") authorize()
                        val devices = addresses.cachedDevices(account)
                        val device = devices.singleOrNull { inventory.handle("device", it.id) == id }
                            ?: throw BusinessFailure("unavailable")
                        val address = addresses.read(account)[device.id]
                        if (action == "unbind") {
                            HostServiceBroker.get(activity).onDeviceUnbound(account, device.id)
                            if (address != null) ble.disconnect(address)
                            addresses.remove(account, device.id)
                            BindingStore(activity).remove(account, device.id)
                            addresses.cacheDevices(account, devices - device)
                        } else if (address == null) throw BusinessFailure("unavailable")
                        else if (action == "connect") ble.connect(address) else {
                            message = services.stop(id)
                            requireOwner()
                            ble.disconnect(address)
                        }
                    }
                    else -> throw BusinessFailure("invalid")
                }
                mapOf("message" to message, "items" to withContext(Dispatchers.IO) { inventory.devices() },
                    "scanning" to (bluetooth.isInitialized() && ble.isScanning),
                    "nearby" to found.entries.mapIndexed { index, (key, value) ->
                        val title = value.name ?: "${tr(R.string.device_bluetooth_device)} ${index + 1}"
                        mapOf("id" to key, "title" to title,
                            "description" to "${value.rssi} dBm")
                    })
            }
            else -> throw BusinessFailure("invalid")
        }
    }
}
