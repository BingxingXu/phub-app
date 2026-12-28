package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.time.Instant

/**
 * Parser and validator for the MiniService distribution manifest, `api.json` and
 * `device-profile.json` (spec §5, §6, §9.3).
 *
 * Everything here is Android-free so `host-app/tests/run-service-install.py` can compile it
 * with the cached Kotlin compiler and exercise it on the JVM. The only third-party type is
 * `org.json`, which is both part of the Android framework and present in the graded test
 * classpath.
 */
internal data class ServiceManifestFile(
    val path: String,
    val url: String,
    val sha256: String,
    val bytes: Int,
)

internal data class ServiceBleCapabilities(
    val serviceUuids: List<String>,
    val readUuids: List<String>,
    val writeUuids: List<String>,
    val notifyUuids: List<String>,
)

internal data class ServiceManifest(
    val origin: String,
    val serviceId: String,
    val releaseId: String,
    val buildId: String,
    val version: String,
    val apiVersion: Int,
    val runtimeAbi: String,
    val minHostServiceProtocol: Int,
    val minAndroidApi: Int,
    val entrypoint: String,
    val apiFile: String,
    val deviceProfileFile: String,
    val files: List<ServiceManifestFile>,
    val capabilities: ServiceBleCapabilities,
    val policy: HostServicePolicySnapshot,
    val manifestDigest: String,
) {
    fun file(path: String): ServiceManifestFile? = files.firstOrNull { it.path == path }
}

internal object HostServiceManifestPolicy {
    const val SCHEMA_VERSION = 1
    const val ARTIFACT_TYPE = "miniservice"
    const val RUNTIME_ABI = "phub-service-js-v1"
    const val HOST_SERVICE_PROTOCOL = 1
    const val MAX_BLE_UUIDS = 16
    const val MAX_SCHEMA_DEPTH = 8
    const val MAX_POLICY_REVISION = Long.MAX_VALUE

    val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    val SHA256 = Regex("[0-9a-f]{64}")
    val SAFE_SEGMENT = Regex("[A-Za-z0-9._-]+")
    val BLE_UUID = Regex("(?:[0-9a-fA-F]{4}|[0-9a-fA-F]{8}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})")
    private val ISO_8601 = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?Z")
    private val FORBIDDEN_SUFFIXES = listOf(
        ".apk", ".dex", ".so", ".jar", ".aar", ".class", ".wasm", ".dylib", ".dll",
        ".exe", ".zip", ".tar", ".gz", ".tgz", ".lynx.bundle", ".jsbundle",
    )

    const val FILE_ENDPOINT = "/distribution/v1/services"

    fun requireSafePath(raw: String, label: String): String {
        if (raw.isEmpty() ||
            raw.length > 512 ||
            raw != raw.trim() ||
            raw.startsWith("/") ||
            raw.endsWith("/") ||
            raw.contains('\\') ||
            raw.contains('?') ||
            raw.contains('#') ||
            raw.contains('\u0000') ||
            raw.any { it.code < 0x20 }
        ) {
            throw HostServiceException("invalid_params", "$label is not a safe relative path")
        }
        val segments = raw.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." || !SAFE_SEGMENT.matches(it) }) {
            throw HostServiceException("invalid_params", "$label is not a safe relative path")
        }
        val lower = raw.lowercase()
        if (FORBIDDEN_SUFFIXES.any { lower.endsWith(it) }) {
            throw HostServiceException("invalid_params", "$label is an executable or archive path")
        }
        return raw
    }

    fun requireManifestBytes(raw: ByteArray) {
        if (raw.isEmpty()) throw HostServiceException("installation_invalid", "manifest response is empty")
        if (raw.size > HostServicePolicy.MAX_SERVICE_MANIFEST_BYTES) {
            throw HostServiceException(
                "resource_exhausted",
                "manifest is ${raw.size} bytes, exceeds ${HostServicePolicy.MAX_SERVICE_MANIFEST_BYTES}",
            )
        }
    }

    fun requireSha256(value: String, label: String): String {
        if (!SHA256.matches(value)) {
            throw HostServiceException("installation_invalid", "$label must be 64 lowercase hex characters")
        }
        return value
    }

    fun requireIsoMillis(value: String?, label: String): Long? {
        if (value == null) return null
        if (!ISO_8601.matches(value)) {
            throw HostServiceException("installation_invalid", "$label must be an ISO-8601 UTC timestamp")
        }
        return try {
            Instant.parse(value).toEpochMilli()
        } catch (_: Exception) {
            throw HostServiceException("installation_invalid", "$label is not a valid timestamp")
        }
    }

    fun rejectUnknown(json: JSONObject, allowed: Set<String>, label: String) {
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in allowed) {
                throw HostServiceException("invalid_params", "$label contains unknown field \"$key\"")
            }
        }
    }
}

internal object HostServiceManifestParser {
    private val ROOT_KEYS = setOf(
        "schemaVersion", "artifactType", "serviceId", "releaseId", "buildId", "version",
        "apiVersion", "runtime", "entrypoint", "apiFile", "deviceProfileFile", "files",
        "capabilities", "policy",
    )
    private val RUNTIME_KEYS = setOf("abi", "minHostServiceProtocol", "minAndroidApi")
    private val FILE_KEYS = setOf("path", "url", "sha256", "bytes")
    private val CAPABILITY_KEYS = setOf("ble")
    private val BLE_KEYS = setOf("serviceUuids", "readUuids", "writeUuids", "notifyUuids")
    private val POLICY_KEYS = setOf("revision", "state", "admission", "validUntil")

    /**
     * Validates a manifest that was downloaded from [manifestOrigin]
     * (`scheme://host[:port]`). File URLs must stay on that origin and under the exact
     * `/{serviceId}/{releaseId}/files/` path; redirects are refused by the downloader.
     */
    fun parse(
        raw: ByteArray,
        manifestOrigin: String,
        hostAbi: String = HostServiceManifestPolicy.RUNTIME_ABI,
        hostProtocol: Int = HostServiceManifestPolicy.HOST_SERVICE_PROTOCOL,
        androidApi: Int,
    ): ServiceManifest {
        HostServiceManifestPolicy.requireManifestBytes(raw)
        val json = try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (error: Throwable) {
            throw HostServiceException("installation_invalid", "manifest is not valid JSON")
        }
        HostServiceManifestPolicy.rejectUnknown(json, ROOT_KEYS, "manifest")

        if (json.optInt("schemaVersion", -1) != HostServiceManifestPolicy.SCHEMA_VERSION) {
            throw HostServiceException("installation_invalid", "manifest schemaVersion must be 1")
        }
        if (json.optString("artifactType") != HostServiceManifestPolicy.ARTIFACT_TYPE) {
            throw HostServiceException("installation_invalid", "manifest artifactType must be miniservice")
        }
        val serviceId = requireUuid(json, "serviceId")
        val releaseId = requireUuid(json, "releaseId")
        val buildId = requireUuid(json, "buildId")
        val version = try {
            HostServiceVersions.parse(requireString(json, "version", 32))
        } catch (error: HostServiceException) {
            throw HostServiceException("installation_invalid", error.message ?: "invalid version")
        }
        if (json.optInt("apiVersion", -1) != 1) {
            throw HostServiceException("installation_invalid", "manifest apiVersion must be 1")
        }

        val runtime = json.optJSONObject("runtime")
            ?: throw HostServiceException("installation_invalid", "manifest runtime must be an object")
        HostServiceManifestPolicy.rejectUnknown(runtime, RUNTIME_KEYS, "runtime")
        val abi = runtime.optString("abi")
        if (abi != hostAbi) {
            throw HostServiceException("host_incompatible", "runtime ABI \"$abi\" is not supported by this host")
        }
        val minProtocol = runtime.optInt("minHostServiceProtocol", -1)
        if (minProtocol < 1 || minProtocol > hostProtocol) {
            throw HostServiceException(
                "host_incompatible",
                "service needs host protocol $minProtocol but this host speaks $hostProtocol",
            )
        }
        val minAndroidApi = runtime.optInt("minAndroidApi", -1)
        if (minAndroidApi < 1 || minAndroidApi > androidApi) {
            throw HostServiceException(
                "host_incompatible",
                "service needs Android API $minAndroidApi but this host is API $androidApi",
            )
        }
        HostServicePolicy.requireApiSupported(androidApi)

        val entrypoint = HostServiceManifestPolicy.requireSafePath(requireString(json, "entrypoint", 512), "entrypoint")
        val apiFile = HostServiceManifestPolicy.requireSafePath(requireString(json, "apiFile", 512), "apiFile")
        // A non-BLE service ships no device profile. The key may be absent or
        // empty; when present it must still be a safe .json path.
        val profileRaw = if (json.isNull("deviceProfileFile")) "" else json.optString("deviceProfileFile", "")
        val profileFile = if (profileRaw.isEmpty()) {
            null
        } else {
            HostServiceManifestPolicy.requireSafePath(profileRaw, "deviceProfileFile")
        }
        if (!entrypoint.endsWith(".js")) {
            throw HostServiceException("installation_invalid", "entrypoint must be a .js file")
        }
        if (!apiFile.endsWith(".json") || (profileFile != null && !profileFile.endsWith(".json"))) {
            throw HostServiceException("installation_invalid", "api and device profile files must be .json")
        }
        if (entrypoint == apiFile || (profileFile != null && (entrypoint == profileFile || apiFile == profileFile))) {
            throw HostServiceException("installation_invalid", "entrypoint, apiFile and deviceProfileFile must differ")
        }

        val array = json.optJSONArray("files")
            ?: throw HostServiceException("installation_invalid", "manifest files must be an array")
        if (array.length() !in 1..HostServicePolicy.MAX_SERVICE_FILES) {
            throw HostServiceException(
                "resource_exhausted",
                "manifest must declare 1..${HostServicePolicy.MAX_SERVICE_FILES} files",
            )
        }
        val files = ArrayList<ServiceManifestFile>(array.length())
        val paths = HashSet<String>()
        val urls = HashSet<String>()
        var total = 0L
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index)
                ?: throw HostServiceException("installation_invalid", "files[$index] must be an object")
            HostServiceManifestPolicy.rejectUnknown(item, FILE_KEYS, "files[$index]")
            val path = HostServiceManifestPolicy.requireSafePath(
                requireString(item, "path", 512),
                "files[$index].path",
            )
            val url = requireFileUrl(item.optString("url"), manifestOrigin, serviceId, releaseId, path, index)
            val sha256 = HostServiceManifestPolicy.requireSha256(item.optString("sha256"), "files[$index].sha256")
            val bytes = item.optInt("bytes", -1)
            if (bytes < 0 || bytes > HostServicePolicy.MAX_SERVICE_PACKAGE_BYTES) {
                throw HostServiceException("installation_invalid", "files[$index].bytes is out of range")
            }
            if (!paths.add(path)) throw HostServiceException("installation_invalid", "manifest repeats path $path")
            if (!urls.add(url)) throw HostServiceException("installation_invalid", "manifest repeats a file URL")
            total += bytes
            if (total > HostServicePolicy.MAX_SERVICE_PACKAGE_BYTES) {
                throw HostServiceException(
                    "resource_exhausted",
                    "service package exceeds ${HostServicePolicy.MAX_SERVICE_PACKAGE_BYTES} bytes",
                )
            }
            files += ServiceManifestFile(path, url, sha256, bytes)
        }
        val entry = files.firstOrNull { it.path == entrypoint }
            ?: throw HostServiceException("installation_invalid", "manifest files omit the entrypoint")
        if (entry.bytes <= 0) throw HostServiceException("installation_invalid", "entrypoint must not be empty")
        if (files.none { it.path == apiFile }) {
            throw HostServiceException("installation_invalid", "manifest files omit apiFile")
        }
        if (profileFile != null && files.none { it.path == profileFile }) {
            throw HostServiceException("installation_invalid", "manifest files omit deviceProfileFile")
        }

        val capabilities = parseCapabilities(json.optJSONObject("capabilities"))
        if (profileFile == null && (json.has("capabilities") || json.has("deviceProfileFile") ||
                files.any { it.path == "device-profile.json" })) {
            throw HostServiceException(
                "installation_invalid",
                "session manifests must omit device declarations and files",
            )
        }
        val policyObject = json.optJSONObject("policy")
            ?: throw HostServiceException("installation_invalid", "manifest policy must be an object")
        HostServiceManifestPolicy.rejectUnknown(policyObject, POLICY_KEYS, "policy")
        val policyRevision = policyObject.optLong("revision", -1L)
        if (policyRevision < 1L || policyRevision > HostServiceManifestPolicy.MAX_POLICY_REVISION) {
            throw HostServiceException("installation_invalid", "policy.revision must be a positive integer")
        }
        val validUntil = HostServiceManifestPolicy.requireIsoMillis(
            if (policyObject.isNull("validUntil")) null else policyObject.optString("validUntil"),
            "policy.validUntil",
        )
        val policy = HostServicePolicySnapshot.parse(
            policyObject.optString("state"),
            policyObject.optString("admission"),
            policyRevision,
            validUntil,
        )

        return ServiceManifest(
            origin = manifestOrigin,
            serviceId = serviceId,
            releaseId = releaseId,
            buildId = buildId,
            version = version.toString(),
            apiVersion = 1,
            runtimeAbi = abi,
            minHostServiceProtocol = minProtocol,
            minAndroidApi = minAndroidApi,
            entrypoint = entrypoint,
            apiFile = apiFile,
            deviceProfileFile = profileFile ?: "",
            files = files,
            capabilities = capabilities,
            policy = policy,
            manifestDigest = HostServicePolicy.sha256Hex(raw),
        )
    }

    private fun parseCapabilities(node: JSONObject?): ServiceBleCapabilities {
        // Non-BLE services may omit capabilities entirely.
        if (node == null) {
            return ServiceBleCapabilities(
                serviceUuids = emptyList(),
                readUuids = emptyList(),
                writeUuids = emptyList(),
                notifyUuids = emptyList(),
            )
        }
        HostServiceManifestPolicy.rejectUnknown(node, CAPABILITY_KEYS, "capabilities")
        val ble = node.optJSONObject("ble")
        if (ble == null) {
            return ServiceBleCapabilities(
                serviceUuids = emptyList(),
                readUuids = emptyList(),
                writeUuids = emptyList(),
                notifyUuids = emptyList(),
            )
        }
        HostServiceManifestPolicy.rejectUnknown(ble, BLE_KEYS, "capabilities.ble")
        return ServiceBleCapabilities(
            serviceUuids = uuidList(ble, "serviceUuids"),
            readUuids = uuidList(ble, "readUuids"),
            writeUuids = uuidList(ble, "writeUuids"),
            notifyUuids = uuidList(ble, "notifyUuids"),
        )
    }

    private fun uuidList(node: JSONObject, key: String): List<String> {
        val array = node.optJSONArray(key)
            ?: throw HostServiceException("installation_invalid", "capabilities.ble.$key must be an array")
        if (array.length() > HostServiceManifestPolicy.MAX_BLE_UUIDS) {
            throw HostServiceException("installation_invalid", "capabilities.ble.$key has too many entries")
        }
        val result = ArrayList<String>(array.length())
        val seen = HashSet<String>()
        for (index in 0 until array.length()) {
            val value = array.optString(index)
            if (!HostServiceManifestPolicy.BLE_UUID.matches(value)) {
                throw HostServiceException("installation_invalid", "capabilities.ble.$key[$index] is not a UUID")
            }
            if (seen.add(value.lowercase())) result += value.lowercase()
        }
        return result
    }

    private fun requireFileUrl(
        raw: String,
        origin: String,
        serviceId: String,
        releaseId: String,
        path: String,
        index: Int,
    ): String {
        if (raw.isEmpty()) throw HostServiceException("installation_invalid", "files[$index].url is empty")
        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            throw HostServiceException("installation_invalid", "files[$index].url is not a valid URL")
        }
        if (uri.scheme != "https" && uri.scheme != "http") {
            throw HostServiceException("installation_invalid", "files[$index].url must be HTTP(S)")
        }
        if (!uri.userInfo.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) {
            throw HostServiceException("installation_invalid", "files[$index].url must not carry credentials or query")
        }
        val originUri = try {
            URI(origin)
        } catch (_: Exception) {
            throw HostServiceException("installation_invalid", "manifest origin is invalid")
        }
        val uriHost = uri.host ?: throw HostServiceException("installation_invalid", "files[$index].url has no host")
        val originHost = originUri.host
            ?: throw HostServiceException("installation_invalid", "manifest origin has no host")
        val uriPort = if (uri.port == -1) defaultPort(uri.scheme) else uri.port
        val originPort = if (originUri.port == -1) defaultPort(originUri.scheme) else originUri.port
        if (uri.scheme != originUri.scheme || !uriHost.equals(originHost, ignoreCase = true) || uriPort != originPort) {
            throw HostServiceException("installation_invalid", "files[$index].url must share the manifest origin")
        }
        val prefix = "${HostServiceManifestPolicy.FILE_ENDPOINT}/$serviceId/$releaseId/files/"
        val rawPath = uri.rawPath ?: ""
        if (!rawPath.startsWith(prefix)) {
            throw HostServiceException("installation_invalid", "files[$index].url is outside the release")
        }
        val remainder = rawPath.substring(prefix.length)
        val segments = remainder.split('/')
        if (segments.any { !HostServiceManifestPolicy.SAFE_SEGMENT.matches(it) } ||
            segments.joinToString("/") != path
        ) {
            throw HostServiceException("installation_invalid", "files[$index].url does not match its declared path")
        }
        return uri.toString()
    }

    private fun defaultPort(scheme: String?): Int = if (scheme == "https") 443 else 80

    private fun requireUuid(json: JSONObject, key: String): String {
        val value = json.optString(key)
        if (!HostServiceManifestPolicy.UUID.matches(value)) {
            throw HostServiceException("installation_invalid", "manifest $key must be a lowercase UUID")
        }
        return value
    }

    private fun requireString(json: JSONObject, key: String, max: Int): String {
        val value = json.optString(key, "")
        if (value.isEmpty() || value.length > max) {
            throw HostServiceException("installation_invalid", "manifest $key is missing or too long")
        }
        return value
    }
}

// ---------------------------------------------------------------------------
// api.json (spec §5, §7.3).
// ---------------------------------------------------------------------------

internal data class ServiceMethodContract(
    val name: String,
    val access: String,
    val timeoutMs: Int,
)

internal data class ServiceApiContract(
    val methods: Map<String, ServiceMethodContract>,
    val events: Set<String>,
) {
    fun accessFor(method: String): String? = methods[method]?.access
}

internal object HostServiceApiContractParser {
    const val MAX_METHODS = 64
    const val MAX_SCHEMA_BYTES = 64 * 1024
    const val MAX_TIMEOUT_MS = 30_000
    private const val MAX_ENUM = 64
    private const val MAX_SCHEMA_KEYS = 4096

    private val METHOD_NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    private val EVENT_NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    private val ACCESS = setOf("read", "control", "stop")
    private val TYPES = setOf("object", "array", "string", "number", "integer", "boolean", "null")
    private val SCHEMA_KEYS = setOf(
        "type", "properties", "required", "additionalProperties", "enum", "items",
        "minimum", "maximum", "minLength", "maxLength", "minItems", "maxItems",
    )
    private val METHOD_KEYS = setOf("access", "input", "output", "timeoutMs")
    private val CONTRACT_KEYS = setOf("schemaVersion", "methods", "events")
    private val EVENT_KEYS = setOf("payload")

    fun parse(raw: ByteArray): ServiceApiContract {
        if (raw.isEmpty() || raw.size > MAX_SCHEMA_BYTES) {
            throw HostServiceException("installation_invalid", "api.json is empty or too large")
        }
        val json = try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (_: Exception) {
            throw HostServiceException("installation_invalid", "api.json is not valid JSON")
        }
        HostServiceManifestPolicy.rejectUnknown(json, CONTRACT_KEYS, "api.json")
        if (json.optInt("schemaVersion", -1) != 1) {
            throw HostServiceException("installation_invalid", "api.json schemaVersion must be 1")
        }
        val methodsJson = json.optJSONObject("methods")
            ?: throw HostServiceException("installation_invalid", "api.json methods must be an object")
        if (methodsJson.length() !in 1..MAX_METHODS) {
            throw HostServiceException("installation_invalid", "api.json must declare 1..$MAX_METHODS methods")
        }
        val methods = LinkedHashMap<String, ServiceMethodContract>(methodsJson.length())
        var schemaEntries = 0
        val methodNames = methodsJson.keys()
        while (methodNames.hasNext()) {
            val name = methodNames.next()
            if (!METHOD_NAME.matches(name)) {
                throw HostServiceException("installation_invalid", "api.json has an invalid method name")
            }
            val method = methodsJson.optJSONObject(name)
                ?: throw HostServiceException("installation_invalid", "api.json method $name must be an object")
            HostServiceManifestPolicy.rejectUnknown(method, METHOD_KEYS, "api.json methods.$name")
            val access = method.optString("access")
            if (access !in ACCESS) {
                throw HostServiceException("installation_invalid", "api.json method $name has an invalid access level")
            }
            val timeout = if (method.has("timeoutMs")) {
                method.optInt("timeoutMs", -1).also {
                    if (it !in 1..MAX_TIMEOUT_MS) {
                        throw HostServiceException("installation_invalid", "api.json method $name timeout is out of range")
                    }
                }
            } else {
                10_000
            }
            for (field in listOf("input", "output")) {
                if (!method.has(field) || method.isNull(field)) continue
                val schema = method.optJSONObject(field)
                    ?: throw HostServiceException("installation_invalid", "api.json method $name $field must be an object")
                schemaEntries += 1
                if (schemaEntries > MAX_SCHEMA_KEYS) {
                    throw HostServiceException("invalid_params", "api.json has too many schema nodes")
                }
                requireSchema(schema, 1, "methods.$name.$field")
            }
            methods[name] = ServiceMethodContract(name, access, timeout)
        }
        val eventsJson = json.optJSONObject("events")
            ?: throw HostServiceException("installation_invalid", "api.json events must be an object")
        if (eventsJson.length() > MAX_METHODS) {
            throw HostServiceException("installation_invalid", "api.json declares too many events")
        }
        val events = LinkedHashSet<String>()
        val eventNames = eventsJson.keys()
        while (eventNames.hasNext()) {
            val name = eventNames.next()
            if (!EVENT_NAME.matches(name)) {
                throw HostServiceException("installation_invalid", "api.json has an invalid event name")
            }
            val event = eventsJson.optJSONObject(name)
                ?: throw HostServiceException("installation_invalid", "api.json event $name must be an object")
            HostServiceManifestPolicy.rejectUnknown(event, EVENT_KEYS, "api.json events.$name")
            val payload = event.optJSONObject("payload")
            if (payload != null) requireSchema(payload, 1, "events.$name.payload")
            events += name
        }
        if (!methods.values.any { it.access == "stop" }) {
            throw HostServiceException("installation_invalid", "api.json must declare a stop method")
        }
        return ServiceApiContract(methods, events)
    }

    fun requireSchema(node: JSONObject, depth: Int, label: String) {
        if (depth > HostServiceManifestPolicy.MAX_SCHEMA_DEPTH) {
            throw HostServiceException("invalid_params", "$label exceeds the schema depth limit")
        }
        HostServiceManifestPolicy.rejectUnknown(node, SCHEMA_KEYS, label)
        val type = node.optString("type", "")
        if (type.isNotEmpty() && type !in TYPES) {
            throw HostServiceException("invalid_params", "$label has an unsupported type")
        }
        if (type == "object") {
            val properties = node.optJSONObject("properties")
            if (properties != null) {
                val names = properties.keys()
                while (names.hasNext()) {
                    val key = names.next()
                    val child = properties.optJSONObject(key)
                        ?: throw HostServiceException("invalid_params", "$label.properties.$key must be an object")
                    requireSchema(child, depth + 1, "$label.properties.$key")
                }
            }
            val required = node.optJSONArray("required")
            if (required != null && required.length() > 64) {
                throw HostServiceException("invalid_params", "$label has too many required fields")
            }
        } else if (type == "array") {
            node.optJSONObject("items")?.let { requireSchema(it, depth + 1, "$label.items") }
        }
        if (node.has("additionalProperties") && node.optBoolean("additionalProperties", true)) {
            throw HostServiceException("invalid_params", "$label must not allow additional properties")
        }
        val enum = node.optJSONArray("enum")
        if (enum != null && enum.length() > MAX_ENUM) {
            throw HostServiceException("invalid_params", "$label enum is too large")
        }
    }
}

// ---------------------------------------------------------------------------
// device-profile.json (spec §9.3).
// ---------------------------------------------------------------------------

internal data class ServiceProfileCommand(
    val cmd: Int,
    val name: String,
    val kind: String,
    val payloadLength: Int,
    val minValue: Int?,
    val maxValue: Int?,
)

internal data class ServiceStopFrame(
    val cmd: Int,
    val value: Int,
    val meaning: String,
)

internal data class ServiceStopPlan(
    val strategy: String,
    val frames: List<ServiceStopFrame>,
    val verifyCmd: Int,
    val expected: Map<String, Int>,
    val requiresValidHeartbeat: Boolean,
    val maxDurationMs: Int,
    val onFailure: String,
)

internal data class ServiceDeviceProfile(
    val profileId: String,
    val profileVersion: Int,
    val serviceUuid: String,
    val writeUuid: String,
    val notifyUuid: String,
    val readUuid: String?,
    val writeType: String,
    val header: Int,
    val channelControl: Int,
    val appSource: Int,
    val maxFrameBytes: Int,
    val allowlist: List<ServiceProfileCommand>,
    val stop: ServiceStopPlan,
    val expectedModel: String? = null,
) {
    fun accessFor(cmd: Int): String? = allowlist.firstOrNull { it.cmd == cmd }?.kind
}

/**
 * A service without a BLE device profile can be installed but never opened
 * against a device. Kept at top level so both the broker and JVM fixtures share
 * the exact refusal.
 */
internal fun requireBleDeviceProfile(profile: ServiceDeviceProfile) {
    if (profile.profileId.isEmpty()) {
        throw HostServiceException(
            "service_unavailable",
            "service does not declare a BLE device profile",
        )
    }
}

internal object HostServiceDeviceProfileParser {
    const val MAX_PROFILE_BYTES = 64 * 1024
    const val MAX_PROFILE_COMMANDS = 64
    const val MAX_STOP_FRAMES = 8
    const val MAX_STOP_MS = 5_000

    private val SUPPORTED_PROFILE_IDS = setOf("xor8-command-v1")

    /**
     * Profile used by a non-BLE service that ships no device-profile.json. Every
     * BLE write is rejected because the id is not a supported validator, and no
     * stop frame exists to be mistaken for a device action.
     */
    val NO_DEVICE_PROFILE = ServiceDeviceProfile(
        profileId = "",
        profileVersion = 1,
        serviceUuid = "",
        writeUuid = "",
        notifyUuid = "",
        readUuid = null,
        writeType = "without-response",
        header = 0,
        channelControl = 0,
        appSource = 0,
        maxFrameBytes = 1,
        allowlist = emptyList(),
        stop = ServiceStopPlan(
            strategy = "none",
            frames = emptyList(),
            verifyCmd = 0,
            expected = emptyMap(),
            requiresValidHeartbeat = false,
            maxDurationMs = 1,
            onFailure = "stop_unconfirmed",
        ),
    )
    private val WRITE_TYPES = setOf("without-response", "with-response")
    private val KINDS = setOf("read", "control", "stop")
    private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val PROFILE_ID = Regex("[A-Za-z][A-Za-z0-9-]{0,63}")
    private val ROOT_KEYS = setOf(
        "schemaVersion", "profileId", "profileVersion", "device", "gatt", "frame",
        "allowlist", "forbidden", "responses", "stop", "stateFreshness",
    )
    private val GATT_KEYS = setOf(
        "serviceUuid", "writeUuid", "notifyUuid", "readUuid", "writeType",
        "uuidNote", "deviceInformation",
    )
    private val FRAME_KEYS = setOf(
        "header", "channelControl", "lengthIncludesHeaderAndBcc", "bcc", "appSource",
        "maxFrameBytes", "note",
    )
    private val STOP_KEYS = setOf("strategy", "frames", "verify", "maxDurationMs", "onFailure", "note")
    private val STOP_FRAME_KEYS = setOf("cmd", "value", "meaning")
    private val VERIFY_KEYS = setOf("cmd", "expect", "requiresValidHeartbeat")
    private val ALLOW_KEYS = setOf(
        "cmd", "name", "kind", "payloadLength", "valueRange", "source", "allowed", "note",
        "payload",
    )

    /**
     * The host only ships one declarative frame validator (`xor8-command-v1`). A profile
     * naming another validator requires a host upgrade instead of being interpreted
     * loosely, which keeps the stop plan trustworthy without the worker.
     */
    fun parse(raw: ByteArray): ServiceDeviceProfile {
        if (raw.isEmpty() || raw.size > MAX_PROFILE_BYTES) {
            throw HostServiceException("installation_invalid", "device profile is empty or too large")
        }
        val json = try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (_: Exception) {
            throw HostServiceException("installation_invalid", "device profile is not valid JSON")
        }
        HostServiceManifestPolicy.rejectUnknown(json, ROOT_KEYS, "device profile")
        if (json.optInt("schemaVersion", -1) != 1) {
            throw HostServiceException("installation_invalid", "device profile schemaVersion must be 1")
        }
        val profileId = json.optString("profileId")
        if (!PROFILE_ID.matches(profileId)) {
            throw HostServiceException("installation_invalid", "device profile id is invalid")
        }
        if (profileId !in SUPPORTED_PROFILE_IDS) {
            throw HostServiceException("host_incompatible", "device profile \"$profileId\" is not supported")
        }
        val profileVersion = json.optInt("profileVersion", -1)
        if (profileVersion < 1) {
            throw HostServiceException("installation_invalid", "device profile version must be positive")
        }
        val gatt = json.optJSONObject("gatt")
            ?: throw HostServiceException("installation_invalid", "device profile gatt must be an object")
        HostServiceManifestPolicy.rejectUnknown(gatt, GATT_KEYS, "device profile gatt")
        val serviceUuid = requireUuid(gatt, "serviceUuid", "gatt.serviceUuid")
        val writeUuid = requireUuid(gatt, "writeUuid", "gatt.writeUuid")
        val notifyUuid = requireUuid(gatt, "notifyUuid", "gatt.notifyUuid")
        val readUuid = if (gatt.has("readUuid")) {
            requireUuid(gatt, "readUuid", "gatt.readUuid")
        } else {
            null
        }
        val info = gatt.optJSONObject("deviceInformation")
        val expectedModel = if (info != null && info.has("expectedModel")) {
            (info.opt("expectedModel") as? String)?.takeIf { it.isNotBlank() && it.length <= 128 }
                ?: throw HostServiceException("installation_invalid", "invalid device model")
        } else null
        val writeType = gatt.optString("writeType")
        if (writeType !in WRITE_TYPES) {
            throw HostServiceException("installation_invalid", "device profile writeType is unsupported")
        }

        val frame = json.optJSONObject("frame")
            ?: throw HostServiceException("installation_invalid", "device profile frame must be an object")
        HostServiceManifestPolicy.rejectUnknown(frame, FRAME_KEYS, "device profile frame")
        val header = frame.optInt("header", -1)
        val channelControl = frame.optInt("channelControl", -1)
        val appSource = frame.optInt("appSource", -1)
        val maxFrameBytes = frame.optInt("maxFrameBytes", -1)
        if (header !in 0..255 || channelControl !in 0..255 || appSource !in 0..255) {
            throw HostServiceException("installation_invalid", "device profile frame bytes are out of range")
        }
        if (maxFrameBytes !in 1..255) {
            throw HostServiceException("installation_invalid", "device profile maxFrameBytes is out of range")
        }
        if (frame.optString("bcc") != "xor8-over-all-preceding-bytes") {
            throw HostServiceException("installation_invalid", "device profile checksum rule is unsupported")
        }
        if (frame.optBoolean("lengthIncludesHeaderAndBcc", false).not()) {
            throw HostServiceException("installation_invalid", "device profile length rule is unsupported")
        }

        val allowJson = json.optJSONArray("allowlist")
            ?: throw HostServiceException("installation_invalid", "device profile allowlist must be an array")
        if (allowJson.length() > MAX_PROFILE_COMMANDS) {
            throw HostServiceException("installation_invalid", "device profile allowlist is too large")
        }
        val commands = ArrayList<ServiceProfileCommand>(allowJson.length())
        val seen = HashSet<Int>()
        for (index in 0 until allowJson.length()) {
            val item = allowJson.optJSONObject(index)
                ?: throw HostServiceException("installation_invalid", "device profile allowlist[$index] is invalid")
            HostServiceManifestPolicy.rejectUnknown(item, ALLOW_KEYS, "allowlist[$index]")
            val cmd = item.optInt("cmd", -1)
            if (cmd !in 0..255) {
                throw HostServiceException("installation_invalid", "device profile allowlist[$index].cmd is out of range")
            }
            if (!seen.add(cmd)) {
                throw HostServiceException("installation_invalid", "device profile repeats command $cmd")
            }
            val name = item.optString("name")
            if (!PROFILE_ID.matches(name)) {
                throw HostServiceException("installation_invalid", "device profile allowlist[$index].name is invalid")
            }
            val kind = item.optString("kind")
            if (kind !in KINDS) {
                throw HostServiceException("installation_invalid", "device profile allowlist[$index].kind is invalid")
            }
            val payloadLength = item.optInt("payloadLength", -1)
            if (payloadLength !in 0..255) {
                throw HostServiceException("installation_invalid", "device profile allowlist[$index].payloadLength is invalid")
            }
            val range = item.optJSONObject("valueRange")
            var min: Int? = null
            var max: Int? = null
            if (range != null) {
                min = range.optInt("min", -1)
                max = range.optInt("max", -1)
                if (min < 0 || max < min || max > 65_535) {
                    throw HostServiceException("installation_invalid", "device profile allowlist[$index] valueRange is invalid")
                }
            }
            commands += ServiceProfileCommand(cmd, name, kind, payloadLength, min, max)
        }

        val stopJson = json.optJSONObject("stop")
            ?: throw HostServiceException("installation_invalid", "device profile stop plan is required")
        HostServiceManifestPolicy.rejectUnknown(stopJson, STOP_KEYS, "device profile stop")
        val strategy = stopJson.optString("strategy")
        if (strategy.isEmpty() || strategy.length > 120) {
            throw HostServiceException("installation_invalid", "device profile stop strategy is invalid")
        }
        val framesJson = stopJson.optJSONArray("frames")
            ?: throw HostServiceException("installation_invalid", "device profile stop frames are required")
        if (framesJson.length() !in 1..MAX_STOP_FRAMES) {
            throw HostServiceException("installation_invalid", "device profile stop frame count is invalid")
        }
        val stopFrames = ArrayList<ServiceStopFrame>(framesJson.length())
        for (index in 0 until framesJson.length()) {
            val item = framesJson.optJSONObject(index)
                ?: throw HostServiceException("installation_invalid", "device profile stop frame $index is invalid")
            HostServiceManifestPolicy.rejectUnknown(item, STOP_FRAME_KEYS, "stop.frames[$index]")
            val cmd = item.optInt("cmd", -1)
            val value = item.optInt("value", -1)
            val meaning = item.optString("meaning")
            if (cmd !in 0..255 || value !in 0..255 || meaning.isEmpty() || meaning.length > 120) {
                throw HostServiceException("installation_invalid", "device profile stop frame $index is invalid")
            }
            val declared = commands.firstOrNull { it.cmd == cmd }
            // A stop plan may reuse a control command at its safe lower bound (zero)
            // or a command explicitly classified as stop. Anything else is not trustworthy.
            val trusted = declared != null && (
                declared.kind == "stop" ||
                    (declared.kind == "control" && value == 0 && declared.minValue == 0)
                )
            if (!trusted) {
                throw HostServiceException(
                    "installation_invalid",
                    "stop frame $index must use an allowlisted stop or zeroed control command",
                )
            }
            stopFrames += ServiceStopFrame(cmd, value, meaning)
        }
        val verify = stopJson.optJSONObject("verify")
            ?: throw HostServiceException("installation_invalid", "device profile stop verify rule is required")
        HostServiceManifestPolicy.rejectUnknown(verify, VERIFY_KEYS, "stop.verify")
        val verifyCmd = verify.optInt("cmd", -1)
        val responseCommands = HashSet<Int>()
        json.optJSONObject("responses")?.let { responses ->
            val names = responses.keys()
            while (names.hasNext()) {
                val response = responses.optJSONObject(names.next()) ?: continue
                val cmd = response.optInt("cmd", -1)
                if (cmd in 0..255) responseCommands += cmd
            }
        }
        if (commands.none { it.cmd == verifyCmd && it.kind == "read" } && verifyCmd !in responseCommands) {
            throw HostServiceException(
                "installation_invalid",
                "stop verify command must be an allowlisted read or declared response",
            )
        }
        val expect = verify.optJSONObject("expect")
            ?: throw HostServiceException("installation_invalid", "stop verify expectation is required")
        val maxDurationMs = stopJson.optInt("maxDurationMs", -1)
        if (maxDurationMs !in 1..MAX_STOP_MS) {
            throw HostServiceException("installation_invalid", "stop budget must be within 1..$MAX_STOP_MS ms")
        }
        val onFailure = stopJson.optString("onFailure")
        if (onFailure != "stop_unconfirmed") {
            throw HostServiceException("installation_invalid", "stop failure must surface stop_unconfirmed")
        }
        val fieldName = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")
        if (expect.length() !in 1..64) {
            throw HostServiceException("installation_invalid", "expected 1..64 stop fields")
        }
        val expected = expect.keys().asSequence().associateWith { key ->
            if (!fieldName.matches(key) || key == "stopped" || expect.opt(key) != 0) {
                throw HostServiceException("installation_invalid", "invalid stop field or nonzero target")
            }
            0
        }
        val requiresHeartbeat = if (verify.has("requiresValidHeartbeat")) {
            verify.opt("requiresValidHeartbeat") as? Boolean
                ?: throw HostServiceException("installation_invalid", "invalid heartbeat requirement")
        } else false
        return ServiceDeviceProfile(
            profileId = profileId,
            profileVersion = profileVersion,
            serviceUuid = serviceUuid,
            writeUuid = writeUuid,
            notifyUuid = notifyUuid,
            readUuid = readUuid,
            writeType = writeType,
            expectedModel = expectedModel,
            header = header,
            channelControl = channelControl,
            appSource = appSource,
            maxFrameBytes = maxFrameBytes,
            allowlist = commands,
            stop = ServiceStopPlan(
                strategy = strategy,
                frames = stopFrames,
                verifyCmd = verifyCmd,
                expected = expected,
                requiresValidHeartbeat = requiresHeartbeat,
                maxDurationMs = maxDurationMs,
                onFailure = onFailure,
            ),
        )
    }

    private fun requireUuid(json: JSONObject, key: String, label: String): String {
        val value = json.optString(key)
        if (!UUID.matches(value)) {
            throw HostServiceException("installation_invalid", "device profile $label must be a UUID")
        }
        return value.lowercase()
    }
}

// ---------------------------------------------------------------------------
// App v2 manifest dependency binding (spec §11, §13).
// ---------------------------------------------------------------------------

internal object HostServiceDependenciesJson {
    private val KEYS = setOf("serviceId", "versionRange", "apiVersion", "methods", "events", "digest")

    /**
     * Parses the `serviceDependencies` array from an app v2 manifest and refuses a list
     * whose canonical digest differs from the one the build declared. App JS has no path
     * into this function: the host only calls it with bytes from the verified manifest.
     */
    fun parse(array: JSONArray, declaredDigest: String?): List<ServiceDependency> {
        if (array.length() > HostServiceDependencies.MAX_DEPENDENCIES) {
            throw HostServiceException("invalid_params", "manifest declares too many service dependencies")
        }
        val dependencies = ArrayList<ServiceDependency>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index)
                ?: throw HostServiceException("invalid_params", "serviceDependencies[$index] must be an object")
            HostServiceManifestPolicy.rejectUnknown(item, KEYS, "serviceDependencies[$index]")
            val serviceId = item.optString("serviceId")
            if (!HostServiceManifestPolicy.UUID.matches(serviceId)) {
                throw HostServiceException("invalid_params", "serviceDependencies[$index].serviceId must be a UUID")
            }
            val methods = stringList(item, "methods", index)
            val events = stringList(item, "events", index)
            dependencies += ServiceDependency(
                serviceId = serviceId,
                versionRange = item.optString("versionRange"),
                apiVersion = item.optInt("apiVersion", -1),
                methods = methods,
                events = events,
                digest = item.optString("digest"),
            )
        }
        HostServiceDependencies.validateAll(dependencies)
        if (!declaredDigest.isNullOrEmpty()) {
            val expected = HostServiceManifestPolicy.requireSha256(declaredDigest, "serviceDependenciesDigest")
            val actual = HostServiceDependencies.digest(dependencies)
            if (actual != expected) {
                throw HostServiceException(
                    "installation_invalid",
                    "service dependency digest does not match the build declaration",
                )
            }
        }
        return dependencies
    }

    /** Serializes a verified dependency list for the Bundle handed to the miniapp process. */
    fun encode(dependencies: List<ServiceDependency>): String {
        val array = JSONArray()
        for (dependency in dependencies) {
            array.put(
                JSONObject()
                    .put("serviceId", dependency.serviceId)
                    .put("versionRange", dependency.versionRange)
                    .put("apiVersion", dependency.apiVersion)
                    .put("methods", JSONArray(dependency.methods))
                    .put("events", JSONArray(dependency.events))
                    .put("digest", dependency.digest),
            )
        }
        return array.toString()
    }

    private fun stringList(item: JSONObject, key: String, index: Int): List<String> {
        val array = item.optJSONArray(key)
            ?: throw HostServiceException("invalid_params", "serviceDependencies[$index].$key must be an array")
        if (array.length() > HostServiceDependencies.MAX_NAMES) {
            throw HostServiceException("invalid_params", "serviceDependencies[$index].$key is too large")
        }
        return List(array.length()) { position ->
            val value = array.optString(position)
            if (value.length > HostServiceDependencies.MAX_NAME_LENGTH) {
                throw HostServiceException("invalid_params", "serviceDependencies[$index].$key has an invalid name")
            }
            value
        }
    }
}

// ---------------------------------------------------------------------------
// App manifest schema versions and build-declared service dependencies (spec §11, §13).
// ---------------------------------------------------------------------------

internal data class AppManifestDependencies(
    val schemaVersion: Int,
    val dependencies: List<ServiceDependency>,
    val dependenciesDigest: String,
    val minHostServiceProtocol: Int,
)

internal object HostAppManifestSchema {
    const val VERSION_1 = 1
    const val VERSION_2 = 2

    /**
     * Decides dependency behaviour from the manifest's `schemaVersion`, not from the URL.
     * v1 stays dependency-free and rejects dependency fields; v2 requires the list and the
     * host-service protocol. Any other version fails closed with `schema_unsupported`.
     */
    fun parse(
        schemaVersion: Int,
        dependencies: JSONArray?,
        dependenciesDigest: String?,
        minHostServiceProtocol: Int?,
        hostProtocol: Int = HostServiceManifestPolicy.HOST_SERVICE_PROTOCOL,
    ): AppManifestDependencies {
        return when (schemaVersion) {
            VERSION_1 -> {
                if (dependencies != null ||
                    !dependenciesDigest.isNullOrEmpty() ||
                    minHostServiceProtocol != null
                ) {
                    throw HostServiceException(
                        "invalid_params",
                        "v1 app manifest must not declare service dependencies",
                    )
                }
                AppManifestDependencies(
                    VERSION_1,
                    emptyList(),
                    HostServiceDependencies.EMPTY_DIGEST,
                    hostProtocol,
                )
            }

            VERSION_2 -> {
                val array = dependencies
                    ?: throw HostServiceException(
                        "invalid_params",
                        "v2 app manifest is missing serviceDependencies",
                    )
                val declaredProtocol = minHostServiceProtocol
                    ?: throw HostServiceException(
                        "invalid_params",
                        "v2 app manifest is missing minHostServiceProtocol",
                    )
                if (declaredProtocol < 1 || declaredProtocol > hostProtocol) {
                    throw HostServiceException(
                        "host_incompatible",
                        "app needs host protocol $declaredProtocol but this host speaks $hostProtocol",
                    )
                }
                val list = HostServiceDependenciesJson.parse(array, dependenciesDigest)
                AppManifestDependencies(
                    VERSION_2,
                    list,
                    HostServiceDependencies.digest(list),
                    declaredProtocol,
                )
            }

            else -> throw HostServiceException(
                "schema_unsupported",
                "unsupported app manifest schemaVersion $schemaVersion",
            )
        }
    }
}

internal object HostAppServiceDependencies {
    /**
     * A service handle may only be opened for a dependency declared by the verified app
     * build. Missing declarations surface as `service_not_declared`; a declared but
     * uninstalled service is handled by `HostServiceInstaller.verifyInstalled` as
     * `service_not_installed`.
     */
    fun requireDeclared(dependencies: List<ServiceDependency>, serviceId: String): ServiceDependency =
        dependencies.firstOrNull { it.serviceId == serviceId }
            ?: throw HostServiceException(
                "service_not_declared",
                "this app build does not declare service $serviceId",
            )
}
