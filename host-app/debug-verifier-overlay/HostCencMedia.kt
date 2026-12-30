package __PACKAGE__

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.Call
import okhttp3.Request

/**
 * Hongguo's anonymous app API serves CENC AES-CTR progressive MP4s that Media3's
 * progressive extractor cannot decrypt itself. Decrypt the whole small episode
 * into the host's private cache once, then expose it to ExoPlayer as a normal
 * local progressive file with Range support.
 */
internal object HostCencMedia {
    private const val MAX_FILE = 128 * 1024 * 1024
    private const val CACHE_DIR = "phub-cenc"
    private const val MAX_CACHE_FILES = 8
    private const val MAX_CACHE_BYTES = 256L * 1024 * 1024
    private val locks = ConcurrentHashMap<String, Any>()

    private data class Box(val start: Int, val end: Int, val type: String, val payload: Int)
    private data class Sample(val offset: Int, val size: Int, val iv: ByteArray)
    private data class Stsc(val firstChunk: Int, val samplesPerChunk: Int)

    private fun u32(b: ByteArray, p: Int): Int =
        ((b[p].toInt() and 255) shl 24) or ((b[p + 1].toInt() and 255) shl 16) or
            ((b[p + 2].toInt() and 255) shl 8) or (b[p + 3].toInt() and 255)

    private fun u32i(b: ByteArray, p: Int): Int =
        (b[p].toInt() and 255) or ((b[p + 1].toInt() and 255) shl 8) or
            ((b[p + 2].toInt() and 255) shl 16) or ((b[p + 3].toInt() and 255) shl 24)

    private fun boxes(data: ByteArray, start: Int, end: Int): List<Box> {
        require(start >= 0 && end <= data.size && start <= end) { "invalid MP4 box range" }
        val out = ArrayList<Box>()
        var p = start
        var count = 0
        while (p + 8 <= end) {
            if (++count > 4096) throw IOException("MP4 结构过多")
            var size = u32(data, p)
            var header = 8
            if (size == 1) {
                if (p + 16 > end) throw IOException("MP4 扩展盒截断")
                val high = u32(data, p + 8)
                val low = u32(data, p + 12)
                if (high != 0 || low <= 0) throw IOException("MP4 扩展盒无效")
                size = low
                header = 16
            } else if (size == 0) size = end - p
            if (size < header || p + size > end) throw IOException("MP4 盒大小无效")
            val type = String(data, p + 4, 4, Charsets.US_ASCII)
            out.add(Box(p, p + size, type, p + header))
            p += size
        }
        return out
    }

    private fun child(data: ByteArray, parent: Box, type: String): Box? =
        boxes(data, parent.payload, parent.end).firstOrNull { it.type == type }

    private fun path(data: ByteArray, root: Box, vararg names: String): Box? {
        var current = root
        for (name in names) current = child(data, current, name) ?: return null
        return current
    }

    private fun readMp4Samples(data: ByteArray, stbl: Box, senc: Box): List<Sample> {
        val stsc = child(data, stbl, "stsc") ?: throw IOException("MP4 缺少 stsc")
        val stsz = child(data, stbl, "stsz") ?: throw IOException("MP4 缺少 stsz")
        val chunk = child(data, stbl, "stco") ?: child(data, stbl, "co64") ?: throw IOException("MP4 缺少块偏移")
        if (senc.payload + 8 > senc.end) throw IOException("MP4 senc 无效")
        val flags = u32(data, senc.payload) and 0xffffff
        if (flags and 2 != 0) throw IOException("暂不支持子样本加密")

        var p = stsc.payload + 4
        if (p + 4 > stsc.end) throw IOException("MP4 stsc 截断")
        val entryCount = u32(data, p)
        p += 4
        if (entryCount < 0 || entryCount > 100000) throw IOException("MP4 stsc 条目过多")
        val entries = ArrayList<Stsc>(entryCount)
        repeat(entryCount) {
            if (p + 12 > stsc.end) throw IOException("MP4 stsc 截断")
            entries.add(Stsc(u32(data, p), u32(data, p + 4)))
            p += 12
        }
        if (entries.isEmpty()) throw IOException("MP4 stsc 为空")

        p = stsz.payload + 4
        if (p + 8 > stsz.end) throw IOException("MP4 stsz 截断")
        val constant = u32(data, p)
        val sampleCount = u32(data, p + 4)
        p += 8
        if (sampleCount < 0 || sampleCount > 200000) throw IOException("MP4 样本过多")
        val sizes = IntArray(sampleCount)
        for (i in 0 until sampleCount) {
            if (constant != 0) sizes[i] = constant
            else {
                if (p + 4 > stsz.end) throw IOException("MP4 stsz 截断")
                sizes[i] = u32(data, p)
                p += 4
            }
        }

        p = chunk.payload + 4
        if (p + 4 > chunk.end) throw IOException("MP4 块偏移截断")
        val chunkCount = u32(data, p)
        p += 4
        if (chunkCount < 0 || chunkCount > 200000) throw IOException("MP4 块数量过多")
        val wide = chunk.type == "co64"
        val offsets = IntArray(chunkCount)
        for (i in 0 until chunkCount) {
            if (wide) {
                if (p + 8 > chunk.end) throw IOException("MP4 co64 截断")
                val high = u32(data, p)
                val low = u32(data, p + 4)
                if (high != 0 || low < 0) throw IOException("MP4 偏移过大")
                offsets[i] = low
                p += 8
            } else {
                if (p + 4 > chunk.end) throw IOException("MP4 stco 截断")
                offsets[i] = u32(data, p)
                p += 4
            }
        }

        val positions = IntArray(sampleCount)
        var sampleIndex = 0
        for (chunkNo in 1..chunkCount) {
            if (sampleIndex >= sampleCount) break
            var entry = entries.last()
            for (candidate in entries) if (candidate.firstChunk <= chunkNo) entry = candidate
            var current = offsets[chunkNo - 1]
            var n = 0
            while (n < entry.samplesPerChunk && sampleIndex < sampleCount) {
                positions[sampleIndex] = current
                val size = sizes[sampleIndex]
                current += size
                sampleIndex++
                n++
            }
        }
        if (sampleIndex != sampleCount) throw IOException("MP4 stsc 样本数量不匹配")

        val ivs = parseSencIv(data, senc, sampleCount)
        return List(sampleCount) { i -> Sample(positions[i], sizes[i], ivs[i]) }
    }

    private fun parseSencIv(data: ByteArray, box: Box, sampleCount: Int): Array<ByteArray> {
        val p0 = box.payload
        if (p0 + 8 > box.end) throw IOException("MP4 senc 无效")
        val count = u32(data, p0 + 4)
        if (count != sampleCount) throw IOException("MP4 senc 数量不匹配")
        var p = p0 + 8
        val remaining = box.end - p
        val ivSize = if (count > 0 && remaining == count * 16) 16 else 8
        val out = Array(count) { ByteArray(0) }
        for (i in 0 until count) {
            if (p + ivSize > box.end) throw IOException("MP4 senc 截断")
            out[i] = data.copyOfRange(p, p + ivSize)
            p += ivSize
        }
        return out
    }

    private fun stsdHasEncrypted(data: ByteArray, stsd: Box): Boolean {
        if (stsd.payload + 8 > stsd.end) return false
        var p = stsd.payload + 8
        val count = u32(data, stsd.payload + 4)
        for (i in 0 until count) {
            if (p + 8 > stsd.end) return false
            val size = u32(data, p)
            if (size < 8 || p + size > stsd.end) return false
            val type = String(data, p + 4, 4, Charsets.US_ASCII)
            if (type == "encv" || type == "enca") return true
            p += size
        }
        return false
    }

    private fun renameSampleEntry(data: ByteArray, stbl: Box) {
        val stsd = child(data, stbl, "stsd") ?: throw IOException("MP4 缺少 stsd")
        if (stsd.payload + 8 > stsd.end) throw IOException("MP4 stsd 无效")
        var p = stsd.payload + 8
        val count = u32(data, stsd.payload + 4)
        for (i in 0 until count) {
            if (p + 8 > stsd.end) throw IOException("MP4 stsd 截断")
            val size = u32(data, p)
            if (size < 8 || p + size > stsd.end) throw IOException("MP4 stsd 条目无效")
            val type = String(data, p + 4, 4, Charsets.US_ASCII)
            if (type == "encv" || type == "enca") {
                val childrenStart = p + 8 + if (type == "encv") 78 else 28
                var format = if (type == "enca") "mp4a" else "hvc1"
                if (type == "encv" && childrenStart <= p + size) {
                    val sinf = boxes(data, childrenStart, p + size).firstOrNull { it.type == "sinf" }
                    if (sinf != null) {
                        val frma = child(data, sinf, "frma")
                        if (frma != null && frma.payload + 4 <= frma.end) {
                            val candidate = String(data, frma.payload, 4, Charsets.US_ASCII)
                            if (candidate == "avc1" || candidate == "hvc1" || candidate == "hev1") format = candidate
                        }
                    }
                }
                val formatBytes = format.toByteArray(Charsets.US_ASCII)
                for (k in 0 until 4) data[p + 4 + k] = formatBytes[k]
                if (childrenStart <= p + size) {
                    for (child in boxes(data, childrenStart, p + size)) {
                        if (child.type != "sinf") continue
                        val free = "free".toByteArray(Charsets.US_ASCII)
                        for (k in 0 until 4) data[child.start + 4 + k] = free[k]
                        for (j in child.payload until child.end) data[j] = 0
                    }
                }
            }
            p += size
        }
    }

    private fun decryptMp4(data: ByteArray, key: ByteArray): ByteArray {
        if (key.size != 16) throw IOException("CENC 密钥无效")
        val top = boxes(data, 0, data.size)
        val moov = top.firstOrNull { it.type == "moov" } ?: throw IOException("MP4 缺少 moov")
        val media = top.filter { it.type == "mdat" }
        if (media.isEmpty()) throw IOException("MP4 缺少媒体数据")
        val tracks = boxes(data, moov.payload, moov.end).filter { it.type == "trak" }
        var samples = ArrayList<Sample>()
        var sawEncrypted = false
        for (track in tracks) {
            val stbl = path(data, track, "mdia", "minf", "stbl") ?: continue
            val senc = child(data, stbl, "senc") ?: continue
            val stsd = child(data, stbl, "stsd") ?: continue
            if (stsdHasEncrypted(data, stsd)) sawEncrypted = true
            val trackSamples = readMp4Samples(data, stbl, senc)
            if (trackSamples.isNotEmpty()) {
                renameSampleEntry(data, stbl)
                samples.addAll(trackSamples)
            }
        }
        if (!sawEncrypted) return data
        if (samples.isEmpty()) throw IOException("MP4 缺少可解密的 CENC 样本")
        samples.sortBy { it.offset }
        var previousEnd = 0
        for (sample in samples) {
            if (sample.offset < 0 || sample.size < 0 || sample.offset + sample.size > data.size)
                throw IOException("CENC 样本范围无效")
            if (sample.offset < previousEnd) throw IOException("CENC 样本重叠")
            if (sample.size == 0) continue
            val inMedia = media.any { sample.offset >= it.payload && sample.offset + sample.size <= it.end }
            if (!inMedia) throw IOException("CENC 样本不在媒体区")
            previousEnd = sample.offset + sample.size
        }
        val secret = SecretKeySpec(key, "AES")
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        for (sample in samples) {
            if (sample.size == 0) continue
            val counter = ByteArray(16)
            System.arraycopy(sample.iv, 0, counter, 0, sample.iv.size)
            cipher.init(Cipher.DECRYPT_MODE, secret, IvParameterSpec(counter))
            val plain = cipher.doFinal(data, sample.offset, sample.size)
            System.arraycopy(plain, 0, data, sample.offset, plain.size)
        }
        return data
    }

    private fun digest(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) out.append(String.format("%02x", b.toInt() and 255))
        return out.toString()
    }

    private fun download(src: String, client: Call.Factory): ByteArray {
        val request = Request.Builder().url(src).header("Accept-Encoding", "identity").build()
        val call = client.newCall(request)
        call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("加密视频下载失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("加密视频响应为空")
            val declared = body.contentLength()
            if (declared > MAX_FILE) throw IOException("加密视频超出大小限制")
            val out = ByteArrayOutputStream()
            var total = 0L
            body.byteStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_FILE) throw IOException("加密视频超出大小限制")
                    out.write(buffer, 0, read)
                }
            }
            return out.toByteArray()
        }
    }

    private fun prune(directory: File, keep: File) {
        val files = directory.listFiles { file -> file.isFile && file.extension == "mp4" }?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        var kept = 0
        for (file in files) {
            total += file.length()
            if (file.absolutePath != keep.absolutePath) kept++
            if (kept > MAX_CACHE_FILES || total > MAX_CACHE_BYTES) {
                file.delete()
            }
        }
    }

    fun decryptToCache(context: Context, src: String, key: ByteArray, client: Call.Factory): File {
        val keyHex = key.joinToString("") { "%02x".format(it.toInt() and 255) }
        val name = digest(src + "\u0000" + keyHex)
        val directory = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
        val target = File(directory, "$name.mp4")
        if (target.isFile && target.length() > 0) return target
        val lock = locks.computeIfAbsent(name) { Any() }
        synchronized(lock) {
            if (target.isFile && target.length() > 0) return target
            val encrypted = download(src, client)
            val plain = decryptMp4(encrypted.copyOf(), key)
            val temp = File(directory, "$name.${System.nanoTime()}.part")
            try {
                temp.writeBytes(plain)
                if (!temp.renameTo(target)) {
                    target.delete()
                    if (!temp.renameTo(target)) throw IOException("无法保存解密视频")
                }
            } finally {
                if (temp.exists()) temp.delete()
            }
            prune(directory, target)
            return target
        }
    }
}

internal class HostCencDataSource(
    private val context: Context,
    private val src: String,
    private val key: ByteArray,
    private val client: Call.Factory,
) : DataSource {
    private var file: RandomAccessFile? = null
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L

    override fun addTransferListener(transferListener: TransferListener) {}

    override fun open(dataSpec: DataSpec): Long {
        close()
        val target = HostCencMedia.decryptToCache(context, src, key, client)
        val f = RandomAccessFile(target, "r")
        val total = f.length()
        if (dataSpec.position > total) {
            f.close()
            throw DataSourceException(DataSourceException.POSITION_OUT_OF_RANGE)
        }
        f.seek(dataSpec.position)
        val available = total - dataSpec.position
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(dataSpec.length, available)
        position = dataSpec.position
        file = f
        uri = dataSpec.uri
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val f = file ?: return C.RESULT_END_OF_INPUT
        val want = minOf(length.toLong(), remaining).toInt()
        f.seek(position)
        val count = f.read(buffer, offset, want)
        if (count < 0) return C.RESULT_END_OF_INPUT
        position += count
        remaining -= count
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        file?.close()
        file = null
        uri = null
        position = 0
        remaining = 0
    }
}
