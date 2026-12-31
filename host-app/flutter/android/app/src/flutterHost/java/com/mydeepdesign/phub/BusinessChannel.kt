package com.mydeepdesign.phub

import android.content.Context
import androidx.lifecycle.lifecycleScope
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal fun profileRoutes(signedIn: Boolean, configured: Boolean) = buildSet {
        addAll(listOf("profile.account", "profile.api", "profile.language", "profile.appearance",
            "profile.voice", "profile.videos", "profile.storage", "profile.network",
            "profile.lexicon", "profile.model"))
        if (signedIn && configured) addAll(listOf("profile.profile", "profile.redeem", "profile.auth"))
    }

internal class BusinessFailure(val code: String) : Exception(code)

/** Only installed role cards and the built-in card are exposed to this account. */
internal fun businessRoles(context: Context, owner: HostOwner): List<HostCharacter> {
    val account = owner.local
    val prefs = context.getSharedPreferences("chat-settings", Context.MODE_PRIVATE)
    val ids = prefs.getStringSet("roles-$account", emptySet()).orEmpty() -
        prefs.getStringSet("removed-$account", emptySet()).orEmpty()
    val cards = RoleLibrary(context, account).withBuiltin()
    return cards.filter { it.id == cards.first().id || it.id in ids }
}

/** One native identity per Flutter engine. Recreating the engine invalidates all old handles. */
internal class BusinessChannel(
    private val activity: HostFlutterActivity,
    messenger: BinaryMessenger,
    private val owner: HostOwner,
) : MethodChannel.MethodCallHandler {
    private val channel = MethodChannel(messenger, "phub/business/v1")
    private val store = HostSessionStore(activity)
    private val scope = HostAccountScope(owner.signedIn, store.load()?.loginId)
    private val auth = hostClientConfig.takeIf { it.configured }?.let {
        HostAuthClient(requireNotNull(it.authOrigin), it.authKey, store).also { client -> client.restore() }
    }
    @Volatile private var disposed = false
    private val chat = BusinessChat(activity, owner, ::sameOwner, auth)
    private val market = BusinessMarket(activity, owner, auth, ::current)
    private val webMarket = HostWebMarket(activity, owner, auth, ::current)
    private val inventory = BusinessInventory(activity.applicationContext, owner.local, scope.id)

    private val browser = MethodChannel(messenger, "phub/market-browser/v1")
    init {
        channel.setMethodCallHandler(this)
        browser.setMethodCallHandler { call, result ->
            if (call.method == "webMarket") dispatch(call, result, browserOnly = true)
            else result.notImplemented()
        }
    }

    // HostChannel watches account changes and synchronously disposes us on the main
    // thread. Check storage on both sides of each asynchronous operation.
    private fun current() = scope.active
    private fun sameOwner() = current() && store.load().let {
        scope.matches(it?.userId, it?.loginId) && store.activeLocalAccountId(it?.userId) == owner.local
    }

    private val localApps = FlutterLocalApps(activity, owner, ::sameOwner)
    private val settings = FlutterSettings(activity, owner, auth, ::sameOwner)
    private val accounts = FlutterAccount(activity, owner, auth, ::sameOwner)
    private val roleEditor = FlutterRoles(activity, owner, auth, ::sameOwner)
    private val manager = FlutterManagement(activity, owner, inventory, ::sameOwner, auth)
    private val scanner = FlutterScanner(activity, owner, auth, ::sameOwner)
    private val avatarPrefs = activity.getSharedPreferences("avatar-layout", Context.MODE_PRIVATE)
    @Volatile private var avatars = emptyMap<String, RoleAvatar>()

    private fun avatar(args: Map<*, *>): Map<String, Any> {
        val id = args["id"] as? String ?: throw BusinessFailure("invalid")
        val model = avatars[id] ?: throw BusinessFailure("unavailable")
        val key = "flutter:" + HostMediaFiles.digest(listOf(owner.local, id, model.revision).joinToString("\u0000"))
        val defaults = model.defaults
        if (args["action"] == "position") {
            require(args["key"] == model.revision)
            val pose = (args["position"] as? List<*>)?.map { (it as Number).toFloat() }
                ?: throw BusinessFailure("invalid")
            require(pose.size == 4 && pose[0] in 0f..1f && pose[1] in 0f..1f &&
                pose[2] in .55f..1.65f && pose[3] in setOf(0f, 1f))
            avatarPrefs.edit().putFloat("$key.x", pose[0]).putFloat("$key.y", pose[1])
                .putFloat("$key.size", pose[2]).putBoolean("$key.enabled", pose[3] == 1f).apply()
            return emptyMap()
        }
        require(args["action"] == "read")
        return mapOf("key" to model.revision, "live" to true, "scale" to defaults.scale.toDouble(),
            "motion" to defaults.motion.toDouble(), "position" to listOf(
                avatarPrefs.getFloat("$key.x", defaults.x).toDouble(),
                avatarPrefs.getFloat("$key.y", defaults.y).toDouble(),
                avatarPrefs.getFloat("$key.size", defaults.scale).toDouble(),
                if (avatarPrefs.getBoolean("$key.enabled", true)) 1.0 else 0.0))
    }

    fun registerPreviews(engine: io.flutter.embedding.engine.FlutterEngine) {
        roleEditor.registerPreview(engine)
        engine.platformViewsController.registry.registerViewFactory("phub/chat-avatar",
            object : io.flutter.plugin.platform.PlatformViewFactory(io.flutter.plugin.common.StandardMessageCodec.INSTANCE) {
                override fun create(context: Context, viewId: Int, args: Any?): io.flutter.plugin.platform.PlatformView {
                    val data = args as? Map<*, *>
                    val binding = avatars[data?.get("id") as? String]?.takeIf {
                        !disposed && sameOwner() && data?.get("key") == it.revision
                    }
                    val player = binding?.let { AvatarTexture(context, it) }
                    chat.avatar = player
                    return object : io.flutter.plugin.platform.PlatformView {
                        override fun getView() = player ?: android.view.View(context)
                        override fun dispose() {
                            if (chat.avatar === player) chat.avatar = null
                            player?.running = false
                        }
                    }
                }
            })
        scanner.registerPreview(engine)
    }
    private val profiles = profileRoutes(owner.signedIn != null, auth != null)

    private fun profileDetails(): Map<String, String> {
        if (profiles.isEmpty()) return emptyMap()
        val proxy = HostNetworkSettings.current(activity)
        // Localized presentation only. The proxy address and voice sample names stay native.
        val voice = chatVoice(activity, owner, auth)
        return mapOf(
            "profile.voice" to (voice.phub?.model ?: voice.mode.modelName),
            "profile.network" to tr(when {
                !proxy.enabled -> R.string.host_off
                proxy.available -> R.string.host_on
                else -> R.string.host_proxy_unavailable
            }),
        )
    }

    private suspend fun state(): Map<String, Any> {
        val roles = withContext(Dispatchers.IO) {
            val library = RoleLibrary(activity, owner.local)
            val cards = businessRoles(activity, owner)
            val available = mutableMapOf<String, RoleAvatar>()
            if (android.os.Process.is64Bit() && "arm64-v8a" in android.os.Build.SUPPORTED_ABIS) {
                for (card in cards) {
                    val model = runCatching { library.visibleAvatar(card.id) }.getOrNull()
                    if (model != null && model.manifest?.isFile == true) available[card.id] = model
                }
            }
            avatars = available
            cards.map {
                mapOf("id" to it.id, "name" to it.name, "description" to it.description, "editable" to true,
                    "avatarRevision" to available[it.id]?.revision.orEmpty())
            }
        }
        val session = store.load()
        val options = chat.state()
        val capabilities = buildSet {
            addAll(listOf("flutterPages", "nativeChatAvatar", "profileCache", "androidPlugins", "hostRoles", "roles", "role.create", "role.edit",
                "devices", "services", "apps.home", "apps.replays", "publicReplays"))
            if (hostClientConfig.releaseOrigin != null) add("role.directory")
            if (hostClientConfig.configured) add("apps.scan")
            add("permissions")
            add("localApps")
            addAll(listOf("sharedBle", "deviceList", "serviceList", "conversations", "threads", "newThread"))
            add("gameCompanion")
            addAll(profiles)
            addAll(market.capabilities())
            addAll(webMarket.capabilities())
            if (auth != null) add("login")
            addAll((options["capabilities"] as? List<*>)?.filterIsInstance<String>().orEmpty())
        }
        return options + mapOf(
            "localAppsOwner" to localApps.ownerKey,
            "storageKey" to HostMediaFiles.digest(owner.local),
            "chatDirectory" to activity.noBackupFilesDir.absolutePath,
            "scope" to scope.id, "roles" to roles, "signedIn" to (owner.signedIn != null),
            "name" to (session?.displayName ?: session?.email?.substringBefore('@')?.ifBlank { null } ?: "访客"),
            "appVersion" to BuildConfig.VERSION_NAME,
            "appearance" to HostEnvironment.appearance(activity),
            "language" to HostLanguage.selection(activity),
            "customReady" to withContext(Dispatchers.IO) { HostCustomModel(activity, owner.local).saved != null },
            "companionRole" to (activity.intent.getStringExtra("companionRole")
                ?.takeIf { activity.intent.getStringExtra("companionOwner") == (owner.signedIn ?: HOST_GUEST) }.orEmpty()),
            "profileDetails" to withContext(Dispatchers.IO) { profileDetails() },
            "capabilities" to capabilities.toList()
        )
    }

    private suspend fun signOut(): Boolean {
        if (owner.signedIn == null) throw BusinessFailure("unauthorized")
        scope.close()
        try {
            chat.dispose()
            market.dispose()
            webMarket.dispose()
            withContext(Dispatchers.IO) {
                if (store.load()?.userId != owner.signedIn) throw BusinessFailure("account_changed")
                if (auth != null) auth.signOut() else store.clear()
            }
            if (hostClientConfig.googleWebClientId != null) runCatching { clearGoogleSession(activity) }
            return true
        } finally {
            // A failed sign-out must not leave disposed providers behind on the current screen.
            if (!disposed && !activity.isFinishing && !activity.isDestroyed) activity.accountChanged()
        }
    }

    private fun replayPage(args: Map<*, *>): Map<String, Any?> {
        if (!sameOwner()) throw BusinessFailure("account_changed")
        val archive = HostAgentStore(activity, owner.local, "", "")
        val action = args["action"]
        if (action != "list") {
            val row = archive.replays().singleOrNull { it.game == args["id"] } ?: throw BusinessFailure("stale_entry")
            if (!sameOwner()) throw BusinessFailure("account_changed")
            val plan = HostCore.call("replayAction", org.json.JSONObject().put("action", action)
                .put("finished", true).put("also", args["also"] == true))
            when (plan.getString("next")) {
                "delete" -> archive.deleteReplay(row.game, plan.getBoolean("dropMemory"))
                "page" -> {
                    val page = HostCore.call("replay", org.json.JSONObject().put("events", row.steps)
                        .put("outcome", row.result).put("step", args["step"]))
                    val evidence = page.getJSONArray("evidence")
                    val cards = savedRoleCards(activity, owner.local).hostedRoles()
                    val memory = row.memoryPlan(cards, args)
                    val offers = memory.getJSONArray("offers")
                    val result = mutableMapOf<String, Any>("text" to page.getString("text"),
                        "step" to page.getInt("step"), "count" to page.getInt("count"),
                        "evidence" to List(evidence.length()) { evidence.getInt(it) },
                        "offers" to List(offers.length()) { index ->
                            val offer = offers.getJSONObject(index)
                            listOf("seat", "name", "text").associateWith { offer.getString(it) }
                        })
                    memory.optJSONObject("write")?.let { write ->
                        archive.confirmReplay(row, write) {
                            sameOwner() && cards == savedRoleCards(activity, owner.local).hostedRoles()
                        }
                        result["message"] = memory.getString("message")
                    }
                    return result
                }
                else -> throw BusinessFailure("invalid")
            }
        }
        return mapOf("items" to archive.replays().map {
            mapOf("id" to it.game, "title" to it.title, "created" to it.created, "watch" to it.watch,
                "label" to it.result.optString("label", "已完成"), "hasMemories" to it.hasMemories)
        })
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) =
        dispatch(call, result, browserOnly = false)

    private fun dispatch(call: MethodCall, result: MethodChannel.Result, browserOnly: Boolean) {
        val args = call.arguments as? Map<*, *> ?: emptyMap<Any, Any>()
        val session = store.load()
        if (!scope.accepts(session?.userId, call.method, args["scope"], session?.loginId)) {
            return result.error("account_changed", null, null)
        }
        activity.lifecycleScope.launch {
            try {
                val value: Any = if (browserOnly) webMarket.call(args) else when (call.method) {
                    "state" -> state()
                    "localApps.open" -> localApps.open(args)
                    "hostAvatar" -> avatar(args)
                    "logout" -> signOut()
                    "hostScanner" -> scanner.call(args)
                    "hostAccount" -> accounts.call(args)
                    "hostRoles" -> roleEditor.call(args)
                    "hostSettings" -> settings.call(args)
                    "hostManagement" -> if (args["page"] == "apps.replays") {
                        withContext(Dispatchers.IO) { replayPage(args) }
                    } else manager.call(args)
                    "services" -> withContext(Dispatchers.IO) {
                        if (!sameOwner()) throw BusinessFailure("account_changed")
                        inventory.services()
                    }
                    "installedIcons", "market", "openPrivate", "download", "downloads", "remove" -> market.call(call.method, args)
                    "roleData", "modelAccess", "cancel", "stopVoice", "speakText",
                    "pickChatImage", "discardChatImage", "settings", "installModel" ->
                        chat.call(call.method, args)
                    else -> return@launch result.notImplemented()
                }
                if (!disposed) {
                    if (sameOwner() || call.method == "logout") result.success(value)
                    else result.error("account_changed", null, null)
                }
            } catch (error: Exception) {
                if (disposed) return@launch
                val code = when (error) {
                    is BusinessFailure -> error.code
                    is HostAuthMissingException, is HostAuthHttpException -> "unauthorized"
                    is HostNetworkException, is IOException -> "offline"
                    is IllegalArgumentException -> "invalid"
                    is CancellationException -> "cancelled"
                    else -> "failed"
                }
                result.error(if (sameOwner()) code else "account_changed", null, null)
            }
        }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        scope.close()
        browser.setMethodCallHandler(null)
        channel.setMethodCallHandler(null)
        scanner.dispose()
        settings.dispose()
        roleEditor.dispose()
        manager.dispose()
        chat.dispose()
        market.dispose()
        webMarket.dispose()
    }
}
