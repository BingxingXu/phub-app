package com.mydeepdesign.phub

import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class HostChannel(
    private val activity: ComponentActivity,
    messenger: BinaryMessenger,
    private val owner: HostOwner,
    accountChanged: () -> Unit,
) :
    MethodChannel.MethodCallHandler, EventChannel.StreamHandler {
    private val commands = MethodChannel(messenger, "phub/host/v1")
    private val events = EventChannel(messenger, "phub/host/events/v1")
    private val registry = HostRuntimeRegistry.shared
    private val catalog = HostCatalog(activity, owner)
    private val coordinator = HostLaunchCoordinator(activity, owner)
    private var entries = emptyMap<String, HostCatalog.Entry>()
    private val freshGames = mutableMapOf<String, String>()
    private fun handle(entry: String, game: String?) = HostMediaFiles.digest("$entry/${game.orEmpty()}")

    // Keep game identifiers native. Resolve every action against this owner's live ledger.
    private fun history(call: MethodCall, result: MethodChannel.Result) {
        val index = entries
        val byApp = index.entries.filter { it.value.source == HostCatalog.Source.DOWNLOAD }
            .associate { it.value.appId to it.key }
        val action = call.method
        val token = call.argument<String>("handle")
        val request = call.argument<String>("requestId")
        activity.lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                runCatching {
                    val db = HostAgentStore(activity, owner.local, "", "")
                    val rows = db.appVisits().mapNotNull { row ->
                        val key = byApp[row.app] ?: return@mapNotNull null
                        handle(key, row.game) to (key to row)
                    }.toMap()
                    val selected = rows[token]
                    if (action == "hideRecent" && selected != null) {
                        check(owner == HostOwner.read(activity))
                        db.removeRecent(selected.second)
                    }
                    rows to selected
                }.getOrNull()
            }
            if (disposed) return@launch
            if (owner != HostOwner.read(activity) || entries !== index || data == null)
                return@launch result.error("stale_entry", null, null)
            val (rows, selected) = data
            if (action == "recent") {
                val offset = call.argument<Int>("offset")?.coerceAtLeast(0) ?: 0
                val limit = call.argument<Int>("limit")?.coerceIn(1, 100) ?: rows.size
                return@launch result.success(rows.entries.drop(offset).take(limit).map { (id, pair) ->
                val (key, item) = pair
                mapOf("entryId" to key, "handle" to id, "label" to item.game?.take(4)?.uppercase(),
                    "time" to item.time, "steps" to item.steps, "finished" to item.finished,
                    "progress" to item.progress)
                })
            }
            if (selected == null) return@launch result.error("stale_entry", null, null)
            val (key, row) = selected
            val entry = index.getValue(key)
            when {
                action == "hideRecent" -> result.success(null)
                action != "openRecent" || row.finished || request == null || request.length !in 1..128 ||
                    !entry.available -> result.error("stale_entry", null, null)
                else -> try {
                    result.success(registry.open(key, request, entry.appId, entry.preview, row.game) {
                        coordinator.open(entry, it, row.game, resume = row.game != null)
                    })
                } catch (_: IllegalStateException) { result.error("request_conflict", null, null) }
            }
        }
    }

    private var unsubscribe: (() -> Unit)? = null
    private val unwatch: () -> Unit
    private var disposed = false
    private var revision = 0L

    init {
        registry.bindAccount(owner.local, owner.signedIn)
        commands.setMethodCallHandler(this)
        events.setStreamHandler(this)
        unwatch = HostSessionStore(activity).watchAccount(owner.signedIn) {
            val next = HostOwner.read(activity)
            registry.bindAccount(next.local, next.signedIn)
            runCatching { HostServiceBroker.get(activity).onAccountChanged(next.signedIn) }
            accountChanged()
        }
    }

    private fun event(raw: Map<String, Any>): Map<String, Any> {
        val entry = entries[raw["entryId"]]
        return raw + mapOf("capabilities" to (entry?.versions ?: HostDirectPolicy.capabilities),
            "missingReasons" to HostDirectPolicy.missingReasons, "required" to entry?.required.orEmpty(),
            "optional" to entry?.optional.orEmpty())
    }

    private fun permissions(result: MethodChannel.Result, id: String?) {
        activity.lifecycleScope.launch {
            val value = withContext(Dispatchers.IO) {
                runCatching {
                    check(owner == HostOwner.read(activity))
                    if (id == null) HostNetworkGroups.grants(activity, owner.local)
                    else HostNetworkGroups.revoke(activity, owner.local, id)
                }
            }
            when {
                disposed -> return@launch
                owner != HostOwner.read(activity) -> result.error("account_changed", null, null)
                value.isFailure -> result.error("permission_failed", null, null)
                else -> result.success(value.getOrNull())
            }
        }
    }

    override fun onListen(arguments: Any?, sink: EventChannel.EventSink) {
        unsubscribe?.invoke()
        unsubscribe = registry.subscribe { if (!disposed && owner == HostOwner.read(activity)) sink.success(event(it)) }
    }

    override fun onCancel(arguments: Any?) {
        unsubscribe?.invoke()
        unsubscribe = null
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (disposed || owner != HostOwner.read(activity)) return result.error("account_changed", null, null)
        val args = call.arguments as? Map<*, *>
        fun field(key: String) = requireNotNull(args?.get(key) as? String).also { require(it.length in 1..128) }
        try {
            when (call.method) {
                "catalog" -> refresh(result)
                "recent", "openRecent", "hideRecent" -> history(call, result)
                "snapshot" -> result.success(registry.snapshot().map(::event))
                "grants" -> permissions(result, null)
                "revoke" -> permissions(result, field("grantId"))
                "back" -> {
                    result.success(null)
                    activity.finish()
                }
                "open" -> {
                    val key = field("entryId")
                    val entry = entries[key] ?: return result.error("stale_entry", null, null)
                    require(entry.available)
                    val request = field("requestId")
                    val game = if (entry.source == HostCatalog.Source.DOWNLOAD && entry.runtime == "lynx")
                        freshGames.getOrPut(request) { java.util.UUID.randomUUID().toString() } else null
                    result.success(registry.open(key, request, entry.appId, entry.preview, game) {
                        coordinator.open(entry, it, game)
                    })
                }
                "focus", "close" -> {
                    val id = field("sessionId")
                    val raw = args?.get("generation")
                    require(raw is Int || raw is Long)
                    val generation = (raw as Number).toLong()
                    result.success(if (call.method == "close") registry.close(id, generation)
                        else registry.focus(id, generation))
                }
                else -> result.notImplemented()
            }
        } catch (_: IllegalArgumentException) {
            result.error("invalid_arguments", null, null)
        } catch (_: IllegalStateException) {
            result.error("request_conflict", null, null)
        }
    }

    private fun refresh(result: MethodChannel.Result) {
        val read = ++revision
        activity.lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                runCatching {
                    catalog.read().associateBy {
                        HostMediaFiles.digest(listOf("host-v1", owner.local, owner.signedIn, it.source, it.appId,
                            it.build).joinToString("\u0000"))
                    }
                }.getOrNull()
            }
            when {
                disposed -> return@launch
                owner != HostOwner.read(activity) -> result.error("account_changed", null, null)
                read != revision || data == null -> result.error("catalog_failed", null, null)
                else -> {
                    entries = data
                    data.forEach { (id, entry) -> registry.registerEntry(id, entry.appId, entry.preview) }
                    result.success(data.map { (id, entry) -> entry.display(id) })
                }
            }
        }
    }

    fun dispose() {
        disposed = true
        unwatch()
        onCancel(null)
        commands.setMethodCallHandler(null)
        events.setStreamHandler(null)
    }
}
