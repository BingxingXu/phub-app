package com.mydeepdesign.phub

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.UUID

/** An editor belongs to one engine and one account. An imported ZIP stays private until
 * the preview renders and the user saves. No filesystem paths or credentials cross the bridge. */
internal class FlutterRoles(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val auth: HostAuthClient?,
    private val current: () -> Boolean,
) {
    private val account = owner.local
    private val library = RoleLibrary(activity, account)
    private val prefs = activity.getSharedPreferences("home_role_profiles", 0)
    private val chat = activity.getSharedPreferences("chat-settings", 0)
    private val api = hostClientConfig.releaseOrigin?.let(::HostApiClient)
    private val service = HostChatService(activity, api, auth)
    private val audio = FlutterRolesAudio(activity, service)
    private val market = linkedMapOf<String, HostCharacter>()
    private val reactions = mutableMapOf<String, HostReaction>()
    private val labels = mutableMapOf<String, CatalogLabels>()
    private var cursor: String? = null
    private val lock = Mutex()
    private class Draft(val card: HostCharacter, val creating: Boolean, val initial: RoleAvatar) {
        val token = UUID.randomUUID().toString()
        var model = initial
        @Volatile var ready = true
        var photo: ByteArray? = null
    }
    @Volatile private var draft: Draft? = null
    @Volatile private var closed = false
    private var pending: CompletableDeferred<Uri?>? = null
    private val picker = activity.activityResultRegistry.register(
        "phub.roles.picker." + UUID.randomUUID(), ActivityResultContracts.GetContent(),
    ) { pending?.complete(it) }
    private var texture: AvatarTexture? = null

    private fun invalid(): Nothing = throw BusinessFailure("invalid")
    private fun checkOwner() {
        if (closed || !current() || HostOwner.read(activity) != owner) throw BusinessFailure("account_changed")
    }
    private fun known(id: Any?) = businessRoles(activity, owner).firstOrNull { it.id == id }
    private fun local(id: Any?) = known(id) ?: invalid()
    private fun published(id: Any?) = market[id as? String ?: invalid()] ?: invalid()
    private fun findDraft(args: Map<*, *>) = draft?.takeIf {
        args["draft"] == it.token && args["page"] == if (it.creating) "role.create" else "role.edit"
    } ?: invalid()

    fun registerPreview(engine: FlutterEngine) {
        engine.platformViewsController.registry.registerViewFactory("phub/role-preview",
            object : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
                override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
                    val data = args as? Map<*, *>
                    val edit = draft
                    val model = edit?.model
                    val preview = if (!closed && current() && edit != null && model?.manifest != null &&
                        data != null && data["draft"] == edit.token && data["revision"] == model.revision) {
                        AvatarTexture(context, model).apply {
                            texture = this
                            status = {
                                if (texture === this && edit.model == model) edit.ready = failure == null && frames > 0
                            }
                            previewMotion(model.defaults.motion, true)
                        }
                    } else null
                    return object : PlatformView {
                        override fun getView(): View = preview ?: View(context)
                        override fun dispose() {
                            if (texture === preview) texture = null
                            preview?.running = false
                        }
                    }
                }
            })
    }

    private suspend fun pick(type: String): Uri? = withContext(Dispatchers.Main.immediate) {
        checkOwner()
        if (pending != null) throw BusinessFailure("busy")
        val result = CompletableDeferred<Uri?>()
        pending = result
        try {
            picker.launch(type)
            result.await()?.also { if (it.scheme != "content") invalid() }
        } finally { pending = null }
    }

    private fun select(id: String, added: Boolean) {
        val roles = chat.getStringSet("roles-$account", emptySet()).orEmpty()
        val removed = chat.getStringSet("removed-$account", emptySet()).orEmpty()
        chat.edit().putStringSet("roles-$account", if (added) roles + id else roles - id)
            .putStringSet("removed-$account", if (added) removed - id else removed + id).apply()
    }

    private fun portrait(card: HostCharacter, remote: Boolean): ByteArray? {
        val id = card.id
        if (remote) {
            val hash = card.portraitHash ?: return null
            return service.marketMedia(account, card, hash, false).takeIf { HostServicePolicy.sha256Hex(it) == hash }
        }
        prefs.getString("avatar:$account:$id", null)?.let { return Base64.decode(it, Base64.NO_WRAP) }
        RoleMedia.portrait(activity, account, id)?.let { return RoleMedia.read(activity, account, id, it) }
        return null
    }

    private fun feedback(ids: List<String>, action: String? = null, enabled: Boolean? = null): Map<String, HostReaction> {
        val client = api ?: throw BusinessFailure("unavailable")
        val login = auth ?: throw BusinessFailure("unauthorized")
        fun request(session: HostSession): Map<String, HostReaction> {
            checkOwner()
            if (session.userId != owner.signedIn) throw BusinessFailure("account_changed")
            return client.reactions(session.accessToken, "role", ids, action, enabled)
        }
        val session = login.requireSession()
        return try { request(session) } catch (error: HostApiException) {
            if (error.status != 401) throw error
            request(login.refreshAfterUnauthorized(session.accessToken))
        }
    }

    private fun summary(card: HostCharacter, installed: Boolean): Map<String, Any?> {
        val state = reactions[card.id]
        val metadata = labels[card.id]
        return mapOf(
            "id" to card.id, "name" to card.name, "description" to card.description,
            "greeting" to card.greeting,
            "prompt" to ((if (installed) rolePromptEdit(activity, account, card.id) else null) ?: card.persona),
            "tags" to cleanMarketTags(card.tags + metadata?.tags.orEmpty()), "category" to metadata?.category,
            "local" to installed, "builtin" to (card.id == BuiltinRole.card(activity).id),
            "model" to (card.avatar != null), "recording" to (card.voiceHash != null),
            "liked" to state?.liked, "favorite" to state?.favorite, "likes" to state?.likes,
        )
    }

    private fun directory(more: Boolean): Map<String, Any?> {
        val client = api ?: throw BusinessFailure("unavailable")
        val next = if (more) cursor ?: invalid() else null
        val page = if (owner.signedIn == null) client.characterPage(null, next)
            else service.marketPage(account, next)
        checkOwner()
        val ids = page.first.map { it.id }
        if (!more) { market.clear(); reactions.clear(); labels.clear() }
        for (card in page.first) market[card.id] = card
        cursor = page.second
        var partial = false
        if (ids.isNotEmpty()) {
            runCatching { client.catalogLabels("role", ids) }
                .onSuccess { labels.putAll(it) }.onFailure { partial = true }
            if (owner.signedIn != null) runCatching { feedback(ids) }
                .onSuccess { reactions.putAll(it) }.onFailure { partial = true }
        }
        checkOwner()
        val installed = businessRoles(activity, owner).associateBy { it.id }
        return mapOf("rows" to market.values.map { summary(installed[it.id] ?: it, it.id in installed) },
            "more" to (cursor != null), "partial" to partial)
    }

    private fun selectMarketRole(id: String): Map<String, Any?> {
        if (owner.signedIn == null) throw BusinessFailure("unauthorized")
        if (id.startsWith("local:")) invalid()
        market.clear()
        val card = marketItemById(id, HostCharacter::id) { next ->
            checkOwner()
            // The signed-in directory includes this author's unpublished roles.
            service.marketPage(account, next)
        } ?: throw BusinessFailure("unavailable")
        checkOwner()
        market[id] = card
        val installed = known(id)
        val update = installed != null && library.hasUpdate(card)
        return summary(if (update) card else installed ?: card, installed != null) + ("update" to update)
    }

    private fun install(card: HostCharacter, update: Boolean) {
        if (owner.signedIn == null) throw BusinessFailure("unauthorized")
        if (card.id.startsWith("local:") || card.id == BuiltinRole.card(activity).id) invalid()
        val installed = known(card.id)
        if (!update && installed != null) return
        if (update && (installed == null || !library.hasUpdate(card))) invalid()
        // The user may leave the confirmation dialog open across an edit or withdrawal.
        val current = marketItemById(card.id, HostCharacter::id) { next ->
            checkOwner()
            service.marketPage(account, next)
        }
        if (current != card) throw BusinessFailure("unavailable")
        checkOwner()
        val old = library.avatar(card.id)
        val model = when {
            library.customModel(card.id) -> old
            card.avatar == null -> RoleAvatar(null)
            else -> service.installAvatar(account, card).let {
                if (installed == null) it else it.copy(defaults = old.defaults)
            }
        }
        try {
            checkOwner()
            service.installMedia(account, card)
            checkOwner()
            val edit = prefs.edit()
            library.saveMarket(edit, card, model)
            edit.apply()
        } catch (e: Exception) {
            if (old.manifest != model.manifest) library.discard(model)
            throw e
        }
        select(card.id, true)
        if (old.manifest != model.manifest) library.discard(old)
    }

    private fun remove(card: HostCharacter, reset: Boolean) {
        val id = card.id
        if (id == BuiltinRole.card(activity).id) invalid()
        select(id, false)
        if (!reset && !id.startsWith("local:")) return
        val old = library.avatar(id)
        val edit = prefs.edit()
        library.remove(edit, id)
        for (prefix in listOf("avatar", "prompt", "melo", "speaker")) edit.remove("$prefix:$account:$id")
        edit.apply()
        library.discard(old)
        RoleMedia.remove(activity, account, id)
    }

    private fun voices() = buildList {
        for (mode in VoiceStyle.entries) {
            if (mode == VoiceStyle.CLOUD || !mode.pack.installed(activity)) continue
            add(VoiceChoice(mode))
            if (mode.supportsSamples) for (sample in VoiceSamples.list(activity)) add(VoiceChoice(mode, sample))
        }
    }
    private fun voice(key: Any?): VoiceChoice? = if (key == "") null else
        voices().firstOrNull { it.key == key } ?: invalid()
    private fun original(card: HostCharacter) = card.persona.ifBlank { card.description }
        .takeIf { HostChatLimits.characterCount(it) <= HostChatLimits.MAX_USER_CHARS }.orEmpty()
    private fun modelData(model: RoleAvatar) = mapOf(
        "model" to model.manifest?.name, "revision" to model.revision,
        "scale" to model.defaults.scale.toDouble(), "motion" to model.defaults.motion.toDouble(),
    )

    private fun begin(page: String, id: Any?): Map<String, Any?> {
        if (draft != null) throw BusinessFailure("busy")
        val creating = page == "role.create"
        val card = if (creating && id == null) HostCharacter("local:" + UUID.randomUUID(), "", "", "", "", "natural", false)
            else if (page == "role.edit") local(id) else invalid()
        val edit = Draft(card, creating, if (creating) RoleAvatar(null) else library.avatar(card.id))
        val choices = voices()
        val selected = VoiceChoice.role(activity, account, card.id)?.key
        val result = modelData(edit.model) + mapOf(
            "draft" to edit.token, "name" to card.name, "greeting" to card.greeting,
            "scenario" to card.scenarioEdit.ifBlank { card.scenario }, "originalScenario" to card.scenario,
            "original" to original(card), "prompt" to (rolePromptEdit(activity, account, card.id) ?: original(card)),
            "photo" to portrait(card, false), "live" to library.liveEnabled(card.id),
            "recording" to (RoleMedia.voice(activity, account, card.id) != null),
            "defaultVoice" to VoiceChoice.saved(activity).label,
            "voice" to (choices.firstOrNull { it.key == selected }?.key ?: ""),
            "voices" to choices.map { mapOf("key" to it.key, "label" to it.label, "sample" to (it.sample != null)) },
        )
        checkOwner()
        draft = edit
        return result
    }

    private fun setting(args: Map<*, *>, name: String, min: Float, max: Float) =
        (args[name] as? Number)?.toFloat()?.takeIf { it in min..max } ?: invalid()

    private fun save(edit: Draft, args: Map<*, *>) {
        fun text(key: String, limit: Int) = (args[key] as? String)?.trim()?.takeIf {
            HostChatLimits.characterCount(it) <= limit
        } ?: invalid()
        val name = text("name", 64).takeIf { it.isNotEmpty() } ?: invalid()
        val prompt = text("prompt", HostChatLimits.MAX_USER_CHARS)
        val scenario = if (args.containsKey("scenario")) text("scenario", HostChatLimits.MAX_USER_CHARS)
            else edit.card.scenarioEdit
        val card = edit.card.copy(name = name, greeting = text("greeting", 8000),
            scenarioEdit = scenario.takeUnless { it == edit.card.scenario }.orEmpty())
        val id = card.id
        if (!edit.creating && local(id) != edit.card) throw BusinessFailure("account_changed")
        if (!edit.ready) throw BusinessFailure("avatar_pending")
        val model = edit.model.copy(defaults = edit.model.defaults.copy(
            scale = setting(args, "scale", .55f, 1.65f), motion = setting(args, "motion", .25f, 1f)))
        val live = args["live"] as? Boolean ?: invalid()
        val out = prefs.edit().putString("prompt:$account:$id", prompt.takeUnless { it.isBlank() || it == original(card).trim() })
            .also { prefsEdit ->
                val selected = voice(args["voice"])?.key
                val current = VoiceChoice.role(activity, account, id)?.key
                // Editing only the photo or prompt must not convert a market default into an override.
                if (selected != current) prefsEdit.putString("melo:$account:$id", selected.orEmpty())
            }
        when (args["photo"]) {
            "set" -> out.putString("avatar:$account:$id", Base64.encodeToString(edit.photo ?: invalid(), Base64.NO_WRAP))
            "reset" -> out.remove("avatar:$account:$id")
            "keep" -> Unit
            else -> invalid()
        }
        checkOwner()
        library.save(out, card, model)
        out.apply()
        library.setLiveEnabled(id, live)
        select(id, true)
        draft = null
        if (edit.initial.manifest != model.manifest) library.discard(edit.initial)
    }

    private fun memories(edit: Draft, args: Map<*, *>): Map<String, Any?> {
        if (edit.creating) invalid()
        val db = HostAgentStore(activity, account, "", "")
        val id = edit.card.id
        if (args["action"] != "memories") {
            val item = db.experiences(id).firstOrNull { it.id == args["memory"] } ?: invalid()
            checkOwner()
            when (args["action"]) {
                "deleteMemory" -> db.deleteExperience(item.id)
                "revokeMemory" -> db.modifyExperience(item.id, item.text, false)
                "approveMemory" -> db.modifyExperience(item.id,
                    (args["text"] as? String)?.trim()?.takeIf(::validExperience) ?: invalid(), true)
                else -> invalid()
            }
        }
        return mapOf("rows" to db.experiences(id).map {
            mapOf("id" to it.id, "text" to it.text, "approved" to it.approved)
        })
    }

    private fun replace(edit: Draft, model: RoleAvatar) {
        val old = edit.model
        edit.model = model
        edit.ready = model.manifest == null
        if (old.manifest != edit.initial.manifest) library.discard(old)
    }

    private suspend fun edit(args: Map<*, *>): Map<String, Any?> {
        val edit = findDraft(args)
        when (args["action"]) {
            "close" -> {
                replace(edit, RoleAvatar(null))
                draft = null
            }
            "save" -> save(edit, args)
            "pickPhoto" -> {
                val uri = pick("image/*") ?: return emptyMap()
                val bytes = ByteArrayOutputStream().use { stream ->
                    val bitmap = readHostAvatar(activity, uri)
                    try { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream)) }
                    finally { bitmap.recycle() }
                    stream.toByteArray()
                }
                checkOwner()
                edit.photo = bytes
                return mapOf("photo" to bytes)
            }
            "pickModel" -> {
                val uri = pick("application/zip") ?: return emptyMap()
                val model = activity.contentResolver.openInputStream(uri)?.use { library.unpack(it) } ?: invalid()
                replace(edit, model)
                return modelData(model)
            }
            "removeModel" -> {
                replace(edit, RoleAvatar(null))
                return modelData(edit.model)
            }
            "motion" -> withContext(Dispatchers.Main.immediate) {
                texture?.previewMotion(setting(args, "motion", .25f, 1f), true)
            }
            "memories", "deleteMemory", "approveMemory", "revokeMemory" -> return memories(edit, args)
            else -> invalid()
        }
        return emptyMap()
    }

    private suspend fun preview(args: Map<*, *>) {
        val edit = findDraft(args)
        val speaker = voice(args["voice"]) ?: VoiceChoice.saved(activity)
        if (args["action"] == "speak") audio.speak(speaker)
        else audio.play {
            speaker.sample?.let { VoiceSamples.read(activity, it).second } ?: run {
                val id = edit.card.id
                val hash = RoleMedia.voice(activity, account, id) ?: invalid()
                RoleReference(account, id, hash).read(activity)?.second ?: invalid()
            }
        }
    }

    suspend fun call(args: Map<*, *>): Map<String, Any?> {
        checkOwner()
        val page = args["page"] as? String ?: invalid()
        val action = args["action"] as? String ?: invalid()
        if (action == "stop") { audio.stop(); return emptyMap() }
        if (action == "speak" || action == "sample") {
            preview(args)
            return emptyMap()
        }
        if (action == "recording" && page == "role.directory") {
            val card = lock.withLock { published(args["id"]) }
            if (owner.signedIn == null || card.voiceHash == null) invalid()
            audio.play { service.marketRecording(account, card) }
            return emptyMap()
        }
        return withContext(Dispatchers.IO) {
            lock.withLock {
                checkOwner()
                val id = args["id"]
                when {
                    page == "roles" && action == "list" -> mapOf("rows" to
                        businessRoles(activity, owner).map { summary(it, true) })
                    page == "role.directory" && action == "select" -> selectMarketRole(id as? String ?: invalid())
                    page == "role.directory" && action == "list" -> directory(args["more"] == true)
                    page == "role.directory" && action in setOf("favorite", "like") -> {
                        val card = published(id)
                        val updated = feedback(listOf(card.id), action, args["enabled"] as? Boolean ?: invalid())
                        reactions[card.id] = updated[card.id] ?: invalid()
                        val local = known(card.id)
                        summary(local ?: card, local != null)
                    }
                    page == "role.directory" && action in setOf("install", "update") -> {
                        install(published(id), action == "update")
                        emptyMap()
                    }
                    page == "roles" && action == "remove" -> {
                        remove(local(id), args["reset"] as? Boolean ?: invalid())
                        emptyMap()
                    }
                    page == "roles" && action == "portrait" -> mapOf("photo" to portrait(local(id), false))
                    page == "role.directory" && action == "portrait" -> mapOf("photo" to portrait(published(id), true))
                    page == "role.create" || page == "role.edit" ->
                        if (action == "begin") begin(page, id) else edit(args)
                    else -> invalid()
                }
            }
        }
    }

    fun dispose() {
        closed = true
        pending?.cancel()
        picker.unregister()
        audio.dispose()
        val abandoned = draft
        if (abandoned != null) {
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                lock.withLock {
                    if (draft === abandoned) {
                        replace(abandoned, RoleAvatar(null))
                        draft = null
                    }
                }
            }
        }
    }
}
