package __PACKAGE__

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UriUtil
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class VideoFailure(val reason: String) : IOException(reason)

internal inline fun <T> File.extract(block: (MediaExtractor) -> T): T {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(absolutePath)
        return block(extractor)
    } finally { extractor.release() }
}

/** The final name is published only after local decoding and duration checks. */
internal class VideoDownload(private val context: Context, private val task: JSONObject,
                            private val dir: File, private val progress: (String, Int, Long) -> Unit,
                            private val transport: ((Request) -> Response)? = null) {
    private val hosts = task.getJSONArray("hosts").let { array ->
        (0 until array.length()).map { array.getString(it) }.toSet()
    }
    private val anyHost = task.getBoolean("anyHost")
    private val dns = AllowlistDns(hosts, anyHost, fakeIpResolver = AndroidVpnPublicDns(context))
    private val client = OkHttpClient.Builder().dns(dns).followRedirects(false).followSslRedirects(false)
        .readTimeout(20, TimeUnit.SECONDS).build()
    private val parts = File(dir, "parts").apply { mkdirs() }
    private val url = task.getString("url")
    private val prefs = context.getSharedPreferences("workbench_host_capability_consent", 0)
    private var bytes = 0L

    private val source = ServiceOrigin.parse(url)
    private val app = task.optString("appId")
    private val owner = task.optString("owner")
    private val grants = if (app.isBlank() || owner.isBlank()) null else
        context.getSharedPreferences(ServiceOrigin.scope(owner,app),Context.MODE_PRIVATE)
    private val storage = task.optString("storageConsent")
    private fun checkAccess() {
        if (!prefs.getBoolean(task.getString("consent"), true)) throw VideoFailure("网络授权已撤回")
        if (ServiceOrigin.scoped(source) &&
            grants?.getStringSet("origins",emptySet())?.contains(ServiceOrigin.key(source)) != true)
            throw VideoFailure("服务授权已失效，请从小程序重新授权")
    }

    private fun validate(raw: String, transientKey: Boolean): HttpUrl {
        checkAccess()
        return try {
            val uri = ServiceOrigin.parse(raw)
            if (!ServiceOrigin.scoped(uri)) HostMediaUrlPolicy.validate(raw,hosts,anyHost)
            else {
                // A playlist cannot borrow a grant for a different LAN service or port.
                if (ServiceOrigin.key(uri) != ServiceOrigin.key(source) ||
                    (!ServiceOrigin.local(uri.host) && !anyHost && uri.host.trimEnd('.') !in hosts))
                    throw IOException("origin not authorized")
                uri
            }
        } catch (_: IOException) {
            throw VideoFailure(if (transientKey) "密钥地址不在小程序授权范围内" else "视频地址不在小程序授权范围内")
        }
    }

    private fun request(raw: String, range: String? = null, validator: String? = null, transientKey: Boolean = false): Response {
        val uri = validate(raw,transientKey)
        if (!ServiceOrigin.local(uri.host) && !HostNetworkSettings.host().enabled) dns.lookup(uri.host)
        val cookie = if (storage.isNotEmpty() && grants != null && prefs.getBoolean(storage,true) &&
            ServiceOrigin.key(uri) == ServiceOrigin.key(source)) NetworkSessions(grants).header(uri) else null
        val request = Request.Builder().url(uri).header("Accept-Encoding", "identity").apply {
            if (raw == url && task.has("mp4Headers")) {
                require(uri.encodedPath.endsWith(".mp4", true))
                HostMediaSources.parseHeaders(task.getJSONObject("mp4Headers")).forEach { (name, value) ->
                    header(name, value)
                }
            }
            if (cookie != null) header("Cookie",cookie)
            if (range != null) header("Range", range)
            if (validator != null) header("If-Range", validator)
        }.build()
        val response = transport?.invoke(request) ?: ServiceOrigin.call(client,request) {
            checkAccess()
            cookie == null || prefs.getBoolean(storage,true)
        }.execute()
        if (response.code == 416) {
            response.close()
            parts.resolve("validator").delete()
            throw VideoFailure("续传范围失效，请重试")
        }
        if (!response.isSuccessful || (!transientKey && response.cacheControl.noStore)) {
            response.close()
            throw VideoFailure(when {
                response.isSuccessful -> "来源禁止离线保存"
                response.code in listOf(401,403) -> "来源拒绝访问，请从小程序重新获取授权"
                else -> "下载失败 HTTP ${response.code}"
            })
        }
        return response
    }

    private fun space() {
        if (parts.usableSpace < 96L * 1024 * 1024) throw VideoFailure("存储空间不足")
        checkAccess()
    }

    fun run(): File {
        val target = File(dir, "video.mp4")
        if (target.isFile) return target
        val tmp = File(dir, "assembling.mp4")
        val path = Uri.parse(url).path.orEmpty()
        val hls = path.endsWith(".m3u8", true) || !path.endsWith(".mp4",true) && request(url).use {
            it.header("Content-Type").orEmpty().contains("mpegurl", true) ||
                it.peekBody(7).string() == "#EXTM3U"
        }
        val expected = if (hls) hls(tmp) else { mp4(tmp); 0L }
        progress("校验离线视频", 100, bytes)
        try {
            verifyVideo(tmp, expected)
        } catch (e: Exception) {
            tmp.delete()
            parts.deleteRecursively()
            throw e
        }
        val fingerprint = tmp.inputStream().use { stream ->
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val block = ByteArray(128*1024)
            while (true) {
                val n = stream.read(block)
                if (n < 0) break
                digest.update(block,0,n)
                progress("校验离线视频",100,bytes)
            }
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        val stamp = dir.resolve("media.sha256")
        if (!stamp.exists() || stamp.readText() != fingerprint) {
            check(dir.resolve("analysis").deleteRecursively())
            val prep = dir.resolve("prep.json")
            check(!prep.exists() || prep.delete())
            stamp.publish(fingerprint)
        }
        checkAccess()
        check(tmp.renameTo(target))
        parts.deleteRecursively()
        return target
    }

    private fun mp4(tmp: File) {
        val tag = File(parts, "validator")
        val validator = tag.takeIf { it.exists() }?.readText()
        val start = if (validator == null) 0 else tmp.length()
        request(url, if (start > 0) "bytes=$start-" else null, validator).use { response ->
            val body = requireNotNull(response.body)
            val append = response.code == 206
            if (append && (start == 0L || response.header("ETag") != validator ||
                    response.header("Content-Range") != "bytes $start-${start + body.contentLength()-1}/${start + body.contentLength()}"))
                run { tag.delete(); throw VideoFailure("续传校验失败，请重试") }
            bytes = if (append) start else 0L
            val total = body.contentLength().let { if (it < 0) -1L else bytes + it }
            if (body.contentLength() > parts.usableSpace - 96L*1024*1024) throw VideoFailure("存储空间不足")
            java.io.FileOutputStream(tmp, append).use { output ->
                val etag = response.header("ETag")
                if (etag != null && !etag.startsWith("W/")) tag.writeText(etag) else tag.delete()
                val input = body.byteStream()
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    space()
                    output.write(buffer, 0, n)
                    bytes += n
                    progress("下载中", if (total > 0) (100 * bytes / total).toInt() else -1, bytes)
                }
                output.fd.sync()
            }
            check(total < 0 || total == bytes)
        }
    }

    private fun playlist(src: String) = request(src).use { response ->
        val body = requireNotNull(response.body)
        val data = body.source()
        if (data.request(4L * 1024 * 1024)) throw VideoFailure("播放列表过大")
        val bytes = data.readByteArray()
        // Media3 may ignore unsupported KEYFORMAT declarations. Never treat those as clear media.
        String(bytes,Charsets.UTF_8).lineSequence().map { it.trim() }.filter {
            it.startsWith("#EXT-X-KEY:")
        }.forEach { line ->
            val method = Regex("""(?:^|,)METHOD=([^,]+)""").find(line.substringAfter(':'))?.groupValues?.get(1)
            val format = Regex("""(?:^|,)KEYFORMAT="([^"]+)"""").find(line.substringAfter(':'))?.groupValues?.get(1)
            if (method !in setOf("AES-128","NONE") || format != null && format != "identity")
                throw VideoFailure("此视频使用 DRM 或不支持的加密格式，仅可在线播放")
        }
        HlsPlaylistParser().parse(Uri.parse(src), bytes.inputStream())
    }

    // RFC 8216 identity keys use the same origin checks as their media playlist.
    // Keep only the current key in memory. No credentials or key bytes go into task storage.
    private var currentKey: Pair<String,SecretKeySpec>? = null
    private fun segmentCipher(keyUrl: String, iv: String?): Cipher {
        val hex = iv?.lowercase()?.removePrefix("0x")
        if (hex == null || !hex.matches(Regex("[0-9a-f]{1,32}"))) throw VideoFailure("分片初始化向量无效")
        val vector = hex.padStart(32,'0').chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val key = currentKey?.takeIf { it.first == keyUrl }?.second ?: request(keyUrl,transientKey = true).use {
            val source = requireNotNull(it.body).source()
            if (source.request(17) || source.buffer.size != 16L) throw VideoFailure("来源未提供有效的分片密钥")
            val raw = source.readByteArray(16)
            try { SecretKeySpec(raw,"AES").also { value -> currentKey = keyUrl to value } }
            finally { raw.fill(0) }
        }
        return Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.DECRYPT_MODE,key,IvParameterSpec(vector))
        }
    }

    private fun hls(tmp: File): Long {
        val root = playlist(url)
        val lists = if (root is HlsMultivariantPlaylist) {
            val variants = root.variants.sortedBy { it.format.height }
            val height = task.optInt("height", 720)
            val variant = variants.lastOrNull { it.format.height <= height } ?: variants.first()
            val audio = root.audios.firstOrNull { it.groupId == variant.audioGroupId && it.url != null }
            listOfNotNull(playlist(variant.url.toString()), audio?.url?.let { playlist(it.toString()) })
        } else listOf(root)
        val streams = lists.map { it as? HlsMediaPlaylist ?: throw VideoFailure("不支持嵌套播放列表") }
        if (streams.any { !it.hasEndTag || it.segments.isEmpty() }) throw VideoFailure("仅支持完整点播视频")
        val total = streams.sumOf { it.segments.size }
        if (total > 30000) throw VideoFailure("分片数量过多")
        var completed = 0
        val inputs = streams.map { list ->
            if (list.segments.any { it.relativeDiscontinuitySequence != 0 })
                throw VideoFailure("暂不支持时间轴不连续的播放列表")
            list.segments.map { segment ->
                if (segment.hasGapTag) throw VideoFailure("播放列表缺少分片")
                val files = listOfNotNull(segment.initializationSegment, segment).map { part ->
                    if (part.drmInitData != null)
                        throw VideoFailure("此视频受 DRM 保护，仅可在线播放")
                    val keyUrl = part.fullSegmentEncryptionKeyUri?.let { UriUtil.resolve(list.baseUri,it) }
                    val cipher = keyUrl?.let { segmentCipher(it,part.encryptionIV) }
                    val src = UriUtil.resolve(list.baseUri, part.url)
                    val length = part.byteRangeLength
                    val start = part.byteRangeOffset
                    val range = if (length != C.LENGTH_UNSET.toLong()) "bytes=$start-${start+length-1}" else null
                    val identity = if (keyUrl == null) "$src|$range" else "$src|$range|$keyUrl|${part.encryptionIV}"
                    val file = File(parts, HostMediaFiles.digest(identity))
                    if (!file.exists()) {
                        val partial = File(parts, "pending")
                        request(src, range).use { response ->
                            if (range != null && (response.code != 206 ||
                                response.header("Content-Range")?.startsWith("bytes $start-${start+length-1}/") != true))
                                throw VideoFailure("分片范围不匹配")
                            var received = 0L
                            partial.outputStream().use { out ->
                                val input = requireNotNull(response.body).byteStream()
                                val buffer = ByteArray(128 * 1024)
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    space()
                                    received += n
                                    if (cipher == null) out.write(buffer,0,n)
                                    else cipher.update(buffer,0,n)?.let { out.write(it) }
                                    progress("下载分片", 100*completed/total, bytes + received)
                                }
                                if (cipher != null) {
                                    try { out.write(cipher.doFinal()) }
                                    catch (_: java.security.GeneralSecurityException) {
                                        throw VideoFailure("分片校验失败，请重新获取视频")
                                    }
                                }
                            }
                            check(partial.length() > 0 && (range == null || received == length))
                            check(partial.renameTo(file))
                        }
                    }
                    file
                }
                bytes += files.last().length()
                progress("下载分片", 100 * ++completed / total, bytes)
                files
            }
        }
        currentKey = null
        if (parts.usableSpace < bytes + 96L*1024*1024) throw VideoFailure("合并分片需要更多空间")
        muxVideo(inputs, tmp) { progress("合并分片", 100*it/total, bytes) }
        return streams.first().durationUs
    }
}

internal fun verifyVideo(file: File, expectedUs: Long): Long = file.extract { ex ->
    val track = (0 until ex.trackCount).firstOrNull {
        ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
    } ?: throw VideoFailure("未找到视频轨道")
    val duration = ex.getTrackFormat(track).getLong(MediaFormat.KEY_DURATION)
    if (duration <= 0 || duration + 500000 < expectedUs) throw VideoFailure("视频时长不完整")
    ex.selectTrack(track)
    ex.seekTo((duration-250000).coerceAtLeast(0), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    val buffer = ByteBuffer.allocateDirect(8*1024*1024)
    do {
        if (ex.readSampleData(buffer, 0) <= 0) throw VideoFailure("无法读取视频尾部")
    } while (ex.advance())
    duration / 1000
}
