package com.mydeepdesign.phub

import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One instance per engine. No caller-supplied accounts, filesystem paths or document URIs. */
internal class FlutterSettings(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val auth: HostAuthClient?,
    private val current: () -> Boolean,
) : DefaultLifecycleObserver {
    private val prep = DownloadPrep(activity, ::checkOwner)
    private val prefs = activity.getSharedPreferences("chat-settings", 0)
    private val engineKey = "rig-engine-${owner.local}"
    private val sessions = HostSessionStore(activity)
    private var pending: CompletableDeferred<Uri?>? = null
    private var speaker: HostVoicePlayer? = null
    private var probe: HostCloudVoice? = null
    private var online: Boolean? = null
    private var playing = false
    private var voiceError: String? = null
    private val playback = AndroidMediaSessions(activity,::checkOwner)
    @Volatile private var speechDownload: HostChatCall? = null
    @Volatile private var speechFailed = false
    private var modelJob: Job? = null
    private var speedCall: HostChatCall? = null
    @Volatile private var progress = 0
    @Volatile private var failure = false
    @Volatile private var speed: LocalSpeed? = null
    @Volatile private var disposed = false
    private var busy = false
    private val cloudAvailable = auth != null && owner.signedIn != null
    private val refreshing = mutableSetOf<String>()
    private val picker = activity.activityResultRegistry.register(
        "phub-settings-" + java.util.UUID.randomUUID(), ActivityResultContracts.OpenDocument()
    ) { uri -> pending?.complete(uri) }

    init { activity.lifecycle.addObserver(this) }

    private fun checkOwner() {
        if (disposed || !current() || sessions.load()?.userId != owner.signedIn) {
            throw BusinessFailure("account_changed")
        }
    }

    private suspend fun pick(mime: String): Uri {
        if (pending != null) throw BusinessFailure("busy")
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED) throw BusinessFailure("foreground_required")
        val result = CompletableDeferred<Uri?>()
        pending = result
        try {
            picker.launch(arrayOf(mime))
            val uri = result.await() ?: throw BusinessFailure("cancelled")
            checkOwner()
            require(uri.scheme == "content")
            return uri
        } finally {
            pending = null
        }
    }

    override fun onStop(owner: LifecycleOwner) { stopPreview(); prep.cancel(); playback.detach() }

    private fun stopPreview() {
        speaker?.stop()
        playing = false
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        prep.cancel()
        activity.lifecycle.removeObserver(this)
        pending?.cancel()
        picker.unregister()
        speaker?.shutdown()
        probe?.shutdown()
        playback.release()
        speechDownload?.cancel()
        speedCall?.cancel()
        modelJob?.cancel()
    }

    suspend fun call(args: Map<*, *>): Map<String, Any?> {
        checkOwner()
        val page = args.string("page")
        val action = args.string("action")
        if (page == "profile.videos" && action in setOf("events","command","watch","close")) {
            return playback.handle(action,args)
        }
        if ((page == "profile.api" && action in setOf("save","clear")) ||
            (page == "profile.model" && action in setOf("select","cloud"))) {
            prep.cancel()
            playback.revoke()
        }
        if (page == "profile.videos" && action == "speechInstall") {
            if (!VideoPrepAgent.available) throw BusinessFailure("unavailable")
            if (speechDownload != null) throw BusinessFailure("busy")
            val download = HostChatCall()
            speechDownload = download
            speechFailed = false
            activity.lifecycleScope.launch(Dispatchers.IO) {
                try {
                    checkOwner()
                    VideoPrepAgent.models(activity, download)
                } catch (e: Exception) {
                    speechFailed = !download.isCancelled
                } finally {
                    speechDownload = null
                }
            }
        }
        if (page == "profile.videos" && action == "speechCancel") speechDownload?.cancel()
        // Catalog I/O must not prevent selecting cached rows, polling or stopping a preview.
        if (action == "cloudList" && page in setOf("profile.model", "profile.voice")) {
            if (!refreshing.add(page)) throw BusinessFailure("busy")
            try {
                return withContext(Dispatchers.IO) { refreshCatalog(page == "profile.voice") }.also { checkOwner() }
            } finally { refreshing.remove(page) }
        }
        if (busy) throw BusinessFailure("busy")
        busy = true
        try {
            val uri = if (action == "import") when (page) {
                "profile.voice" -> pick("audio/*")
                "profile.lexicon", "profile.model", "profile.videos" -> pick("*/*")
                else -> throw BusinessFailure("invalid")
            } else null
            return withContext(Dispatchers.IO) {
                checkOwner()
                when (page) {
                    "profile.appearance" -> {
                        if (action == "set") {
                            val value = args.string("value")
                            require(value in listOf("auto", "light", "dark"))
                            HostEnvironment.saveAppearance(activity, value)
                        } else require(action == "read")
                        mapOf("value" to HostEnvironment.appearance(activity))
                    }
                    "profile.language" -> {
                        if (action == "set") {
                            val value = args.string("value")
                            require(value in listOf("", "zh", "en"))
                            check(activity.getSharedPreferences("host-language", 0).edit().putString("language", value).commit())
                            HostLanguage.initialize(activity)
                        } else require(action == "read")
                        mapOf("value" to HostLanguage.selection(activity))
                    }
                    "profile.storage" -> {
                        val cache = HostMediaCache.get(activity)
                        if (action == "clear") cache.clear(HostMediaCache.Section.valueOf(args.string("id")))
                        else require(action == "read")
                        val usage = cache.usage()
                        mapOf("IMAGES" to usage.images, "FILES" to usage.other,
                            "STREAM" to usage.stream, "ALL" to usage.total)
                    }
                    "profile.lexicon" -> {
                        val store = HostLexiconStore(activity, owner.local)
                        var badRow: Int? = null
                        val access = CompanionAccess(owner.local)
                        val choices = activity.getSharedPreferences(COMPANION_PREFS, 0)
                        val roles = savedRoleCards(activity, owner.local).map { it.id }
                        val games = HostCatalog(activity, owner).read().filter {
                            it.kind == HostAppKind.GAME && it.source != HostCatalog.Source.PREVIEW && it.available
                        }.distinctBy { it.appId }.associateBy { it.handle(owner) }
                        checkOwner()
                        when (action) {
                            "setCompanionAllowed" -> access.setAllowed(choices, args.boolean("allowed"))
                            "selectCompanion" -> {
                                val id = args.string("id")
                                val app = if (args.containsKey("entryId")) games[args.string("entryId")]
                                    ?: throw BusinessFailure("invalid") else null
                                require(id in roles || (app != null && id.isEmpty()))
                                val key = if (app == null) access.defaultRole else access.key(app.appId)
                                check(choices.edit().putString(key, id.ifEmpty { null }).commit())
                            }
                            "set" -> store.setEnabled(args.boolean("enabled"))
                            "import" -> try { store.install(requireNotNull(uri)) }
                                catch (e: LexiconCsv.BadRow) { badRow = e.number }
                            "remove" -> store.remove()
                            else -> require(action == "read")
                        }
                        mapOf("enabled" to store.enabled(), "count" to store.keywordCount(), "badRow" to badRow,
                            "companionAllowed" to access.allowed(access.revision(choices)),
                            "companionRoleIds" to roles, "companionDefault" to true,
                            "companionRole" to access.preferred(null, choices.getString(access.defaultRole, null), roles),
                            "companionApps" to games.map { (entryId, game) ->
                                val roleId = choices.getString(access.key(game.appId), null)?.takeIf { it in roles }
                                mapOf("entryId" to entryId, "title" to game.title, "roleId" to roleId.orEmpty())
                            })
                    }
                    "profile.network" -> networkSettings(activity, action, args)
                    "profile.api" -> api(action, args)
                    "profile.model" -> model(action, args, uri)
                    "profile.voice" -> voice(action, args, uri)
                    "profile.videos" -> videoSettings(activity, owner.local,
                        if (action == "speechInstall" || action == "speechCancel") "read" else action,
                        args, uri, prep, playback, ::videoTarget).let { data ->
                            if ("progress" in data) data
                            else data + ("speechModel" to mapOf("downloading" to (speechDownload != null), "failed" to speechFailed))
                        }
                    else -> throw BusinessFailure("invalid")
                }
            }.also { checkOwner() }
        } finally { busy = false }
    }

    private fun videoTarget(): VideoTarget? {
        if (!VideoPrepAgent.available) return null
        val user = owner.signedIn
        val modelKey = "model-${owner.local}"
        val engine = prefs.getString(engineKey, null)
        if (engine == "cloud" && user != null && auth != null) {
            val model = prefs.getString(modelKey, null)
            return VideoTarget("${model ?: "自动选择"} · PHub 云端") { call, body ->
                checkOwner()
                check(!call.isCancelled && prefs.getString(engineKey,null) == engine && prefs.getString(modelKey,null) == model)
                auth.forUser(user) { token ->
                    checkOwner()
                    HostNewApi.shared.video(token,model,call,body)
                }
            }
        }
        val saved = HostCustomModel(activity,owner.local).saved ?: return null
        return VideoTarget("${saved.model} · ${saved.url.host}") { call, body ->
            checkOwner()
            val current = requireNotNull(HostCustomModel(activity,owner.local).saved)
            check(!call.isCancelled && current.url == saved.url && current.model == saved.model && current.key == saved.key)
            VideoPrepAgent.request(current,call,body)
        }
    }

    private fun api(action: String, args: Map<*, *>): Map<String, Any?> {
        val custom = HostCustomModel(activity, owner.local)
        val search = RigSearch(activity, owner.local)
        var error: String? = null
        when (action) {
            "search" -> error = search.save(args.string("searchAddress"), args.boolean("searchEnabled"))
            "save" -> {
                error = custom.save(args.string("address").trim(), args.string("model"), args.string("secret"))
                if (error == null) check(prefs.edit().putString(engineKey, "custom").commit())
            }
            "clear" -> {
                custom.clear()
                if (prefs.getString(engineKey, null) == "custom") check(prefs.edit().putString(engineKey, "local").commit())
            }
            else -> require(action == "read")
        }
        return mapOf("address" to custom.saved?.url?.toString(), "model" to custom.saved?.model,
            "enabled" to (prefs.getString(engineKey, null) == "custom" && custom.saved != null), "legacy" to custom.hasLegacy, "error" to error) + search.settings()
    }

    private fun catalog(voice: Boolean): CloudCatalog {
        val user = owner.signedIn
        val raw = if (user != null && auth != null) prefs.getString(CloudCatalog.key(user, voice), null) else null
        return CloudCatalog.decode(raw)
    }

    private fun refreshCatalog(voice: Boolean): Map<String, Any> {
        val user = owner.signedIn ?: throw BusinessFailure("unauthorized")
        val client = auth ?: throw BusinessFailure("unauthorized")
        val api = HostNewApi.shared
        val rows = client.forUser(user) { token ->
            checkOwner()
            api.cloudModels(token, voice)
        }
        checkOwner()
        val now = System.currentTimeMillis()
        val fresh = CloudCatalog(rows, now)
        prefs.edit().putString(CloudCatalog.key(user, voice), fresh.encode()).apply()
        return fresh.snapshot(now)
    }

    private var operation: String? = null
    private var workingOn: String? = null

    private suspend fun model(action: String, args: Map<*, *>, uri: Uri?): Map<String, Any?> {
        val custom = HostCustomModel(activity, owner.local)
        val key = "model-${owner.local}"
        val localModels = LocalFiles.models
        val account = owner.signedIn
        if (modelJob?.isCompleted == false && action !in listOf("read","cancel")) throw BusinessFailure("busy")
        when (action) {
            "cloud" -> {
                if (account == null || auth == null) throw BusinessFailure("unauthorized")
                val choice = HostCore.call("chatChoice",org.json.JSONObject().put("save",true)
                    .put("model",args.string("id")).put("ids",org.json.JSONArray(catalog(false).models.map { it.first })))
                require(!choice.has("deny"))
                val id = choice.opt("selection") as? String
                check(custom.selectCustom(false))
                check(prefs.edit().putString(key, id).putString(engineKey, "cloud").commit())
            }
            "cancel" -> {
                speedCall?.cancel()
                modelJob?.cancel()
            }
            "refresh" -> CompanionUpdates.refresh(activity)
            "download", "import", "delete", "select", "benchmark" -> {
                if (!LocalFiles.supported(activity)) throw BusinessFailure("unavailable")
                val item = localModels.firstOrNull { it.name == args["id"] } ?: throw BusinessFailure("invalid")
                val files = listOfNotNull(item, item.projector)
                when (action) {
                    "delete" -> {
                        require(item != custom.local)
                        files.forEach { val file = it.file(activity); if (file.exists()) check(file.delete()) }
                    }
                    "select" -> {
                        check(item.verified(item.file(activity)))
                        checkOwner()
                        check(custom.selectLocal(item))
                        check(prefs.edit().putString(engineKey, "local").commit())
                    }
                    else -> {
                        val part = if (args["vision"] == true) requireNotNull(item.projector) else item
                        val targets = if (uri == null && part == item) files else listOf(part)
                        speedCall = if (action == "benchmark") HostChatCall() else null
                        failure = false
                        speed = null
                        progress = 0
                        operation = action
                        workingOn = item.name
                        modelJob = activity.lifecycleScope.launch(Dispatchers.IO) {
                            try {
                                checkOwner()
                                if (action == "benchmark") {
                                    val file = item.file(activity)
                                    val call = requireNotNull(speedCall)
                                    check(item.verified(file) { !call.isCancelled })
                                    speed = LocalEngine.benchmark(file, call)
                                } else {
                                    val total = targets.sumOf { it.size }
                                    var done = 0L
                                    for (target in targets) {
                                        checkOwner()
                                        target.install(activity, uri) {
                                            if (disposed || !current()) throw CancellationException()
                                            progress = ((done * 100 + target.size * it) / total).toInt()
                                        }
                                        done += target.size
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                failure = speedCall?.isCancelled != true
                            } catch (_: LinkageError) {
                                failure = true
                            }
                        }
                    }
                }
            }
            else -> require(action == "read")
        }
        val engine = prefs.getString(engineKey, "local")
        val models = LocalFiles.models
        val local = if (engine == "local") custom.dialogueWeight(activity) else null
        return mapOf(
            "local" to local?.name, "engine" to engine, "supported" to LocalFiles.supported(activity),
            "models" to models.map { item ->
                mapOf("name" to item.name, "title" to item.title, "description" to item.description,
                    "bytes" to item.size, "ready" to item.ready(activity), "vision" to item.projector?.ready(activity))
            },
            "cloud" to (auth != null && account != null), "selected" to prefs.getString(key, null),
            "operation" to operation, "workingOn" to workingOn, "working" to (modelJob?.isCompleted == false),
            "progress" to progress, "failed" to failure, "speed" to speed?.let {
                mapOf("rate" to it.tokensPerSecond, "firstMs" to it.firstMs, "count" to it.count)
            }) + catalog(false).snapshot(System.currentTimeMillis())
    }

    private suspend fun voice(action: String, args: Map<*, *>, uri: Uri?): Map<String, Any?> {
        val saved = chatVoice(activity, owner, auth)
        fun choose(choice: VoiceChoice) {
            checkOwner()
            require(choice.pack.installed(activity))
            val edit = prefs.edit().putString("meloStyle", choice.key)
            owner.signedIn?.let { edit.remove(cloudVoiceKey(it)) }
            check(edit.commit())
        }
        withContext(Dispatchers.Main.immediate) {
            checkOwner()
            if (action != "read") {
                stopPreview()
                voiceError = null
            }
            if (probe == null && action != "stop") probe = HostCloudVoice(activity) { online = it }
        }
        when (action) {
            "cloud" -> {
                val user = owner.signedIn ?: throw BusinessFailure("unauthorized")
                val id = args.string("id")
                require(catalog(true).contains(id))
                checkOwner()
                check(prefs.edit().putString(cloudVoiceKey(user), id).commit())
            }
            "select", "download", "cancel" -> {
                val mode = VoiceStyle.valueOf(args.string("id"))
                val pack = mode.pack
                when (action) {
                    "select" -> {
                        if (mode == VoiceStyle.CLOUD && online != true) throw BusinessFailure("unavailable")
                        val sample = (args["sample"] as? String)?.let { id ->
                            VoiceSamples.list(activity).firstOrNull { it.id == id } ?: throw BusinessFailure("invalid")
                        }
                        choose(VoiceChoice(mode, sample))
                    }
                    "download" -> pack.start(activity)
                    "cancel" -> pack.cancel()
                }
            }
            "import" -> {
                require(saved.pack == neuTtsPack)
                val sample = VoiceSamples.importAudio(activity, requireNotNull(uri), args.string("name"), args.string("transcript"))
                choose(VoiceChoice(saved.mode, sample))
            }
            "delete" -> {
                val sample = VoiceSamples.list(activity).firstOrNull { it.id == args["id"] }
                    ?: throw BusinessFailure("invalid")
                VoiceSamples.remove(activity, sample)
                if (saved.sample == sample) choose(VoiceChoice(saved.mode))
            }
            "preview" -> withContext(Dispatchers.Main.immediate) {
                checkOwner()
                if (activity.lifecycle.currentState != Lifecycle.State.RESUMED) throw BusinessFailure("foreground_required")
                if (saved.mode == VoiceStyle.CLOUD && saved.phub == null && online != true) throw BusinessFailure("unavailable")
                val player = speaker ?: HostVoicePlayer(activity).also { speaker = it }
                player.problemListener = { voiceError = it; playing = false }
                playing = true
                player.speak(saved.mode.previewText, saved) { playing = false }
            }
            "stop", "read" -> Unit
            else -> throw BusinessFailure("invalid")
        }
        val active = chatVoice(activity, owner, auth)
        val voices = catalog(true)
        val selected = active.phub?.model
        val label = voices.models.firstOrNull { it.first == selected }?.second ?: selected ?: active.label
        return mapOf("mode" to (if (selected == null) active.mode.name else "PHUB"),
            "cloud" to cloudAvailable, "selected" to selected, "label" to label, "sample" to active.sample?.id,
            "online" to online, "playing" to playing, "error" to voiceError,
            "samples" to VoiceSamples.list(activity).map { mapOf("id" to it.id, "name" to it.name) },
            "voices" to VoiceStyle.entries.filter { it != VoiceStyle.NEUTTS || NeuTts.supported }.map { mode ->
                val download = mode.pack.state.value
                mapOf("id" to mode.name, "title" to mode.modelName, "label" to mode.label,
                    "installed" to mode.pack.installed(activity), "status" to download.label,
                    "downloading" to download.active, "sample" to (mode.pack == neuTtsPack))
            }) + voices.snapshot(System.currentTimeMillis())
    }
}

private fun Map<*, *>.string(key: String) = this[key] as? String ?: throw BusinessFailure("invalid")
private fun Map<*, *>.boolean(key: String) = this[key] as? Boolean ?: throw BusinessFailure("invalid")
