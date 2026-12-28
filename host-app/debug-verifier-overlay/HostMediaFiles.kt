package __PACKAGE__

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Complete, re-downloadable payloads. Never store URL parameters or headers in file names. */
internal class HostMediaFiles(private val directory: File, private val scope: String, grouped: Boolean = false) {
    // Only speculative downloads are grouped. They count towards the existing
    // global cap and can be evicted independently of demanded player media.
    private val prefix = if (grouped) digest(scope).take(24) else ""
    private fun target(key: String) = File(directory, prefix + digest("$scope\u0000$key").drop(prefix.length))
    private fun group() = entries(directory).filter { prefix.isNotEmpty() && it.name.startsWith(prefix) }
    fun groupBytes() = synchronized(lock) { group().sumOf { it.length() } }
    fun trimGroup(limit: Long) = synchronized(lock) {
        require(limit >= 0 && prefix.isNotEmpty())
        val files = group().sortedBy { it.lastModified() }
        var bytes = files.sumOf { it.length() }
        for (file in files) {
            if (bytes <= limit) break
            val size = file.length()
            if (file.delete()) bytes -= size
        }
        bytes
    }
    fun verified(key: String, size: Long): File? {
        val file = find(key) ?: return null
        return try { file.takeIf { it.length() == size && checksum(it) == key } }
        catch (_: IOException) { null }
    }

    fun find(key: String): File? = synchronized(lock) {
        val file = target(key)
        if (file.length() == 0L) return null
        file.setLastModified(System.currentTimeMillis())
        file
    }

    fun store(key: String, size: Long, write: (File) -> Unit) = storeLimited(key, size, LIMIT, write)
    fun storeLimited(key: String, size: Long, limit: Long, write: (File) -> Unit): File? {
        val before = synchronized(lock) { generation }
        if (size !in 1..minOf(limit,LIMIT) || (!directory.isDirectory && !directory.mkdirs())) return null
        val temp = File.createTempFile("part-", ".tmp", directory)
        try {
            write(temp)
            if (temp.length() != size) throw IOException("Incomplete media")
            synchronized(lock) {
                if (before != generation) return null
                if (prefix.isNotEmpty() && trimGroup(limit - size) > limit - size) return null
                val file = target(key)
                if (!temp.renameTo(file)) return null
                val files = entries(directory).sortedBy { it.lastModified() }
                var bytes = files.sumOf { it.length() }
                for (old in files) {
                    if (bytes <= LIMIT) break
                    val length = old.length()
                    if (old != file && old.delete()) bytes -= length
                }
                return file
            }
        } finally { temp.delete() }
    }

    data class Sizes(val images: Long, val other: Long)

    companion object {
        private const val LIMIT = 256L * 1024 * 1024
        private val lock = Any()
        private var generation = 0L
        fun checksum(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    md.update(buffer,0,n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }

        private fun entries(dir: File) = dir.listFiles().orEmpty().filter {
            if (it.name.startsWith("part-") && System.currentTimeMillis() - it.lastModified() > 86400000L) it.delete()
            it.isFile && it.name.length == 64
        }
        fun bytes(dir: File) = synchronized(lock) { entries(dir).sumOf { it.length() } }
        // Names are opaque hashes, including for older downloads. Inspect only the header.
        private fun isImage(file: File): Boolean {
            val header = ByteArray(12)
            val length = file.inputStream().use { it.read(header) }
            if (length < 4) return false
            val signature = String(header, Charsets.ISO_8859_1)
            return signature.startsWith("\u00ff\u00d8\u00ff") || signature.startsWith("\u0089PNG") ||
                signature.startsWith("GIF8") || signature.startsWith("BM") ||
                (signature.startsWith("RIFF") && signature.endsWith("WEBP")) ||
                signature.substring(4) in listOf("ftypavif", "ftypheic", "ftypheix")
        }

        fun sizes(dir: File): Sizes {
            var images = 0L
            var other = 0L
            for (file in entries(dir)) {
                try {
                    if (isImage(file)) images += file.length() else other += file.length()
                } catch (error: java.io.FileNotFoundException) {
                    if (file.exists()) throw error // Evicted while counting.
                }
            }
            return Sizes(images, other)
        }

        fun clear(dir: File, images: Boolean? = null) = synchronized(lock) {
            generation++
            for (file in entries(dir)) {
                if (images != null && isImage(file) != images) continue
                if (!file.delete() && file.exists()) throw IOException("Cannot clear media")
            }
        }
    }
}
