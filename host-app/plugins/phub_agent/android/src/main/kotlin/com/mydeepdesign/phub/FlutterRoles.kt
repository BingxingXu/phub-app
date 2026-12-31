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
import org.json.JSONObject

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
        return login.authorized(::checkOwner, ::request)
    }

    private fun summary(card: HostCharacter, installed: Boolean): Map<String, Any?> {
        return mapOf(
            "id" to card.id, "name" to card.name, "description" to card.description,
            "greeting" to card.greeting,
            "prompt" to ((if (installed) rolePromptEdit(activity, account, card.id) else null) ?: card.persona),
            "tags" to card.tags.toList(),
            "builtin" to (installed && card.id == BuiltinRole.card(activity).id),
            "model" to (card.avatar != null), "recording" to (card.voiceHash != null),
        )
    }

    private fun directory(next: String?): Map<String, Any?> {
        val client = api ?: throw BusinessFailure("unavailable")
        val (cards, cursor) = if (owner.signedIn == null) client.characterPage(null, next)
            else service.marketPage(account, next)
        checkOwner()
        val ids = cards.map { it.id }
        val labels = if (ids.isEmpty()) emptyMap() else runCatching { client.catalogLabels("role", ids) }.getOrNull()
        val reactions = if (ids.isEmpty() || owner.signedIn == null) emptyMap() else runCatching { feedback(ids) }.getOrNull()
        checkOwner()
        // Keep trusted media and install handles. Flutter owns the visible directory.
        if (next == null) market.clear()
        for (card in cards) market[card.id] = card
        return mapOf("rows" to cards.map { summary(it, false) },
            "installedRows" to businessRoles(activity, owner).filter { it.id in market }.map { summary(it, true) },
            "labels" to labels?.map { (id, v) -> mapOf("target_id" to id, "category" to v.category, "tags" to v.tags) },
            "reactions" to reactions?.map { (id, v) -> mapOf("id" to id, "liked" to v.liked, "favorite" to v.favorite, "likes" to v.likes) },
            "nextCursor" to cursor, "partial" to (labels == null || reactions == null))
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
        val old = library.avatar(card.id)
        val plan = HostCore.call("roleAssets", JSONObject().put("action","market")
            .put("hasModel",old.manifest != null).put("custom",library.customModel(card.id))
            .put("incoming",card.avatar != null).put("installed", installed != null)
            .put("update",update).put("changed",library.hasUpdate(card)))
        if (plan.getBoolean("skip")) return
        // The user may leave the confirmation dialog open across an edit or withdrawal.
        val current = marketItemById(card.id, HostCharacter::id) { next ->
            checkOwner()
            service.marketPage(account, next)
        }
        if (current != card) throw BusinessFailure("unavailable")
        checkOwner()
        val model = when (plan.getString("avatar")) {
            "keep" -> old
            "remove" -> RoleAvatar(null)
            "replace" -> service.installAvatar(account, card).let {
                if (plan.getBoolean("keepLayout")) it.copy(defaults = old.defaults) else it
            }
            else -> invalid()
        }
        try {
            checkOwner()
            service.installMedia(account, card) { edit ->
                checkOwner()
                if (known(card.id) != installed) throw BusinessFailure("busy")
                library.saveMarket(edit, card, model)
            }
        } catch (e: Exception) {
            if (plan.getBoolean("discardNewOnFailure") && old.manifest != model.manifest) library.discard(model)
            throw e
        }
        select(card.id, true)
        if (plan.getBoolean("releaseOld") && old.manifest != model.manifest) library.discard(old)
    }

    private fun remove(card: HostCharacter, reset: Boolean) {
        val id = card.id
        if (id == BuiltinRole.card(activity).id) invalid()
        val plan = HostCore.call("roleRemove", JSONObject().put("id", id).put("reset", reset))
        select(id, false)
        if (plan.getBoolean("retain")) return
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
        val input = JSONObject()
        for (key in listOf("name", "prompt", "greeting")) input.put(key, args[key] as? String ?: invalid())
        input.put("scenario", if (args.containsKey("scenario")) args["scenario"] as? String ?: invalid()
            else edit.card.scenarioEdit)
        input.put("original", original(edit.card)).put("originalScenario", edit.card.scenario)
        val fields = try { HostCore.call("roleSave", input) } catch (_: IllegalArgumentException) { invalid() }
        val prompt = fields.getString("promptEdit")
        val card = edit.card.copy(name = fields.getString("name"), greeting = fields.getString("greeting"),
            scenarioEdit = fields.getString("scenarioEdit"))
        val id = card.id
        if (!edit.creating && local(id) != edit.card) throw BusinessFailure("account_changed")
        if (!edit.ready) throw BusinessFailure("avatar_pending")
        val change = when {
            edit.model.manifest == null -> "remove"
            edit.initial.manifest == edit.model.manifest -> "keep"
            else -> "replace"
        }
        val live = args["live"] as? Boolean ?: invalid()
        val plan = HostCore.call("roleAssets", JSONObject().put("action","edit")
            .put("hasModel",edit.initial.manifest != null).put("avatar", change)
            .put("scale",args["scale"]).put("motion",args["motion"]).put("live",live))
        val model = if (change == "remove") edit.model else edit.model.copy(defaults = edit.model.defaults.copy(
            scale = (args["scale"] as Number).toFloat(), motion = (args["motion"] as Number).toFloat()))
        val out = prefs.edit().putString("prompt:$account:$id", prompt.ifEmpty { null })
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
        if (plan.getBoolean("releaseOld")) library.discard(edit.initial)
    }

    private fun memories(edit: Draft, args: Map<*, *>): Map<String, Any?> {
        if (edit.creating) invalid()
        val db = HostAgentStore(activity, account, "", "")
        val id = edit.card.id
        if (args["action"] == "writeMemory") {
            checkOwner()
            val deleting = args["delete"] == true
            val changed = db.writeMemory(id, args["memory"] as? String ?: invalid(),
                args["expectedText"] as? String ?: invalid(),
                args["expectedApproval"] as? Boolean ?: invalid(),
                if (deleting) null else (args["text"] as? String ?: invalid()),
                if (deleting) false else (args["approved"] as? Boolean ?: invalid()))
            if (!changed) throw BusinessFailure("busy")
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
            "memories", "writeMemory" -> return memories(edit, args)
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
                    page == "role.directory" && action == "list" -> directory(args["cursor"] as? String)
                    page == "role.directory" && action in setOf("favorite", "like") -> {
                        val card = published(id)
                        val updated = feedback(listOf(card.id), action, args["enabled"] as? Boolean ?: invalid())
                        val state = updated[card.id] ?: invalid()
                        mapOf("liked" to state.liked, "favorite" to state.favorite, "likes" to state.likes)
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
