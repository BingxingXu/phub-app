package __PACKAGE__

import org.json.JSONObject

/**
 * Native outlet safety for the single declarative BLE profile the host ships
 * (`xor8-command-v1`, spec §9.3).
 *
 * The validator is deliberately Android-free so `host-app/tests/run-service-broker.py`
 * can exercise every rejection on the JVM. The broker installs one [HostXor8FrameGate]
 * per service device session and calls it from [HostBleBroker] **before** a frame reaches
 * the GATT queue.
 *
 * Trusted purpose comes from the native call site, never from JS:
 *
 *  - [HostFramePurpose.READ]      raw `write()` / diagnostic path: read-class commands only;
 *  - [HostFramePurpose.CONTROL]   `writeValidated()` after an exclusive control lease;
 *  - [HostFramePurpose.STOP]      host-built stop plan, allowed even without a lease.
 *
 * A service that calls the raw write bridge from a read context therefore cannot emit
 * a control command; the frame is rejected with `control_required` before any BLE write.
 */
internal enum class HostFramePurpose {
    READ,
    CONTROL,
    STOP,
}

/** Result of validating one outbound frame. */
internal sealed class HostFrameVerdict {
    data class Allowed(
        val command: Int,
        val kind: String,
        val payload: ByteArray,
    ) : HostFrameVerdict() {
        override fun equals(other: Any?): Boolean =
            other is Allowed &&
                command == other.command &&
                kind == other.kind &&
                payload.contentEquals(other.payload)

        override fun hashCode(): Int =
            31 * (31 * command + kind.hashCode()) + payload.contentHashCode()
    }

    data class Rejected(
        val code: String,
        val message: String,
    ) : HostFrameVerdict()
}

/** Installed by the broker on one [GattSession]; called on the main thread before queueing. */
internal interface HostOutboundFrameGate {
    fun validate(frame: ByteArray, purpose: HostFramePurpose): HostFrameVerdict
}

/** A fully built stop frame for one declared `stop.frames[]` entry. */
internal data class HostStopFrameBytes(
    val command: Int,
    val value: Int,
    val meaning: String,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is HostStopFrameBytes &&
            command == other.command &&
            value == other.value &&
            meaning == other.meaning &&
            bytes.contentEquals(other.bytes)

    override fun hashCode(): Int =
        ((command * 31 + value) * 31 + meaning.hashCode()) * 31 + bytes.contentHashCode()
}

/** Only the readback fields selected by the reviewed stop plan. */
internal data class HostHeartbeatLayout(
    val command: Int,
    val payloadLength: Int,
    val offsets: Map<String, Int>,
)

internal object HostDeviceSafety {
    const val PROFILE_ID = "xor8-command-v1"

    private val approvedDigests = BuildConfig.PHUB_DEVICE_PROFILE_DIGESTS.split(',')
        .filter { it.isNotEmpty() }.toSet()

    /** Only independently reviewed bytes can define commands, ranges, stops and ACKs. */
    fun reviewedResponses(profile: ServiceDeviceProfile, raw: ByteArray): Xor8ResponseSpec {
        if (HostServicePolicy.sha256Hex(raw) !in approvedDigests ||
            HostServiceDeviceProfileParser.parse(raw) != profile
        ) throw HostServiceException("permission_denied", "Unreviewed device profile")
        heartbeatLayout(profile, raw)
        return try {
            val responses = JSONObject(String(raw, Charsets.UTF_8)).getJSONObject("responses")
            val ack = responses.getJSONObject("ack")
            val rejected = responses.getJSONObject("rejected")
            require(ack.getBoolean("requestCmdHighBitSet"))
            Xor8ResponseSpec(
                profile.header, profile.maxFrameBytes,
                rejected.getInt("cmd"), rejected.getInt("payloadLength"),
                rejected.getInt("requestCmdOffset"), rejected.getInt("codeOffset"),
                ack.getInt("payloadLength"), ack.getInt("echoOffset"),
                ack.getInt("statusOffset"), ack.getInt("statusOk"),
            )
        } catch (_: Exception) {
            throw HostServiceException("host_incompatible", "Unsupported response layout")
        }
    }

    const val MIN_FRAME_BYTES = 5
    const val HEADER_OFFSET = 0
    const val CHANNEL_OFFSET = 1
    const val LENGTH_OFFSET = 2
    const val COMMAND_OFFSET = 3
    const val PAYLOAD_OFFSET = 4

    fun heartbeatLayout(profile: ServiceDeviceProfile, profileJson: ByteArray): HostHeartbeatLayout? {
        if (!profile.stop.requiresValidHeartbeat) return null
        fun invalid(): Nothing = throw HostServiceException("installation_invalid", "Invalid stop readback layout")
        val heartbeat = JSONObject(String(profileJson, Charsets.UTF_8))
            .optJSONObject("responses")?.optJSONObject("heartbeat") ?: invalid()
        val command = heartbeat.opt("cmd") as? Int ?: invalid()
        val length = heartbeat.opt("payloadLength") as? Int ?: invalid()
        if (command != profile.stop.verifyCmd || length !in 1..(profile.maxFrameBytes - MIN_FRAME_BYTES)) invalid()
        val fields = heartbeat.optJSONObject("fields") ?: invalid()
        val offsets = profile.stop.expected.keys.associateWith { name ->
            val offset = fields.opt(name) as? Int ?: invalid()
            if (offset !in 0 until length) invalid()
            offset
        }
        if (offsets.isEmpty() || offsets.values.toSet().size != offsets.size) invalid()
        return HostHeartbeatLayout(command, length, offsets)
    }

    /**
     * Parses one complete heartbeat response. Header, LEN and BCC are checked again so a
     * malformed notification can never confirm a stop.
     */
    fun parseHeartbeat(
        profile: ServiceDeviceProfile,
        layout: HostHeartbeatLayout,
        bytes: ByteArray,
    ): Map<String, Int>? {
        if (profile.profileId != PROFILE_ID) return null
        if (bytes.size != layout.payloadLength + MIN_FRAME_BYTES) return null
        if (bytes[HEADER_OFFSET].toInt() and 0xFF != profile.header) return null
        if (bytes[LENGTH_OFFSET].toInt() and 0xFF != bytes.size) return null
        if (bccOf(bytes, bytes.size - 1) != (bytes[bytes.size - 1].toInt() and 0xFF)) return null
        if (bytes[COMMAND_OFFSET].toInt() and 0xFF != layout.command) return null
        val payload = bytes.copyOfRange(PAYLOAD_OFFSET, bytes.size - 1)
        if (payload.size != layout.payloadLength) return null
        return layout.offsets.mapValues { (_, offset) -> payload[offset].toInt() and 0xFF }
    }

    /**
     * Builds and validates the declarative stop plan. A profile whose stop plan cannot pass
     * its own outlet gate is an installation error, never a best-effort write.
     */
    fun buildStopFrames(
        profile: ServiceDeviceProfile,
        profileJson: ByteArray,
    ): List<HostStopFrameBytes> {
        val gate = HostXor8FrameGate(profile, profileJson)
        val result = ArrayList<HostStopFrameBytes>(profile.stop.frames.size)
        for (declared in profile.stop.frames) {
            val frame = buildFrame(
                profile = profile,
                command = declared.cmd,
                value = declared.value,
            )
            when (val verdict = gate.validate(frame, HostFramePurpose.STOP)) {
                is HostFrameVerdict.Rejected ->
                    throw HostServiceException(
                        "installation_invalid",
                        "declared stop frame 0x%02X/%d is not trustworthy: %s".format(
                            declared.cmd,
                            declared.value,
                            verdict.code,
                        ),
                    )

                is HostFrameVerdict.Allowed -> Unit
            }
            result += HostStopFrameBytes(declared.cmd, declared.value, declared.meaning, frame)
        }
        return result
    }

    /**
     * Builds a `A5 | C0|mode | LEN | CMD | payload | BCC` frame for one allowlisted
     * command. Payload 0 is the value; when the profile declares two bytes, payload 1 is
     * the fixed app source declared by the reviewed device profile.
     */
    fun buildFrame(
        profile: ServiceDeviceProfile,
        command: Int,
        value: Int,
        mode: Int = 0,
        explicitPayload: ByteArray? = null,
    ): ByteArray {
        val declared = profile.allowlist.firstOrNull { it.cmd == command }
            ?: throw HostServiceException("invalid_params", "command is not allowlisted")
        val payload = explicitPayload?.copyOf() ?: ByteArray(declared.payloadLength)
        if (explicitPayload == null && payload.isNotEmpty()) {
            payload[0] = value.toByte()
            if (payload.size >= 2) payload[1] = profile.appSource.toByte()
        }
        val length = MIN_FRAME_BYTES + payload.size
        if (length > minOf(profile.maxFrameBytes, 255)) {
            throw HostServiceException("resource_exhausted", "frame exceeds the profile limit")
        }
        val out = ByteArray(length)
        out[HEADER_OFFSET] = profile.header.toByte()
        out[CHANNEL_OFFSET] = ((profile.channelControl and 0xF0) or (mode and 0x0F)).toByte()
        out[LENGTH_OFFSET] = length.toByte()
        out[COMMAND_OFFSET] = command.toByte()
        payload.copyInto(out, PAYLOAD_OFFSET)
        out[length - 1] = bccOf(out, length - 1).toByte()
        return out
    }

    internal fun bccOf(bytes: ByteArray, count: Int): Int {
        var value = 0
        for (index in 0 until count) value = value xor (bytes[index].toInt() and 0xFF)
        return value
    }
}

/**
 * One per physical service device session. The profile is immutable for the installation
 * generation; a newer release always creates a new instance.
 */
internal class HostXor8FrameGate(
    private val profile: ServiceDeviceProfile,
    private val profileJson: ByteArray,
) : HostOutboundFrameGate {
    // Digest and typed profile must agree before any identity can be used for discovery.
    val responses = HostDeviceSafety.reviewedResponses(profile, profileJson)
    val identity = GattIdentitySpec(
        profile.serviceUuid.lowercase(), profile.writeUuid.lowercase(), profile.notifyUuid.lowercase(),
        profile.readUuid?.lowercase() ?: throw HostServiceException("device_mismatch", "Missing read characteristic"),
        profile.expectedModel ?: throw HostServiceException("device_mismatch", "Missing expected model"),
    )

    override fun validate(frame: ByteArray, purpose: HostFramePurpose): HostFrameVerdict {
        if (profile.profileId != HostDeviceSafety.PROFILE_ID) {
            return rejected("host_incompatible", "unsupported device profile")
        }
        if (frame.size < HostDeviceSafety.MIN_FRAME_BYTES ||
            frame.size > profile.maxFrameBytes ||
            frame.size > 255
        ) {
            return rejected("invalid_params", "frame length is outside the profile limit")
        }
        if (frame[HostDeviceSafety.HEADER_OFFSET].toInt() and 0xFF != profile.header) {
            return rejected("invalid_params", "frame header does not match the profile")
        }
        val channel = frame[HostDeviceSafety.CHANNEL_OFFSET].toInt() and 0xFF
        if ((channel and 0xF0) != (profile.channelControl and 0xF0)) {
            return rejected("invalid_params", "frame channel/control byte does not match the profile")
        }
        val length = frame[HostDeviceSafety.LENGTH_OFFSET].toInt() and 0xFF
        if (length != frame.size) {
            return rejected("invalid_params", "frame LEN does not match the written bytes")
        }
        val expectedBcc = HostDeviceSafety.bccOf(frame, length - 1)
        if (expectedBcc != (frame[length - 1].toInt() and 0xFF)) {
            return rejected("invalid_params", "frame BCC does not match its contents")
        }
        val command = frame[HostDeviceSafety.COMMAND_OFFSET].toInt() and 0xFF
        val declared = profile.allowlist.firstOrNull { it.cmd == command }
            ?: return rejected("permission_denied", "command 0x%02X is not allowlisted by the profile".format(command))
        val payload = frame.copyOfRange(HostDeviceSafety.PAYLOAD_OFFSET, length - 1)
        if (payload.size != declared.payloadLength) {
            return rejected(
                "invalid_params",
                "payload length ${payload.size} does not match ${declared.payloadLength}",
            )
        }
        val value = if (payload.isEmpty()) 0 else payload[0].toInt() and 0xFF
        if (declared.kind == "control") {
            val min = declared.minValue
            val max = declared.maxValue
            if (min != null && max != null && value !in min..max) {
                return rejected(
                    "invalid_params",
                    "value $value is outside the declared range $min..$max",
                )
            }
            if (payload.size >= 2 && (payload[1].toInt() and 0xFF) != profile.appSource) {
                return rejected("permission_denied", "control payload source byte is not trusted")
            }
        }

        when (purpose) {
            HostFramePurpose.READ -> if (declared.kind != "read") {
                return rejected(
                    "control_required",
                    "read context cannot write a ${declared.kind} frame",
                )
            }

            HostFramePurpose.CONTROL -> if (declared.kind == "stop") {
                return rejected("permission_denied", "stop frames are host-only")
            }

            HostFramePurpose.STOP -> {
                val matchesPlan = profile.stop.frames.any {
                    it.cmd == command && it.value == value && declared.kind != "read"
                }
                if (!matchesPlan) {
                    return rejected(
                        "permission_denied",
                        "stop context may only send a declared stop frame",
                    )
                }
            }
        }
        return HostFrameVerdict.Allowed(command, declared.kind, payload)
    }

    /** Parses the profile heartbeat without exposing an Android dependency. */
    fun heartbeatLayout(): HostHeartbeatLayout? =
        HostDeviceSafety.heartbeatLayout(profile, profileJson)

    fun heartbeat(bytes: ByteArray, layout: HostHeartbeatLayout): Map<String, Int>? =
        HostDeviceSafety.parseHeartbeat(profile, layout, bytes)

    private fun rejected(code: String, message: String) = HostFrameVerdict.Rejected(code, message)
}
