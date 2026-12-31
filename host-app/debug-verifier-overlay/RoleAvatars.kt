package __PACKAGE__

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

// Keep stable public names independent of ZIP order and internal compound clip indices.
internal fun modelMotions(ref: JSONObject): Map<String, String> {
    if (!ref.has("Motions")) return emptyMap()
    val groups = ref.getJSONObject("Motions")
    val result = linkedMapOf<String,String>()
    for (group in groups.keys().asSequence().sorted()) {
        val entries = groups.getJSONArray(group)
        val base = group.replace(Regex("[^A-Za-z0-9_一-龥-]"),"_").take(34).ifBlank { "motion" }
        repeat(entries.length()) { index ->
            require(result.size < 60)
            var name = if (entries.length() == 1) base else "${base}_${index+1}"
            var n = 1
            while (name in avatarMotions || name == "none" || name in result) name = "${base}_${n++}"
            result[name] = entries.getJSONObject(index).getString("File").removePrefix("./")
        }
    }
    return result
}

internal data class AvatarDefaults(val scale: Float = .78f, val motion: Float = 1f,
    val x: Float = .93f, val y: Float = .78f) {
    fun json() = JSONObject().put("scale",scale).put("motion",motion).put("x",x).put("y",y)
    companion object {
        fun parse(o: JSONObject) = AvatarDefaults(o.getDouble("scale").toFloat(),o.getDouble("motion").toFloat(),
            o.getDouble("x").toFloat(),o.getDouble("y").toFloat()).also {
            require(it.scale in .55f..1.65f && it.motion in .25f..1f && it.x in 0f..1f && it.y in 0f..1f)
        }
    }
}

internal data class MarketAvatar(val sha: String, val defaults: AvatarDefaults) {
    init { require(sha.matches(Regex("[a-f0-9]{64}"))) }
}

internal data class RoleAvatar(val manifest: File?, val defaults: AvatarDefaults = AvatarDefaults()) {
    val revision = HostServicePolicy.sha256Hex(("${manifest?.path}:$defaults").toByteArray())
}

/** Installed cards and imported models are independent of the replaceable market directory. */
internal class RoleLibrary(private val context: Context, private val owner: String) {
    private val prefs = context.getSharedPreferences("home_role_profiles",0)
    private val accountKey = HostServicePolicy.sha256Hex(owner.toByteArray())
    private val prefix = "role:$accountKey:"
    private val root = File(context.noBackupFilesDir,"avatars/$accountKey")
    private fun row(id: String) = prefs.getString(prefix+id,null)?.let(::JSONObject)

    // Separate from the scene visibility setting. Keep the installed model available to the editor.
    private fun liveKey(id: String) = "live:$accountKey:$id"
    fun liveEnabled(id: String) = prefs.getBoolean(liveKey(id), true)
    fun setLiveEnabled(id: String, enabled: Boolean) {
        prefs.edit().putBoolean(liveKey(id), enabled).apply()
    }
    fun visibleAvatar(id: String) = if (liveEnabled(id)) avatar(id) else RoleAvatar(null)

    fun active() = prefs.getString("active:$owner",null)?.let(::visibleAvatar) ?: RoleAvatar(AvatarTexture.model(context))
    fun activate(id: String) { prefs.edit().putString("active:$owner",id).apply() }

    fun cards() = prefs.all.keys.filter { it.startsWith(prefix) }.mapNotNull { key ->
        val id = key.removePrefix(prefix)
        row(id)?.let { o -> HostCharacter(id,o.getString("name"),o.getString("description"),
            o.getString("persona"),o.getString("greeting"),o.getString("voice"),o.getBoolean("published"),
            scenario = o.optString("scenario"), scenarioEdit = o.optString("scenarioEdit"),
            marketVersion = source(id)?.optString("version").orEmpty()) }
    }.sortedBy { it.name }

    fun withBuiltin(): List<HostCharacter> {
        val builtin = BuiltinRole.card(context)
        val local = cards()
        return listOf(local.firstOrNull { it.id == builtin.id } ?: builtin) + local.filterNot { it.id == builtin.id }
    }

    fun avatar(id: String): RoleAvatar {
        val o = row(id)
        if (o == null || !o.has("model")) {
            if (id == BuiltinRole.card(context).id) return BuiltinRole.avatar(context, this)
            return RoleAvatar(AvatarTexture.model(context))
        }
        val path = o.getString("model")
        if (path.isEmpty()) return RoleAvatar(null)
        return RoleAvatar(File(root,path),AvatarDefaults.parse(o))
    }

    fun save(edit: SharedPreferences.Editor, role: HostCharacter, model: RoleAvatar) {
        val o = model.defaults.json().put("name",role.name).put("description",role.description)
            .put("persona",role.persona).put("greeting",role.greeting).put("voice",role.voice)
            .put("published",role.published)
            .put("scenario",role.scenario).put("scenarioEdit",role.scenarioEdit)
        val file = model.manifest
        if (file == null) o.put("model","")
        else if (file.startsWith(root)) o.put("model",file.relativeTo(root).path)
        edit.putString(prefix+role.id,o.toString())
    }

    // A separate baseline survives local edits. Its key has the same owner boundary as the profile.
    private fun sourceKey(id: String) = "market:$accountKey:$id"
    private fun source(id: String) = prefs.getString(sourceKey(id), null)?.let(::JSONObject)

    fun hasUpdate(role: HostCharacter) = role.marketVersion.isNotEmpty() &&
        source(role.id)?.optString("version") != role.marketVersion

    fun customModel(id: String): Boolean {
        val saved = row(id) ?: return false
        val baseline = source(id)
        // Older releases did not record where an existing model came from.
        return if (baseline == null) saved.optString("model").isNotEmpty()
            else baseline.optBoolean("custom") || saved.optString("model") != baseline.optString("model")
    }

    fun saveMarket(edit: SharedPreferences.Editor, role: HostCharacter, model: RoleAvatar) {
        val old = row(role.id)
        val baseline = source(role.id)
        val card = JSONObject().put("name", role.name).put("greeting", role.greeting)
            .put("persona", role.persona).put("description", role.description)
        val fields = HostCore.call("roleInstall", JSONObject().put("card", card)
            .put("previous", old?.let { JSONObject(it, arrayOf("name", "greeting", "scenarioEdit")) })
            .put("baseline", baseline?.let { JSONObject(it, arrayOf("name", "greeting")) }))
        val updated = role.copy(name = fields.getString("name"), greeting = fields.getString("greeting"),
            scenarioEdit = fields.getString("scenarioEdit"))
        val meta = JSONObject().put("version", role.marketVersion).put("name", role.name)
            .put("greeting", role.greeting).put("custom", customModel(role.id))
            .put("model", model.manifest?.takeIf { it.startsWith(root) }?.relativeTo(root)?.path.orEmpty())
        save(edit, updated, model)
        edit.putString(sourceKey(role.id), meta.toString())
        edit.putString("marketVoice:$owner:${role.id}", role.androidVoice)
    }

    fun keepIfMissing(role: HostCharacter) {
        if (row(role.id) != null) return
        val edit = prefs.edit()
        save(edit, role, RoleAvatar(null))
        edit.apply()
    }

    fun remove(edit: SharedPreferences.Editor, id: String) {
        edit.remove(prefix+id).remove(liveKey(id)).remove(sourceKey(id)).remove("marketVoice:$owner:$id")
        if (prefs.getString("active:$owner",null) == id) edit.remove("active:$owner")
    }

    fun discard(model: RoleAvatar) {
        val file = model.manifest ?: return
        if (!file.startsWith(root)) return
        val folder = file.relativeTo(root).path.substringBefore('/')
        if (runCatching { UUID.fromString(folder) }.isSuccess) File(root,folder).deleteRecursively()
    }

    // A fresh directory is private to one pending edit. Only a successful save makes it visible.
    fun unpack(input: InputStream, expected: MarketAvatar? = null): RoleAvatar {
        val dir = File(root, UUID.randomUUID().toString())
        val zip = File(dir,"upload.zip")
        try {
            check(dir.mkdirs())
            val digest = MessageDigest.getInstance("SHA-256")
            zip.outputStream().use { out ->
                val buffer = ByteArray(65536)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    require(total <= (64L shl 20))
                    out.write(buffer,0,n)
                    digest.update(buffer,0,n)
                }
            }
            if (expected != null) require(digest.digest().joinToString("") { "%02x".format(it) } == expected.sha)
            ZipFile(zip).use { z ->
                require(z.size() in 1..256)
                val entries = z.entries().asSequence().filterNot { it.isDirectory || it.name.startsWith("__MACOSX/") }.toList()
                val files = entries.associateBy { it.name }
                require(files.size == entries.size)
                fun safe(path: String): String {
                    val name = path.removePrefix("./")
                    require(name.length in 1..512 && name.none { it == '\\' || it == ':' || it == '\u0000' } &&
                        name.split('/').none { it == ".." || it == "." || it.isBlank() })
                    return name
                }
                files.keys.forEach { safe(it) }
                val main = files.keys.single { it.endsWith(".model3.json") }
                val folder = main.removeSuffix(main.substringAfterLast('/'))
                var expanded = 0L
                fun extract(raw: String, suffix: String, mb: Int): File {
                    val name = safe(raw)
                    require(name.endsWith(suffix,true))
                    val e = files.getValue(folder+name)
                    require(e.size in 1..(mb.toLong() shl 20))
                    expanded += e.size
                    require(expanded <= (96L shl 20))
                    val dest = File(dir,name)
                    require(!dest.exists())
                    dest.parentFile!!.mkdirs()
                    z.getInputStream(e).use { src -> dest.outputStream().use { out ->
                        val buffer = ByteArray(65536)
                        var total = 0L
                        while (true) {
                            val n = src.read(buffer)
                            if (n < 0) break
                            total += n
                            require(total <= e.size)
                            out.write(buffer,0,n)
                        }
                        require(total == e.size)
                    } }
                    return dest
                }
                val manifest = extract(main.substringAfterLast('/'),".model3.json",1)
                val document = JSONObject(manifest.readText())
                val ref = document.getJSONObject("FileReferences")
                val moc = extract(ref.getString("Moc"),".moc3",32)
                moc.inputStream().use { require(ByteArray(4).also { b -> java.io.DataInputStream(it).readFully(b) }.decodeToString()=="MOC3") }
                val textures = ref.getJSONArray("Textures")
                require(textures.length() in 1..4)
                repeat(textures.length()) {
                    val f = extract(textures.getString(it),".png",32)
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.path,options)
                    require(options.outMimeType=="image/png" && options.outWidth in 1..8192 && options.outHeight in 1..8192)
                }
                if (ref.optString("Physics").isNotBlank()) JSONObject(extract(ref.getString("Physics"),".physics3.json",2).readText())
                if (!ref.has("Expressions")) {
                    val discovered = org.json.JSONArray()
                    files.keys.filter { it.startsWith(folder) && it.endsWith(".exp3.json") }.sorted().forEach { path ->
                        val file = path.removePrefix(folder)
                        val label = file.substringAfterLast('/').removeSuffix(".exp3.json")
                        discovered.put(JSONObject().put("File",file).put("Name",label))
                    }
                    ref.put("Expressions",discovered)
                    manifest.writeText(document.toString())
                }
                ref.optJSONArray("Expressions")?.let { faces ->
                    require(faces.length() <= MAX_AVATAR_EXPRESSIONS)
                    repeat(faces.length()) { i ->
                        val face = extract(faces.getJSONObject(i).getString("File"),".exp3.json",1)
                        JSONObject(face.readText()).getJSONArray("Parameters")
                    }
                }
                modelMotions(ref).values.distinct().forEach { path ->
                    val motion = JSONObject(extract(path,".motion3.json",4).readText())
                    require(motion.getJSONArray("Curves").length() > 0)
                }
                val triggers = if (folder+"phub/triggers.json" in files)
                    extract("phub/triggers.json",".json",1).readText() else null
                if (folder+"phub/actions.json" in files) {
                    AvatarActions.parse(extract("phub/actions.json",".json",1).readText(),triggers)
                } else require(triggers == null)
                return RoleAvatar(manifest,expected?.defaults ?: AvatarDefaults())
            }
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        } finally { zip.delete() }
    }
}
