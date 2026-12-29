package com.mydeepdesign.phub

import android.content.Context

/** The shared UI displays snapshots. Device identifiers stay in the engine-scoped Android adapter. */
internal class BusinessInventory(
    private val context: Context,
    private val account: String,
    private val scope: String,
) {
    fun handle(kind: String, key: String) =
        HostMediaFiles.digest(listOf(scope, kind, key).joinToString("\u0000"))

    private fun row(kind: String, key: String, title: String, description: String, connected: Boolean) =
        mapOf(
            "id" to handle(kind, key),
            "title" to title,
            "description" to description,
            "connected" to connected,
        )

    fun devices(management: Boolean = false): List<Map<String, Any>> {
        val store = HostDeviceAddressStore(context)
        val addresses = store.read(account)
        val bindings = linkedServiceNames(context, account)
        return store.cachedDevices(account).map { device ->
            val state = addresses[device.id]?.let { HostBleManager.connectionSnapshot(context, it) }
                ?: HostBleState.DISCONNECTED
            val status = when (state) {
                HostBleState.CONNECTED -> R.string.host_connected_alt
                HostBleState.CONNECTING -> R.string.host_connecting
                HostBleState.DISCONNECTED -> R.string.host_disconnected
                HostBleState.DISCONNECTING -> R.string.host_disconnecting
                HostBleState.FAILED -> R.string.host_connection_failed
            }
            row("device", device.id, inventoryTitle(device.name, tr(R.string.device_bluetooth_device)),
                tr(R.string.host_bluetooth, tr(status)), state == HostBleState.CONNECTED) + buildMap<String, Any> {
                if (management) addresses[device.id]?.let { put("radio", it.uppercase()) }
                put("connectionState", state.name.lowercase())
                put("addressMissing", device.id !in addresses)
                put("hasLinkedService", device.id in bindings)
                if (device.id in bindings) {
                    put("linkedService", inventoryTitle(bindings[device.id], "MiniService"))
                }
            }
        }
    }

    fun services(): List<Map<String, Any>> = buildList {
        add(row("service", HostAvatarService.ID, tr(R.string.role_builtin_avatar),
            "在聊天和应用中显示动态角色，播放动作并切换表情。", true) +
            mapOf("version" to HostAvatarService.VERSION, "apiVersion" to 1, "builtIn" to true))
        add(row("service",VideoService.ID,"视频服务 · Video Service","陪看 → 备课 · 对白识别、镜头分析和解说轨道",VideoPrepAgent.available) +
            mapOf("version" to VideoService.VERSION, "apiVersion" to 1, "builtIn" to true))
        val names = installedServiceNames(context, account)
        val info = context.getSharedPreferences("installed-service-info:$account", Context.MODE_PRIVATE)
        val installed = HostServiceBroker.get(context).installer.inventory(account)
        val records = installed.map { it.first }
        val pair = legacyDevicePair(records)
        val counterpart = pair?.market
        val legacy = pair?.local
        val bindings = BindingStore(context).load(account).groupBy { it.serviceId }
        for ((record, enabled) in installed) {
            if (counterpart != null && record == legacy) continue
            if (record.accountId != account || record.serviceId in setOf(HostAvatarService.ID, VideoService.ID)) continue
            val title = inventoryTitle(names[record.serviceId], tr(R.string.host_installed_miniservice))
            val version = inventoryTitle(record.version, "—")
            val device = record.deviceProfileFile.isNotEmpty()
            val description = info.getString("${record.serviceId}.description", null)?.takeIf { it.isNotBlank() }
                ?: if (device) "蓝牙设备服务，配对后供已授权的小程序调用。" else "供已授权的小程序调用的本地服务。"
            val previous = if (record == counterpart && legacy != null) {
                mapOf("legacyId" to handle("service", legacy.installationId), "legacyVersion" to legacy.version)
            } else emptyMap()
            val selected = if (device) HostServiceBroker.get(context).installer.deviceEnabled(account, record.serviceId) else enabled
            val bound = bindings[record.serviceId].orEmpty()
                .map { handle("device", it.deviceId) }
            add(row("service", record.installationId, title, description, selected) + previous +
                mapOf("bound" to bound, "canEnable" to device) +
                mapOf("version" to version, "apiVersion" to record.apiVersion, "device" to device,
                    "publisher" to info.getString("${record.serviceId}.publisher", null).orEmpty()))
        }
    }

    /** The opaque handle belongs to this account and release. Inspecting tools does not start a service. */
    fun serviceDetail(id: String?): Map<String, Any> {
        val broker = HostServiceBroker.get(context)
        val api = when (id) {
            handle("service", HostAvatarService.ID) -> HostServiceApiContractParser.parse(broker.avatarContract)
            handle("service", VideoService.ID) -> return mapOf("tools" to listOf(
                mapOf("name" to "video_transcribe", "description" to "识别对白及切镜时间"),
                mapOf("name" to "video_inspect", "description" to "查看指定时间的视频画面"),
            ))
            else -> {
                val record = broker.installer.inventory(account).singleOrNull {
                    it.first.accountId == account && handle("service", it.first.installationId) == id
                }?.first ?: throw BusinessFailure("unavailable")
                val dependency = ServiceDependency(record.serviceId, record.version, record.apiVersion,
                    emptyList(), emptyList(), HostServiceDependencies.EMPTY_DIGEST)
                val installed = broker.installer.verifyInstalled(account, dependency, record.releaseId,
                    requireOpenPolicy = false)
                if (installed.installationId != record.installationId) throw BusinessFailure("unavailable")
                installed.api
            }
        }
        return mapOf("tools" to api.methods.values.map { method ->
            mapOf("name" to method.name, "access" to method.access)
        }, "events" to api.events.toList())
    }
}
