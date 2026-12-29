package __PACKAGE__

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Result delivered to a broker caller. Kept small so it can cross a Lynx callback boundary. */
internal sealed class GattValue {
    data class Success(val bytes: ByteArray? = null) : GattValue()
    data class Failure(val code: String, val message: String) : GattValue()
}

/** Immediate result of a connect attempt: a session, a busy address, or an unavailable stack. */
internal sealed class BrokerConnectResult {
    data class Connected(val session: GattSession) : BrokerConnectResult()
    data class Busy(val code: String, val message: String) : BrokerConnectResult()
    data class Unavailable(val code: String, val message: String) : BrokerConnectResult()
}

/** Per-client callbacks. All callbacks run on the main thread. */
internal interface GattSessionListener {
    val identitySpec: GattIdentitySpec? get() = null
    val probeProfiles: Set<GattIdentitySpec> get() = emptySet()
    val responses: Xor8ResponseSpec? get() = null
    fun onStateChanged(address: String, state: HostBleState, reason: String?) {}
    fun onReady(address: String) {}
    fun onIdentity(address: String, identity: DeviceIdentity) {}
    fun onNotification(address: String, characteristic: String, value: ByteArray) {}
    fun onFrame(address: String, frame: Xor8Response) {}
    fun onProtocolFailure(address: String, code: String) {}
}

/**
 * The one connection handle for a physical BLE address. The broker owns the only
 * BluetoothGatt; callers may attach to an existing session but cannot connect twice.
 * Operations are queued in [GattIoCoordinator]; control/stop writes own the single
 * protocol transaction slot until the matching device ACK.
 */
internal interface GattSession {
    val address: String
    val owner: String
    val generation: Long
    val state: HostBleState

    /** True only after service discovery and the notify/indicate CCCD both succeeded. */
    val isProtocolReady: Boolean
    val identity: DeviceIdentity?

    /**
     * Last read-only discovery snapshot (full service/characteristic UUIDs, property bits,
     * model-number read). Present after discovery even when identity verification fails, so
     * the device page can show the truth without opening a second GATT connection.
     */
    val snapshot: GattDeviceSnapshot?

    fun addListener(listener: GattSessionListener)
    fun removeListener(listener: GattSessionListener)

    fun read(characteristicUuid: String, callback: (GattValue) -> Unit)
    fun write(
        characteristicUuid: String,
        value: ByteArray,
        withResponse: Boolean,
        callback: (GattValue) -> Unit,
    )

    /**
     * Trusted write for the worker BLE port. Raw legacy writes always use READ; the broker
     * passes CONTROL only for the lease holder and supplies [leaseValid] so an expired
     * lease cannot be used by a future port.
     */
    fun writeValidated(
        characteristicUuid: String,
        value: ByteArray,
        withResponse: Boolean,
        purpose: HostFramePurpose,
        leaseValid: () -> Boolean,
        callback: (GattValue) -> Unit,
    )

    fun subscribe(characteristicUuid: String, indicate: Boolean, callback: (GattValue) -> Unit)
    fun unsubscribe(characteristicUuid: String, callback: (GattValue) -> Unit)

    /** Queues a pre-built stop frame, discarding unsent control commands first. */
    fun sendStop(stop: HostStopFrameBytes, timeoutMs: Long, callback: (GattValue) -> Unit)

    /** Re-enables control for the exact session/lease granted by the host. */
    fun authorizeControl(leaseId: String, sessionId: String)

    /**
     * Revokes control. A non-null [sessionId] only revokes that session's authorization, so
     * a read-only session cannot tear down the controller's link.
     */
    fun revokeControl(sessionId: String? = null)

    /**
     * Installs the native `xor8-command-v1` outlet gate for a service session. Every raw
     * write is then validated as a read-class frame; control/stop writes are validated by
     * their own call path before queueing.
     */
    fun setOutboundGate(gate: HostOutboundFrameGate?)

    /** Drops unsent control ops so a stale command cannot follow a stop. */
    fun clearPendingControl()

    /** Client-initiated disconnect. Idempotent. */
    fun disconnect()
}

/**
 * Process-wide BLE broker. One BluetoothGatt per physical address, one I/O queue per
 * connection, and one owner per address. The legacy `bluetooth.*` capability session, the
 * debug device page and future miniservice drivers all share this instance; a second
 * caller either attaches to the legal session or gets `device_busy`.
 */
internal class HostBleBroker private constructor(context: Context) {
    internal interface Observer {
        fun onConnectionStateChanged(
            address: String,
            owner: String,
            state: HostBleState,
            reason: String?,
        )
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val adapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val owners = PhysicalAddressLock()
    private val sessions = LinkedHashMap<String, GattSessionImpl>()
    private val reasons = HashMap<String, String>()
    private val metadata = LinkedHashMap<String, BleScanMetadata>()
    private val observers = LinkedHashSet<Observer>()
    private val suspendedControl = HashSet<String>()
    private val opIds = AtomicLong(0L)

    private val manual = mutableMapOf<String, String>()
    fun reserveManual(address: String, owner: String): Boolean = synchronized(lock) {
        val id = key(address)
        if (sessions.containsKey(id) || manual.containsKey(id)) return@synchronized false
        manual[id] = owner
        true
    }
    fun releaseManual(owner: String, address: String? = null) = synchronized(lock) {
        manual.entries.removeAll { it.value == owner && (address == null || it.key == key(address)) }
    }

    private fun key(address: String): String = address.lowercase()

    val supported: Boolean get() = adapter != null

    val enabled: Boolean
        get() = try {
            adapter?.isEnabled == true
        } catch (_: SecurityException) {
            false
        }

    companion object {
        private val singletonLock = Any()

        @Volatile
        private var singleton: HostBleBroker? = null

        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val DISCONNECT_FALLBACK_MS = 2_000L
        private const val DISCOVERY_TIMEOUT_MS = 10_000L
        private const val DEFAULT_OP_TIMEOUT_MS = 10_000L
        private const val MAX_SCAN_METADATA = 128

        fun get(context: Context): HostBleBroker =
            singleton ?: synchronized(singletonLock) {
                singleton ?: HostBleBroker(context.applicationContext).also { created -> singleton = created }
            }
    }

    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun missingPermissions(): List<String> = requiredPermissions().filter {
        appContext.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }

    /**
     * Connects [address] for [owner], or attaches to the existing legal session. A second
     * owner receives [BrokerConnectResult.Busy] with `device_busy` and never disconnects the
     * first caller.
     */
    fun connect(
        address: String,
        owner: String,
        listener: GattSessionListener? = null,
    ): BrokerConnectResult {
        if (!isBluetoothAddress(address)) {
            return BrokerConnectResult.Unavailable("invalid_address", tr(R.string.device_invalid_bluetooth_address))
        }
        if (adapter == null) {
            return BrokerConnectResult.Unavailable("bluetooth_unsupported", tr(R.string.device_bluetooth_is_not_supported))
        }
        if (!enabled) {
            return BrokerConnectResult.Unavailable("bluetooth_off", tr(R.string.device_turn_on_bluetooth_and_retry))
        }
        if (missingPermissions().isNotEmpty()) {
            return BrokerConnectResult.Unavailable(
                "permission_required",
                tr(R.string.device_allow_nearby_devices_when_prompted_and_retry),
            )
        }
        val addressKey = key(address)
        val spec = listener?.identitySpec
        val probes = listener?.probeProfiles.orEmpty().toSet()
        val responses = listener?.responses
        synchronized(lock) {
            if (manual.containsKey(addressKey))
                return BrokerConnectResult.Busy("device_busy", tr(R.string.device_another_page_is_using_this_bluetooth_device))
            val existing = sessions[addressKey]
            if (existing != null) {
                if (existing.owner != owner || existing.spec != spec ||
                    existing.responses != responses || existing.probes != probes) {
                    return BrokerConnectResult.Busy("device_busy", tr(R.string.device_another_page_is_using_this_bluetooth_device))
                }
                if (existing.state == HostBleState.FAILED ||
                    existing.state == HostBleState.DISCONNECTING ||
                    existing.state == HostBleState.DISCONNECTED
                ) {
                    return BrokerConnectResult.Busy(
                        "device_busy",
                        tr(R.string.device_bluetooth_is_disconnecting_try_again_shortly),
                    )
                }
                listener?.let(existing::addListener)
                existing.republish()
                return BrokerConnectResult.Connected(existing)
            }
            when (owners.acquire(addressKey, owner)) {
                LockResult.BUSY -> return BrokerConnectResult.Busy(
                    "device_busy",
                    tr(R.string.device_another_page_is_using_this_bluetooth_device),
                )

                LockResult.ACQUIRED, LockResult.REUSED -> Unit
            }
            val session = GattSessionImpl(addressKey, owner, spec, responses, probes)
            sessions[addressKey] = session
            listener?.let(session::addListener)
            main.post { session.open() }
            return BrokerConnectResult.Connected(session)
        }
    }

    fun sessionFor(address: String, owner: String): GattSession? = synchronized(lock) {
        val session = sessions[key(address)] ?: return null
        if (session.owner != owner) null else session
    }

    fun owns(address: String, owner: String): Boolean = synchronized(lock) {
        sessions[key(address)]?.owner == owner
    }

    fun stateFor(address: String): HostBleState = synchronized(lock) {
        sessions[key(address)]?.state ?: HostBleState.DISCONNECTED
    }

    fun stateFor(address: String, owner: String): HostBleState = synchronized(lock) {
        val session = sessions[key(address)] ?: return HostBleState.DISCONNECTED
        if (session.owner == owner) session.state else HostBleState.DISCONNECTED
    }

    fun reasonFor(address: String): String? = synchronized(lock) { reasons[key(address)] }

    fun release(address: String, owner: String): Boolean {
        val addressKey = key(address)
        val session = synchronized(lock) {
            val existing = sessions[addressKey] ?: return false
            if (existing.owner != owner) return false
            sessions.remove(addressKey)
            owners.release(addressKey, owner)
            existing
        }
        session.shutdown()
        return true
    }

    fun releaseAll(owner: String): Int {
        val owned = synchronized(lock) {
            sessions.filterValues { it.owner == owner }.keys.toList().mapNotNull { address ->
                val session = sessions.remove(address)
                if (session != null) owners.release(address, owner)
                session
            }
        }
        owned.forEach { it.shutdown() }
        return owned.size
    }

    fun addObserver(observer: Observer) {
        synchronized(lock) { observers += observer }
    }

    fun removeObserver(observer: Observer) {
        synchronized(lock) { observers -= observer }
    }

    /** Records sanitized scan metadata; identification still happens after connecting. */
    fun recordScan(metadata: BleScanMetadata) {
        synchronized(lock) {
            this.metadata[metadata.address] = metadata
            while (this.metadata.size > MAX_SCAN_METADATA) {
                val oldest = this.metadata.keys.firstOrNull() ?: break
                this.metadata.remove(oldest)
            }
        }
    }

    fun scanMetadata(address: String): BleScanMetadata? = synchronized(lock) { metadata[address] }

    /** Adapter turned off: close every session with an explicit reason. */
    fun onBluetoothOff() {
        val active = synchronized(lock) {
            val copy = sessions.values.toList()
            sessions.clear()
            owners.clear()
            copy
        }
        active.forEach { it.forceShutdown(GattDisconnectReason.BLUETOOTH_OFF) }
    }

    /** Called by a session when its GATT link is gone; only removes the matching instance. */
    private fun forget(address: String, session: GattSessionImpl) {
        synchronized(lock) {
            if (sessions[address] === session) {
                sessions.remove(address)
                owners.release(address, session.owner)
            }
        }
    }

    private fun noteReason(address: String, reason: String?) {
        synchronized(lock) {
            val addressKey = key(address)
            if (reason == null) reasons.remove(addressKey) else reasons[addressKey] = reason
        }
    }

    private fun notifyObservers(
        address: String,
        owner: String,
        state: HostBleState,
        reason: String?,
    ) {
        val snapshot = synchronized(lock) { observers.toList() }
        snapshot.forEach { it.onConnectionStateChanged(address, owner, state, reason) }
    }

    private fun nextOpId(): Long = opIds.incrementAndGet()

    private data class Prepared(
        val characteristicUuid: String,
        val value: ByteArray? = null,
        /** null = derive from the characteristic properties / driver profile write type. */
        val withResponse: Boolean? = null,
        val indicate: Boolean = false,
        val disable: Boolean = false,
        val leaseValid: (() -> Boolean)? = null,
    )

    /**
     * One physical connection. All state transitions and GATT calls happen on the main
     * thread; binder callbacks are posted there before touching any field.
     */
    private inner class GattSessionImpl(
        override val address: String,
        override val owner: String,
        val spec: GattIdentitySpec?,
        val responses: Xor8ResponseSpec?,
        val probes: Set<GattIdentitySpec>,
    ) : GattSession {
        private val io = GattIoCoordinator()
        private val listeners = LinkedHashSet<GattSessionListener>()
        private val opCallbacks = HashMap<Long, (GattValue) -> Unit>()
        private val opPrepared = HashMap<Long, Prepared>()
        private val opTimeouts = HashMap<Long, Runnable>()
        private val stream = responses?.let(::Xor8ResponseStream)
        private val throttle = WriteWithoutResponseThrottle()

        @Volatile
        override var state: HostBleState = HostBleState.CONNECTING
            private set

        @Volatile
        override var identity: DeviceIdentity? = null
            private set

        @Volatile
        override var snapshot: GattDeviceSnapshot? = null
            private set

        override val generation: Long get() = io.currentGeneration
        override val isProtocolReady: Boolean get() = io.readiness.isReady

        private var gatt: BluetoothGatt? = null
        private var closed = false
        private var expectedDisconnect = false
        private var readyNotified = false
        private var writeCharacteristicUuid: String? = null
        private var notifyCharacteristicUuid: String? = null
        private var modelNumber: String? = null

        @Volatile
        private var outboundGate: HostOutboundFrameGate? = null

        @Volatile
        private var controlAuthorized = false

        @Volatile
        private var controlSessionId: String? = null

        @Volatile
        private var controlLeaseId: String? = null

        init {
            io.openConnection()
            if (synchronized(lock) { suspendedControl.contains(address) }) {
                io.suspendControl()
            }
        }

        override fun addListener(listener: GattSessionListener) {
            synchronized(listeners) { listeners += listener }
        }

        override fun removeListener(listener: GattSessionListener) {
            synchronized(listeners) { listeners -= listener }
        }

        fun republish() {
            val reason = synchronized(lock) { reasons[address] }
            publish(reason)
        }

        @SuppressLint("MissingPermission")
        fun open() {
            if (closed) return
            val device = try {
                adapter?.getRemoteDevice(address)
            } catch (_: Exception) {
                null
            }
            if (device == null) {
                state = HostBleState.FAILED
                publish("connect_failed")
                finish()
                return
            }
            val connected = try {
                device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
            } catch (_: Exception) {
                null
            }
            if (connected == null) {
                state = HostBleState.FAILED
                publish("connect_failed")
                finish()
                return
            }
            gatt = connected
            state = HostBleState.CONNECTING
            publish(null)
            main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
        }

        private val connectTimeout = Runnable {
            if (!closed && state == HostBleState.CONNECTING) {
                state = HostBleState.FAILED
                publish(GattDisconnectReason.TIMEOUT.wire)
                finish()
            }
        }

        /** Client-initiated disconnect: best effort, resolves even when the OS stalls. */
        fun shutdown() {
            if (closed) return
            expectedDisconnect = true
            main.removeCallbacks(connectTimeout)
            main.post {
                if (closed) return@post
                state = HostBleState.DISCONNECTING
                publish(GattDisconnectReason.LOCAL.wire)
                failPending("disconnected", tr(R.string.device_bluetooth_disconnected))
                val active = gatt
                if (active == null) {
                    state = HostBleState.DISCONNECTED
                    publish(GattDisconnectReason.LOCAL.wire)
                    finish()
                } else {
                    runCatching { active.disconnect() }
                    main.postDelayed({
                        if (!closed) {
                            state = HostBleState.DISCONNECTED
                            publish(GattDisconnectReason.LOCAL.wire)
                            finish()
                        }
                    }, DISCONNECT_FALLBACK_MS)
                }
            }
        }

        /** Adapter off / broker teardown: no callbacks, just close the link. */
        fun forceShutdown(reason: GattDisconnectReason) {
            if (closed) return
            expectedDisconnect = true
            main.removeCallbacks(connectTimeout)
            main.post {
                if (closed) return@post
                state = HostBleState.DISCONNECTED
                publish(reason.wire)
                failPending("disconnected", tr(R.string.device_bluetooth_disconnected))
                finish()
            }
        }

        override fun disconnect() {
            HostBleBroker.get(appContext).release(address, owner)
        }

        override fun authorizeControl(leaseId: String, sessionId: String) {
            synchronized(lock) { suspendedControl.remove(address) }
            controlLeaseId = leaseId
            controlSessionId = sessionId
            controlAuthorized = true
            io.authorizeControl()
        }

        override fun revokeControl(sessionId: String?) {
            val current = controlSessionId
            if (sessionId != null && current != null && current != sessionId) return
            controlAuthorized = false
            controlLeaseId = null
            controlSessionId = null
            io.suspendControl()
        }

        override fun setOutboundGate(gate: HostOutboundFrameGate?) {
            outboundGate = gate
        }

        override fun clearPendingControl() {
            runOnMain { io.queue.clearControl(generation) }
        }

        /** Returns a failure when the installed outlet gate rejects the frame. */
        private fun gateFailure(frame: ByteArray, purpose: HostFramePurpose): GattValue.Failure? =
            when (val verdict = outboundGate?.validate(frame, purpose)) {
                is HostFrameVerdict.Rejected -> GattValue.Failure(verdict.code, verdict.message)
                else -> null
            }

        // --- Public operations -----------------------------------------------------------

        override fun read(characteristicUuid: String, callback: (GattValue) -> Unit) {
            runOnMain {
                val characteristic = findCharacteristic(characteristicUuid)
                if (characteristic == null) {
                    return@runOnMain callback(GattValue.Failure("characteristic_missing", tr(R.string.device_bluetooth_characteristic_not_found)))
                }
                if (!supports(characteristic, GattProperty.READ)) {
                    return@runOnMain callback(
                        GattValue.Failure("characteristic_read_unsupported", tr(R.string.device_characteristic_is_not_readable)),
                    )
                }
                submit(
                    purpose = GattPurpose.READ,
                    prepared = Prepared(characteristicUuid),
                    command = 0,
                    echo = GattOp.NO_ECHO,
                    timeoutMs = DEFAULT_OP_TIMEOUT_MS,
                    callback = callback,
                )
            }
        }

        override fun write(
            characteristicUuid: String,
            value: ByteArray,
            withResponse: Boolean,
            callback: (GattValue) -> Unit,
        ) {
            writeValidated(
                characteristicUuid,
                value,
                withResponse,
                HostFramePurpose.READ,
                { true },
                callback,
            )
        }

        override fun writeValidated(
            characteristicUuid: String,
            value: ByteArray,
            withResponse: Boolean,
            purpose: HostFramePurpose,
            leaseValid: () -> Boolean,
            callback: (GattValue) -> Unit,
        ) {
            runOnMain {
                gateFailure(value, purpose)?.let { return@runOnMain callback(it) }
                if (outboundGate != null &&
                    purpose == HostFramePurpose.CONTROL &&
                    !leaseValid()
                ) {
                    return@runOnMain callback(
                        GattValue.Failure(HostServiceErrors.CONTROL_REQUIRED, tr(R.string.device_control_lease_expired)),
                    )
                }
                if (outboundGate != null &&
                    purpose == HostFramePurpose.CONTROL &&
                    (!controlAuthorized || controlSessionId == null)
                ) {
                    return@runOnMain callback(
                        GattValue.Failure(HostServiceErrors.CONTROL_REQUIRED, tr(R.string.device_control_lease_not_granted)),
                    )
                }
                val characteristic = findCharacteristic(characteristicUuid)
                if (characteristic == null) {
                    return@runOnMain callback(GattValue.Failure("characteristic_missing", tr(R.string.device_bluetooth_characteristic_not_found)))
                }
                val property = if (withResponse) GattProperty.WRITE else GattProperty.WRITE_NO_RESPONSE
                if (!supports(characteristic, property)) {
                    return@runOnMain callback(
                        GattValue.Failure("characteristic_write_unsupported", tr(R.string.device_write_mode_unsupported)),
                    )
                }
                submit(
                    purpose = GattPurpose.WRITE,
                    prepared = Prepared(
                        characteristicUuid, value, withResponse,
                        leaseValid = leaseValid.takeIf { purpose == HostFramePurpose.CONTROL },
                    ),
                    command = 0,
                    echo = GattOp.NO_ECHO,
                    timeoutMs = DEFAULT_OP_TIMEOUT_MS,
                    callback = callback,
                )
            }
        }

        override fun subscribe(
            characteristicUuid: String,
            indicate: Boolean,
            callback: (GattValue) -> Unit,
        ) {
            runOnMain {
                val characteristic = findCharacteristic(characteristicUuid)
                if (characteristic == null) {
                    return@runOnMain callback(GattValue.Failure("characteristic_missing", tr(R.string.device_bluetooth_characteristic_not_found)))
                }
                val property = if (indicate) GattProperty.INDICATE else GattProperty.NOTIFY
                if (!supports(characteristic, property)) {
                    return@runOnMain callback(
                        GattValue.Failure("characteristic_notify_unsupported", tr(R.string.device_notifications_unsupported)),
                    )
                }
                submit(
                    purpose = GattPurpose.SUBSCRIBE,
                    prepared = Prepared(characteristicUuid, indicate = indicate),
                    command = 0,
                    echo = GattOp.NO_ECHO,
                    timeoutMs = DEFAULT_OP_TIMEOUT_MS,
                    callback = callback,
                )
            }
        }

        override fun unsubscribe(characteristicUuid: String, callback: (GattValue) -> Unit) {
            runOnMain {
                if (findCharacteristic(characteristicUuid) == null) {
                    return@runOnMain callback(GattValue.Failure("characteristic_missing", tr(R.string.device_bluetooth_characteristic_not_found)))
                }
                submit(
                    purpose = GattPurpose.SUBSCRIBE,
                    prepared = Prepared(characteristicUuid, disable = true),
                    command = 0,
                    echo = GattOp.NO_ECHO,
                    timeoutMs = DEFAULT_OP_TIMEOUT_MS,
                    callback = callback,
                )
            }
        }

        override fun sendStop(
            stop: HostStopFrameBytes,
            timeoutMs: Long,
            callback: (GattValue) -> Unit,
        ) {
            runOnMain {
                val frame = stop.bytes.copyOf()
                gateFailure(frame, HostFramePurpose.STOP)?.let { return@runOnMain callback(it) }
                if (state != HostBleState.CONNECTED) {
                    return@runOnMain callback(GattValue.Failure("not_connected", tr(R.string.device_bluetooth_disconnected_detail)))
                }
                if (!io.readiness.isReady) {
                    return@runOnMain callback(
                        GattValue.Failure(
                            io.readiness.failureReason ?: "not_ready",
                            tr(R.string.device_stop_frame_blocked_because_device_identity_is),
                        ),
                    )
                }
                val target = writeCharacteristicUuid
                    ?: return@runOnMain callback(GattValue.Failure("device_profile_unavailable", tr(R.string.device_write_characteristic_not_found)))
                submit(
                    purpose = GattPurpose.STOP,
                    prepared = Prepared(target, frame),
                    command = stop.command,
                    echo = stop.value,
                    timeoutMs = timeoutMs,
                    callback = callback,
                )
            }
        }

        // --- Queue plumbing --------------------------------------------------------------

        private fun submit(
            purpose: GattPurpose,
            prepared: Prepared,
            command: Int,
            echo: Int,
            timeoutMs: Long,
            callback: (GattValue) -> Unit,
        ) {
            if (!isOnMain()) {
                main.post { submit(purpose, prepared, command, echo, timeoutMs, callback) }
                return
            }
            if (closed) {
                callback(GattValue.Failure("disconnected", tr(R.string.device_bluetooth_disconnected)))
                return
            }
            val id = nextOpId()
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            val op = GattOp(
                id = id,
                generation = generation,
                purpose = purpose,
                deadlineMs = deadline,
                command = command,
                echo = echo,
            )
            opCallbacks[id] = callback
            opPrepared[id] = prepared
            val accepted = if (purpose == GattPurpose.STOP) {
                io.submitStop(op)
            } else {
                io.submit(op)
            }
            if (!accepted) {
                opCallbacks.remove(id)
                opPrepared.remove(id)
                val failure = when {
                    purpose == GattPurpose.CONTROL && io.transactions.isControlSuspended ->
                        GattValue.Failure("control_suspended", tr(R.string.device_authorize_control_again_after_a_command_timeout))

                    purpose == GattPurpose.CONTROL && !io.readiness.isReady ->
                        GattValue.Failure("not_ready", tr(R.string.device_device_connection_not_ready))

                    else -> GattValue.Failure("busy", tr(R.string.device_bluetooth_queue_full))
                }
                callback(failure)
                return
            }
            val timeout = Runnable { handleTimeout(id) }
            opTimeouts[id] = timeout
            main.postDelayed(timeout, timeoutMs)
            pump()
        }

        private fun handleTimeout(id: Long) {
            if (closed) return
            opTimeouts.remove(id)?.let { main.removeCallbacks(it) }
            val callback = opCallbacks.remove(id) ?: return
            val prepared = opPrepared.remove(id)
            val inFlight = io.inFlight
            if (inFlight != null && inFlight.id == id) {
                val outcome = io.timeout(id, generation)
                val control = prepared != null &&
                    (inFlight.purpose == GattPurpose.CONTROL || inFlight.purpose == GattPurpose.STOP)
                callback(
                    if (control) {
                        GattValue.Failure("ack_timeout", tr(R.string.device_command_not_acknowledged_outcome_unknown))
                    } else {
                        GattValue.Failure("gatt_timeout", tr(R.string.device_bluetooth_operation_timed_out))
                    },
                )
                if (outcome != IoTimeout.IGNORED) {
                    if (outcome == IoTimeout.CONTROL_SUSPENDED) {
                        synchronized(lock) { suspendedControl += address }
                    }
                    state = HostBleState.FAILED
                    publish("gatt_timeout")
                    finish()
                }
            } else {
                io.queue.remove(id)
                callback(GattValue.Failure("queue_timeout", tr(R.string.device_bluetooth_queue_timed_out)))
            }
        }

        private fun pump() {
            if (closed) return
            if (!isOnMain()) {
                main.post { pump() }
                return
            }
            // One dispatch per pump. Callbacks (and the paced-write timer) pump again;
            // never spin here, especially while a write-without-response is throttled.
            val op = io.next(SystemClock.uptimeMillis()) ?: return
            dispatch(op)
        }

        @SuppressLint("MissingPermission")
        private fun dispatch(op: GattOp) {
            val active = gatt
            val prepared = opPrepared[op.id]
            if (active == null || prepared == null) {
                abortOp(op, "disconnected", tr(R.string.device_bluetooth_disconnected))
                return
            }
            when (op.purpose) {
                GattPurpose.DISCOVER -> {
                    if (!runCatching { active.discoverServices() }.getOrDefault(false)) {
                        abortOp(op, "discovery_failed", tr(R.string.device_cannot_start_service_discovery))
                    }
                }

                GattPurpose.SUBSCRIBE -> writeCccd(active, op, prepared)
                GattPurpose.READ -> {
                    val characteristic = findCharacteristic(prepared.characteristicUuid)
                    if (characteristic == null) {
                        abortOp(op, "characteristic_missing", tr(R.string.device_bluetooth_characteristic_not_found))
                    } else if (!runCatching { active.readCharacteristic(characteristic) }.getOrDefault(false)) {
                        abortOp(op, "gatt_read_failed", tr(R.string.device_cannot_read_bluetooth_characteristic))
                    }
                }

                GattPurpose.WRITE, GattPurpose.CONTROL, GattPurpose.STOP -> {
                    if (prepared.leaseValid?.invoke() == false) {
                        abortOp(op, HostServiceErrors.CONTROL_REQUIRED, tr(R.string.device_control_lease_expired))
                        return
                    }
                    val characteristic = findCharacteristic(prepared.characteristicUuid)
                    if (characteristic == null) {
                        abortOp(op, "characteristic_missing", tr(R.string.device_bluetooth_characteristic_not_found))
                        return
                    }
                    val now = SystemClock.uptimeMillis()
                    val mode = prepared.withResponse?.let {
                        if (it) GattWriteMode.WITH_RESPONSE else GattWriteMode.WITHOUT_RESPONSE
                    } ?: GattWriteMode.preferred(characteristic.properties)
                    val withResponse = mode == GattWriteMode.WITH_RESPONSE
                    if (!withResponse && !throttle.tryAcquire(now)) {
                        val delay = throttle.waitMs(now).coerceAtLeast(1L)
                        // next() already opened the protocol transaction; release it before
                        // re-queueing or the retry's begin() fails and later controls starve.
                        io.abandon(op.id, generation)
                        io.queue.enqueue(op)
                        main.postDelayed({ pump() }, delay)
                        return
                    }
                    characteristic.writeType = if (withResponse) {
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    } else {
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    }
                    @Suppress("DEPRECATION")
                    characteristic.value = prepared.value ?: ByteArray(0)
                    @Suppress("DEPRECATION")
                    val started = runCatching { active.writeCharacteristic(characteristic) }
                        .getOrDefault(false)
                    if (!started) {
                        abortOp(op, "gatt_write_failed", tr(R.string.device_cannot_write_bluetooth_characteristic))
                    } else if (!withResponse) {
                        if (op.purpose == GattPurpose.WRITE) {
                            // No response is expected; local write acceptance completes it.
                            io.complete(op.id, generation)
                            settle(op.id, GattValue.Success())
                            main.post { pump() }
                        } else {
                            // Control/stop use the profile's without-response write. The OS
                            // callback is best-effort here, so record the write now; the
                            // device ACK still has to arrive before the transaction settles.
                            io.markWriteCompleted(op.id, generation)
                        }
                    }
                }

                GattPurpose.DISCONNECT, GattPurpose.CONNECT -> abortOp(
                    op,
                    "unsupported",
                    tr(R.string.device_unsupported_operation),
                )
            }
        }

        private fun writeCccd(active: BluetoothGatt, op: GattOp, prepared: Prepared) {
            val characteristic = findCharacteristic(prepared.characteristicUuid)
            if (characteristic == null) {
                failCccd(op, tr(R.string.device_bluetooth_characteristic_not_found))
                return
            }
            val enable = !prepared.disable
            if (!runCatching { active.setCharacteristicNotification(characteristic, enable) }
                    .getOrDefault(false)
            ) {
                failCccd(op, tr(R.string.device_cannot_enable_notifications))
                return
            }
            val descriptor = characteristic.getDescriptor(CCCD_UUID)
            if (descriptor == null) {
                failCccd(op, tr(R.string.device_notification_descriptor_missing))
                return
            }
            val value = when {
                !enable -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                prepared.indicate -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            descriptor.value = value
            val started = runCatching { active.writeDescriptor(descriptor) }.getOrDefault(false)
            if (!started) {
                failCccd(op, tr(R.string.device_cannot_write_notification_descriptor))
            }
        }

        /**
         * Synchronous CCCD setup failure. Mirrors the descriptor-callback path: release the
         * SUBSCRIBE op, fail readiness closed, publish `onProtocolFailure` and keep pumping.
         * Without this a setCharacteristicNotification/writeDescriptor rejection could leave
         * the session stuck in SUBSCRIBING with no further queued work.
         */
        private fun failCccd(op: GattOp, message: String) {
            io.complete(op.id, generation)
            settle(op.id, GattValue.Failure("cccd_failed", message))
            failReadiness("cccd_failed")
            pump()
        }

        private fun abortOp(op: GattOp, code: String, message: String) {
            if (op.purpose == GattPurpose.CONTROL || op.purpose == GattPurpose.STOP) {
                io.abort(op.id, generation)
            } else {
                io.complete(op.id, generation)
            }
            settle(op.id, GattValue.Failure(code, message))
            pump()
        }

        private fun settle(opId: Long, result: GattValue) {
            opTimeouts.remove(opId)?.let { main.removeCallbacks(it) }
            opPrepared.remove(opId)
            opCallbacks.remove(opId)?.invoke(result)
        }

        private fun failPending(code: String, message: String) {
            val ids = opCallbacks.keys.toList()
            ids.forEach { id ->
                val callback = opCallbacks.remove(id) ?: return@forEach
                opTimeouts.remove(id)?.let { main.removeCallbacks(it) }
                opPrepared.remove(id)
                callback(GattValue.Failure(code, message))
            }
            io.queue.clear()
            io.transactions.clear()
        }

        // --- GATT callbacks --------------------------------------------------------------

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(target: BluetoothGatt, status: Int, newState: Int) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    handleConnectionState(target, status, newState)
                } else {
                    main.post { handleConnectionState(target, status, newState) }
                }
            }

            override fun onServicesDiscovered(target: BluetoothGatt, status: Int) {
                main.post { handleServicesDiscovered(target, status) }
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicRead(
                target: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                val value = characteristic.value?.copyOf()
                main.post { handleCharacteristicRead(target, characteristic.uuid.toString(), value, status) }
            }

            override fun onCharacteristicWrite(
                target: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                main.post { handleCharacteristicWrite(target, characteristic.uuid.toString(), status) }
            }

            override fun onDescriptorWrite(
                target: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                main.post { handleDescriptorWrite(target, descriptor.uuid.toString(), status) }
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(
                target: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                val value = characteristic.value?.copyOf() ?: return
                main.post { handleNotification(target, characteristic.uuid.toString(), value) }
            }
        }

        private fun handleConnectionState(target: BluetoothGatt, status: Int, newState: Int) {
            if (closed) {
                runCatching { target.close() }
                return
            }
            if (target !== gatt) {
                runCatching { target.close() }
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    main.removeCallbacks(connectTimeout)
                    state = HostBleState.CONNECTED
                    publish(null)
                    startSetup()
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    main.removeCallbacks(connectTimeout)
                    val expected = expectedDisconnect
                    val reason = if (expected) {
                        GattDisconnectReason.LOCAL
                    } else {
                        GattDisconnectReason.fromStatus(status)
                    }
                    state = if (expected) HostBleState.DISCONNECTED else HostBleState.FAILED
                    publish(reason.wire)
                    failPending("disconnected", tr(R.string.device_bluetooth_disconnected))
                    finish()
                }

                BluetoothProfile.STATE_CONNECTING -> {
                    state = HostBleState.CONNECTING
                    publish(null)
                }

                BluetoothProfile.STATE_DISCONNECTING -> {
                    state = HostBleState.DISCONNECTING
                    publish(null)
                }
            }
        }

        private fun startSetup() {
            io.readiness.startDiscovery()
            submit(
                purpose = GattPurpose.DISCOVER,
                prepared = Prepared(spec?.serviceUuid.orEmpty()),
                command = 0,
                echo = GattOp.NO_ECHO,
                timeoutMs = DISCOVERY_TIMEOUT_MS,
            ) { result ->
                if (result is GattValue.Failure) {
                    io.readiness.discoveryFailed()
                    if (!closed) {
                        state = HostBleState.FAILED
                        publish("discovery_failed")
                        finish()
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        private fun handleServicesDiscovered(target: BluetoothGatt, status: Int) {
            if (closed || target !== gatt) return
            val op = io.inFlight
            if (op == null || op.purpose != GattPurpose.DISCOVER) return
            if (!io.complete(op.id, generation)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                settle(op.id, GattValue.Failure("discovery_failed", tr(R.string.device_bluetooth_service_discovery_failed)))
                io.readiness.discoveryFailed()
                state = HostBleState.FAILED
                publish("discovery_failed")
                finish()
                return
            }
            settle(op.id, GattValue.Success())
            io.readiness.discoverySucceeded()

            if (spec == null) {
                // A read-only pairing probe never subscribes, writes or becomes protocol-ready.
                if (probes.any { target.getService(UUID.fromString(it.serviceUuid)) != null }) {
                    enqueueModelRead()
                } else {
                    evaluateIdentity()
                }
                return
            }
            val service = target.getService(UUID.fromString(spec.serviceUuid))
            if (service == null) {
                // Legacy endpoints may still use an unrelated device; stay connected but not ready.
                evaluateIdentity()
                return
            }
            val notify = service.getCharacteristic(UUID.fromString(spec.notifyUuid))
            val write = service.getCharacteristic(UUID.fromString(spec.writeUuid))
            val read = service.getCharacteristic(UUID.fromString(spec.readUuid))
            val reasons = ArrayList<String>()
            if (write == null || (!supports(write, GattProperty.WRITE) &&
                        !supports(write, GattProperty.WRITE_NO_RESPONSE))
            ) {
                reasons += "write_characteristic_missing"
            }
            if (notify == null || (!supports(notify, GattProperty.NOTIFY) &&
                        !supports(notify, GattProperty.INDICATE))
            ) {
                reasons += "notify_characteristic_missing"
            }
            if (read == null || !supports(read, GattProperty.READ)) {
                reasons += "read_characteristic_missing"
            }
            if (reasons.isNotEmpty()) {
                evaluateIdentity()
                return
            }
            writeCharacteristicUuid = spec.writeUuid
            notifyCharacteristicUuid = spec.notifyUuid
            val indicate = !supports(notify!!, GattProperty.NOTIFY) &&
                supports(notify, GattProperty.INDICATE)
            subscribeInternal(spec.notifyUuid, indicate)
            enqueueModelRead()
        }

        private fun subscribeInternal(characteristicUuid: String, indicate: Boolean) {
            submit(
                purpose = GattPurpose.SUBSCRIBE,
                prepared = Prepared(characteristicUuid, indicate = indicate),
                command = 0,
                echo = GattOp.NO_ECHO,
                timeoutMs = DEFAULT_OP_TIMEOUT_MS,
            ) { result ->
                if (result is GattValue.Success) {
                    io.readiness.notifyEnabled()
                    markReady()
                }
            }
        }

        private fun enqueueModelRead() {
            val characteristic = findCharacteristic(GattIdentitySpec.MODEL_UUID) ?: run {
                evaluateIdentity()
                return
            }
            if (!supports(characteristic, GattProperty.READ)) {
                evaluateIdentity()
                return
            }
            submit(
                purpose = GattPurpose.READ,
                prepared = Prepared(GattIdentitySpec.MODEL_UUID),
                command = 0,
                echo = GattOp.NO_ECHO,
                timeoutMs = DEFAULT_OP_TIMEOUT_MS,
            ) { result ->
                if (result is GattValue.Failure) evaluateIdentity()
            }
        }

        private fun handleCharacteristicRead(
            target: BluetoothGatt,
            characteristicUuid: String,
            value: ByteArray?,
            status: Int,
        ) {
            if (closed || target !== gatt) return
            val op = io.inFlight ?: return
            if (op.purpose != GattPurpose.READ) return
            if (!io.complete(op.id, generation)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                settle(op.id, GattValue.Failure("gatt_read_failed", tr(R.string.device_bluetooth_read_failed)))
                return
            }
            if (characteristicUuid.equals(GattIdentitySpec.MODEL_UUID, ignoreCase = true)) {
                modelNumber = value?.toString(Charsets.UTF_8)?.trim('\u0000', ' ')
            }
            settle(op.id, GattValue.Success(value))
            if (characteristicUuid.equals(GattIdentitySpec.MODEL_UUID, ignoreCase = true)) {
                evaluateIdentity()
            }
            pump()
        }

        private fun handleCharacteristicWrite(
            target: BluetoothGatt,
            characteristicUuid: String,
            status: Int,
        ) {
            if (closed || target !== gatt) return
            val op = io.inFlight ?: return
            when (op.purpose) {
                GattPurpose.WRITE -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        abortOp(op, "gatt_write_failed", tr(R.string.device_bluetooth_write_failed))
                    } else {
                        io.complete(op.id, generation)
                        settle(op.id, GattValue.Success())
                        pump()
                    }
                }

                GattPurpose.CONTROL, GattPurpose.STOP -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        io.abort(op.id, generation)
                        settle(op.id, GattValue.Failure("gatt_write_failed", tr(R.string.device_control_command_write_failed)))
                        state = HostBleState.FAILED
                        publish("write_failed")
                        finish()
                    } else {
                        // The write is on the air; only now can an ACK settle this
                        // transaction. A duplicate earlier ACK cannot complete it.
                        io.markWriteCompleted(op.id, generation)
                    }
                }

                else -> Unit
            }
        }

        private fun handleDescriptorWrite(
            target: BluetoothGatt,
            descriptorUuid: String,
            status: Int,
        ) {
            if (closed || target !== gatt) return
            val op = io.inFlight ?: return
            if (op.purpose != GattPurpose.SUBSCRIBE) return
            val prepared = opPrepared[op.id]
            if (!io.complete(op.id, generation)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                settle(op.id, GattValue.Failure("cccd_failed", tr(R.string.device_notification_descriptor_write_failed)))
                failReadiness("cccd_failed")
                pump()
                return
            }
            settle(op.id, GattValue.Success())
            if (prepared?.disable == true) {
                failReadiness("unsubscribed")
            } else {
                io.readiness.notifyEnabled()
                markReady()
            }
            pump()
        }

        private fun handleNotification(
            target: BluetoothGatt,
            characteristicUuid: String,
            value: ByteArray,
        ) {
            if (closed || target !== gatt) return
            val listenerSnapshot = synchronized(listeners) { listeners.toList() }
            listenerSnapshot.forEach { it.onNotification(address, characteristicUuid, value) }
            val decoder = stream ?: return
            if (!characteristicUuid.equals(notifyCharacteristicUuid, ignoreCase = true)) return
            for (frame in decoder.feed(value)) {
                listenerSnapshot.forEach { it.onFrame(address, frame) }
                if (frame.isRejection) {
                    val op = io.inFlight
                    if (op != null && io.onReject(frame.rejectionCommand, generation)) {
                        settle(
                            op.id,
                            GattValue.Failure(
                                "device_rejected",
                                tr(R.string.ble_rejected, "%02X".format(frame.rejectionCommand), frame.rejectionCode),
                            ),
                        )
                        pump()
                    }
                    continue
                }
                if (!frame.isAck) continue
                val op = io.inFlight
                if (op == null) continue
                if (op.purpose != GattPurpose.CONTROL && op.purpose != GattPurpose.STOP) continue
                val now = SystemClock.uptimeMillis()
                if (io.onAck(frame.baseCommand, frame.echo, generation, now) == AckResult.MATCH) {
                    settle(op.id, GattValue.Success(frame.bytes))
                    pump()
                }
            }
        }

        // --- Helpers ---------------------------------------------------------------------

        private fun markReady() {
            if (!io.readiness.isReady || readyNotified) return
            if (identity !is DeviceIdentity.Verified) return
            readyNotified = true
            val listenerSnapshot = synchronized(listeners) { listeners.toList() }
            listenerSnapshot.forEach { it.onReady(address) }
        }

        /**
         * Read-only identity probe result: only a verified driver profile (full service UUID,
         * characteristic properties and model 0x2A24) makes the session protocol-ready.
         * Anything else fails readiness closed and publishes `device_mismatch`; control and
         * stop stay blocked until a new connection re-runs the probe.
         */
        private fun evaluateIdentity() {
            val value = identitySnapshot()
            publishIdentity(value)
            if (spec == null) return
            if (value is DeviceIdentity.Verified) {
                io.readiness.identityVerified()
                markReady()
                return
            }
            failReadiness("device_mismatch")
        }

        private fun failReadiness(reason: String) {
            io.readiness.fail(reason)
            readyNotified = false
            val listenerSnapshot = synchronized(listeners) { listeners.toList() }
            listenerSnapshot.forEach { it.onProtocolFailure(address, reason) }
            publish(reason)
        }

        private fun identitySnapshot(): DeviceIdentity =
            spec?.identify(buildSnapshot()) ?: identifyInstalled(probes, buildSnapshot())

        private fun buildSnapshot(): GattDeviceSnapshot {
            val active = gatt
            val services = active?.services?.map { service ->
                GattServiceInfo(
                    uuid = service.uuid.toString(),
                    characteristics = service.characteristics.map { characteristic ->
                        GattCharacteristicInfo(
                            uuid = characteristic.uuid.toString(),
                            properties = characteristic.properties,
                        )
                    },
                )
            } ?: emptyList()
            return GattDeviceSnapshot(services, modelNumber).also { snapshot = it }
        }

        private fun publishIdentity(value: DeviceIdentity) {
            identity = value
            val listenerSnapshot = synchronized(listeners) { listeners.toList() }
            listenerSnapshot.forEach { it.onIdentity(address, value) }
        }

        private fun publish(reason: String?) {
            noteReason(address, reason)
            val listenerSnapshot = synchronized(listeners) { listeners.toList() }
            listenerSnapshot.forEach { it.onStateChanged(address, state, reason) }
            notifyObservers(address, owner, state, reason)
        }

        private fun finish() {
            if (closed) return
            closed = true
            main.removeCallbacks(connectTimeout)
            failPending("disconnected", tr(R.string.device_bluetooth_disconnected))
            val active = gatt
            gatt = null
            active?.let {
                runCatching { it.disconnect() }
                runCatching { it.close() }
            }
            stream?.reset()
            io.readiness.reset()
            HostBleBroker.get(appContext).forget(address, this)
        }

        private fun findCharacteristic(uuid: String): BluetoothGattCharacteristic? {
            val target = try {
                UUID.fromString(uuid)
            } catch (_: IllegalArgumentException) {
                return null
            }
            val services = gatt?.services ?: return null
            for (service in services) {
                service.getCharacteristic(target)?.let { return it }
            }
            return null
        }

        private fun supports(
            characteristic: BluetoothGattCharacteristic,
            property: GattProperty,
        ): Boolean = characteristic.properties and property.bit != 0
    }
}

private fun runOnMain(block: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) block() else Handler(Looper.getMainLooper()).post(block)
}

private fun isOnMain(): Boolean = Looper.myLooper() == Looper.getMainLooper()
