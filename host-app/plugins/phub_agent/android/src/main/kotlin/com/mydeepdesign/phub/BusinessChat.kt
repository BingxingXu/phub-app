package com.mydeepdesign.phub

import android.content.Context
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

/** Handles live only as long as this channel. Never interpret a Dart argument as a DB scope.
 * All public operations run on IO and serialize access to the handle table, not generation. */
internal class BusinessThreads(private val context: Context, private val owner: HostOwner) {
    data class Target(val key: ThreadKey, val card: HostCharacter, val existing: Boolean)
    private data class Handle(val id: String = UUID.randomUUID().toString(), var pending: Boolean)
    private val store = HostChatStore.get(context)
    private val repository = LocalChatRepository(store)
    private val handles = mutableMapOf<ThreadKey, Handle>()
    private data class Archive(val key: ThreadKey, val latest: Long)
    private val archives = mutableMapOf<String, Archive>()
    private val session = Regex(Regex.escape(HostChatLimits.SESSION_PREFIX) +
        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)

    // A single indexed preview query provides the last 160 characters and recency order.
    // Re-check roles and existence even for a handle previously returned by this channel.
    private fun snapshot(): Pair<Map<String, HostCharacter>, Map<ThreadKey, HostChatPreview>> {
        val inbox = repository.inbox(owner.local)
        val roles = businessRoles(context, owner, inbox).associateBy { it.id }
        val previews = inbox.previews.filter {
            it.characterId in roles && (it.scope == HostChatLimits.SCOPE_HOME || session.matches(it.scope))
        }.associateBy { ThreadKey(owner.local, it.scope, it.characterId) }
        handles.entries.removeAll { (key, handle) ->
            if (key in previews) handle.pending = false
            key.character !in roles || (!handle.pending && key !in previews)
        }
        return roles to previews
    }

    @Synchronized fun conversations(): List<Map<String, Any>> =
        snapshot().second.map { (key, preview) ->
            buildMap {
                put("role", key.character)
                put("text", chatPreviewText(preview.lastMessage))
                put("updatedAt", preview.updatedAt)
                if (key.scope != HostChatLimits.SCOPE_HOME) {
                    put("thread", handles.getOrPut(key) { Handle(pending = false) }.id)
                }
            }
        }

    /** Home history only. Removed roles get a separate, non-chat handle. No miniapp
     * scope or raw database identifier may be used to read or mutate a conversation. */
    @Synchronized fun allConversations(): List<Map<String, Any>> {
        val roles = snapshot().first
        val prior = archives.entries.associate { it.value to it.key }
        archives.clear()
        return store.conversations(owner.local).mapNotNull { row ->
            if (row.scope != HostChatLimits.SCOPE_HOME && !session.matches(row.scope)) return@mapNotNull null
            val key = ThreadKey(owner.local, row.scope, row.characterId)
            val card = roles[row.characterId]
            val source = Archive(key, row.latestRow)
            val token = prior[source] ?: UUID.randomUUID().toString()
            archives[token] = source
            buildMap {
                put("archive", token)
                put("name", card?.name ?: row.displayName ?: "已移除的角色")
                put("text", chatPreviewText(row.lastMessage))
                put("updatedAt", row.updatedAt)
                if (card != null) {
                    put("role", card.id)
                    if (key.scope != HostChatLimits.SCOPE_HOME)
                        put("thread", handles.getOrPut(key) { Handle(pending = false) }.id)
                }
            }
        }
    }

    @Synchronized fun changeConversation(args: Map<*, *>, discard: Boolean): String {
        val token = args["archive"] as? String ?: throw BusinessFailure("invalid")
        val source = archives[token] ?: throw BusinessFailure("invalid")
        val roles = snapshot().first
        val replacement = if (discard) {
            // Visible conversations must use their ordinary clear action, which also drops their drafts.
            if (source.key.character in roles) throw BusinessFailure("invalid")
            null
        } else {
            val id = args["role"] as? String ?: throw BusinessFailure("invalid")
            roles[id]?.takeIf { it.id != source.key.character } ?: throw BusinessFailure("invalid")
        }
        val key = store.changeArchived(source.key, source.latest, replacement)
        archives.remove(token)
        handles.remove(source.key)
        if (key == null) return ""
        val handle = Handle(pending = false)
        handles[key] = handle
        return handle.id
    }

    private fun role(args: Map<*, *>): HostCharacter {
        val id = (args["role"] as? String)?.takeIf { it.isNotBlank() } ?: throw BusinessFailure("invalid")
        return snapshot().first[id] ?: throw BusinessFailure("invalid")
    }

    @Synchronized fun newThread(args: Map<*, *>): String {
        if (args.containsKey("thread")) throw BusinessFailure("invalid")
        val role = role(args)
        handles.entries.firstOrNull { it.key.character == role.id && it.value.pending }?.let { return it.value.id }
        val key = ThreadKey(owner.local, HostChatLimits.newSession(), role.id)
        val handle = Handle(pending = true)
        handles[key] = handle
        return handle.id
    }

    @Synchronized fun resolve(args: Map<*, *>): Target {
        val role = role(args)
        if (!args.containsKey("thread")) {
            return Target(ThreadKey(owner.local, HostChatLimits.SCOPE_HOME, role.id), role, false)
        }
        val id = (args["thread"] as? String)?.takeIf { it.length == 36 } ?: throw BusinessFailure("invalid")
        val (key, handle) = handles.entries.firstOrNull { it.value.id == id && it.key.character == role.id }
            ?: throw BusinessFailure("invalid")
        return Target(key, role, !handle.pending)
    }

    @Synchronized fun history(args: Map<*, *>): List<Map<String, String>> {
        val key = resolve(args).key
        val limit = (args["limit"] as? Number)?.toInt() ?: 100
        return store.history(key.account, key.scope, key.character, limit).map {
            buildMap {
                put("role", it.role)
                put("text", it.content)
                it.recording?.let { ref ->
                    put("recording", ref)
                    put("durationMs", it.durationMs.toString())
                }
                it.imageUrl?.let { ref -> put("image", ref) }
            }
        }
    }

    @Synchronized fun image(args: Map<*, *>): ByteArray {
        val ref = args["image"] as? String ?: throw BusinessFailure("invalid")
        return store.image(resolve(args).key, ref) ?: throw BusinessFailure("invalid")
    }

    /** Never expose a general speech synthesizer to the channel. Return only stored text. */
    fun replayMessage(args: Map<*, *>) = storedMessage(args, "assistant")

    @Synchronized private fun storedMessage(args: Map<*, *>, author: String): Pair<String, String> {
        val text = (args["text"] as? String)?.takeIf { it.isNotBlank() } ?: throw BusinessFailure("invalid")
        val key = resolve(args).key
        val message = store.history(key.account, key.scope, key.character, 200)
            .lastOrNull { it.role == author && it.content == text } ?: throw BusinessFailure("invalid")
        return key.character to message.content
    }

    @Synchronized fun clear(args: Map<*, *>) {
        val key = resolve(args).key
        store.clearThread(key.account, key.scope, key.character)
        handles.remove(key)
    }

    @Synchronized fun sent(key: ThreadKey) {
        handles[key]?.pending = false
    }
}

/** Owned by one native business-channel generation. Never accept an account from Dart. */
internal class BusinessChat(
    private val activity: ComponentActivity,
    private val owner: HostOwner,
    private val current: () -> Boolean,
    private val delta: (String, String) -> Unit,
    private val auth: HostAuthClient?,
) : DefaultLifecycleObserver {
    private val account = owner.local
    private val threads = BusinessThreads(activity, owner)
    private val home = HostChatLimits.SCOPE_HOME
    private val store = HostChatStore.get(activity)
    private val sessions = HostSessionStore(activity)
    private val cloud = owner.signedIn != null && hostClientConfig.configured && auth != null
    private val service = HostChatService(
        activity, hostClientConfig.releaseOrigin?.let(::HostApiClient), auth,
        homeAgent = { provider ->
            val rig = RigChatProvider(provider, ::valid)
            ChatModelProvider { request ->
                val reply = rig.generate(request)
                // Re-read identity on IO before HostChatService persists the turn.
                // A queued account observer alone is not a commit barrier.
                if (!valid() || sessions.load()?.userId != owner.signedIn) throw HostChatCancelledException()
                reply
            }
        },
    )
    private val preferences = activity.getSharedPreferences("chat-settings", 0)
    private val engineKey = "rig-engine-$account"
    private class Turn(val id: String, val call: HostChatCall = HostChatCall()) {
        val settled = CompletableDeferred<Unit>()
        var muted = false
        var voiceOverride: Boolean? = null
        var streamed = false
    }
    private data class Model(val spec: LocalFiles, val file: File)
    // Only a system-picked image can enter a vision turn. Never accept a file
    // name or bytes from Dart, and never move this draft between threads or engines.
    private data class Photo(val key: ThreadKey, val engine: String, val image: ChatImage, val token: String = UUID.randomUUID().toString())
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
            val (key, selected) = withContext(Dispatchers.IO) {
                threads.resolve(args).key to engine()
            }
            checkOwner()
            picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
            val uri = answer.await() ?: return emptyMap()
            if (uri.scheme != "content") throw BusinessFailure("invalid")
            val photo = withContext(Dispatchers.IO) {
                checkOwner()
                if (key != threads.resolve(args).key || engine() != selected) throw BusinessFailure("invalid")
                Photo(key, selected, loadChatImage(activity, uri, remote = selected != "local"))
            }
            requireIdle()
            checkOwner()
            attachment = photo
            return mapOf("token" to photo.token, "bytes" to photo.image.jpeg)
        } finally { picking = null }
    }

    private val recorder = ChatRecorder(activity)
    private var active: Turn? = null
    private var clearing = false
    private var speaking: Turn? = null
    private val settingsLock = Mutex()
    private var playbackEpoch = 0L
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
        if (BuildConfig.DEBUG && activity.packageName == "com.mydeepdesign.phub.community.minigametest") {
            val test = File(activity.cacheDir, "rig-qw08.gguf")
            if (test.length() == LocalFiles.qwen.size) return Model(LocalFiles.qwen, test)
        }
        return null
    }

    suspend fun state(): Map<String, Any> = withContext(Dispatchers.IO) {
        checkOwner()
        val local = if (BuildConfig.PHUB_RIG) installed() else null
        val engine = engine()
        val model = when {
            !BuildConfig.PHUB_RIG -> "Rig 未启用"
            engine == "custom" -> HostCustomModel(activity, owner.local).saved?.model ?: "自定义 API 未配置"
            engine == "cloud" -> preferences.getString("model-$account", null) ?: "PHub 云端"
            else -> (local?.spec ?: LocalFiles.qwen).description
        }
        mapOf(
            "engine" to engine, "model" to model,
            "cloudReady" to (BuildConfig.PHUB_RIG && cloud),
            "localReady" to (local != null),
            "voice" to store.voiceEnabled(account, home),
            "capabilities" to buildList {
                add("voice")
                add("replayVoice")
                add("recordChatVoice")
                add("chatScene")
                add("allConversations")
                if (BuildConfig.PHUB_RIG) add("pickChatImage")
                if (BuildConfig.PHUB_RIG && LocalFiles.supported(activity)) add("modelInstall")
            },
        )
    }

    private fun requireIdle() {
        if (active != null || clearing) throw BusinessFailure("busy")
    }

    private fun stop() {
        active?.muted = true
        playbackEpoch++
        avatar?.speechPose = null
        speaking = null
        val previous = replay
        replay = null
        val player = service.voice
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

    private suspend fun replayVoice(args: Map<*, *>): Boolean {
        requireIdle()
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED) throw BusinessFailure("foreground_required")
        stop()
        // Reserve before the IO hop so stop, replacement and onPause also cancel a pending lookup.
        val done = CompletableDeferred<Boolean>()
        replay = done
        try {
            val (text, choice) = withContext(Dispatchers.IO) {
                val (role, message) = threads.replayMessage(args)
                message to localSpeaker(role)
            }
            if (replay !== done || activity.lifecycle.currentState != Lifecycle.State.RESUMED) return false
            checkOwner()
            if (sessions.load()?.userId != owner.signedIn) throw BusinessFailure("account_changed")
            // HostVoicePlayer.speak's finished callback also runs on stop and synthesis
            // failure. Only an actual playback start followed by playback end is success.
            var started = false
            val player = service.voice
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
        service.voice.shutdown()
    }

    suspend fun call(method: String, args: Map<*, *>): Any {
        checkOwner()
        return try {
            when (method) {
                "startRecording" -> {
                    requireIdle()
                    stop()
                    val key = withContext(Dispatchers.IO) { threads.resolve(args).key }
                    checkOwner()
                    recorder.start(key)
                }
                "recordingLevel" -> recorder.level()
                "finishRecording" -> recorder.finish()
                "cancelRecording" -> { recorder.cancel(); true }
                "chatRecording" -> withContext(Dispatchers.IO) {
                    val id = args["recording"] as? String ?: throw BusinessFailure("invalid")
                    store.recording(threads.resolve(args).key, id) ?: throw BusinessFailure("invalid")
                }
                "send" -> send(args)
                "pickChatImage" -> pick(args)
                "discardChatImage" -> {
                    if (args["token"] == attachment?.token) attachment = null
                    true
                }
                "chatImage" -> withContext(Dispatchers.IO) { threads.image(args) }
                "cancel" -> {
                    val id = args["requestId"] as? String ?: throw BusinessFailure("invalid")
                    val turn = active?.takeIf { it.id == id }
                    turn?.call?.cancel()
                    if (turn != null || speaking?.id == id) stop()
                    // An immediately following engine switch must not race an
                    // outstanding turn still releasing its native provider.
                    turn?.settled?.await()
                    true
                }
                "stopVoice" -> { stop(); true }
                "replayVoice" -> replayVoice(args)
                "allConversations" -> withContext(Dispatchers.IO) { threads.allConversations() }
                "restoreConversation", "discardConversation" -> {
                    requireIdle()
                    clearing = true
                    try {
                        stop()
                        withContext(Dispatchers.IO) {
                            checkOwner()
                            if (HostOwner.read(activity) != owner) throw BusinessFailure("account_changed")
                            threads.changeConversation(args, method == "discardConversation")
                        }
                    } finally { clearing = false }
                }
                "conversations" -> withContext(Dispatchers.IO) { threads.conversations() }
                "newThread" -> {
                    requireIdle()
                    withContext(Dispatchers.IO) { threads.newThread(args) }
                }
                "history" -> withContext(Dispatchers.IO) { threads.history(args) }
                "clear" -> {
                    requireIdle()
                    clearing = true
                    try {
                        stop()
                        withContext(Dispatchers.IO) {
                            checkOwner()
                            if (attachment?.key == threads.resolve(args).key) attachment = null
                            threads.clear(args)
                        }
                        true
                    } finally {
                        clearing = false
                    }
                }
                "settings" -> settingsLock.withLock {
                    if (args.containsKey("engine")) requireIdle()
                    val enabled = args["voice"] as? Boolean
                    if (enabled == false) stop()
                    val epoch = playbackEpoch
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
                        if (voice is Boolean) store.setVoiceEnabled(account, home, voice)
                    }
                    if (enabled != null && epoch == playbackEpoch && activity.lifecycle.currentState == Lifecycle.State.RESUMED) {
                        active?.voiceOverride = enabled
                        active?.muted = !enabled
                    }
                    true
                }
                "installModel" -> {
                    requireIdle()
                    withContext(Dispatchers.IO) {
                        if (!BuildConfig.PHUB_RIG || !LocalFiles.supported(activity)) {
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

    // Main thread only. Late chunks cannot restart a muted or replaced turn.
    private fun narrate(turn: Turn, choice: VoiceChoice?, enabled: Boolean, text: String, final: Boolean) {
        if (active !== turn || turn.muted || !(turn.voiceOverride ?: enabled) || turn.call.isCancelled ||
            !valid() || activity.lifecycle.currentState != Lifecycle.State.RESUMED) return
        if (choice == null) {
            turn.muted = true
            android.widget.Toast.makeText(activity, tr(R.string.host_speech_failed_check_your_voice_settings_and),
                android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        // Only submit completed replies to a remote voice provider.
        if (!final && choice.mode == VoiceStyle.CLOUD) return
        // Once any delta was submitted, the final reply must only flush the
        // current queue. A stop followed by re-enabling must never replay it.
        if (final && turn.streamed && speaking !== turn) return
        val player = service.voice
        val epoch = playbackEpoch
        fun fail(message: String) {
            if (speaking !== turn || playbackEpoch != epoch) return
            stop()
            if (valid()) android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show()
        }
        try {
            if (speaking !== turn) {
                speaking = turn
                player.onPlaybackStart = {
                    if (speaking === turn && playbackEpoch == epoch) avatar?.speechPose = player.speechPose()
                }
                player.onPlaybackEnd = {
                    if (speaking === turn && playbackEpoch == epoch) {
                        avatar?.speechPose = null
                        speaking = null
                        player.onPlaybackStart = null
                        player.onPlaybackEnd = null
                        player.problemListener = null
                    }
                }
                player.problemListener = ::fail
                player.begin(choice)
                if (speaking !== turn) return
            }
            player.append(if (final && turn.streamed) "" else text, final)
            turn.streamed = true
        } catch (_: Exception) {
            fail(tr(R.string.host_speech_failed_check_your_voice_settings_and))
        } catch (_: LinkageError) {
            fail(tr(R.string.host_speech_failed_check_your_voice_settings_and))
        }
    }

    private suspend fun send(args: Map<*, *>): Map<String, String> {
        if (!BuildConfig.PHUB_RIG) throw BusinessFailure("unavailable")
        requireIdle()
        val id = (args["requestId"] as? String)?.takeIf { it.length in 1..128 }
            ?: throw BusinessFailure("invalid")
        val text = args["text"] as? String ?: throw BusinessFailure("invalid")
        HostChatLimits.requireText("消息", text)
        val scene = args["scene"] as? String ?: ""
        if (scene.isNotBlank()) HostChatLimits.requireText("场景", scene)
        stop()
        val turn = Turn(id).apply { muted = args["externalSpeech"] == true }
        active = turn
        try {
            val (reply, speaker, enabled) = withContext(Dispatchers.IO) {
                val (key, card, existing) = threads.resolve(args)
                val selected = engine()
                val photo = args["attachment"]?.let { token ->
                    attachment?.takeIf { it.token == token && it.key == key && selected == it.engine }
                        ?: throw BusinessFailure("invalid")
                }
                val clip = args["recording"]?.let { id ->
                    recorder.draft?.takeIf { it.id == id && it.key == key } ?: throw BusinessFailure("invalid")
                }
                val provider = when (selected) {
                    "local" -> {
                        val model = installed() ?: throw BusinessFailure("model_missing")
                        if (!model.spec.verified(model.file)) throw BusinessFailure("model_missing")
                        val projector = if (photo == null) null else {
                            val spec = model.spec.projector ?: throw BusinessFailure("vision_missing")
                            spec.file(activity).also { if (!spec.verified(it)) throw BusinessFailure("vision_missing") }
                        }
                        LocalProvider(model.file, projector)
                    }
                    "custom" -> {
                        // The key remains in Android secure storage. Do not fall back to PHub
                        // cloud if this endpoint is absent, disabled or fails to respond.
                        val endpoint = HostCustomModel(activity, owner.local).saved ?: throw BusinessFailure("unavailable")
                        ChatModelProvider { request ->
                            checkOwner()
                            endpoint.send(request.prompt, request.scenario, request.messages,
                                request.call, experiences = request.experiences, onDelta = request.delta)
                        }
                    }
                    "cloud" -> {
                        if (!cloud || card.id.startsWith("local:")) throw BusinessFailure("unauthorized")
                        null
                    }
                    else -> throw BusinessFailure("invalid")
                }
                // A send arriving while a toggle is committing must observe the new value.
                val voiceEnabled = settingsLock.withLock { store.voiceEnabled(account, home) }
                val choice = try {
                    VoiceChoice.role(activity, account, card.id)?.takeIf { it.pack.installed(activity) }
                        ?: chatVoice(activity, owner, auth)
                } catch (_: RuntimeException) {
                    // A broken voice preference must not prevent text generation.
                    null
                }
                checkOwner()
                if (turn.call.isCancelled) throw HostChatCancelledException()
                val roleScene = card.scenarioEdit.ifBlank { card.scenario }
                val context = listOf(roleScene, scene).filter { it.isNotBlank() }.joinToString("\n")
                    .takeIf { HostChatLimits.characterCount(it) <= HostChatLimits.MAX_USER_CHARS } ?: roleScene
                val answer = service.send(
                    account, key.scope, card, context, text, call = turn.call, image = photo?.image,
                    requireExistingThread = existing, recording = clip,
                    systemPrompt = rolePromptEdit(activity, account, card.id),
                    provider = provider,
                ) { chunk ->
                    if (valid() && !turn.call.isCancelled) {
                        delta(id, chunk)
                        activity.runOnUiThread { narrate(turn, choice, voiceEnabled, chunk, false) }
                    }
                }
                if (photo != null && attachment === photo) attachment = null
                threads.sent(key)
                Triple(answer, choice, voiceEnabled)
            }
            checkOwner()
            narrate(turn, speaker, enabled, reply, true)
            return mapOf("text" to reply)
        } catch (error: Throwable) {
            stop()
            throw error
        } finally {
            active = null
            turn.settled.complete(Unit)
        }
    }
}
