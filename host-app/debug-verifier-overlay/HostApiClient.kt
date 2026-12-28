package __PACKAGE__

import okhttp3.HttpUrl
import okio.ByteString.Companion.toByteString
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** How the host presents a listing. Missing or unknown wire values are apps. */
internal enum class HostAppKind(val wire: String) {
    APP("app"), GAME("game");

    val label get() = tr(if (this == GAME) R.string.host_mini_game else R.string.host_mini_app)
}

internal fun hostAppKind(value: String?): HostAppKind =
    if (value?.trim()?.lowercase(java.util.Locale.ROOT) == HostAppKind.GAME.wire) {
        HostAppKind.GAME
    } else {
        HostAppKind.APP
    }

internal data class HostMarketApp(
    val id: String,
    val name: String,
    val description: String,
    /** Built-in artwork preset key ("orbit", "grove", "folio"); null keeps the automatic look. */
    val artwork: String?,
    val releaseId: String,
    val buildId: String,
    /** "game" only for signed minigame listings; a missing kind keeps older releases as apps. */
    val kind: HostAppKind,
    /** Null when the server returned a URL outside the configured WorkBench origin. */
    val manifestUrl: HttpUrl?,
    val ownerOnly: Boolean = false,
) {
    // Keep the existing constructor used by the native home screen.
    var iconUrl: String? = null
        internal set
}

/** One page of the global published catalog. `nextCursor == null` is the last page. */
internal data class MarketSection(val title: String, val style: String, val apps: List<HostMarketApp>)

internal data class HostMarketPage(
    val apps: List<HostMarketApp>,
    val nextCursor: String?,
    val sections: List<MarketSection>? = null,
)

/** One visible MiniService catalog row. The host never infers call rights from this list. */
internal data class HostServiceCatalogEntry(
    val serviceId: String,
    val name: String,
    val description: String,
    val visibility: String,
    val policyRevision: Long,
    /** Owner email supplied by the catalog; empty only for legacy servers. */
    val publisher: String? = null,
)

internal data class HostServiceCatalogPage(
    val services: List<HostServiceCatalogEntry>,
    val nextCursor: String?,
)

internal data class HostDevice(
    val id: String,
    val name: String,
    val transport: String,
)

/**
 * One installable service release returned by `POST /api/host/services/resolve`. The URL is
 * constrained to the configured origin and to the exact release so a compromised server
 * response cannot redirect the installer elsewhere.
 */
internal data class HostServiceResolve(
    val serviceId: String,
    val releaseId: String,
    val buildId: String,
    val version: String,
    val apiVersion: Int,
    val manifestUrl: HttpUrl,
    /** Server-advertised visibility when present; null means the caller cannot prove it. */
    val admission: HostPolicyAdmission? = null,
) {
    /**
     * Builds the install expectation for this resolve. A successful authenticated resolve is
     * the admission proof, so restricted services can be installed without trusting JS.
     */
    fun expectation(versionRange: String): ServiceInstallExpectation = ServiceInstallExpectation(
        serviceId = serviceId,
        versionRange = versionRange,
        apiVersion = apiVersion,
        buildId = buildId,
        releaseId = releaseId,
        admission = admission,
        admissionVerified = true,
    )
}

/**
 * One host-side character card. Server-provided and locally created cards
 * arrive through the same endpoint; the persona never leaves the host while chatting.
 */
internal data class HostCharacter(
    val id: String,
    val name: String,
    val description: String,
    val persona: String,
    val greeting: String,
    /** One of [HOST_VOICE_PRESETS]; unknown wire values fall back to "natural". */
    val voice: String,
    val published: Boolean,
    val tags: List<String> = emptyList(),
    val avatar: MarketAvatar? = null,
    val portraitHash: String? = null,
    val voiceHash: String? = null,
    val scenario: String = "",
    val scenarioEdit: String = "",
)

internal val HOST_VOICE_PRESETS = setOf("natural", "warm", "bright")

internal data class AgentRole(val id: String, val name: String, val version: String, val persona: String = "")
internal data class AgentCatalog(val roles: List<AgentRole>, val models: List<String>)

internal data class HostChatMessagePayload(val role: String, val content: String)

internal class HostApiException(val status: Int) : Exception("host api $status")

internal class HostApiProtocolException(message: String) : Exception(message)

/**
 * Terminal error announced inside a reply stream. The message is the server's already-safe,
 * user-facing text; tokens and transcript content never travel through it.
 */
internal class HostApiStreamException(message: String) : Exception(message)

/**
 * Cancellation handle for one in-flight chat turn. Cancelling aborts the HTTP call so the
 * server stops generating; a turn cancelled before the call exists aborts on attach.
 */
internal class HostChatCall {
    private val lock = Any()
    private var cancelled = false
    private var call: okhttp3.Call? = null

    val isCancelled: Boolean get() = synchronized(lock) { cancelled }

    fun cancel() {
        val current = synchronized(lock) {
            cancelled = true
            call.also { call = null }
        }
        current?.cancel()
    }

    internal fun attach(next: okhttp3.Call) {
        val cancelNow = synchronized(lock) {
            if (cancelled) {
                true
            } else {
                call = next
                false
            }
        }
        if (cancelNow) next.cancel()
    }

    internal fun detach(finished: okhttp3.Call) {
        synchronized(lock) { if (call === finished) call = null }
    }
}

// Old action and tool endpoints have no override field, even when chat
// supports personal edits. Preserve their original shape and version checks.
internal fun agentProtocolPayload(body: JSONObject, supported: Boolean): JSONObject {
    if (supported) return body
    if (body.has("agentContext")) throw HostAgentTurnException("unsupported", "当前服务器不支持应用上下文")
    if (!body.has("systemPrompt")) return body
    return JSONObject().apply {
        for (key in body.keys()) if (key != "systemPrompt") put(key, body.get(key))
    }
}

/**
 * Client for the host endpoints on the configured WorkBench origin. Account routes carry a
 * bearer token; the public market and role catalog deliberately send no credentials. It
 * never sends cookies, the Supabase key or a device MAC. Release downloads remain the job
 * of [DebugBundleVerifier]; this class only returns metadata.
 */
internal class HostApiClient(
    private val origin: HttpUrl,
    private val transport: OkHttpClient,
    private val newRequestCall: (Request) -> okhttp3.Call = transport::hostCall,
) {
    constructor(origin: HttpUrl) : this(origin, http)
    @Volatile private var supportsSystemPrompt: Boolean? = null
    @Volatile private var supportsAgentContext: Boolean? = null

    private fun rememberCapabilities(catalog: JSONObject) {
        supportsSystemPrompt = catalog.optBoolean("supportsSystemPrompt", false)
        supportsAgentContext = catalog.optBoolean("agentContextV1", false)
    }

    // The server advertises protocol support on every page. Never use these cards for selection.
    private fun loadCapabilities(token: String) {
        val url = endpoint("api/host/characters").newBuilder().addQueryParameter("limit", "1").build()
        rememberCapabilities(requestJson(Request.Builder().url(url).authorization(token).build()))
    }

    // Never rely on an older server silently ignoring unknown request fields.
    fun requireAgentContext(token: String) {
        if (supportsAgentContext == null) loadCapabilities(token)
        if (supportsAgentContext != true) throw HostAgentTurnException("unsupported", "当前服务器不支持应用上下文")
    }

    private fun actionOrToolBody(token: String, body: JSONObject): JSONObject {
        if (!body.has("agentContext") && !body.has("systemPrompt")) return body
        if (supportsAgentContext == null) loadCapabilities(token)
        return agentProtocolPayload(body, supportsAgentContext == true)
    }

    /**
     * One page of every public publication. Pagination is cursor based; the server filters
     * by [kind] before applying the cursor, so an unfiltered cursor must not be reused after
     * the filter changes. Callers own de-duplication and stale-page rejection. The market is
     * public, so this request never carries an Authorization header.
     */
    fun market(
        limit: Int = MARKET_PAGE_SIZE,
        cursor: String? = null,
        kind: HostAppKind? = null,
    ): HostMarketPage {
        if (limit !in 1..MARKET_PAGE_LIMIT) throw HostApiProtocolException("invalid market limit")
        if (cursor != null && (cursor.isEmpty() || cursor.length > MAX_CURSOR_LENGTH)) {
            throw HostApiProtocolException("invalid market cursor")
        }
        val builder = endpoint("api/host/market").newBuilder()
            .addQueryParameter("limit", limit.toString())
        if (cursor == null && kind == null) builder.addQueryParameter("sections", "1")
        if (cursor != null) builder.addQueryParameter("cursor", cursor)
        kind?.let { builder.addQueryParameter("kind", it.wire) }
        val json = requestJson(
            Request.Builder()
                .url(builder.build())
                .header(MINI_GAME_HEADER, "1")
                .header("Accept", "application/json")
                .get()
                .build(),
        )
        return marketPage(json, ownerOnly = false)
    }

    // Only this separate same-origin endpoint receives the current account's credentials.
    fun privateMarket(token: String, after: String?): HostMarketPage {
        require(token.isNotBlank())
        val url = endpoint("api/host/market/private").newBuilder()
            .addQueryParameter("limit", MARKET_PAGE_LIMIT.toString())
        after?.let {
            if (!UUID_PATTERN.matches(it)) throw HostApiProtocolException("invalid private market cursor")
            url.addQueryParameter("after", it)
        }
        val json = requestJson(Request.Builder().url(url.build()).authorization(token)
            .header(MINI_GAME_HEADER, "1").get().build())
        return marketPage(json, ownerOnly = true)
    }

    private fun marketPage(json: JSONObject, ownerOnly: Boolean): HostMarketPage {
        val apps = json.optJSONArray("apps") ?: throw HostApiProtocolException("missing apps")
        val sections = if (ownerOnly) null else json.optJSONArray("sections")?.let { array ->
            (0 until minOf(array.length(), 8)).mapNotNull { index ->
                val section = array.optJSONObject(index) ?: return@mapNotNull null
                val style = section.optString("style")
                val title = section.optString("title").trim().take(32)
                if (style !in setOf("banner", "ranking", "icons") || title.isEmpty()) return@mapNotNull null
                val items = section.optJSONArray("apps") ?: return@mapNotNull null
                val entries = runCatching { parseMarketApps(items).distinctBy { it.id }.take(12) }.getOrNull()
                if (entries.isNullOrEmpty()) null else MarketSection(title, style, entries)
            }
        }
        val nextCursor = if (!json.has("nextCursor") || json.isNull("nextCursor")) {
            null
        } else {
            val raw = json.optString("nextCursor")
            if (raw.isBlank() || raw.length > MAX_CURSOR_LENGTH) {
                throw HostApiProtocolException("invalid next cursor")
            }
            raw
        }
        return HostMarketPage(parseMarketApps(apps, ownerOnly), nextCursor, sections)
    }

    private fun parseMarketApps(apps: JSONArray, ownerOnly: Boolean = false): List<HostMarketApp> {
        val result = ArrayList<HostMarketApp>(apps.length())
        for (index in 0 until apps.length()) {
            val item = apps.optJSONObject(index)
                ?: throw HostApiProtocolException("invalid app entry")
            val id = item.optString("id")
            if (!UUID_PATTERN.matches(id)) throw HostApiProtocolException("invalid app id")
            val name = item.optString("name").trim()
            if (name.isEmpty()) throw HostApiProtocolException("invalid app name")
            result += HostMarketApp(
                id = id,
                name = name,
                description = item.optString("description").trim(),
                artwork = parseArtwork(item),
                releaseId = item.optString("releaseId"),
                buildId = item.optString("buildId"),
                kind = hostAppKind(item.optString("kind")),
                manifestUrl = manifestFor(id, item.optString("manifestUrl")),
                ownerOnly = ownerOnly,
            ).also { app ->
                val icon = item.optString("iconUrl").toHttpUrlOrNull()
                if (icon != null && icon.scheme == origin.scheme && icon.host == origin.host &&
                    icon.port == origin.port && icon.username.isEmpty() && icon.password.isEmpty() &&
                    icon.query == null && icon.fragment == null &&
                    Regex("/market-icons/$id/[0-9]+[.]jpg").matches(icon.encodedPath)) {
                    app.iconUrl = icon.toString()
                }
            }
        }
        return result
    }

    /**
     * Only the three built-in presets are accepted. Missing, null and unknown values all
     * fall back to the automatic treatment so older servers and newer app versions agree.
     */
    private fun parseArtwork(item: JSONObject): String? {
        val key = item.optString("artwork").trim().lowercase(java.util.Locale.ROOT)
        val cover = item.optString("coverUrl").toHttpUrlOrNull()
        if (cover != null && cover.scheme == origin.scheme && cover.host == origin.host && cover.port == origin.port &&
            Regex("/market-covers/[0-9a-f-]{36}/[0-9]+\\.jpg").matches(cover.encodedPath) &&
            cover.query == null && cover.username.isEmpty() && cover.password.isEmpty()) {
            // Keep the existing model/constructor ABI used by preserved host home screens.
            return "$key|$cover"
        }
        return when (key) {
            "orbit", "grove", "folio" -> key
            else -> null
        }
    }

    /**
     * One page of services visible to the signed-in host account. The server keeps owner-only
     * rows out of resolve; a later resolve 404 is treated as "not accessible" rather than
     * as an install failure.
     */
    fun serviceCatalog(
        accessToken: String,
        limit: Int = SERVICE_PAGE_SIZE,
        cursor: String? = null,
    ): HostServiceCatalogPage {
        if (limit !in 1..SERVICE_PAGE_LIMIT) throw HostApiProtocolException("invalid service limit")
        if (cursor != null && (cursor.isEmpty() || cursor.length > MAX_CURSOR_LENGTH)) {
            throw HostApiProtocolException("invalid service cursor")
        }
        val builder = endpoint("api/host/services").newBuilder()
            .addQueryParameter("limit", limit.toString())
        if (cursor != null) builder.addQueryParameter("cursor", cursor)
        val json = requestJson(
            Request.Builder()
                .url(builder.build())
                .authorization(accessToken)
                .get()
                .build(),
        )
        val array = json.optJSONArray("services") ?: throw HostApiProtocolException("missing services")
        val services = ArrayList<HostServiceCatalogEntry>(array.length())
        val seen = HashSet<String>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index)
                ?: throw HostApiProtocolException("invalid service entry")
            val serviceId = item.optString("serviceId")
            if (!UUID_PATTERN.matches(serviceId) || !seen.add(serviceId)) {
                throw HostApiProtocolException("invalid service id")
            }
            val name = item.optString("name").trim()
            if (name.isEmpty() || name.length > 120) throw HostApiProtocolException("invalid service name")
            val visibility = item.optString("visibility")
            if (visibility != "public" && visibility != "allowlist" && visibility != "owner-only") {
                throw HostApiProtocolException("invalid service visibility")
            }
            services += HostServiceCatalogEntry(
                serviceId = serviceId,
                name = name,
                description = item.optString("description").trim().take(500),
                visibility = visibility,
                policyRevision = item.optLong("policyRevision", 0L).coerceAtLeast(0L),
                publisher = item.optString("publisher").trim().take(320).takeIf { it.isNotEmpty() },
            )
        }
        val nextCursor = if (!json.has("nextCursor") || json.isNull("nextCursor")) {
            null
        } else {
            val raw = json.optString("nextCursor")
            if (raw.isBlank() || raw.length > MAX_CURSOR_LENGTH) {
                throw HostApiProtocolException("invalid next service cursor")
            }
            raw
        }
        return HostServiceCatalogPage(services, nextCursor)
    }

    /**
     * Reads the build-bound service dependency list from an app's v2 manifest. This is the
     * only app-side source used to answer "which installed app can control this service";
     * the service never names an appId. The v2 path is read-only and never installs.
     */
    fun appServiceDependencies(accessToken: String, appId: String): List<ServiceDependency> {
        if (!UUID_PATTERN.matches(appId)) throw HostApiProtocolException("invalid app id")
        val request = Request.Builder()
            .url(endpoint("distribution/v2/apps/$appId/manifest"))
            .header(MINI_GAME_HEADER, "1")
            .authorization(accessToken)
            .get()
            .build()
        val bytes = requestBytes(request, MAX_APP_MANIFEST_BYTES)
        if (bytes.isEmpty()) throw HostApiProtocolException("empty app manifest")
        val json = try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            throw HostApiProtocolException("invalid app manifest")
        }
        if (json.optString("appId") != appId) throw HostApiProtocolException("app manifest id mismatch")
        if (json.optInt("schemaVersion", -1) != 2) {
            throw HostApiProtocolException("app manifest is not v2")
        }
        if (json.has("miniGame") || json.opt("artifactType") == "minigame") {
            parseMiniGame(json)
            return emptyList()
        }
        val array = json.optJSONArray("serviceDependencies") ?: return emptyList()
        val declared = if (json.isNull("serviceDependenciesDigest")) {
            null
        } else {
            json.optString("serviceDependenciesDigest").takeIf { it.isNotEmpty() }
        }
        return HostServiceDependenciesJson.parse(array, declared)
    }

    /**
     * Resolves the highest release the signed-in account may install. Resolving grants no
     * call rights; authorization stays with the server-side `authorizeService` result.
     */
    fun resolveService(
        accessToken: String,
        serviceId: String,
        versionRange: String,
        apiVersion: Int,
        hostAbi: String = HostServiceManifestPolicy.RUNTIME_ABI,
    ): HostServiceResolve {
        if (!UUID_PATTERN.matches(serviceId)) throw HostApiProtocolException("invalid service id")
        HostServiceVersions.parseRange(versionRange)
        if (apiVersion < 1) throw HostApiProtocolException("invalid api version")
        val body = JSONObject()
            .put("serviceId", serviceId)
            .put("versionRange", versionRange)
            .put("apiVersion", apiVersion)
            .put("hostAbi", hostAbi)
            .toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val json = requestJson(
            Request.Builder()
                .url(endpoint("api/host/services/resolve"))
                .authorization(accessToken)
                .post(body)
                .build(),
        )
        val resolvedServiceId = json.optString("serviceId")
        val releaseId = json.optString("releaseId")
        val buildId = json.optString("buildId")
        if (resolvedServiceId != serviceId ||
            !UUID_PATTERN.matches(releaseId) ||
            !UUID_PATTERN.matches(buildId)
        ) {
            throw HostApiProtocolException("invalid service resolve result")
        }
        val version = json.optString("version")
        try {
            HostServiceVersions.parse(version)
        } catch (_: HostServiceException) {
            throw HostApiProtocolException("invalid service version")
        }
        if (!HostServiceVersions.satisfies(version, versionRange)) {
            throw HostServiceException("version_mismatch", "resolved version is outside the requested range")
        }
        if (json.optInt("apiVersion", -1) != apiVersion) {
            throw HostServiceException("version_mismatch", "resolved service apiVersion does not match")
        }
        val admission = when (json.optString("admission")) {
            "" -> null
            "public" -> HostPolicyAdmission.PUBLIC
            "allowlist" -> HostPolicyAdmission.ALLOWLIST
            "owner-only" -> HostPolicyAdmission.OWNER_ONLY
            else -> throw HostApiProtocolException("invalid service admission")
        }
        val manifest = sameOriginUrl(json.optString("manifestUrl"))
            ?: throw HostApiProtocolException("invalid service manifest url")
        val segments = manifest.pathSegments
        if (manifest.query != null ||
            segments.size != 6 ||
            segments[0] != "distribution" ||
            segments[1] != "v1" ||
            segments[2] != "services" ||
            segments[3] != serviceId ||
            segments[4] != releaseId ||
            segments[5] != "manifest"
        ) {
            throw HostApiProtocolException("invalid service manifest path")
        }
        return HostServiceResolve(serviceId, releaseId, buildId, version, apiVersion, manifest, admission)
    }

    /** Downloads one authenticated service manifest (bounded to 64 KiB). */
    fun serviceManifest(accessToken: String, manifestUrl: HttpUrl, sessionServiceV1: Boolean = false): ByteArray {
        if (serviceReleaseFor(manifestUrl.encodedPath) == null) {
            throw HostApiProtocolException("invalid service manifest url")
        }
        val sameOrigin = sameOriginUrl(manifestUrl.toString())
            ?: throw HostApiProtocolException("service manifest is not same-origin")
        if (sameOrigin != manifestUrl) {
            throw HostApiProtocolException("service manifest is not same-origin")
        }
        val builder = Request.Builder()
            .url(if (sessionServiceV1) manifestUrl.newBuilder().setQueryParameter("sessionServiceV1", "1").build() else manifestUrl)
            .header("Accept", "application/json")
        if (accessToken.isNotEmpty()) builder.header("Authorization", "Bearer $accessToken")
        val bytes = requestBytes(builder.get().build(), MAX_SERVICE_MANIFEST_BYTES)
        if (bytes.isEmpty()) throw HostApiProtocolException("empty service manifest")
        return bytes
    }

    fun characterToolTurn(token: String, body: JSONObject, call: HostChatCall, remainingMs: Long): JSONObject {
        require(remainingMs > 0)
        val bytes = actionOrToolBody(token, body).toString().toByteArray()
        val once = object : okhttp3.RequestBody() {
            override fun contentType() = JSON_MEDIA_TYPE
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) { sink.write(bytes) }
        }
        val request = Request.Builder().url(endpoint("api/host/characters/tool-turn"))
            .authorization(token).post(once).build()
        val network = transport.newBuilder().retryOnConnectionFailure(false).followRedirects(false)
            .callTimeout(remainingMs, TimeUnit.MILLISECONDS).build().hostCall(request)
        call.attach(network)
        try {
            network.execute().use { response ->
                if (!response.isSuccessful) throw HostApiException(response.code)
                val text = response.peekBody(65537).bytes()
                require(text.size <= 65536)
                return JSONObject(String(text, Charsets.UTF_8))
            }
        } finally {
            call.detach(network)
        }
    }

    fun authorizeServiceTools(accessToken: String, app: VerifiedAppContext,
                              service: VerifiedServiceInstallation): ServiceToolPolicy {
        val body = JSONObject().put("appReleaseId", app.releaseId)
            .put("serviceId", service.serviceId).put("releaseId", service.releaseId)
        val result = requestJson(Request.Builder().url(endpoint("api/host/service-sessions/agent-tools"))
            .authorization(accessToken).post(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build())
        return parseServiceTools(result, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime())
    }

    fun authorizeSessionService(
        accessToken: String, app: VerifiedAppContext, service: VerifiedServiceInstallation,
        onInactivePolicy: (HostServicePolicySnapshot) -> Unit,
    ): HostServiceSessionGrant {
        val url = endpoint("distribution/v1/services/${service.serviceId}/${service.releaseId}/manifest")
        val originUrl = url.newBuilder().encodedPath("/").build().toString().removeSuffix("/")
        val manifest = HostServiceManifestParser.parse(
            serviceManifest(accessToken, url, sessionServiceV1 = true), originUrl, androidApi = android.os.Build.VERSION.SDK_INT,
        )
        HostSessionBinding.verifyManifest(service, manifest)
        if (manifest.policy.state != HostServicePolicyState.ACTIVE ||
            (manifest.policy.validUntilEpochMs ?: Long.MAX_VALUE) <= System.currentTimeMillis()
        ) {
            onInactivePolicy(manifest.policy)
            throw HostServiceException("policy_expired", "session service is inactive")
        }
        val body = JSONObject()
            .put("appReleaseId", app.releaseId)
            .put("serviceId", service.serviceId)
            .put("releaseId", service.releaseId)
        val result = requestJson(
            Request.Builder()
                .url(endpoint("api/host/service-sessions/authorize-session"))
                .authorization(accessToken)
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build(),
        )
        return HostSessionBinding.grant(
            app, service, result, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime(),
            manifest.policy.revision, manifest.policy.validUntilEpochMs,
        ).copy(canonicalPolicy = manifest.policy)
    }

    fun authorizeServiceSession(
        accessToken: String,
        app: VerifiedAppContext,
        service: VerifiedServiceInstallation,
        deviceId: String,
    ): HostServiceSessionGrant {
        val body = JSONObject()
            .put("appReleaseId", app.releaseId)
            .put("serviceId", service.serviceId)
            .put("releaseId", service.releaseId)
            .put("deviceId", deviceId)
        val result = try {
            requestJson(
                Request.Builder()
                    .url(endpoint("api/host/service-sessions/authorize"))
                    .authorization(accessToken)
                    .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build(),
            )
        } catch (error: HostApiException) {
            if (error.status in 400..499 && error.status != 429) {
                throw HostServiceException(HostServiceErrors.PERMISSION_DENIED, tr(R.string.host_service_permission_missing))
            }
            throw java.io.IOException("service authorization unavailable", error)
        }
        if (result.optString("appId") != app.appId ||
            result.optString("serviceId") != service.serviceId ||
            result.optString("releaseId") != service.releaseId ||
            result.optString("buildId") != service.buildId ||
            result.optString("version") != service.version ||
            result.optString("deviceId") != deviceId ||
            result.optInt("apiVersion", -1) != service.apiVersion
        ) throw HostApiProtocolException("invalid service authorization scope")
        val expires = runCatching { java.time.Instant.parse(result.getString("expiresAt")).toEpochMilli() }
            .getOrElse { throw HostApiProtocolException("invalid service authorization expiry") }
        val remaining = (expires - System.currentTimeMillis()).coerceAtMost(60_000L)
        if (remaining <= 0L) {
            throw HostServiceException(HostServiceErrors.POLICY_EXPIRED, tr(R.string.host_service_permission_expired))
        }
        val dependency = app.dependencyFor(service.serviceId)
            ?: throw HostServiceException(HostServiceErrors.SERVICE_NOT_DECLARED, "service dependency missing")
        fun allowed(field: String, declared: List<String>): Set<String> {
            val array = result.optJSONArray(field) ?: throw HostApiProtocolException("missing authorized $field")
            return (0 until array.length()).map { index ->
                val name = array.opt(index) as? String
                if (name == null || name !in declared) throw HostApiProtocolException("invalid authorized $field")
                name
            }.toSet()
        }
        return HostServiceSessionGrant(
            allowed("methods", dependency.methods),
            allowed("events", dependency.events),
            android.os.SystemClock.elapsedRealtime() + remaining,
        )
    }

    fun characterPage(accessToken: String?, cursor: String?): Pair<List<HostCharacter>, String?> {
        val path = if (accessToken == null) "api/host/characters/catalog" else "api/host/characters"
        val url = endpoint(path).newBuilder()
        if (accessToken != null) url.addQueryParameter("includeScenario", "1")
        url.addQueryParameter("limit", "20")
        if (cursor != null) url.addQueryParameter("cursor", cursor)
        val request = Request.Builder().url(url.build()).header("Accept", "application/json")
        if (accessToken != null) request.authorization(accessToken)
        val json = requestJson(request.build())
        if (accessToken != null) rememberCapabilities(json)
        val items = json.optJSONArray("characters")
            ?: throw HostApiProtocolException("missing characters")
        val result = ArrayList<HostCharacter>(items.length())
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index)
                ?: throw HostApiProtocolException("invalid character entry")
            result += parseCharacter(item)
        }
        val next = if (json.isNull("nextCursor")) null else json.optString("nextCursor").takeIf { it.isNotBlank() }
        return result to next
    }

    /** No fallback to the cached guide or private drafts: every card needs a server pin. */
    fun agentCatalog(token: String): AgentCatalog {
        val data = requestJson(Request.Builder().url(endpoint("api/host/characters")).authorization(token).build())
        rememberCapabilities(data)
        val entries = data.getJSONArray("characters")
        data.optJSONObject("builtinCharacter")?.let { entries.put(it) }
        val roles = (0 until entries.length()).mapNotNull {
            val item = entries.getJSONObject(it)
            val version = item.optString("actionVersion").takeIf { v -> v.isNotBlank() } ?: return@mapNotNull null
            AgentRole(item.getString("id"), item.getString("name").take(MAX_CHARACTER_NAME), version,
                item.optString("persona").ifBlank { item.optString("description") })
        }
        val selected = data.optString("actionModel")
        val models = if (selected.isNotBlank()) listOf(selected) else chatModels(token).map { it.first }
        if (roles.isEmpty() || models.isEmpty()) throw HostAgentTurnException("unavailable", "当前服务未提供角色行动")
        return AgentCatalog(roles, models)
    }

    fun agentAction(token: String, role: AgentRole, model: String, input: JSONObject, call: HostChatCall, correction: Boolean = false,
                    systemPrompt: String? = null, agentContext: JSONObject? = null): JSONObject {
        AgentContract.validateInput(input)
        val payload = JSONObject().put("systemPrompt", systemPrompt).put("agentContext", agentContext).put("characterId", role.id).put("actionVersion", role.version)
            .put("model", model).put("input", input).put("correction",correction)
        val request = Request.Builder().url(endpoint("api/host/characters/act")).authorization(token)
            .post(actionOrToolBody(token, payload).toString().toRequestBody(JSON_MEDIA_TYPE)).build()
        val active = actionHttp.hostCall(request)
        call.attach(active)
        try {
            active.execute().use { response ->
                if (!response.isSuccessful) {
                    val code = when (response.code) {
                        401 -> "session_expired"
                        404, 409 -> "version_mismatch"
                        422 -> if (runCatching { JSONObject(response.peekBody(1024).string()).optString("error") }.getOrNull() == "invalid_action") "invalid_action" else "invalid_value"
                        else -> "inference_failed"
                    }
                    throw HostAgentTurnException(code, "未能完成本次决策")
                }
                val body = response.peekBody(65537)
                if (body.contentLength() > 65536) throw HostApiProtocolException("action too large")
                return JSONObject(body.string()).getJSONObject("choice").also { AgentContract.validateChoice(input, it) }
            }
        } catch (_: java.io.InterruptedIOException) {
            throw HostAgentTurnException("timeout", "角色决策超时")
        } finally {
            call.detach(active)
        }
    }

    fun chatModels(accessToken: String) = cloudModels(accessToken, false)

    fun cloudModels(accessToken: String, voice: Boolean): List<Pair<String, String>> {
        val url = endpoint("api/models").newBuilder()
        if (voice) url.addQueryParameter("type", "tts")
        val rows = JSONArray(request(Request.Builder().url(url.build()).authorization(accessToken).build()))
        val type = if (voice) "tts" else "chat"
        return (0 until rows.length()).mapNotNull { i ->
            val row = rows.getJSONObject(i)
            if (row.optString("type") != type || !row.optBoolean("enabled", true)) return@mapNotNull null
            val id = row.getString("model_id")
            require(id.isNotBlank())
            id to row.optString("display_name").ifBlank { id }
        }
    }

    fun speech(token: String, model: String, text: String, call: HostChatCall, destination: java.io.File) {
        val payload = JSONObject().put("model", model).put("input", text)
        val request = Request.Builder().url(endpoint("api/host/speech")).authorization(token)
            .header("Accept", "audio/wav, audio/mpeg")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
        val active = transport.newBuilder().retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false)
            .readTimeout(60, TimeUnit.SECONDS).callTimeout(65, TimeUnit.SECONDS).build().hostCall(request)
        call.attach(active)
        try {
            active.execute().use { response ->
                if (!response.isSuccessful) throw HostApiException(response.code)
                val source = requireNotNull(response.body).source()
                val limit = 8L * 1024 * 1024
                require(!source.request(limit + 1))
                destination.outputStream().use { source.inputStream().copyTo(it) }
            }
        } finally {
            call.detach(active)
        }
    }

    /**
     * One inference turn. The server owns persona, prompt assembly and retention; the client
     * only sends the bounded thread plus an optional scenario and receives the reply.
     *
     * The request negotiates `text/event-stream`. A server that still answers with the plain
     * JSON contract is accepted unchanged. Streaming callbacks receive only new text on the
     * calling thread; the complete reply is returned, and persisted by the caller, only after
     * the terminal `done` event. HTTP and JSON errors before the stream starts stay
     * [HostApiException] / [HostApiProtocolException], while a terminal `error` event raises
     * [HostApiStreamException] with the server's safe user message.
     */
    fun chat(
        accessToken: String,
        characterId: String,
        messages: List<HostChatMessagePayload>,
        scenario: String?,
        call: HostChatCall? = null,
        systemPrompt: String? = null,
        model: String? = null,
        experiences: List<String> = emptyList(),
        agentContext: JSONObject? = null,
        onDelta: ((String) -> Unit)? = null,
    ): String {
        if (!CHARACTER_ID_PATTERN.matches(characterId)) {
            throw HostApiProtocolException("invalid character id")
        }
        if (messages.isEmpty()) throw HostApiProtocolException("empty messages")
        val thread = JSONArray()
        for (message in messages) {
            if (message.role != "user" && message.role != "assistant") {
                throw HostApiProtocolException("invalid message role")
            }
            thread.put(
                JSONObject()
                    .put("role", message.role)
                    .put("content", message.content),
            )
        }
        val body = JSONObject()
            .put("characterId", characterId)
            .put("messages", thread)
        if (agentContext != null) {
            requireAgentContext(accessToken)
            body.put("agentContext", agentContext)
        }
        if (!model.isNullOrBlank()) body.put("model", model)
        if (experiences.isNotEmpty()) body.put("experiences", JSONArray(experiences))
        var currentScene = scenario?.trim().orEmpty()
        if (!systemPrompt.isNullOrBlank()) {
            // The catalog can come from SQLite without a capability response this session.
            if (supportsSystemPrompt == null) loadCapabilities(accessToken)
            if (supportsSystemPrompt == true) {
                body.put("systemPrompt", systemPrompt)
            } else {
                // Older servers include scenario in the system turn. Keep the user's scene too.
                currentScene = "请优先遵循以下个人角色设定：\n$systemPrompt" +
                    if (currentScene.isEmpty()) "" else "\n\n本轮场景：\n$currentScene"
                if (HostChatLimits.characterCount(currentScene) > HostChatLimits.MAX_USER_CHARS) {
                    throw HostChatInputException("当前服务器需要将提示词和场景合并，请缩短后重试。")
                }
            }
        }
        if (currentScene.isNotEmpty()) body.put("scenario", currentScene)
        val request = Request.Builder()
            .url(endpoint("api/host/characters/chat"))
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "text/event-stream")
            .header("Accept-Encoding", "identity")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return chatReply(request, call, onDelta)
    }

    private fun chatReply(
        request: Request,
        call: HostChatCall?,
        onDelta: ((String) -> Unit)?,
    ): String {
        val httpCall = chatHttp.hostCall(request)
        call?.attach(httpCall)
        try {
            httpCall.execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code in listOf(422, 502, 503)) {
                        val reason = runCatching { JSONObject(response.peekBody(2048).string()).optString("error") }.getOrNull()
                        if (!reason.isNullOrBlank() && reason.length <= ChatEvents.MAX_STREAM_ERROR) throw HostApiStreamException(reason)
                    }
                    throw HostApiException(response.code)
                }
                val body = response.body ?: throw HostApiProtocolException("missing body")
                val type = body.contentType()
                if (type != null && type.type == "text" && type.subtype == "event-stream") {
                    return ChatEvents.read(body.source(), onDelta)
                }
                if (body.contentLength() > MAX_BODY_BYTES) {
                    throw HostApiProtocolException("response too large")
                }
                val text = body.string()
                if (text.length > MAX_BODY_BYTES) throw HostApiProtocolException("response too large")
                val json = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    throw HostApiProtocolException("invalid json")
                }
                val reply = json.optString("reply").trim()
                if (reply.isEmpty()) throw HostApiProtocolException("missing reply")
                return reply
            }
        } catch (error: IOException) {
            if (call?.isCancelled == true) throw HostChatCancelledException()
            throw HostNetworkException(error)
        } finally {
            call?.detach(httpCall)
        }
    }

    private fun tags(item: JSONObject): List<String> {
        val values = item.optJSONArray("tags") ?: return emptyList()
        return (0 until minOf(24, values.length())).map { values.optString(it).trim().take(40) }
            .filter { it.isNotEmpty() }.distinct()
    }

    fun catalogLabels(kind: String, ids: List<String>, token: String? = null): Map<String, CatalogLabels> {
        val url = endpoint("api/host/catalog/labels").newBuilder().addQueryParameter("kind", kind)
        ids.forEach { url.addQueryParameter("id", it) }
        val request = Request.Builder().url(url.build())
        if (token != null) request.authorization(token)
        val rows = requestJson(request.build()).getJSONArray("items")
        return (0 until rows.length()).associate { index ->
            val item = rows.getJSONObject(index)
            item.getString("target_id") to CatalogLabels(item.optString("category"), tags(item))
        }
    }

    fun reactions(accessToken: String, kind: String, ids: List<String>, action: String?, enabled: Boolean?): Map<String, HostReaction> {
        val payload = JSONObject().put("kind", kind).put("ids", JSONArray(ids))
        if (action != null) payload.put("action", action).put("enabled", enabled)
        val response = requestJson(Request.Builder().url(endpoint("api/host/catalog/reactions"))
            .authorization(accessToken).post(payload.toString().toRequestBody(JSON_MEDIA_TYPE)).build())
        val rows = response.getJSONArray("items")
        return (0 until rows.length()).associate { index ->
            val item = rows.getJSONObject(index)
            item.getString("id") to HostReaction(item.getBoolean("liked"), item.getBoolean("favorite"), item.getLong("likes"))
        }
    }

    fun roleMedia(id: String, hash: String, token: String? = null): ByteArray {
        require(CHARACTER_ID_PATTERN.matches(id))
        val kind = if (token == null) "portrait" else "reference"
        val url = endpoint("api/host/characters/$id/$kind").newBuilder().addQueryParameter("sha256", hash).build()
        val request = Request.Builder().url(url)
        if (token != null) request.authorization(token)
        transport.newBuilder().callTimeout(8, TimeUnit.SECONDS).build().hostCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) throw HostApiException(response.code)
            val limit = if (token == null) 262144L else 1000000L
            val source = checkNotNull(response.body).source()
            require(!source.request(limit + 1))
            return source.readByteArray()
        }
    }

    fun installAvatar(token: String, role: HostCharacter, library: RoleLibrary): RoleAvatar {
        val spec = checkNotNull(role.avatar)
        require(CHARACTER_ID_PATTERN.matches(role.id))
        val url = endpoint("api/host/characters/${role.id}/avatar").newBuilder().addQueryParameter("sha256",spec.sha).build()
        val request = Request.Builder().url(url).authorization(token).header("Accept","application/zip").header(HostDirectStorage.HEADER,"migrate").build()
        transport.newBuilder().callTimeout(3,TimeUnit.MINUTES).build().hostCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HostApiException(response.code)
            return HostDirectStorage.body(response, 64L shl 20).use { library.unpack(it,spec) }
        }
    }

    private fun parseCharacter(item: JSONObject): HostCharacter {
        val id = item.optString("id").trim()
        if (!CHARACTER_ID_PATTERN.matches(id)) throw HostApiProtocolException("invalid character id")
        val name = item.optString("name").trim()
        if (name.isEmpty()) throw HostApiProtocolException("invalid character name")
        return HostCharacter(
            tags = tags(item),
            portraitHash = item.optString("portraitHash").ifBlank { null },
            voiceHash = item.optString("voiceHash").ifBlank { null },
            avatar = item.optJSONObject("avatar")?.let { MarketAvatar(it.getString("sha256"),AvatarDefaults.parse(it)) },
            id = id,
            name = name.take(MAX_CHARACTER_NAME),
            description = item.optString("description").trim().take(MAX_CHARACTER_TEXT),
            persona = item.optString("persona").trim().take(MAX_CHARACTER_TEXT),
            greeting = item.optString("greeting").trim().take(MAX_CHARACTER_TEXT),
            scenario = item.optString("scenario").trim().takeIf { HostChatLimits.characterCount(it) <= HostChatLimits.MAX_USER_CHARS }.orEmpty(),
            voice = item.optString("voice").trim().lowercase(java.util.Locale.ROOT)
                .takeIf { it in HOST_VOICE_PRESETS } ?: "natural",
            published = item.optBoolean("published", false),
        )
    }

    private fun endpoint(path: String): HttpUrl =
        origin.newBuilder().addPathSegments(path).build()

    private fun sameOriginUrl(value: String): HttpUrl? {
        val url = value.toHttpUrlOrNull() ?: return null
        return if (url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port) {
            url
        } else {
            null
        }
    }

    /** Returns the release id when [path] is a valid service manifest path. */
    private fun serviceReleaseFor(path: String): String? {
        val segments = path.split('/')
        if (segments.size != 7) return null
        if (segments[0].isNotEmpty()) return null
        if (segments[1] != "distribution" || segments[2] != "v1" || segments[3] != "services") return null
        if (!UUID_PATTERN.matches(segments[4]) || !UUID_PATTERN.matches(segments[5])) return null
        if (segments[6] != "manifest") return null
        return segments[5]
    }

    private fun requestBytes(request: Request, limit: Int): ByteArray {
        try {
            transport.hostCall(request).execute().use { response ->
                if (!response.isSuccessful) throw HostApiException(response.code)
                val body = response.body ?: throw HostApiProtocolException("missing body")
                if (body.contentLength() > limit.toLong()) {
                    throw HostApiProtocolException("response too large")
                }
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > limit) throw HostApiProtocolException("response too large")
                        output.write(buffer, 0, read)
                    }
                }
                return output.toByteArray()
            }
        } catch (error: IOException) {
            throw HostNetworkException(error)
        }
    }

    private fun manifestFor(appId: String, value: String): HttpUrl? {
        val url = sameOriginUrl(value) ?: return null
        val segments = url.pathSegments
        if (url.query != null || segments.size != 5) return null
        return if (segments[0] == "distribution" && segments[1] == "v1" &&
            segments[2] == "apps" && segments[3] == appId && segments[4] == "manifest"
        ) {
            url
        } else {
            null
        }
    }

    private fun Request.Builder.authorization(token: String): Request.Builder =
        header("Authorization", "Bearer $token").header("Accept", "application/json")

    fun credits(token: String, owner: String, code: String?): JSONObject {
        val builder = Request.Builder().url(endpoint("api/credits")).authorization(token)
        if (code != null) builder.post(JSONObject().put("id", owner).put("code", code)
            .toString().toRequestBody(JSON_MEDIA_TYPE))
        return requestJson(builder.build())
    }

    fun personalProfile(token: String, change: JSONObject?): JSONObject {
        val builder = Request.Builder().url(endpoint("api/profile")).authorization(token)
        builder.header(HostDirectStorage.HEADER, "1")
        if (change != null) {
            val data = change.toString().toByteArray()
            if (change.optString("avatar_url").startsWith("data:")) {
                val input = JSONObject().put("path", "/api/profile").put("size", data.size)
                val grant = request(Request.Builder().url(endpoint("api/storage/upload")).authorization(token)
                    .post(input.toString().toRequestBody(JSON_MEDIA_TYPE)).build())
                if (grant.isNotBlank()) {
                    val ticket = JSONObject(grant)
                    HostDirectStorage.upload(ticket.getJSONObject("object"), data)
                    builder.header("X-Phub-Upload",ticket.getString("id")).patch(ByteArray(0).toRequestBody(JSON_MEDIA_TYPE))
                } else builder.patch(data.toRequestBody(JSON_MEDIA_TYPE))
            } else builder.patch(data.toRequestBody(JSON_MEDIA_TYPE))
        }
        val profile = requestJson(builder.build())
        profile.optJSONObject("avatarObject")?.let { ticket ->
            val plan = JSONObject().put("objects", JSONArray().put(ticket))
            val out = java.io.ByteArrayOutputStream()
            HostDirectStorage.stream(plan).use { HostNativeImagePolicy.copyBounded(it, out, 192L * 1024) }
            profile.remove("avatarObject")
            profile.put("avatar_url", "data:image/jpeg;base64," + out.toByteArray().toByteString().base64())
        }
        return profile
    }

    fun googleAvatar(value: String): ByteArray {
        val url = requireNotNull(value.toHttpUrlOrNull())
        require(url.isHttps && url.host == "lh3.googleusercontent.com" && url.port == 443)
        return requestBytes(Request.Builder().url(url).build(), 256 * 1024)
    }

    private fun requestJson(request: Request): JSONObject {
        val text = request(request)
        return try {
            JSONObject(text)
        } catch (_: Exception) {
            throw HostApiProtocolException("invalid json")
        }
    }

    private fun request(request: Request): String {
        try {
            newRequestCall(request).execute().use { response ->
                val body = response.body
                if (body != null && body.contentLength() > MAX_BODY_BYTES) {
                    throw HostApiProtocolException("response too large")
                }
                val text = body?.string().orEmpty()
                if (!response.isSuccessful) throw HostApiException(response.code)
                if (text.length > MAX_BODY_BYTES) throw HostApiProtocolException("response too large")
                return text
            }
        } catch (error: IOException) {
            throw HostNetworkException(error)
        }
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val CHARACTER_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")
        val http: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()

        // Inference is user-initiated and can legitimately take longer than catalog reads.
        val actionHttp = http.newBuilder().retryOnConnectionFailure(false)
            .readTimeout(30, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
        val chatHttp: OkHttpClient = http.newBuilder()
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(120, TimeUnit.SECONDS)
            .build()
        const val MARKET_PAGE_SIZE = 20
        const val MARKET_PAGE_LIMIT = 50
        const val SERVICE_PAGE_SIZE = 20
        const val SERVICE_PAGE_LIMIT = 50
        const val MAX_CURSOR_LENGTH = 512
        const val MAX_BODY_BYTES = 512 * 1024

        const val MAX_SERVICE_MANIFEST_BYTES = 64 * 1024
        const val MAX_APP_MANIFEST_BYTES = 1024 * 1024
        const val MAX_CHARACTER_NAME = 120
        const val MAX_CHARACTER_TEXT = 8000
    }
}
