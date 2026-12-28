package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure device/service rules for the native device page.
 *
 * Everything in this file is Android-free so `host-app/tests/run-device-services.py` can
 * compile it with the cached Kotlin compiler and pin the decisions that must stay honest:
 * a broadcast name never identifies a device, an unknown device never reads as "ready",
 * install/remove transitions cannot skip verification, and a service binding is local to
 * one account. UI and BLE orchestration live in `HostDeviceServicesUi.kt`.
 */

// ---------------------------------------------------------------------------
// Read-only probe facts
// ---------------------------------------------------------------------------

/**
 * Cooperative cancellation for one user-initiated install. The host checks it between
 * downloads, inside the byte loop, during staging/verification and immediately before the
 * atomic commit. A request that arrives after the commit is ignored, so cancellation can
 * never corrupt or silently delete a committed install.
 */
internal class HostInstallCancellation {
    @Volatile
    private var cancelled = false
    private val hooks = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun cancel() {
        if (cancelled) return
        cancelled = true
        for (hook in hooks) runCatching { hook() }
        hooks.clear()
    }

    val isCancelled: Boolean get() = cancelled

    fun check() {
        if (cancelled) throw HostServiceException("cancelled", "installation cancelled by the user")
    }

    /** Registers an interrupt hook (for example aborting the active HTTP call). */
    fun onCancel(hook: () -> Unit): () -> Unit {
        if (cancelled) {
            runCatching { hook() }
            return {}
        }
        hooks += hook
        return { hooks.remove(hook) }
    }
}

internal data class ProbeCharacteristic(val uuid: String, val properties: Int) {
    fun supports(bit: Int): Boolean = properties and bit != 0
}

internal data class ProbeService(
    val uuid: String,
    val characteristics: List<ProbeCharacteristic> = emptyList(),
) {
    fun characteristic(uuid: String): ProbeCharacteristic? =
        characteristics.firstOrNull { it.uuid.equals(uuid, ignoreCase = true) }
}

internal data class DeviceProbe(
    val model: String?,
    val services: List<ProbeService>,
    val verified: Boolean,
    val reasons: List<String> = emptyList(),
) {
    val serviceCount: Int get() = services.size
    val characteristicCount: Int get() = services.sumOf { it.characteristics.size }
    val serviceUuids: List<String> get() = services.map { it.uuid }
}

internal object ProbeProperties {
    const val BROADCAST = 0x01
    const val READ = 0x02
    const val WRITE_NO_RESPONSE = 0x04
    const val WRITE = 0x08
    const val NOTIFY = 0x10
    const val INDICATE = 0x20
    const val SIGNED_WRITE = 0x40
    const val EXTENDED = 0x80

    /** Stable, user-facing property names; never guesses a property the stack did not report. */
    fun describe(mask: Int): String {
        val names = ArrayList<String>(8)
        if (mask and BROADCAST != 0) names += tr(R.string.device_property_broadcast)
        if (mask and READ != 0) names += tr(R.string.device_property_read)
        if (mask and WRITE_NO_RESPONSE != 0) names += tr(R.string.device_property_writewithoutresponse)
        if (mask and WRITE != 0) names += tr(R.string.device_property_write)
        if (mask and NOTIFY != 0) names += tr(R.string.device_property_notify)
        if (mask and INDICATE != 0) names += tr(R.string.device_property_indicate)
        if (mask and SIGNED_WRITE != 0) names += tr(R.string.device_property_signedwrite)
        if (mask and EXTENDED != 0) names += tr(R.string.device_property_extended)
        return if (names.isEmpty()) tr(R.string.device_no_properties) else names.joinToString(" / ")
    }
}

/** Truthful device headline: a verified identity is the only thing that may sound certain. */
internal fun deviceRecognitionLabel(probe: DeviceProbe, modelFallback: String? = null): String =
    if (probe.verified) {
        tr(R.string.device_verified_device) + (probe.model?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
    } else {
        tr(R.string.device_unidentified_device) + (modelFallback?.takeIf { it.isNotBlank() }?.let { tr(R.string.device_unverified_model, it) } ?: "")
    }

/** An empty discovery snapshot can never be a verified identity. */
internal fun normalizeProbe(probe: DeviceProbe): DeviceProbe =
    if (probe.verified && probe.services.isEmpty()) {
        probe.copy(verified = false, reasons = (probe.reasons + "service_missing").distinct())
    } else {
        probe
    }

/** Install-panel provenance text; unverified probes must not claim a check that did not run. */
internal fun probeVerificationNote(verified: Boolean, reason: String? = null): String =
    if (verified) {
        tr(R.string.device_device_characteristics_verified_by_a_read_only)
    } else {
        tr(R.string.device_device_characteristics_unverified) + (reason?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "") +
            tr(R.string.device_installation_will_not_update_the_paired_gatt)
    }

// ---------------------------------------------------------------------------
// Device-profile matching (manifest capabilities vs the read-only probe)
// ---------------------------------------------------------------------------

internal data class BleProfileRequirement(
    val serviceUuids: List<String>,
    val readUuids: List<String> = emptyList(),
    val writeUuids: List<String> = emptyList(),
    val notifyUuids: List<String> = emptyList(),
)

internal sealed class ProfileMatch {
    data class Matched(val serviceUuid: String) : ProfileMatch()
    data class Unmatched(val reason: String) : ProfileMatch()
}

/**
 * Matches the build-declared GATT contract against what the device actually exposed.
 * The advertised name and model string are deliberately not inputs.
 */
internal fun matchDeviceProfile(probe: DeviceProbe, requirement: BleProfileRequirement): ProfileMatch {
    if (requirement.serviceUuids.isEmpty()) {
        return ProfileMatch.Unmatched(tr(R.string.device_no_ble_service_uuid_declared))
    }
    val candidates = requirement.serviceUuids.map { declared ->
        probe.services.firstOrNull { it.uuid.equals(declared, ignoreCase = true) }
    }
    if (candidates.all { it == null }) {
        return ProfileMatch.Unmatched(tr(R.string.device_declared_gatt_service_missing))
    }
    var firstReason = ""
    for (service in candidates) {
        if (service == null) continue
        val reason = requireCharacteristics(service, requirement)
        if (reason == null) return ProfileMatch.Matched(service.uuid)
        if (firstReason.isEmpty()) firstReason = reason
    }
    return ProfileMatch.Unmatched(firstReason.ifEmpty { tr(R.string.device_gatt_characteristics_do_not_match) })
}

private fun requireCharacteristics(service: ProbeService, requirement: BleProfileRequirement): String? {
    for (uuid in requirement.writeUuids) {
        val characteristic = service.characteristic(uuid)
            ?: return tr(R.string.device_missing_write_characteristic, uuid)
        if (!characteristic.supports(ProbeProperties.WRITE) &&
            !characteristic.supports(ProbeProperties.WRITE_NO_RESPONSE)
        ) {
            return tr(R.string.device_characteristic_does_not_support_writing, uuid)
        }
    }
    for (uuid in requirement.notifyUuids) {
        val characteristic = service.characteristic(uuid)
            ?: return tr(R.string.device_missing_notification_characteristic, uuid)
        if (!characteristic.supports(ProbeProperties.NOTIFY) &&
            !characteristic.supports(ProbeProperties.INDICATE)
        ) {
            return tr(R.string.device_characteristic_does_not_support_notifications, uuid)
        }
    }
    for (uuid in requirement.readUuids) {
        val characteristic = service.characteristic(uuid)
            ?: return tr(R.string.device_missing_read_characteristic, uuid)
        if (!characteristic.supports(ProbeProperties.READ)) {
            return tr(R.string.device_characteristic_does_not_support_reading, uuid)
        }
    }
    return null
}

// ---------------------------------------------------------------------------
// Install panel state machine
// ---------------------------------------------------------------------------

internal sealed class InstallPanelState {
    /** No install in flight. [installedVersion] is the previously installed version, if any. */
    data class Idle(val installedVersion: String? = null) : InstallPanelState()
    object Downloading : InstallPanelState()
    object Verifying : InstallPanelState()
    data class Installed(val version: String) : InstallPanelState()
    data class Failed(val message: String, val retryable: Boolean = true) : InstallPanelState()
    object Removing : InstallPanelState()
}

/**
 * Explicit install transitions. `Installed` is reachable only after `Verifying`, removal only
 * from `Installed`, and `cancel` is only legal while the local manifest fetch is still
 * running; it restores the exact previous state instead of pretending a committed package
 * can be rolled back.
 */
internal class InstallPanelMachine(initial: InstallPanelState = InstallPanelState.Idle()) {
    var state: InstallPanelState = initial
        private set
    private var previous: InstallPanelState = initial

    val canCancel: Boolean
        get() = state is InstallPanelState.Downloading || state is InstallPanelState.Verifying
    val canRetry: Boolean
        get() = state is InstallPanelState.Failed && (state as InstallPanelState.Failed).retryable

    fun begin(): Boolean {
        if (state is InstallPanelState.Downloading || state is InstallPanelState.Verifying ||
            state is InstallPanelState.Removing
        ) {
            return false
        }
        if (state is InstallPanelState.Installed) return false
        previous = state
        state = InstallPanelState.Downloading
        return true
    }

    fun verifying(): Boolean {
        if (state !is InstallPanelState.Downloading) return false
        state = InstallPanelState.Verifying
        return true
    }

    fun installed(version: String): Boolean {
        if (state !is InstallPanelState.Verifying) return false
        state = InstallPanelState.Installed(version)
        return true
    }

    fun failed(message: String): Boolean {
        if (state is InstallPanelState.Installed || state is InstallPanelState.Removing) return false
        state = InstallPanelState.Failed(message)
        return true
    }

    fun cancel(): Boolean {
        if (state !is InstallPanelState.Downloading && state !is InstallPanelState.Verifying) return false
        state = previous
        return true
    }

    fun beginRemoval(): Boolean {
        if (state !is InstallPanelState.Installed) return false
        state = InstallPanelState.Removing
        return true
    }

    fun removed(): Boolean {
        if (state !is InstallPanelState.Removing) return false
        state = InstallPanelState.Idle()
        return true
    }

    fun removalFailed(message: String): Boolean {
        if (state !is InstallPanelState.Removing) return false
        val version = (previous as? InstallPanelState.Installed)?.version
            ?: (initialVersionOrNull())
        state = if (version != null) {
            InstallPanelState.Installed(version)
        } else {
            InstallPanelState.Failed(message)
        }
        return true
    }

    private fun initialVersionOrNull(): String? = when (val start = previous) {
        is InstallPanelState.Installed -> start.version
        is InstallPanelState.Idle -> start.installedVersion
        else -> null
    }
}

// ---------------------------------------------------------------------------
// Install offer derived from the account-scoped installation registry
// ---------------------------------------------------------------------------

/**
 * What the host already has for one matched service release. The add flow must never show
 * “not yet installed” when the account already installed a compatible release.
 */
internal data class InstallOffer(
    val installedVersion: String?,
    val targetVersion: String,
) {
    val installed: Boolean get() = installedVersion != null
    val current: Boolean
        get() {
            val installed = installedVersion ?: return false
            return runCatching {
                HostServiceVersions.parse(installed) == HostServiceVersions.parse(targetVersion)
            }.getOrDefault(installed == targetVersion)
        }
}

internal fun installOffer(status: ServiceInstallationStatus, targetVersion: String): InstallOffer {
    val installed = status.installedVersions.mapNotNull { raw ->
        runCatching { HostServiceVersions.parse(raw) }.getOrNull()
    }.maxOrNull()
    return InstallOffer(
        installedVersion = installed?.toString() ?: status.compatibleVersion,
        targetVersion = targetVersion,
    )
}

// ---------------------------------------------------------------------------
// Three independent host states
// ---------------------------------------------------------------------------

internal data class ServiceStates(
    val installed: Boolean,
    val installedVersion: String?,
    val running: Boolean?,
    val connected: Boolean,
)

internal fun triStateLabel(value: Boolean?, trueLabel: String, falseLabel: String): String = when (value) {
    true -> trueLabel
    false -> falseLabel
    null -> tr(R.string.device_unknown)
}

internal fun serviceStateLines(states: ServiceStates): List<Pair<String, String>> = listOf(
    tr(R.string.host_servicepanels_install) to if (states.installed) tr(R.string.device_installed) + (states.installedVersion?.let { " · v$it" } ?: "") else tr(R.string.device_not_installed),
    tr(R.string.device_runtime) to triStateLabel(states.running, tr(R.string.device_running), tr(R.string.device_not_running)),
    tr(R.string.device_host_ble_connection) to if (states.connected) tr(R.string.host_connected_alt) else tr(R.string.host_disconnected),
)

// ---------------------------------------------------------------------------
// Local account-scoped device -> service binding
// ---------------------------------------------------------------------------

internal data class DeviceServiceBinding(
    val deviceId: String,
    val serviceId: String,
    val serviceName: String? = null,
    val publisher: String? = null,
    val apiVersion: Int = 1,
    val model: String? = null,
    val serviceUuids: List<String> = emptyList(),
    val installedVersion: String? = null,
    val boundAt: Long = 0L,
)

private val BINDING_UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

/** Tolerant codec: malformed rows are dropped instead of being promoted to a binding. */
internal object DeviceServiceBindingCodec {
    fun encode(bindings: List<DeviceServiceBinding>): String {
        val array = JSONArray()
        for (binding in bindings) {
            if (!BINDING_UUID.matches(binding.deviceId) || !BINDING_UUID.matches(binding.serviceId)) continue
            val item = JSONObject()
                .put("deviceId", binding.deviceId)
                .put("serviceId", binding.serviceId)
                .put("boundAt", binding.boundAt)
            binding.serviceName?.takeIf { it.isNotBlank() }?.let { item.put("serviceName", it.take(120)) }
            binding.publisher?.takeIf { it.isNotBlank() }?.let { item.put("publisher", it.take(320)) }
            item.put("apiVersion", binding.apiVersion)
            binding.model?.takeIf { it.isNotBlank() }?.let { item.put("model", it.take(120)) }
            binding.installedVersion?.takeIf { it.isNotBlank() }?.let { item.put("installedVersion", it.take(32)) }
            if (binding.serviceUuids.isNotEmpty()) {
                item.put("serviceUuids", JSONArray(binding.serviceUuids.take(16)))
            }
            array.put(item)
        }
        return array.toString()
    }

    fun decode(raw: String?): List<DeviceServiceBinding> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val result = ArrayList<DeviceServiceBinding>(array.length())
        val seen = HashSet<String>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val deviceId = item.optString("deviceId")
            val serviceId = item.optString("serviceId")
            if (!BINDING_UUID.matches(deviceId) || !BINDING_UUID.matches(serviceId)) continue
            if (!seen.add(deviceId)) continue
            val uuids = item.optJSONArray("serviceUuids")
            val services = if (uuids == null) {
                emptyList()
            } else {
                List(uuids.length()) { position -> uuids.optString(position) }
                    .filter { it.isNotBlank() }
                    .take(16)
            }
            result += DeviceServiceBinding(
                deviceId = deviceId,
                serviceId = serviceId,
                serviceName = item.optString("serviceName").takeIf { it.isNotBlank() },
                publisher = item.optString("publisher").takeIf { it.isNotBlank() },
                apiVersion = item.optInt("apiVersion", 1).coerceAtLeast(1),
                model = item.optString("model").takeIf { it.isNotBlank() },
                serviceUuids = services,
                installedVersion = item.optString("installedVersion").takeIf { it.isNotBlank() },
                boundAt = item.optLong("boundAt", 0L),
            )
        }
        return result
    }

    fun upsert(bindings: List<DeviceServiceBinding>, binding: DeviceServiceBinding): List<DeviceServiceBinding> =
        bindings.filterNot { it.deviceId == binding.deviceId } + binding

    fun remove(bindings: List<DeviceServiceBinding>, deviceId: String): List<DeviceServiceBinding> =
        bindings.filterNot { it.deviceId == deviceId }

    /** Installation state is service-wide; every device bound to it must reflect the same version. */
    fun setInstalledVersion(
        bindings: List<DeviceServiceBinding>,
        serviceId: String,
        version: String?,
    ): List<DeviceServiceBinding> = bindings.map { binding ->
        if (binding.serviceId == serviceId) binding.copy(installedVersion = version) else binding
    }

    fun clearInstalledVersion(
        bindings: List<DeviceServiceBinding>,
        serviceId: String,
    ): List<DeviceServiceBinding> = setInstalledVersion(bindings, serviceId, null)
}

// ---------------------------------------------------------------------------
// Host-only control holder
// ---------------------------------------------------------------------------

internal sealed class ControlHolderState {
    object None : ControlHolderState()
    data class Held(
        val appId: String?,
        val appName: String?,
        val leaseId: String? = null,
    ) : ControlHolderState()
    object Unavailable : ControlHolderState()
}

/**
 * Seam for Task 6's `HostServiceControl`. Until that component is wired, the UI reports
 * `Unavailable`; it never invents a holder and never preempts one on its own.
 */
internal interface HostServiceControlPort {
    fun running(accountId: String, serviceId: String): Boolean?
    fun holder(deviceId: String, serviceId: String): ControlHolderState
    /** Host-initiated revoke only. A false result keeps the current holder. */
    fun revoke(deviceId: String, serviceId: String): Boolean
    /** Host stop path. False means the stop was not confirmed; never report it as stopped. */
    fun stop(deviceId: String, serviceId: String): Boolean
}

internal object UnavailableHostServiceControl : HostServiceControlPort {
    override fun running(accountId: String, serviceId: String): Boolean? = null
    override fun holder(deviceId: String, serviceId: String): ControlHolderState =
        ControlHolderState.Unavailable

    override fun revoke(deviceId: String, serviceId: String): Boolean = false

    override fun stop(deviceId: String, serviceId: String): Boolean = false
}

internal fun controlHolderLabel(state: ControlHolderState): String = when (state) {
    is ControlHolderState.None -> tr(R.string.device_no_controller)
    is ControlHolderState.Held -> tr(R.string.device_control_owner,
        state.appName?.takeIf { it.isNotBlank() }
            ?: state.appId?.takeIf { it.isNotBlank() }
            ?: tr(R.string.device_unknown_app)
        )
    is ControlHolderState.Unavailable -> tr(R.string.device_control_channel_unavailable)
}

// ---------------------------------------------------------------------------
// Controller-app compatibility and the local operation log
// ---------------------------------------------------------------------------

internal data class ControllerAppDependency(
    val appId: String,
    val name: String,
    val serviceIds: Set<String>,
)

internal fun compatibleControllerApps(
    apps: List<ControllerAppDependency>,
    serviceId: String,
): List<ControllerAppDependency> = apps.filter { serviceId in it.serviceIds }

/** Human summary of a bound service used by the device card and detail header. */
internal fun bindingLabel(binding: DeviceServiceBinding?): String = when {
    binding == null -> tr(R.string.device_no_service_linked)
    !binding.serviceName.isNullOrBlank() -> binding.serviceName
    else -> "MiniService " + binding.serviceId.take(8)
}

/**
 * Bounded, in-memory summary of user-visible host actions (install, upgrade, uninstall,
 * verify, control revoke). Runtime driver logs stay with the host runtime; this list never
 * claims to contain them.
 */
internal class HostServiceEventLog(private val limit: Int = 4) {
    private val events = LinkedHashMap<String, MutableList<String>>()

    @Synchronized
    fun note(serviceId: String, text: String) {
        val list = events.getOrPut(serviceId) { ArrayList() }
        list.add(0, text.take(160))
        while (list.size > limit) list.removeAt(list.size - 1)
    }

    @Synchronized
    fun summary(serviceId: String): List<String> = events[serviceId].orEmpty().toList()
}
