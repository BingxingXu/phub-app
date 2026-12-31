package com.mydeepdesign.phub

import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Only files selected by the native model catalog may be handed to Rust. */
internal fun LocalFiles.verifiedAccess(file: File, projectorFile: File?): Map<String, String> {
    if (!verified(file)) throw BusinessFailure("model_missing")
    return buildMap {
        put("path", file.absolutePath)
        put("profile", when {
            isCompanion -> "companion"
            this@verifiedAccess == LocalFiles.miniCPM -> "mini"
            else -> "qwen"
        })
        if (projectorFile != null) {
            if (projector?.verified(projectorFile) != true) throw BusinessFailure("vision_missing")
            put("projector", projectorFile.absolutePath)
        }
    }
}

/** Private home chat fields. Intentionally separate from the game role projection. */
internal fun HostCharacter.chatRoleData(edit: String?): Map<String, Any> = mapOf(
    "role" to id, "name" to name, "description" to description, "original" to persona,
    "prompt" to edit.orEmpty(), "greeting" to greeting,
    "scenario" to scenario, "scenarioEdit" to scenarioEdit,
)

/** Owned by one native business-channel generation. Never accept an account from Dart. */
internal class BusinessChat(
    private val activity: ComponentActivity,
    private val owner: HostOwner,
    private val current: () -> Boolean,
    private val auth: HostAuthClient?,
) : DefaultLifecycleObserver {
    private val account = owner.local
    private val sessions = HostSessionStore(activity)
    private val cloud = owner.signedIn != null && hostClientConfig.configured && auth != null
    private val player = HostVoicePlayer(activity)
    private val preferences = activity.getSharedPreferences("chat-settings", 0)
    private val engineKey = "rig-engine-$account"
    private val voiceKey = "rig-voice-$account"
    private class AccessRequest(val id: String, val call: HostChatCall = HostChatCall()) {
        val settled = CompletableDeferred<Unit>()
    }
    private data class Model(val spec: LocalFiles, val file: File)
    // Only a system-picked image can enter a vision turn. Never accept a file
    // name or bytes from Dart, and never move this draft between roles or engines.
    private data class Photo(val role: String, val engine: String, val jpeg: ByteArray, val token: String = UUID.randomUUID().toString())
    @Volatile private var attachment: Photo? = null
    private var picking: CompletableDeferred<android.net.Uri?>? = null
    private val picker = activity.activityResultRegistry.register(
        "phub.chat.photo." + UUID.randomUUID(), PickVisualMedia(),
    ) { picking?.complete(it) }

    private suspend fun pick(args: Map<*, *>): Map<String, Any> {
        requireIdle()
        if (picking != null) throw BusinessFailure("busy")
        val answer = CompletableDeferred<android.net.Uri?>()
        picking = answer
        try {
            val (roleId, selected) = withContext(Dispatchers.IO) {
                role(args).id to engine()
            }
            checkOwner()
            picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
            val uri = answer.await() ?: return emptyMap()
            if (uri.scheme != "content") throw BusinessFailure("invalid")
            val photo = withContext(Dispatchers.IO) {
                checkOwner()
                if (roleId != role(args).id || engine() != selected) throw BusinessFailure("invalid")
                Photo(roleId, selected, loadChatImage(activity, uri, remote = selected != "local").jpeg)
            }
            requireIdle()
            checkOwner()
            attachment = photo
            return mapOf("token" to photo.token, "bytes" to photo.jpeg)
        } finally { picking = null }
    }

    private val recorder = ChatRecorder(activity)
    private var active: AccessRequest? = null
    private val settingsLock = Mutex()
    var avatar: AvatarTexture? = null
        set(value) {
            if (field !== value) field?.running = false
            field = value
            value?.running = !disposed && activity.lifecycle.currentState == Lifecycle.State.RESUMED
        }
    private var replay: CompletableDeferred<Boolean>? = null
    @Volatile private var disposed = false

    init { activity.lifecycle.addObserver(this) }

    private fun valid() = !disposed && current()
    private fun checkOwner() {
        if (!valid()) throw BusinessFailure("account_changed")
    }

    /** Never fall back to a remote model when a local selection is unavailable. */
    private fun engine(): String = preferences.getString(engineKey, null) ?: "local"

    private fun installed(): Model? {
        if (LocalFiles.supported(activity)) {
            val chosen = HostCustomModel(activity).local
            val available = chosen ?: LocalFiles.models.firstOrNull { it.ready(activity) }
            if (available != null && available.ready(activity)) {
                return Model(available, available.file(activity))
            }
        }
        // The isolated integration package may receive the pinned model over USB.
        // The same full digest check is required before either path can infer.
        if (BuildConfig.DEBUG && activity.packageName in setOf(
                "com.mydeepdesign.phub.community.minigametest",
                "com.mydeepdesign.phub.community.rigchat.minigametest")) {
            val test = File(activity.cacheDir, "rig-qw08.gguf")
            if (test.length() == LocalFiles.qwen.size) return Model(LocalFiles.qwen, test)
        }
        return null
    }

    suspend fun state(): Map<String, Any> = withContext(Dispatchers.IO) {
        checkOwner()
        val local = installed()
        val engine = engine()
        val custom = HostCustomModel(activity, owner.local).saved
        mapOf(
            "engine" to engine,
            "models" to mapOf(
                "local" to local?.spec?.description.orEmpty(),
                "custom" to custom?.model.orEmpty(),
                "cloud" to preferences.getString("model-$account", null).orEmpty(),
            ),
            "customReady" to (custom != null),
            "cloudReady" to cloud,
            "localReady" to (local != null),
            "voice" to preferences.getBoolean(voiceKey, true),
            "capabilities" to buildList {
                add("voice")
                add("replayVoice")
                add("recordChatVoice")
                add("chatScene")
                add("allConversations")
                add("pickChatImage")
                if (LocalFiles.supported(activity)) add("modelInstall")
            },
        )
    }

    private fun role(args: Map<*, *>): HostCharacter {
        if (args.containsKey("thread")) throw BusinessFailure("invalid")
        val id = args["role"] as? String ?: throw BusinessFailure("invalid")
        return businessRoles(activity, owner).firstOrNull { it.id == id } ?: throw BusinessFailure("invalid")
    }

    private fun requireIdle() {
        if (active != null) throw BusinessFailure("busy")
    }

    private fun stop() {
        avatar?.speechPose = null
        val previous = replay
        replay = null
        player.onPlaybackStart = null
        player.onPlaybackEnd = null
        player.problemListener = null
        player.stop()
        previous?.complete(false)
    }

    private fun localSpeaker(role: String): VoiceChoice {
        // Even if the user's automatic voice is online, a manual replay stays on device.
        val local = VoiceChoice.role(activity, account, role)
            ?.takeIf { it.mode != VoiceStyle.CLOUD && it.pack.installed(activity) }
        val choice = local ?: VoiceChoice.saved(activity).takeUnless { it.mode == VoiceStyle.CLOUD }
            ?: VoiceChoice(VoiceStyle.LTVOX)
        if (!choice.pack.installed(activity)) throw BusinessFailure("unavailable")
        if (!choice.mode.supportsSamples || local?.sample != null) return choice
        val hash = RoleMedia.voice(activity, account, role) ?: return choice
        return choice.copy(reference = RoleReference(account, role, hash))
    }

    private suspend fun speakText(args: Map<*, *>): Boolean {
        requireIdle()
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED) throw BusinessFailure("foreground_required")
        stop()
        // Reserve before the IO hop so stop, replacement and onPause also cancel a pending lookup.
        val done = CompletableDeferred<Boolean>()
        replay = done
        try {
            val text = (args["text"] as? String)?.takeIf { it.isNotBlank() && it.length <= 128_000 }
                ?: throw BusinessFailure("invalid")
            val choice = withContext(Dispatchers.IO) {
                val roleId = role(args).id
                // A manual replay must never transmit stored text to a cloud voice.
                if (args["replay"] == true) localSpeaker(roleId)
                else VoiceChoice.role(activity, account, roleId)?.takeIf { it.pack.installed(activity) }
                    ?: chatVoice(activity, owner, auth)
            }
            if (replay !== done || activity.lifecycle.currentState != Lifecycle.State.RESUMED) return false
            checkOwner()
            if (sessions.load()?.userId != owner.signedIn) throw BusinessFailure("account_changed")
            // HostVoicePlayer.speak's finished callback also runs on stop and synthesis
            // failure. Only an actual playback start followed by playback end is success.
            var started = false
            player.onPlaybackStart = { started = true; avatar?.speechPose = player.speechPose() }
            player.problemListener = { done.completeExceptionally(BusinessFailure("unavailable")) }
            player.onPlaybackEnd = {
                if (started) done.complete(true)
                else done.completeExceptionally(BusinessFailure("unavailable"))
            }
            player.speak(text, choice)
            return done.await()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (replay !== done) return false
            throw (error as? BusinessFailure ?: BusinessFailure("unavailable"))
        } catch (_: LinkageError) {
            throw BusinessFailure("unavailable")
        } finally {
            if (replay === done) stop()
        }
    }

    // Keep the current GL model and frame while the platform view is attached.
    override fun onResume(owner: LifecycleOwner) {
        if (!disposed) avatar?.running = true
    }

    override fun onPause(owner: LifecycleOwner) {
        avatar?.running = false
        recorder.cancel()
        stop()
    }

    override fun onStop(owner: LifecycleOwner) = stop()

    fun dispose() {
        if (disposed) return
        disposed = true
        avatar = null
        picking?.cancel()
        picker.unregister()
        recorder.dispose()
        attachment = null
        active?.call?.cancel()
        stop()
        activity.lifecycle.removeObserver(this)
        player.shutdown()
    }

    suspend fun call(method: String, args: Map<*, *>): Any {
        checkOwner()
        return try {
            when (method) {
                "startRecording" -> {
                    requireIdle()
                    stop()
                    withContext(Dispatchers.IO) { role(args) }
                    checkOwner()
                    recorder.start()
                }
                "recordingLevel" -> recorder.level()
                "finishRecording" -> recorder.finish()
                "cancelRecording" -> { recorder.cancel(); true }
                "roleData" -> withContext(Dispatchers.IO) { roleData(args) }
                "modelAccess" -> modelAccess(args)
                "speakText" -> speakText(args)
                "pickChatImage" -> pick(args)
                "discardChatImage" -> {
                    if (args["token"] == attachment?.token) attachment = null
                    true
                }
                "cancel" -> {
                    val id = args["requestId"] as? String ?: throw BusinessFailure("invalid")
                    active?.takeIf { it.id == id }?.let { request ->
                        request.call.cancel()
                        request.settled.await()
                    }
                    true
                }
                "stopVoice" -> { stop(); true }
                "settings" -> settingsLock.withLock {
                    if (args.containsKey("engine")) requireIdle()
                    val enabled = args["voice"] as? Boolean
                    if (enabled == false) stop()
                    withContext(Dispatchers.IO) {
                        checkOwner()
                        val next = args["engine"]
                        val voice = args["voice"]
                        if (voice != null && voice !is Boolean) throw BusinessFailure("invalid")
                        if (next != null) {
                            when (next) {
                                "local" -> Unit
                                "cloud" -> if (!cloud) throw BusinessFailure("unauthorized")
                                "custom" -> if (HostCustomModel(activity, owner.local).saved == null) throw BusinessFailure("unavailable")
                                else -> throw BusinessFailure("invalid")
                            }
                            if (!preferences.edit().putString(engineKey, next as String).commit()) {
                                throw BusinessFailure("failed")
                            }
                        }
                        if (voice is Boolean) preferences.edit().putBoolean(voiceKey, voice).apply()
                    }
                    true
                }
                "installModel" -> {
                    requireIdle()
                    withContext(Dispatchers.IO) {
                        if (!LocalFiles.supported(activity)) {
                            throw BusinessFailure("unavailable")
                        }
                        val spec = LocalFiles.qwen
                        spec.install(activity, null) { checkOwner() }
                        if (!spec.verified(spec.file(activity))) throw BusinessFailure("failed")
                        checkOwner()
                        if (!HostCustomModel(activity).selectLocal(spec)) throw BusinessFailure("failed")
                        preferences.edit().putString(engineKey, "local").apply()
                    }
                    true
                }
                else -> throw BusinessFailure("invalid")
            }.also { checkOwner() }
        } catch (_: HostChatCancelledException) {
            throw BusinessFailure("cancelled")
        } catch (_: HostChatInputException) {
            throw BusinessFailure("invalid")
        } catch (_: HostAuthMissingException) {
            throw BusinessFailure("unauthorized")
        } catch (_: HostNetworkException) {
            throw BusinessFailure("offline")
        } catch (_: IOException) {
            throw BusinessFailure("offline")
        } catch (_: UnsatisfiedLinkError) {
            throw BusinessFailure("unavailable")
        }
    }

    private fun selectedEngine(args: Map<*, *>): String {
        val selected = engine()
        if (args["engine"] != selected) throw HostChatCancelledException()
        return selected
    }

    private fun revision(card: HostCharacter, edit: String?): String =
        HostServicePolicy.sha256Hex(org.json.JSONObject(card.chatRoleData(edit)).toString().toByteArray())

    private fun roleData(args: Map<*, *>): Map<String, Any> {
        checkOwner()
        val card = role(args)
        val selected = selectedEngine(args)
        val photo = args["attachment"]?.let { token ->
            attachment?.takeIf { it.token == token && it.role == card.id && selected == it.engine }
                ?: throw BusinessFailure("invalid")
        }
        if ((args["hasImage"] == true) != (photo != null)) throw BusinessFailure("invalid")
        val edit = rolePromptEdit(activity, account, card.id)
        val lexicon = if (photo == null) HostLexiconStore(activity, account).active() else null
        val memories = if (account == HOST_GUEST) emptyList() else {
            checkExperienceOwner(account, sessions.load()?.userId)
            experiencePayload(HostChatLimits.SCOPE_HOME, runCatching {
                HostAgentStore(activity, account, "", "").approvedForHome(card.id)
            }.getOrDefault(emptyList()))
        }
        checkOwner()
        return card.chatRoleData(edit).toMutableMap().apply {
            put("revision", revision(card, edit))
            put("engine", selected)
            put("searchUrl", RigSearch(activity, account).searchUrl())
            put("memories", memories)
            if (lexicon != null) put("keywords", lexicon.custom)
            if (photo != null) put("jpeg", photo.jpeg)
        }
    }

    private suspend fun modelAccess(args: Map<*, *>): Map<String, String> {
        requireIdle()
        val id = (args["requestId"] as? String)?.takeIf { it.length in 1..128 }
            ?: throw BusinessFailure("invalid")
        val request = AccessRequest(id)
        active = request
        try {
            return withContext(Dispatchers.IO) {
                val selected = preferences.getString("model-$account", null)
                fun verify() {
                    checkOwner()
                    if (request.call.isCancelled) throw HostChatCancelledException()
                    if (HostOwner.read(activity) != owner) throw BusinessFailure("account_changed")
                    if (selectedEngine(args) == "cloud" && selected != preferences.getString("model-$account", null)) {
                        throw HostChatCancelledException()
                    }
                    val current = role(args)
                    if (args["revision"] != revision(current, rolePromptEdit(activity, account, current.id))) {
                        throw HostChatCancelledException()
                    }
                }
                verify()
                val plan = HostCore.call("modelAccess", org.json.JSONObject()
                    .put("requested", args["engine"]).put("engine", engine())
                    .put("role", role(args).id).put("signedIn", cloud)
                    .put("model", selected)
                    .put("refresh", args["refresh"] == true))
                if (plan.has("deny")) throw BusinessFailure(plan.getString("deny"))
                val result = if (plan.getString("source") == "local") {
                    val model = installed() ?: throw BusinessFailure("model_missing")
                    val projector = if (args["hasImage"] == true)
                        model.spec.projector?.file(activity) ?: throw BusinessFailure("vision_missing")
                    else null
                    model.spec.verifiedAccess(model.file, projector)
                } else remoteAccess(plan, request.call)
                verify()
                result
            }
        } finally {
            active = null
            request.settled.complete(Unit)
        }
    }

    private fun remoteAccess(plan: org.json.JSONObject, call: HostChatCall): Map<String, String> {
        val endpoint = when (plan.getString("source")) {
            "custom" -> HostCustomModel(activity, account).saved ?: throw BusinessFailure("unavailable")
            "cloud" -> {
                val client = auth ?: throw BusinessFailure("unauthorized")
                val model = plan.getString("model")
                fun access(session: HostSession): HostCustomModel.Endpoint {
                    if (session.userId != owner.signedIn) throw BusinessFailure("account_changed")
                    if (call.isCancelled) throw HostChatCancelledException()
                    return HostNewApi.shared.modelAccess(session.accessToken, model, call, plan.getBoolean("refresh"))
                }
                val session = client.requireSession()
                try {
                    access(session)
                } catch (failure: HostApiException) {
                    if (failure.status != 401 || call.isCancelled) throw failure
                    access(client.refreshAfterUnauthorized(session.accessToken))
                }
            }
            else -> throw BusinessFailure("invalid")
        }
        return mapOf("url" to endpoint.url.toString(), "key" to endpoint.key, "model" to endpoint.model)
    }
}
