package com.mydeepdesign.phub

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

internal fun downloadHandle(owner: HostOwner, app: String, release: String, build: String) =
    HostMediaFiles.digest(listOf("market-v1", owner.local, owner.signedIn, app, release, build).joinToString("\u0000"))

/**
 * Host-side service for public and owner-only releases. A Flutter handle identifies a
 * particular release, not an arbitrary URL or a file to remove. The launch
 * channel remains responsible for rechecking bundles and runtime capabilities.
 */
internal class BusinessMarket(
    activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val auth: HostAuthClient?,
    private val current: () -> Boolean,
) {
    private val launcher = FlutterScannerLaunch(activity, owner, auth, current)
    private val context = activity.applicationContext
    private val api = hostClientConfig.releaseOrigin?.let(::HostApiClient)
    private val store = HostDownloadStore(context)
    private val registry = HostRuntimeRegistry.shared
    @Volatile private var disposed = false
    private var listings = emptyMap<String, HostMarketApp>()
    private var downloads = emptyMap<String, HostDownloadRecord>()
    private var listingRevision = 0L
    private var libraryRevision = 0L

    private val icons = context.getSharedPreferences("market-icons-v1", 0)

    // Backfill installations from before the host retained Workbench icons.
    private suspend fun installedIcons(refresh: Boolean) = withContext(Dispatchers.IO) {
        ensureOwner()
        val installed = store.load(owner.local)
        if (refresh && api != null && installed.isNotEmpty()) {
            val now = System.currentTimeMillis()
            val missing = installed.mapTo(mutableSetOf()) { it.appId }
            missing.removeAll { now - icons.getLong("updated-$it", 0L) in 0 until 6 * 3600_000L }
            val cursors = mutableSetOf<String>()
            var cursor: String? = null
            while (missing.isNotEmpty()) {
                ensureOwner()
                val page = api.market(50, cursor)
                val edit = icons.edit()
                for (app in page.apps) if (missing.remove(app.id)) {
                    edit.putString("cover:${app.id}", app.artwork?.substringAfter('|', ""))
                    edit.putString(app.id, app.iconUrl).putLong("updated-${app.id}", now)
                }
                edit.apply()
                cursor = page.nextCursor ?: break
                if (!cursors.add(cursor) || cursors.size >= 100) break
            }
        }
        buildMap<String, String?> {
            for (item in installed) {
                val key = handle(item.appId, item.releaseId, item.buildId)
                put(key, icons.getString(item.appId, null))
                val cover = icons.getString("cover:${item.appId}", item.artwork?.substringAfter('|', ""))
                if (!cover.isNullOrEmpty()) put("cover:$key", cover)
            }
        }
    }

    fun capabilities() = if (api == null) listOf("downloads") else listOf("market", "downloads", "installedIcons")

    fun dispose() {
        disposed = true
        listings = emptyMap()
        downloads = emptyMap()
    }

    private fun ensureOwner() {
        if (disposed || owner != HostOwner.read(context)) throw BusinessFailure("account_changed")
    }

    private fun checkScope() {
        if (disposed || !current()) throw BusinessFailure("account_changed")
    }

    private fun handle(app: String, release: String, build: String) =
        downloadHandle(owner, app, release, build)

    private fun id(args: Map<*, *>) = args["id"] as? String ?: throw BusinessFailure("invalid")

    suspend fun call(method: String, args: Map<*, *>): Any {
        checkScope()
        return try {
            val result = when (method) {
                "installedIcons" -> installedIcons(args["refresh"] == true)
                "market" -> market(args["query"] as? String ?: "", args["selection"] as? String)
                "downloads" -> library()
                "openPrivate" -> {
                    val item = listings[id(args)]?.takeIf { it.ownerOnly } ?: throw BusinessFailure("invalid")
                    if (launcher.open(item.manifestUrl ?: throw BusinessFailure("invalid"), item)) {
                        throw BusinessFailure("unauthorized")
                    }
                    true
                }
                "download" -> install(listings[id(args)]?.takeUnless { it.ownerOnly } ?: throw BusinessFailure("invalid"))
                "remove" -> remove(downloads[id(args)] ?: throw BusinessFailure("invalid"))
                else -> throw BusinessFailure("unavailable")
            }
            checkScope()
            result
        } catch (_: HostNetworkException) {
            throw BusinessFailure("offline")
        } catch (error: DebugBundleVerifier.ManifestHttpException) {
            throw BusinessFailure(if (error.status in 401..403) "unauthorized" else "unavailable")
        } catch (error: HostApiException) {
            throw BusinessFailure(if (error.status in 401..403) "unauthorized" else "failed")
        } catch (_: IOException) {
            throw BusinessFailure("failed")
        }
    }

    // Called on IO. A public-only server must still work during a rolling update.
    private fun privateEntries(client: HostApiClient): List<HostMarketApp> {
        val user = owner.signedIn ?: return emptyList()
        val accounts = auth ?: return emptyList()
        fun session(rejected: String? = null): String {
            ensureOwner()
            val value = if (rejected == null) accounts.requireSession() else accounts.refreshAfterUnauthorized(rejected)
            if (value.userId != user) throw BusinessFailure("account_changed")
            return value.accessToken
        }
        val result = mutableListOf<HostMarketApp>()
        val seen = mutableSetOf<String>()
        var after: String? = null
        var token = session()
        do {
            ensureOwner()
            val page = try {
                client.privateMarket(token, after)
            } catch (e: HostApiException) {
                if (e.status != 401) throw e
                token = session(token)
                client.privateMarket(token, after)
            }
            ensureOwner()
            result.addAll(page.apps)
            after = page.nextCursor
            if (after != null && (!seen.add(after) || seen.size >= 100)) {
                throw HostApiProtocolException("invalid owner page sequence")
            }
        } while (after != null)
        return result
    }

    private suspend fun market(query: String, selection: String?): List<Map<String, Any?>> {
        val client = api ?: throw BusinessFailure("unavailable")
        if (query.length > 256) throw BusinessFailure("invalid")
        val revision = ++listingRevision
        val filter = query.trim()
        val (entries, rows) = withContext(Dispatchers.IO) {
            val entries = linkedMapOf<String, HostMarketApp>()
            if (selection != null) {
                val selected = marketItemById(selection, HostMarketApp::id) { cursor ->
                    ensureOwner()
                    val page = client.market(50, cursor)
                    page.apps to page.nextCursor
                } ?: throw BusinessFailure("unavailable")
                entries[selected.id] = selected
            } else {
                fun include(app: HostMarketApp) {
                    if (app.name.contains(filter, true) || app.description.contains(filter, true)) {
                        entries.putIfAbsent(app.id, app)
                    }
                }
                try {
                    privateEntries(client).forEach(::include)
                } catch (e: Exception) {
                    if (e is BusinessFailure || e is CancellationException) throw e
                    // A missing private endpoint or expired login cannot hide the guest catalog.
                    ensureOwner()
                }
                val cursors = mutableSetOf<String>()
                var cursor: String? = null
                do {
                    ensureOwner()
                    val page = client.market(50, cursor)
                    page.apps.forEach(::include)
                    cursor = page.nextCursor
                    if (cursor != null && (!cursors.add(cursor) || cursors.size >= 100)) {
                        throw BusinessFailure("failed")
                    }
                } while (cursor != null)
            }
            ensureOwner()
            val installed = store.load(owner.local).associateBy { it.appId }
            val byHandle = entries.values.associateBy { handle(it.id, it.releaseId, it.buildId) }
            val rows = byHandle.map { (key, app) ->
                val record = installed[app.id]
                val valid = app.manifestUrl != null && app.releaseId.isNotBlank() && app.buildId.isNotBlank()
                mapOf(
                    "id" to key, "title" to app.name.take(128), "iconUrl" to app.iconUrl,
                    "kind" to app.kind.wire, "description" to app.description.take(1024),
                    "private" to app.ownerOnly,
                    "installed" to (!app.ownerOnly && record != null && record.releaseId == app.releaseId &&
                        record.buildId == app.buildId && store.isPresent(record)),
                    "available" to valid, "reason" to if (valid) null else "发布信息不可用",
                )
            }
            byHandle to rows
        }
        checkScope()
        if (revision != listingRevision) throw BusinessFailure("cancelled")
        listings = entries
        return rows
    }

    private suspend fun library(): List<Map<String, Any>> {
        val revision = ++libraryRevision
        val (entries, rows) = withContext(Dispatchers.IO) {
            ensureOwner()
            val byHandle = store.load(owner.local).sortedByDescending { it.verifiedAt }
                .associateBy { handle(it.appId, it.releaseId, it.buildId) }
            byHandle to byHandle.map { (key, record) ->
                mapOf("id" to key, "title" to record.name, "iconUrl" to icons.getString(record.appId, "").orEmpty(), "bytes" to record.sizeBytes,
                    "available" to (api != null && store.isPresent(record)))
            }
        }
        checkScope()
        if (revision != libraryRevision) throw BusinessFailure("cancelled")
        downloads = entries
        return rows
    }

    // Acquire on the same main queue as runtime launches, then keep the lease
    // until disk operations finish, including when the Flutter engine closes.
    private suspend fun mutate(appId: String, operation: () -> Unit): Boolean {
        val release = registry.beginDownloadChange(owner.local, owner.signedIn, appId) ?: throw BusinessFailure("busy")
        try {
            withContext(Dispatchers.IO) {
                ensureOwner()
                operation()
            }
            listingRevision++
            libraryRevision++
            downloads = downloads.filterValues { it.appId != appId }
            return true
        } finally {
            release()
        }
    }

    private suspend fun install(app: HostMarketApp): Boolean {
        if (app.manifestUrl == null) throw BusinessFailure("unavailable")
        return mutate(app.id) {
            val verified = DebugBundleVerifier.downloadMarket(context, app, ::ensureOwner)
            ensureOwner()
            val saved = store.recordSuccess(owner.local, verified, app.artwork, app.description)
                ?: throw BusinessFailure("failed")
            icons.edit().putString(app.id, app.iconUrl)
                .putString("cover:${app.id}", app.artwork?.substringAfter('|', ""))
                .putLong("updated-${app.id}", System.currentTimeMillis()).apply()
            // Failure to prune does not invalidate the durable installation.
            runCatching { store.purgeSuperseded(owner.local, saved.previous, saved.record.directory) }
        }
    }

    private suspend fun remove(record: HostDownloadRecord) = mutate(record.appId) {
        val actual = store.load(owner.local).singleOrNull { it.appId == record.appId }
        if (actual != record) throw BusinessFailure("invalid")
        ensureOwner()
        if (store.delete(owner.local, record.appId).record == null) throw BusinessFailure("failed")
    }
}
