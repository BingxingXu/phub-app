package __PACKAGE__

import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Files stay sealed until the ordinary current-frame HEAD authorizes playback.
// Keys are transient. Never write them to preferences, logs or cache metadata.
internal class HostMediaGroup(private val cache: HostMediaFiles) {
    data class Item(val handle: String, val bytes: Long)
    data class Plan(val branch: String, val revision: Long, val group: String, val items: List<Item>, val missing: Long)

    fun ciphertext(handle: String?): File? = handle?.takeIf { hex.matches(it) }?.let(cache::find)

    fun usage() = cache.groupBytes()
    fun clear() = check(cache.trimGroup(0) == 0L)

    fun plan(branch: String, revision: Long, group: String, json: JSONObject): Plan {
        val files = json.getJSONArray("files")
        require(files.length() <= 10000)
        val items = List(files.length()) { i ->
            val obj = files.getJSONObject(i)
            Item(obj.getString("handle"),obj.getLong("bytes")).also {
                require(it.handle.matches(hex) && it.bytes in 1..(501L * 1048576))
            }
        }
        require(items.sumOf { it.bytes } == json.getLong("bytes"))
        return Plan(branch,revision,group,items,items.filterNot(::present).sumOf { it.bytes })
    }

    fun complete(plan: Plan) = plan.items.all(::present)

    private fun present(item: Item) = cache.find(item.handle)?.length() == item.bytes

    fun download(plan: Plan, receive: (Item,File) -> Unit, progress: (Int) -> Unit) {
        val total = plan.items.sumOf { it.bytes }
        require(total <= LIMIT)
        var done = 0L
        for (item in plan.items) {
            check(!Thread.currentThread().isInterrupted)
            if (!present(item)) {
                checkNotNull(cache.storeLimited(item.handle,item.bytes,LIMIT) { file -> receive(item,file) })
            }
            done += item.bytes
            progress((100 * done / total).toInt())
        }
        check(complete(plan))
    }

    fun unlock(handle: String?, secret: String?, size: Long, digest: String, player: HostMediaFiles): File? {
        if (handle == null || secret == null || !hex.matches(handle) || !hex.matches(secret)) return null
        val sealed = cache.find(handle) ?: return null
        val key = SecretKeySpec(secret.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),"AES")
        return try {
            player.store(digest,size) { file ->
                DataInputStream(sealed.inputStream().buffered()).use { input ->
                    file.outputStream().use { out ->
                        var remaining = size
                        var ordinal = 0
                        while (remaining > 0) {
                            val count = minOf(remaining,4194304L).toInt()
                            val nonce = ByteArray(12).also { input.readFully(it) }
                            val part = ByteArray(count + 16).also { input.readFully(it) }
                            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                            cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,nonce))
                            cipher.updateAAD(ByteBuffer.allocate(4).putInt(ordinal++).array())
                            out.write(cipher.doFinal(part))
                            remaining -= count
                        }
                        check(input.read() == -1)
                    }
                }
                check(HostMediaFiles.checksum(file) == digest)
            }
        } catch (_: Exception) {
            sealed.delete()
            null
        }
    }

    companion object {
        const val LIMIT = 192L * 1048576
        private val hex = Regex("[0-9a-f]{64}")
    }
}
