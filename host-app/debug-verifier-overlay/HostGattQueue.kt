package __PACKAGE__

/**
 * JVM-testable core of the unified host BLE broker.
 *
 * This file deliberately contains no Android imports. The queue ordering, connection
 * generation filtering, protocol ACK matching, physical address lock, stop priority, GATT
 * property/identity checks and the configured frame codec are all pure Kotlin and are compiled by
 * `host-app/tests/run-gatt-queue.py` with the cached Kotlin toolchain (no device, no
 * BluetoothGatt). `HostBleBroker.kt` holds the Android glue and is intentionally left
 * untested by that runner.
 *
 * Invariants encoded here:
 *  - one physical address maps to exactly one connection owner (reuse the legal instance
 *    or return BUSY);
 *  - a single I/O queue per connection; every op carries a connection generation, an
 *    absolute deadline and a trusted purpose;
 *  - stop-class ops overtake unsent control ops (never an in-flight GATT op);
 *  - stale-generation callbacks are dropped; a timed-out op clears the queue;
 *  - one protocol transaction from a write until its matching ACK; a same-CMD/same-echo
 *    ACK that belongs to an earlier generation can never complete a newer transaction,
 *    and a control ACK timeout keeps control suspended across reconnects until an explicit
 *    re-authorization (a new connection stays read-only).
 */

/** Trusted purpose of a GATT operation. Lower [priorityRank] is dispatched first. */
enum class GattPurpose(val priorityRank: Int) {
    /** Stop-class teardown command. May overtake unsent control ops. */
    STOP(0),
    /** Connection teardown. Same rank as STOP so a pending disconnect is never starved. */
    DISCONNECT(0),
    /** Protocol control command that requires a matched device ACK. */
    CONTROL(1),
    /** CCCD write enabling notify/indicate. */
    SUBSCRIBE(2),
    /** Characteristic read (read-only probe). */
    READ(2),
    /** Generic write (with or without response). */
    WRITE(2),
    /** Service discovery. */
    DISCOVER(3),
    /** Initial connect attempt. */
    CONNECT(4);

    val isStopClass: Boolean get() = this == STOP || this == DISCONNECT
}

/** One queued GATT operation. Callers outside the broker cannot fabricate purposes. */
data class GattOp(
    val id: Long,
    val generation: Long,
    val purpose: GattPurpose,
    val deadlineMs: Long = NO_DEADLINE,
    /** Protocol command byte for CONTROL/STOP ops (0 for non-control). */
    val command: Int = 0,
    /** ACK echo value for CONTROL/STOP ops (NO_ECHO when the first payload byte is unused). */
    val echo: Int = NO_ECHO,
) {
    companion object {
        const val NO_DEADLINE = Long.MAX_VALUE
        const val NO_ECHO = -1
    }
}

/**
 * Single I/O queue for one connection. FIFO within the same purpose rank, but stop-class
 * ops are selected before unsent control ops. Expired ops are skipped (and can be purged
 * wholesale via [clearExpired]); stale-generation ops are removed by [dropGeneration].
 */
class HostGattQueue {
    private val items = ArrayList<GattOp>()

    val size: Int get() = items.size
    val isEmpty: Boolean get() = items.isEmpty()

    /** Idempotent submit: an op id already present is rejected. */
    fun enqueue(op: GattOp): Boolean {
        if (items.any { it.id == op.id }) return false
        items.add(op)
        return true
    }

    /** Removes one op by id. Used when a queued op's deadline fires before dispatch. */
    fun remove(id: Long): Boolean = items.removeAll { it.id == id }

    /** Removes every op from a stale connection generation. Returns the count removed. */
    fun dropGeneration(generation: Long): Int {
        val before = items.size
        items.removeAll { it.generation == generation }
        return before - items.size
    }

    /**
     * Removes unsent control commands. Used when a stop is requested so a queued control
     * change cannot raise output after the stop.
     */
    fun clearControl(generation: Long): Int {
        val before = items.size
        items.removeAll { it.generation == generation && it.purpose == GattPurpose.CONTROL }
        return before - items.size
    }

    /** Removes ops whose absolute deadline has passed. Returns the count removed. */
    fun clearExpired(nowMs: Long): Int {
        val before = items.size
        items.removeAll { it.deadlineMs != GattOp.NO_DEADLINE && it.deadlineMs <= nowMs }
        return before - items.size
    }

    fun clear() = items.clear()

    /**
     * Returns the next op to send (and removes it), honoring stop priority and skipping
     * expired entries so a timed-out head cannot block a live op behind it. Returns null
     * when the queue is empty or only holds expired ops.
     */
    fun pollNext(nowMs: Long): GattOp? {
        var bestIndex = -1
        var bestRank = Int.MAX_VALUE
        for (index in items.indices) {
            val op = items[index]
            if (op.deadlineMs != GattOp.NO_DEADLINE && op.deadlineMs <= nowMs) continue
            if (op.purpose.priorityRank < bestRank) {
                bestRank = op.purpose.priorityRank
                bestIndex = index
            }
        }
        if (bestIndex < 0) return null
        return items.removeAt(bestIndex)
    }

    fun snapshot(): List<GattOp> = items.toList()
}

/** Monotonic connection generation. Each reconnect/teardown advances it. */
class GenerationCounter(initial: Long = 0L) {
    @Volatile
    private var current = initial
    val value: Long get() = current
    fun next(): Long {
        current += 1
        return current
    }

    fun isCurrent(generation: Long): Boolean = generation == current
}

enum class AckResult {
    /** The notification ACKed the in-flight transaction; the slot is now free. */
    MATCH,
    /** No transaction is in flight. */
    NO_TRANSACTION,
    /** The ACK belongs to an earlier connection generation; drop it. */
    STALE_GENERATION,
    /** Command/echo does not match the in-flight transaction. */
    NOT_MATCHING,
    /** The transaction's write has not completed yet; an early ACK cannot settle it. */
    WRITE_PENDING,
    /** Identical to the just-settled ACK inside the duplicate guard window. */
    DUPLICATE,
}

/**
 * Protocol transaction slot: exactly one transaction from a write until its matching ACK.
 *
 * This ACK protocol has no transaction id, so a same-CMD ACK can only be disambiguated by
 * (command, echo) *and* by the connection generation carried by the GATT callback. A late
 * ACK delivered for an older generation is [AckResult.STALE_GENERATION] even if it looks
 * identical, so it can never complete a newer transaction. After a control ACK timeout the
 * slot stays suspended across reconnects ([onConnectionAdvanced] keeps it) until the host
 * explicitly re-authorizes control: a freshly reconnected session is read-only.
 */
class ProtocolTransactionLock(private val duplicateGuardMs: Long = 250L) {
    private data class Pending(
        val generation: Long,
        val command: Int,
        val echo: Int,
        val deadlineMs: Long,
        val isControl: Boolean,
        var writeCompleted: Boolean = false,
    )

    private data class Settled(
        val command: Int,
        val echo: Int,
        val atMs: Long,
        val generation: Long,
    )

    @Volatile
    private var pending: Pending? = null

    @Volatile
    private var controlSuspended = false

    private var lastSettled: Settled? = null

    val isBusy: Boolean get() = pending != null
    val isControlSuspended: Boolean get() = controlSuspended
    fun pendingCommand(): Int? = pending?.command

    /**
     * Opens the transaction slot. Returns false when a transaction is already in flight,
     * when control transactions are suspended after a previous control ACK timeout, or
     * when a control transaction is requested before the session is ready.
     */
    fun begin(
        generation: Long,
        command: Int,
        echo: Int,
        deadlineMs: Long,
        isControl: Boolean = true,
    ): Boolean {
        if (pending != null) return false
        if (isControl && controlSuspended) return false
        pending = Pending(generation, command, echo, deadlineMs, isControl)
        return true
    }

    /**
     * Records that the OS accepted the transaction's write. An ACK can only settle a
     * transaction after this point: a duplicate same-command/same-echo ACK that arrives
     * while the next write is still queued cannot complete the newer transaction.
     */
    fun markWriteCompleted(generation: Long): Boolean {
        val tx = pending ?: return false
        if (tx.generation != generation) return false
        tx.writeCompleted = true
        return true
    }

    /**
     * Decides whether [command]/[echo] ACKs the in-flight transaction. [ackGeneration] is
     * the generation of the GATT callback that delivered the bytes; it must be both the
     * transaction's generation and the current connection generation, which is what
     * prevents a late same-CMD/same-echo ACK from completing a newer transaction.
     *
     * For a control transaction, an ACK identical to the one just settled is
     * [AckResult.DUPLICATE] when it arrives inside [duplicateGuardMs]: the protocol has no
     * transaction id, so it cannot be attributed to the newer write. Stop transactions are
     * exempt because a repeated stop with the same command/echo is idempotent. On a match
     * the slot is released.
     */
    fun match(
        command: Int,
        echo: Int,
        ackGeneration: Long,
        currentGeneration: Long,
        nowMs: Long,
    ): AckResult {
        val tx = pending ?: return AckResult.NO_TRANSACTION
        if (ackGeneration != currentGeneration) return AckResult.STALE_GENERATION
        if (tx.generation != currentGeneration) return AckResult.STALE_GENERATION
        if (command != tx.command) return AckResult.NOT_MATCHING
        if (tx.echo != GattOp.NO_ECHO && echo != tx.echo) return AckResult.NOT_MATCHING
        if (!tx.writeCompleted) return AckResult.WRITE_PENDING
        // The protocol has no transaction id. For control, an identical ACK inside the
        // guard window after the previous identical settlement is untrusted even when a
        // newer write has completed: it may be the device's duplicate of the earlier ACK.
        // Stop is idempotent, so its identical ACK is accepted.
        val settled = lastSettled
        if (tx.isControl && settled != null &&
            settled.command == command &&
            settled.echo == echo &&
            settled.generation == currentGeneration &&
            nowMs - settled.atMs <= duplicateGuardMs
        ) {
            return AckResult.DUPLICATE
        }
        pending = null
        lastSettled = Settled(command, echo, nowMs, currentGeneration)
        return AckResult.MATCH
    }

    /** Handles a 0xEF rejection frame: [command] is the original rejected command. */
    fun reject(command: Int, ackGeneration: Long, currentGeneration: Long): Boolean {
        val tx = pending ?: return false
        if (ackGeneration != currentGeneration || tx.generation != currentGeneration) return false
        if (command != tx.command) return false
        if (!tx.writeCompleted) return false
        pending = null
        return true
    }

    /**
     * Times out the in-flight transaction. A control transaction timeout suspends further
     * control transactions (this is what prevents a late, ambiguous same-CMD ACK from
     * completing a newer transaction). Returns true when a transaction was timed out.
     */
    fun timeout(currentGeneration: Long): Boolean {
        val tx = pending ?: return false
        if (tx.generation != currentGeneration) return false
        pending = null
        if (tx.isControl) controlSuspended = true
        return true
    }

    /**
     * Drops the pending slot because the connection was torn down. Deliberately keeps the
     * control suspension: after an ACK timeout the next connection must be read-only until
     * [authorizeControl] is called by a trusted host action (e.g. a new control lease).
     */
    fun onConnectionAdvanced() {
        pending = null
    }

    /** Re-enables control after the host has re-authorized the session. */
    fun authorizeControl() {
        controlSuspended = false
    }

    /** Suspends control without an in-flight transaction (broker-level timeout memory). */
    fun suspendControl() {
        controlSuspended = true
    }

    fun clear() {
        pending = null
    }
}

enum class LockResult { ACQUIRED, REUSED, BUSY }

/**
 * Physical address lock: one real device address maps to exactly one owner (a trusted
 * session/service identity). A second caller for the same address either reuses the legal
 * instance (same owner) or receives [LockResult.BUSY] (different owner).
 */
class PhysicalAddressLock {
    private val owners = HashMap<String, String>()

    private fun key(address: String): String = address.lowercase()

    fun acquire(address: String, owner: String): LockResult {
        val normalized = key(address)
        val existing = owners[normalized]
        return when {
            existing == null -> {
                owners[normalized] = owner
                LockResult.ACQUIRED
            }
            existing == owner -> LockResult.REUSED
            else -> LockResult.BUSY
        }
    }

    /** Only the current owner may release; returns false on a mismatch or a free address. */
    fun release(address: String, owner: String): Boolean {
        val normalized = key(address)
        val existing = owners[normalized] ?: return false
        if (existing != owner) return false
        owners.remove(normalized)
        return true
    }

    /** Releases every address owned by [owner]. Used when a client session is closed. */
    fun releaseAll(owner: String): List<String> {
        val owned = owners.filterValues { it == owner }.keys.toList()
        owned.forEach { owners.remove(it) }
        return owned
    }

    fun owner(address: String): String? = owners[key(address)]
    fun isEmpty(): Boolean = owners.isEmpty()
    fun clear() = owners.clear()
}

enum class GattReadinessState { IDLE, DISCOVERING, SUBSCRIBING, IDENTIFYING, READY, FAILED }

/**
 * Connection readiness state machine. A connection is `ready` only after service
 * discovery succeeds, the notify/indicate CCCD is enabled **and** the read-only identity
 * probe verifies the service UUIDs, characteristic properties and model number. Protocol
 * start (control/stop writes) is gated on [isReady].
 */
class GattReadiness {
    @Volatile
    var state: GattReadinessState = GattReadinessState.IDLE
        private set

    @Volatile
    var failureReason: String? = null
        private set

    @Volatile
    private var identityOk = false

    fun startDiscovery() {
        if (state == GattReadinessState.IDLE) state = GattReadinessState.DISCOVERING
    }

    fun discoveryFailed() {
        fail("discovery_failed")
    }

    fun discoverySucceeded() {
        if (state == GattReadinessState.DISCOVERING) state = GattReadinessState.SUBSCRIBING
    }

    /**
     * CCCD enabled. If the identity probe already succeeded (it can complete first when the
     * device answers the model read quickly), the session becomes ready here; otherwise it
     * waits in [GattReadinessState.IDENTIFYING].
     */
    fun notifyEnabled() {
        if (state == GattReadinessState.SUBSCRIBING) {
            state = if (identityOk) GattReadinessState.READY else GattReadinessState.IDENTIFYING
            if (state == GattReadinessState.READY) failureReason = null
        }
    }

    /**
     * `GattIdentitySpec.identify` verified the profile. Entry is only possible after CCCD
     * completion, so discovery + notify + identity are all required for READY regardless
     * of the order in which their callbacks arrive.
     */
    fun identityVerified() {
        identityOk = true
        if (state == GattReadinessState.IDENTIFYING) {
            state = GattReadinessState.READY
            failureReason = null
        }
    }

    fun fail(reason: String = "readiness_failed") {
        state = GattReadinessState.FAILED
        failureReason = reason
        identityOk = false
    }

    fun reset() {
        state = GattReadinessState.IDLE
        failureReason = null
        identityOk = false
    }

    val isReady: Boolean get() = state == GattReadinessState.READY
    val canStartProtocol: Boolean get() = isReady
}

/** Outcome of an operation timeout reported to the broker. */
enum class IoTimeout {
    /** The timeout belonged to another op/generation; ignore it. */
    IGNORED,
    /** The in-flight op timed out; the queue was cleared and the link must be closed. */
    CLEARED,
    /** A control transaction timed out; control stays suspended until re-authorized. */
    CONTROL_SUSPENDED,
}

/**
 * Couples the per-connection queue, transaction lock, readiness gate and generation.
 *
 * The broker calls [openConnection] on every GATT connection, [submit] for queued work,
 * [next] to dispatch, [complete] for non-transactional callbacks, [onAck]/[onReject] for
 * notifications, and [timeout] from its deadline runnables.
 */
class GattIoCoordinator(
    initialGeneration: Long = 1L,
    duplicateGuardMs: Long = 250L,
) {
    val queue = HostGattQueue()
    val transactions = ProtocolTransactionLock(duplicateGuardMs)
    val readiness = GattReadiness()

    @Volatile
    private var current = initialGeneration

    @Volatile
    var inFlight: GattOp? = null
        private set

    val currentGeneration: Long get() = current

    /** Starts a new connection generation. The new generation is read-only after a timeout. */
    fun openConnection(): Long {
        current += 1
        queue.clear()
        transactions.onConnectionAdvanced()
        readiness.reset()
        inFlight = null
        return current
    }

    /** Queues an op, rejecting stale generations and control before the session is ready. */
    fun submit(op: GattOp): Boolean {
        if (op.generation != current) return false
        if (op.purpose == GattPurpose.CONTROL) {
            if (!readiness.canStartProtocol) return false
            if (transactions.isControlSuspended) return false
        }
        return queue.enqueue(op)
    }

    /**
     * Returns the next op to execute, or null when the queue is empty, an op is still in
     * flight, or a control op cannot open its transaction slot yet.
     */
    fun next(nowMs: Long): GattOp? {
        if (inFlight != null) return null
        queue.clearExpired(nowMs)
        val op = queue.pollNext(nowMs) ?: return null
        if (op.purpose == GattPurpose.CONTROL || op.purpose == GattPurpose.STOP) {
            val begun = transactions.begin(
                generation = op.generation,
                command = op.command,
                echo = op.echo,
                deadlineMs = op.deadlineMs,
                // A stop is allowed even while ordinary control is suspended.
                isControl = op.purpose == GattPurpose.CONTROL,
            )
            if (!begun) {
                queue.enqueue(op)
                return null
            }
        }
        inFlight = op
        return op
    }

    /** Completes a non-transactional op. Stale op ids/generations are dropped. */
    fun complete(opId: Long, generation: Long): Boolean {
        if (generation != current) return false
        val op = inFlight ?: return false
        if (op.id != opId || op.generation != generation) return false
        inFlight = null
        return true
    }

    /** Records the dispatch write callback for a control/stop transaction. */
    fun markWriteCompleted(opId: Long, generation: Long): Boolean {
        if (generation != current) return false
        val op = inFlight ?: return false
        if (op.id != opId || op.generation != generation) return false
        if (op.purpose != GattPurpose.CONTROL && op.purpose != GattPurpose.STOP) return false
        return transactions.markWriteCompleted(generation)
    }

    /** Routes a notification ACK. Stale generations can never match. */
    fun onAck(command: Int, echo: Int, ackGeneration: Long, nowMs: Long): AckResult {
        val result = transactions.match(command, echo, ackGeneration, current, nowMs)
        if (result == AckResult.MATCH) inFlight = null
        return result
    }

    /** Routes a 0xEF rejection. Returns true when it settled the in-flight transaction. */
    fun onReject(command: Int, ackGeneration: Long): Boolean {
        val rejected = transactions.reject(command, ackGeneration, current)
        if (rejected) inFlight = null
        return rejected
    }

    /**
     * Aborts a dispatched op whose OS callback reported a hard failure. The transaction
     * slot is released without suspending control (nothing was acknowledged, but the
     * connection itself is still trusted until the broker decides otherwise).
     */
    fun abort(opId: Long, generation: Long): Boolean {
        if (generation != current) return false
        val op = inFlight ?: return false
        if (op.id != opId || op.generation != generation) return false
        inFlight = null
        transactions.clear()
        return true
    }

    /**
     * Releases the in-flight op and its protocol transaction without settling anything or
     * suspending control. Used when a queued without-response write is merely throttled:
     * the op goes back on the queue and the transaction must be re-opened on the retry.
     * Returns false for stale/foreign ops.
     */
    fun abandon(opId: Long, generation: Long): Boolean {
        if (generation != current) return false
        val op = inFlight ?: return false
        if (op.id != opId || op.generation != generation) return false
        inFlight = null
        transactions.clear()
        return true
    }

    /**
     * Fails the in-flight op. A timeout clears every unsent op for this connection: after
     * an OS-level GATT timeout the outcome is unknown and the link must be closed, not
     * retried in place.
     */
    fun timeout(opId: Long, generation: Long): IoTimeout {
        if (generation != current) return IoTimeout.IGNORED
        val op = inFlight ?: return IoTimeout.IGNORED
        if (op.id != opId || op.generation != generation) return IoTimeout.IGNORED
        inFlight = null
        queue.clear()
        val controlTimedOut = transactions.timeout(generation)
        return if (controlTimedOut && transactions.isControlSuspended) {
            IoTimeout.CONTROL_SUSPENDED
        } else {
            IoTimeout.CLEARED
        }
    }

    /**
     * Queues a stop-class op, first discarding unsent control commands so an older command cannot execute after the stop.
     */
    fun submitStop(op: GattOp): Boolean {
        if (op.generation != current || op.purpose != GattPurpose.STOP) return false
        queue.clearControl(current)
        return queue.enqueue(op)
    }

    /** Called by the host once a control lease/authorization exists again. */
    fun authorizeControl() = transactions.authorizeControl()

    /** Marks this connection read-only after a control ACK timeout. */
    fun suspendControl() = transactions.suspendControl()
}

/** GATT characteristic property bits as reported by the Android stack. */
enum class GattProperty(val bit: Int) {
    BROADCAST(0x01),
    READ(0x02),
    WRITE_NO_RESPONSE(0x04),
    WRITE(0x08),
    NOTIFY(0x10),
    INDICATE(0x20),
    SIGNED_WRITE(0x40),
    EXTENDED_PROPERTIES(0x80),
}

/** One characteristic reduced to what the broker needs for property checks. */
data class GattCharacteristicInfo(val uuid: String, val properties: Int) {
    fun supports(property: GattProperty): Boolean = properties and property.bit != 0
}

/** One service with its characteristics, independent of Android types. */
data class GattServiceInfo(
    val uuid: String,
    val characteristics: List<GattCharacteristicInfo> = emptyList(),
) {
    fun characteristic(uuid: String): GattCharacteristicInfo? =
        characteristics.firstOrNull { it.uuid.equals(uuid, ignoreCase = true) }
}

/** Read-only snapshot of what discovery and the model-number read returned. */
data class GattDeviceSnapshot(
    val services: List<GattServiceInfo>,
    val modelNumber: String? = null,
)

/** Preferred GATT write type for a characteristic, derived from its properties. */
enum class GattWriteMode {
    WITH_RESPONSE, WITHOUT_RESPONSE;

    companion object {
        fun preferred(properties: Int) =
            if (properties and GattProperty.WRITE_NO_RESPONSE.bit != 0) WITHOUT_RESPONSE else WITH_RESPONSE
    }
}

sealed class DeviceIdentity {
    data class Verified(
        val serviceUuid: String,
        val writeUuid: String,
        val notifyUuid: String,
        val readUuid: String,
        val model: String,
    ) : DeviceIdentity()

    data class Rejected(val reasons: List<String>) : DeviceIdentity()
}

/** Immutable identity requirements held for the lifetime of a physical connection. */
data class GattIdentitySpec(
    val serviceUuid: String,
    val writeUuid: String,
    val notifyUuid: String,
    val readUuid: String,
    val expectedModel: String,
) {
    companion object {
        const val MODEL_UUID = "00002a24-0000-1000-8000-00805f9b34fb"
    }

    fun matchesAdvertisement(serviceUuids: List<String>) =
        serviceUuids.any { it.equals(serviceUuid, ignoreCase = true) }

    /**
     * Verifies every requirement in one place. Missing service, missing characteristics,
     * wrong properties or a different model each produce a stable reason string; nothing
     * here consults the advertised name.
     */
    fun identify(snapshot: GattDeviceSnapshot): DeviceIdentity {
        val reasons = ArrayList<String>()
        val service = snapshot.services.firstOrNull {
            it.uuid.equals(serviceUuid, ignoreCase = true)
        }
        if (service == null) {
            return DeviceIdentity.Rejected(listOf("service_missing"))
        }
        val write = service.characteristic(writeUuid)
        val notify = service.characteristic(notifyUuid)
        val read = service.characteristic(readUuid)
        if (write == null) {
            reasons += "write_characteristic_missing"
        } else if (!write.supports(GattProperty.WRITE) && !write.supports(GattProperty.WRITE_NO_RESPONSE)) {
            reasons += "write_properties_missing"
        }
        if (notify == null) {
            reasons += "notify_characteristic_missing"
        } else if (!notify.supports(GattProperty.NOTIFY) && !notify.supports(GattProperty.INDICATE)) {
            reasons += "notify_properties_missing"
        }
        if (read == null) {
            reasons += "read_characteristic_missing"
        } else if (!read.supports(GattProperty.READ)) {
            reasons += "read_properties_missing"
        }
        val model = snapshot.modelNumber?.trim()
        if (model != expectedModel) reasons += "model_mismatch"
        if (reasons.isNotEmpty()) return DeviceIdentity.Rejected(reasons)
        return DeviceIdentity.Verified(
            serviceUuid = serviceUuid,
            writeUuid = write!!.uuid,
            notifyUuid = notify!!.uuid,
            readUuid = read!!.uuid,
            model = expectedModel,
        )
    }
}

/** A probe has no write authority. Each candidate must satisfy the entire snapshot on its own. */
internal fun identifyInstalled(profiles: Set<GattIdentitySpec>, snapshot: GattDeviceSnapshot): DeviceIdentity {
    var failure = DeviceIdentity.Rejected(listOf("profile_unavailable"))
    for (profile in profiles) {
        when (val match = profile.identify(snapshot)) {
            is DeviceIdentity.Verified -> return match
            is DeviceIdentity.Rejected -> if (failure.reasons == listOf("profile_unavailable") ||
                "service_missing" !in match.reasons) failure = match
        }
    }
    return failure
}

/** Sanitized advertisement metadata retained for scan display and identification. */
data class BleScanMetadata(
    val address: String,
    val name: String?,
    val rssi: Int,
    val serviceUuids: List<String> = emptyList(),
) {
    /** Only a hint: the authoritative check is [GattIdentitySpec.identify] after connect. */
    fun advertises(spec: GattIdentitySpec) = spec.matchesAdvertisement(serviceUuids)
}

/** Stable disconnect classification used in broker events and logs. */
enum class GattDisconnectReason(val wire: String) {
    LOCAL("local"),
    REMOTE("remote"),
    TIMEOUT("timeout"),
    LINK_LOSS("link_loss"),
    GATT_ERROR("gatt_error"),
    BLUETOOTH_OFF("bluetooth_off"),
    UNKNOWN("unknown");

    companion object {
        fun fromStatus(status: Int): GattDisconnectReason = when (status) {
            0 -> LOCAL
            8 -> TIMEOUT
            19 -> REMOTE
            22 -> LOCAL
            34 -> LINK_LOSS
            133 -> GATT_ERROR
            else -> UNKNOWN
        }
    }
}

/**
 * Permits at most one write-without-response per connection interval. Android will not
 * buffer unbounded writes without a response; the driver must pace itself instead of
 * assuming a larger MTU or an infinite controller queue.
 */
class WriteWithoutResponseThrottle(private val minIntervalMs: Long = 20L) {
    private var lastAtMs: Long = Long.MIN_VALUE

    fun tryAcquire(nowMs: Long): Boolean {
        if (lastAtMs != Long.MIN_VALUE && nowMs - lastAtMs < minIntervalMs) return false
        lastAtMs = nowMs
        return true
    }

    fun waitMs(nowMs: Long): Long {
        if (lastAtMs == Long.MIN_VALUE) return 0L
        val remaining = minIntervalMs - (nowMs - lastAtMs)
        return if (remaining > 0) remaining else 0L
    }

    fun reset() {
        lastAtMs = Long.MIN_VALUE
    }
}

/** Only the envelope and transaction fields needed for independent stop verification. */
internal data class Xor8ResponseSpec(
    val header: Int,
    val maxBytes: Int,
    val rejectCommand: Int,
    val rejectLength: Int,
    val requestOffset: Int,
    val codeOffset: Int,
    val ackLength: Int,
    val echoOffset: Int,
    val statusOffset: Int,
    val success: Int,
) {
    init {
        require(header in 0..255 && maxBytes in 5..255 && rejectCommand in 0..255 && success in 0..255)
        require(ackLength in 2..(maxBytes - 5) && rejectLength in 2..(maxBytes - 5))
        require(echoOffset in 0 until ackLength && statusOffset in 0 until ackLength && echoOffset != statusOffset)
        require(requestOffset in 0 until rejectLength && codeOffset in 0 until rejectLength && requestOffset != codeOffset)
    }

    fun parse(bytes: ByteArray): Xor8Response? {
        if (bytes.size !in 5..maxBytes || bytes[0].toInt() and 255 != header ||
            bytes[2].toInt() and 255 != bytes.size || bccOf(bytes, bytes.lastIndex) != bytes.last().toInt() and 255
        ) return null
        return Xor8Response(bytes, this)
    }

    companion object {
        fun bccOf(bytes: ByteArray, count: Int): Int {
            var result = 0
            for (index in 0 until count) result = result xor (bytes[index].toInt() and 255)
            return result
        }
    }
}

internal class Xor8Response(val bytes: ByteArray, spec: Xor8ResponseSpec) {
    val command = bytes[3].toInt() and 255
    val payload = bytes.copyOfRange(4, bytes.lastIndex)
    val bcc = bytes.last().toInt() and 255
    val baseCommand = command and 127
    val isResponse = command and 128 != 0
    val isRejection = command == spec.rejectCommand && payload.size == spec.rejectLength
    val rejectionCommand = field(spec.requestOffset)
    val rejectionCode = field(spec.codeOffset)
    val echo = field(spec.echoOffset)
    val isAck = isResponse && command != spec.rejectCommand && payload.size == spec.ackLength &&
        field(spec.statusOffset) == spec.success

    private fun field(offset: Int) = payload.getOrNull(offset)?.toInt()?.and(255) ?: GattOp.NO_ECHO
}

/**
 * Streaming frame decoder. Feeds raw notification bytes and emits complete, BCC-valid
 * frames while buffering partial tails. Handles both a frame split across two
 * notifications and several frames merged into one notification.
 */
internal class Xor8ResponseStream(private val spec: Xor8ResponseSpec) {
    private val buffer = ArrayList<Int>()

    fun feed(bytes: ByteArray): List<Xor8Response> {
        for (b in bytes) buffer.add(b.toInt() and 0xFF)
        val frames = ArrayList<Xor8Response>()
        while (true) {
            val start = buffer.indexOfFirst { it == spec.header }
            if (start < 0) {
                buffer.clear()
                break
            }
            if (start > 0) buffer.subList(0, start).clear()
            if (buffer.size < 3) break
            val len = buffer[2]
            if (len !in 5..spec.maxBytes) {
                buffer.removeAt(0) // corrupt length: drop the header and resync
                continue
            }
            if (buffer.size < len) break // incomplete frame; wait for more bytes
            val frameBytes = ByteArray(len)
            for (i in 0 until len) frameBytes[i] = buffer[i].toByte()
            buffer.subList(0, len).clear()
            spec.parse(frameBytes)?.let(frames::add)
        }
        return frames
    }

    fun reset() = buffer.clear()
    fun buffered(): Int = buffer.size
}
