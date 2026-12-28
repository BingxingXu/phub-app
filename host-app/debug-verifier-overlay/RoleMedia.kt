package __PACKAGE__

import android.content.Context
import kotlin.io.encoding.Base64
import java.io.File
import org.json.JSONObject

/** Installed media are account-local. Readers never contact the catalog or a model service. */
internal object RoleMedia {
    private val digest = Regex("[0-9a-f]{64}")
    private fun index(context: Context) = context.getSharedPreferences("installed-role-media", 0)
    private fun directory(context: Context, owner: String, id: String) =
        File(context.noBackupFilesDir, "role-media/" + HostServicePolicy.sha256Hex("$owner:$id".toByteArray()))

    fun installed(context: Context, owner: String, id: String) = index(context).getBoolean("ready:$owner:$id", false)
    fun portrait(context: Context, owner: String, id: String) = index(context).getString("portrait:$owner:$id", null)
    fun voice(context: Context, owner: String, id: String) = index(context).getString("voice:$owner:$id", null)

    fun read(context: Context, owner: String, id: String, hash: String): ByteArray? =
        runCatching {
            require(digest.matches(hash))
            File(directory(context, owner, id), hash).readBytes().takeIf { HostServicePolicy.sha256Hex(it) == hash }
        }.getOrNull()

    // Called only by explicit market operations. Publish both pointers after verified writes.
    fun install(context: Context, owner: String, role: HostCharacter, fetch: (String, Boolean) -> ByteArray) {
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
        save(role.portraitHash, false)
        save(role.voiceHash, true)
        val previous = listOfNotNull(portrait(context, owner, role.id), voice(context, owner, role.id))
        index(context).edit().putBoolean("ready:$owner:${role.id}", true)
            .putString("portrait:$owner:${role.id}", role.portraitHash)
            .putString("voice:$owner:${role.id}", role.voiceHash).apply()
        for (hash in previous) if (hash != role.portraitHash && hash != role.voiceHash && digest.matches(hash)) {
            File(dir, hash).delete()
        }
    }

    fun remove(context: Context, owner: String, id: String) {
        index(context).edit().remove("ready:$owner:$id").remove("portrait:$owner:$id").remove("voice:$owner:$id").apply()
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
