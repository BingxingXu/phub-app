package com.mydeepdesign.phub

import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Resolve and verify in Android. The confirmation sheet can only commit the release it displayed. */
internal class FlutterDeviceCatalog(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val inventory: BusinessInventory,
    private val auth: HostAuthClient?,
    private val checkOwner: () -> Unit,
) {
    private val defaultRange = "^1.0.0"
    private val catalog = linkedMapOf<String,HostServiceCatalogEntry>()
    private var next: String? = null
    private val client by lazy { hostClientConfig.releaseOrigin?.let(::HostApiClient) }
    private val installer get() = HostServiceBroker.get(activity).installer
    private data class Prepared(
        val ticket: String, val expires: Long, val item: HostServiceCatalogEntry,
        val resolve: HostServiceResolve, val manifest: ServiceManifest, val session: HostSession, val range: String,
    )
    private var offer: Prepared? = null
    private var job: HostInstallCancellation? = null

    fun close() {
        job?.cancel()
        offer = null
        catalog.clear()
        next = null
    }

    private fun <T> authorized(block: (HostApiClient, HostSession) -> T): T {
        val api = client ?: throw BusinessFailure("unavailable")
        val login = auth ?: throw BusinessFailure("unauthorized")
        val session = login.requireSession()
        if (session.userId != owner.signedIn) throw BusinessFailure("account_changed")
        return try { block(api, session) } catch (failure: HostApiException) {
            if (failure.status != 401) throw failure
            val updated = login.refreshAfterUnauthorized(session.accessToken)
            if (updated.userId != owner.signedIn) throw BusinessFailure("account_changed")
            block(api, updated)
        }
    }

    private fun marketService(id: String, cancellation: HostInstallCancellation): HostServiceCatalogEntry {
        if (id == HostAvatarService.ID || id == VideoService.ID) throw BusinessFailure("invalid")
        return marketItemById(id, HostServiceCatalogEntry::serviceId) { cursor ->
            cancellation.check()
            checkOwner()
            val page = authorized { api, session -> api.serviceCatalog(session.accessToken, cursor = cursor) }
            page.services to page.nextCursor
        } ?: throw BusinessFailure("unavailable")
    }

    private fun resolve(item: HostServiceCatalogEntry, range: String): Prepared = authorized { api, session ->
        val resolved = api.resolveService(session.accessToken, item.serviceId, range, 1)
        val url = resolved.manifestUrl
        val initial = api.serviceManifest(session.accessToken, url)
        val raw = if (JSONObject(initial.decodeToString()).optString("deviceProfileFile").isEmpty()) {
            api.serviceManifest(session.accessToken, url, sessionServiceV1 = true)
        } else initial
        val origin = url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().removeSuffix("/")
        val manifest = HostServiceManifestParser.parse(raw, origin, androidApi = Build.VERSION.SDK_INT)
        require(manifest.serviceId == item.serviceId && resolved.serviceId == item.serviceId &&
            manifest.releaseId == resolved.releaseId && manifest.version == resolved.version &&
            manifest.buildId == resolved.buildId && manifest.apiVersion == 1 && resolved.apiVersion == 1)
        Prepared(UUID.randomUUID().toString(), SystemClock.elapsedRealtime()+120_000L, item, resolved, manifest, session, range)
    }

    suspend fun call(action: String, id: String?, version: String?): Map<String,Any?> {
        if (action == "cancel") { close(); return emptyMap() }
        if (job != null) throw BusinessFailure("busy")
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED) throw BusinessFailure("foreground_required")
        val cancellation = HostInstallCancellation()
        job = cancellation
        try {
            when (action) {
                "catalog", "more" -> {
                    offer = null
                    val cursor = if (action == "more") requireNotNull(next) else null
                    val result = withContext(Dispatchers.IO) {
                        authorized { api, session -> api.serviceCatalog(session.accessToken, cursor = cursor) }
                    }
                    cancellation.check()
                    checkOwner()
                    if (cursor == null) catalog.clear()
                    for (entry in result.services) {
                        if (entry.serviceId in setOf(HostAvatarService.ID, VideoService.ID)) continue
                        catalog[inventory.handle("catalog", entry.serviceId)] = entry
                    }
                    next = result.nextCursor?.takeUnless { it == cursor }
                    return mapOf("items" to catalog.map { (key, item) ->
                        mapOf("id" to key, "title" to item.name, "description" to item.description, "publisher" to item.publisher)
                    }, "more" to (next != null))
                }
                "resolve", "resolveMarket" -> {
                    offer = null
                    val cached = if (action == "resolve") catalog[id] ?: throw BusinessFailure("invalid") else null
                    val ready = withContext(Dispatchers.IO) {
                        val exact = version?.takeIf { action == "resolveMarket" }
                        if (exact != null && !HostServiceVersions.satisfies(exact, defaultRange)) {
                            throw BusinessFailure("service_invalid")
                        }
                        val item = cached ?: marketService(requireNotNull(id), cancellation)
                        cancellation.check()
                        checkOwner()
                        resolve(item, exact ?: defaultRange)
                    }
                    val item = ready.item
                    cancellation.check()
                    checkOwner()
                    offer = ready
                    val caps = ready.manifest.capabilities
                    return mapOf("ticket" to ready.ticket, "title" to item.name, "publisher" to item.publisher,
                        "version" to ready.manifest.version, "apiVersion" to ready.manifest.apiVersion,
                        "serviceId" to item.serviceId, "reads" to caps.readUuids, "writes" to caps.writeUuids,
                        "notify" to caps.notifyUuids, "device" to ready.manifest.deviceProfileFile.isNotEmpty())
                }
                "install" -> {
                    val ready = offer?.takeIf { it.ticket == id && it.expires > SystemClock.elapsedRealtime() }
                        ?: throw BusinessFailure("unavailable")
                    offer = null
                    return withContext(Dispatchers.IO) {
                        checkOwner()
                        if (auth?.current()?.accessToken != ready.session.accessToken ||
                            HostSessionStore(activity).load()?.accessToken != ready.session.accessToken) {
                            throw BusinessFailure("unauthorized")
                        }
                        val installed = installer.install(owner.local, ready.manifest, ready.resolve.expectation(ready.range),
                            ready.session.accessToken, cancellation)
                        rememberServiceName(activity, owner.local, installed.serviceId, ready.item.name,
                            ready.item.description, ready.item.publisher)
                        BindingStore(activity).setInstalledVersion(owner.local, installed.serviceId, installed.version)
                        mapOf("version" to installed.version)
                    }
                }
                else -> throw BusinessFailure("invalid")
            }
        } catch (error: HostServiceException) {
            throw BusinessFailure(if (cancellation.isCancelled) "cancelled" else "service_invalid")
        } finally { job = null }
    }
}
