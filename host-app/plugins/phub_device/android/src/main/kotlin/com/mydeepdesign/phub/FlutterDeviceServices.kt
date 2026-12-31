package com.mydeepdesign.phub

import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One foreground engine owns the read-only probe. Flutter sees no radio addresses, lease IDs or tokens. */
internal class FlutterDeviceServices(
    private val activity: HostFlutterActivity,
    private val account: String,
    private val inventory: BusinessInventory,
    private val checkOwner: () -> Unit,
) {
    private val addresses by lazy { HostDeviceAddressStore(activity) }
    private val registry by lazy { HostServiceRegistry(activity.applicationContext) }
    private val broker get() = HostServiceBroker.get(activity)
    private val events = HostServiceEventLog()
    private val probeOwner = "host:device-services-probe:" + UUID.randomUUID()
    private var probeResult: CompletableDeferred<DeviceProbe>? = null
    private var pending: Pairing? = null
    private var generation = 0
    private data class Pairing(
        val ticket: String, val issued: Long, val found: HostBleDevice, val prior: HostDevice?,
        val probe: DeviceProbe, val profiles: Map<String, Candidate>,
    )
    private data class Candidate(
        val binding: DeviceServiceBinding, val required: BleProfileRequirement,
        val generation: Long, val manifestDigest: String,
    )

    fun cancelProbe() {
        generation++
        probeResult?.cancel()
        probeResult = null
        pending = null
        HostBleBroker.get(activity).releaseAll(probeOwner)
    }

    private fun foreground() {
        checkOwner()
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED || activity.isFinishing) {
            throw BusinessFailure("foreground_required")
        }
    }

    private fun device(id: String?) = addresses.cachedDevices(account)
        .singleOrNull { inventory.handle("device", it.id) == id } ?: throw BusinessFailure("unavailable")

    private fun binding(device: HostDevice) = BindingStore(activity).load(account)
        .singleOrNull { it.deviceId == device.id }

    suspend fun probe(id: String?, candidate: HostBleDevice?): Map<String, Any?> {
        foreground()
        cancelProbe()
        val active = generation
        val prior = if (candidate == null) device(id) else null
        val found = candidate ?: HostBleDevice(addresses.read(account)[requireNotNull(prior).id]
            ?: throw BusinessFailure("unavailable"), prior.name, 0)
        val profiles = withContext(Dispatchers.IO) {
            reviewedOptions { identity, _ -> identity }.values.toSet()
        }
        foreground()
        if (active != generation) throw BusinessFailure("cancelled")
        val radio = HostBleBroker.get(activity)
        val result = CompletableDeferred<DeviceProbe>()
        val listener = object : GattSessionListener {
            override val probeProfiles = profiles
            override fun onIdentity(address: String, identity: DeviceIdentity) {
                if (active != generation || result.isCompleted) return
                val snapshot = radio.sessionFor(address, probeOwner)?.snapshot
                val services = snapshot?.services.orEmpty().map { service ->
                    ProbeService(service.uuid, service.characteristics.map { ProbeCharacteristic(it.uuid, it.properties) })
                }
                val model = snapshot?.modelNumber?.takeIf { it.isNotBlank() }
                result.complete(normalizeProbe(when (identity) {
                    is DeviceIdentity.Verified -> DeviceProbe(identity.model.ifBlank { model.orEmpty() }, services, true)
                    is DeviceIdentity.Rejected -> DeviceProbe(model, services, false, identity.reasons)
                }))
            }
            override fun onProtocolFailure(address: String, code: String) {
                result.completeExceptionally(BusinessFailure("probe_failed"))
            }
            override fun onStateChanged(address: String, state: HostBleState, reason: String?) {
                if (state == HostBleState.FAILED) result.completeExceptionally(BusinessFailure("probe_failed"))
            }
        }
        probeResult = result
        val snapshot = try {
            when (radio.connect(found.address, probeOwner, listener)) {
                is BrokerConnectResult.Busy -> throw BusinessFailure("busy")
                is BrokerConnectResult.Unavailable -> throw BusinessFailure("unavailable")
                is BrokerConnectResult.Connected -> withTimeoutOrNull(35_000) { result.await() }
                    ?: throw BusinessFailure("probe_failed")
            }
        } finally {
            if (active == generation) {
                radio.release(found.address, probeOwner)
                probeResult = null
            }
        }
        val options = withContext(Dispatchers.IO) { candidates(snapshot) }
        foreground()
        if (active != generation) throw BusinessFailure("cancelled")
        val ticket = UUID.randomUUID().toString()
        pending = Pairing(ticket, SystemClock.elapsedRealtime(), found, prior, snapshot, options)
        return mapOf("ticket" to ticket, "name" to found.name?.trim()?.take(80)?.ifEmpty { null },
            "verified" to snapshot.verified, "recognition" to deviceRecognitionLabel(snapshot),
            "model" to snapshot.model, "reasons" to snapshot.reasons,
            "services" to snapshot.services.map { service ->
                mapOf("uuid" to service.uuid, "characteristics" to service.characteristics.map {
                    mapOf("uuid" to it.uuid, "properties" to it.properties)
                })
            },
            "profiles" to options.map { (handle, item) ->
                val binding = item.binding
                val gatt = item.required
                mapOf("id" to handle, "title" to binding.serviceName, "version" to binding.installedVersion,
                    "model" to binding.model, "serviceUuid" to gatt.serviceUuids.single(),
                    "readUuid" to gatt.readUuids.singleOrNull(), "writeUuid" to gatt.writeUuids.single(),
                    "notifyUuid" to gatt.notifyUuids.single())
            })
    }

    /** Return reviewed declarations only. Dart matches the snapshot before offering a binding. */
    private fun candidates(snapshot: DeviceProbe): Map<String,Candidate> {
        if (!snapshot.verified || snapshot.services.isEmpty()) return emptyMap()
        val names = installedServiceNames(activity, account)
        return reviewedOptions { identity, installed ->
            val profile = installed.profile
            val required = BleProfileRequirement(listOf(profile.serviceUuid), listOfNotNull(profile.readUuid),
                listOf(profile.writeUuid), listOf(profile.notifyUuid))
            Candidate(DeviceServiceBinding(
                deviceId = "", serviceId = installed.serviceId,
                serviceName = names[installed.serviceId] ?: "MiniService ${installed.serviceId.take(8)}",
                apiVersion = installed.apiVersion, model = identity.expectedModel,
                serviceUuids = required.serviceUuids, installedVersion = installed.version), required, installed.generation, installed.manifestDigest)
        }
    }

    private fun <T : Any> reviewedOptions(
        select: (GattIdentitySpec, VerifiedServiceInstallation) -> T?,
    ): Map<String, T> {
        return devicePairingOptions(account, broker.installer.inventory(account)) { record ->
            if (!broker.installer.deviceEnabled(account, record.serviceId)) return@devicePairingOptions null
            val dependency = ServiceDependency(record.serviceId, record.version, record.apiVersion,
                emptyList(), emptyList(), HostServiceDependencies.EMPTY_DIGEST)
            val installed: VerifiedServiceInstallation
            val identity: GattIdentitySpec
            try {
                installed = broker.installer.verifyInstalled(account, dependency, record.releaseId, requireOpenPolicy = false)
                requireBleDeviceProfile(installed.profile)
                identity = HostXor8FrameGate(installed.profile, installed.profileJson).identity
            } catch (_: HostServiceException) { return@devicePairingOptions null }
            if (installed.installationId != record.installationId || installed.generation != record.generation ||
                installed.manifestDigest != record.manifestDigest) return@devicePairingOptions null
            val value = select(identity, installed) ?: return@devicePairingOptions null
            inventory.handle("binding", installed.installationId) to value
        }
    }

    suspend fun bind(args: Map<*, *>) {
        foreground()
        val active = generation
        val pairing = pending ?: throw BusinessFailure("probe_expired")
        fun checkTicket() {
            val decision = HostCore.call("servicePlan", org.json.JSONObject().put("action", "deviceTicket")
                .put("current", pairing.ticket == args["ticket"] && active == generation)
                .put("elapsed", SystemClock.elapsedRealtime() - pairing.issued))
            if (!decision.getBoolean("allow")) throw BusinessFailure("probe_expired")
        }
        checkTicket()
        pending = null
        val target = args["binding"]
        val service = if (target == null) null else {
            require(target is String)
            val expected = pairing.profiles[target] ?: throw BusinessFailure("invalid")
            val current = withContext(Dispatchers.IO) { candidates(pairing.probe)[target] }
            // Never grant hardware access on the strength of client-side filtering.
            if (current != expected || pairing.probe.model != expected.binding.model ||
                matchDeviceProfile(pairing.probe, expected.required) !is ProfileMatch.Matched)
                throw BusinessFailure("probe_expired")
            expected.binding
        }
        foreground()
        if (active != generation) throw BusinessFailure("cancelled")
        val devices = addresses.cachedDevices(account)
        val name = pairing.prior?.name ?: (args["name"] as? String)?.trim() ?: throw BusinessFailure("invalid")
        val row = localBleDevice(devices, addresses.read(account), pairing.found.address, name)
        if (pairing.prior != null && row.id != pairing.prior.id) throw BusinessFailure("unavailable")
        val prior = binding(row)
        if (service != null && prior != null && broker.runningForHost(account, prior.serviceId)) {
            throw BusinessFailure("busy")
        }
        checkTicket()
        if (devices.none { it.id == row.id }) {
            addresses.put(account, row.id, pairing.found.address)
            addresses.cacheDevices(account, devices + row)
        }
        if (service != null) {
            BindingStore(activity).put(account, service.copy(deviceId = row.id, boundAt = System.currentTimeMillis(),
                publisher = prior?.takeIf { it.serviceId == service.serviceId }?.publisher))
        }
    }

    suspend fun detail(id: String?): Map<String, Any?> = withContext(Dispatchers.IO) {
        checkOwner()
        val row = device(id)
        val address = addresses.read(account)[row.id]
        val bound = binding(row)
        val result = mutableMapOf<String, Any?>("name" to row.name, "transport" to row.transport,
            "canProbe" to (address != null),
            "connected" to (address != null && HostBleBroker.get(activity).stateFor(address) == HostBleState.CONNECTED))
        if (bound != null) {
            val service = bound.serviceId
            val holder = broker.controllerForHost(account, row.id, service)
            val record = HostServiceVersions.highest(registry.installed(account, service)) { it.version }
            result.putAll(mapOf("service" to (bound.serviceName ?: "MiniService"),
                "publisher" to bound.publisher, "model" to bound.model,
                "version" to record?.version, "apiVersion" to (record?.apiVersion ?: bound.apiVersion),
                "running" to broker.runningForHost(account, service), "failure" to registry.failure(account, service),
                "controller" to holder?.appId, "lease" to holder?.let { inventory.handle("lease", it.leaseId) },
                "events" to events.summary(service)))
        }
        result
    }

    suspend fun stop(id: String?, leaseHandle: String? = null): String {
        foreground()
        val row = device(id)
        val bound = binding(row)
        val lease = if (leaseHandle == null) null else {
            val holder = bound?.let { broker.controllerForHost(account, row.id, it.serviceId) }
            if (holder == null || inventory.handle("lease",holder.leaseId) != leaseHandle) throw BusinessFailure("stale_control")
            holder.leaseId
        }
        val result = CompletableDeferred<HostStopResult>()
        broker.stopForHost(account, row.id, bound?.serviceId, lease) { result.complete(it) }
        val outcome = withTimeoutOrNull(5_000) { result.await() }
        checkOwner()
        val message = outcome?.uiMessage ?: tr(R.string.device_stop_not_confirmed_use_the_physical_stop)
        if (bound != null) events.note(bound.serviceId, message)
        return message
    }

    fun uninstall(service: String) {
        checkOwner()
        require(service !in setOf(HostAvatarService.ID, VideoService.ID))
        if (broker.runningForHost(account, service)) throw BusinessFailure("busy")
        broker.installer.uninstall(account, service)
        BindingStore(activity).clearInstalledVersion(account, service)
        broker.onServiceUninstalled(account, service)
    }
}
