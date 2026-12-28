package com.mydeepdesign.phub

import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CompletableDeferred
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
    private val found = linkedMapOf<String, HostBleDevice>()
    private var pending: CompletableDeferred<Boolean>? = null
    private val permissions = activity.activityResultRegistry.register(
        "host-device-permissions", ActivityResultContracts.RequestMultiplePermissions()
    ) { pending?.complete(it.isNotEmpty() && it.values.all { allowed -> allowed }) }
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

    private suspend fun authorize() {
        if (pending != null) throw BusinessFailure("busy")
        if (!ble.hasPermissions(activity)) {
            val result = CompletableDeferred<Boolean>()
            pending = result
            try {
                permissions.launch(ble.missingPermissions(activity).toTypedArray())
                if (!result.await()) throw BusinessFailure("permission_denied")
            } finally { pending = null }
            requireOwner()
        }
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
        pending?.cancel()
        permissions.unregister()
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
                    "scan" -> {
                        authorize()
                        if (!ble.startScan()) throw BusinessFailure("unavailable")
                    }
                    "stop" -> if (bluetooth.isInitialized()) ble.stopScan()
                    "list" -> Unit
                    "detail" -> return services.detail(id)
                    "probe" -> {
                        val candidate = if (args["nearby"] == true) {
                            found[id] ?: throw BusinessFailure("unavailable")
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
