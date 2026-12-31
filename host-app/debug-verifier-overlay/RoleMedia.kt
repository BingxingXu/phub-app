package __PACKAGE__

import android.content.Context
import android.content.SharedPreferences
import kotlin.io.encoding.Base64
import org.json.JSONObject
import java.io.File

/** Installed media are account-local. Readers never contact the catalog or a model service. */
internal object RoleMedia {
    private val digest = Regex("[0-9a-f]{64}")
    private fun profiles(context: Context) = context.getSharedPreferences("home_role_profiles", 0)
    private fun legacy(context: Context) = context.getSharedPreferences("installed-role-media", 0)
    private fun index(context: Context, owner: String, id: String) = profiles(context)
        .takeIf { it.contains("ready:$owner:$id") } ?: legacy(context)
    private fun directory(context: Context, owner: String, id: String) =
        File(context.noBackupFilesDir, "role-media/" + HostServicePolicy.sha256Hex("$owner:$id".toByteArray()))

    fun installed(context: Context, owner: String, id: String) = index(context,owner,id).getBoolean("ready:$owner:$id", false)
    fun portrait(context: Context, owner: String, id: String) = index(context,owner,id).getString("portrait:$owner:$id", null)
    fun voice(context: Context, owner: String, id: String) = index(context,owner,id).getString("voice:$owner:$id", null)

    fun read(context: Context, owner: String, id: String, hash: String): ByteArray? =
        runCatching {
            require(digest.matches(hash))
            File(directory(context, owner, id), hash).readBytes().takeIf { HostServicePolicy.sha256Hex(it) == hash }
        }.getOrNull()

    // Called only by explicit market operations. Publish both pointers after verified writes.
    fun install(context: Context, owner: String, role: HostCharacter,
                profile: (SharedPreferences.Editor) -> Unit, fetch: (String, Boolean) -> ByteArray) {
        val dir = directory(context, owner, role.id)
        fun save(hash: String?, audio: Boolean) {
            if (hash == null || read(context, owner, role.id, hash) != null) return
            require(digest.matches(hash))
            val bytes = fetch(hash, audio)
            require(HostServicePolicy.sha256Hex(bytes) == hash)
            check(dir.mkdirs() || dir.isDirectory)
            val tmp = File.createTempFile("download-", ".tmp", dir)
            try {
                tmp.writeBytes(bytes)
                check(tmp.renameTo(File(dir, hash)))
            } finally { tmp.delete() }
        }
        val previous = listOfNotNull(portrait(context, owner, role.id), voice(context, owner, role.id))
        val added = listOfNotNull(role.portraitHash,role.voiceHash).filter { it !in previous &&
            digest.matches(it) && !File(dir,it).exists() }
        try {
            save(role.portraitHash, false)
            save(role.voiceHash, true)
            // One preferences image contains both verified media pointers and the role revision.
            val edit = profiles(context).edit().putBoolean("ready:$owner:${role.id}", true)
                .putString("portrait:$owner:${role.id}", role.portraitHash)
                .putString("voice:$owner:${role.id}", role.voiceHash)
            profile(edit)
            edit.apply()
        } catch (failure: Exception) {
            for (hash in added) if (hash != portrait(context,owner,role.id) && hash != voice(context,owner,role.id))
                File(dir,hash).delete()
            throw failure
        }
        for (hash in previous) if (hash != role.portraitHash && hash != role.voiceHash && digest.matches(hash)) {
            File(dir, hash).delete()
        }
    }

    fun remove(context: Context, owner: String, id: String) {
        for (store in listOf(legacy(context),profiles(context)))
            store.edit().remove("ready:$owner:$id").remove("portrait:$owner:$id").remove("voice:$owner:$id").apply()
        directory(context, owner, id).deleteRecursively()
    }
}

internal data class RoleReference(val owner: String, val id: String, val hash: String) {
    fun read(context: Context): Pair<String, ByteArray>? = runCatching {
        val data = RoleMedia.read(context, owner, id, hash) ?: return null
        decode(data)
    }.getOrNull()

    companion object {
        fun decode(data: ByteArray): Pair<String, ByteArray> {
            val json = JSONObject(String(data, Charsets.UTF_8))
            val text = json.getString("text").trim()
            val pcm = Base64.decode(json.getString("pcm"))
            require(text.length in 1..300 && pcm.size in 48000..720000 && pcm.size % 2 == 0)
            return text to pcm
        }
    }
}
