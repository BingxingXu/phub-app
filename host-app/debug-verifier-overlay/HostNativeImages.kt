package __PACKAGE__

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Image bytes remain in private native files; only this metadata reaches JavaScript. */
internal data class HostNativeImageResource(
    val src: String, val width: Int, val height: Int, val byteLength: Long,
)

/** One live capability session owns every resource and rechecks consent at display time. */
internal class HostNativeImages(
    context: Context,
    private val calls: Call.Factory,
    private val validateUrl: (String) -> HttpUrl,
    private val requireActive: () -> Unit,
    private val disk: HostMediaFiles? = null,
    private val checkCached: (String) -> Unit = {},
) {
    private data class Entry(val key: String, val token: String, val file: File,
        val resource: HostNativeImageResource)
    private val session = UUID.randomUUID().toString()
    private val directory = File(context.cacheDir, "workbench-images/$session")
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private var cachedBytes = 0L
    private val closed = AtomicBoolean(false)
    private val generation = AtomicLong(0)
    private val pending = ConcurrentHashMap.newKeySet<ImageJob>()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    private val executor = ThreadPoolExecutor(2, 2, 0L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(16))

    init {
        cleanAbandonedDirectories(context)
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("无法创建图片缓存")
    }

    fun prepare(raw: String, rawOptions: String?, success: (HostNativeImageResource) -> Unit,
        failure: (Throwable) -> Unit) {
        val epoch = generation.get()
        try {
            checkEpoch(epoch)
            val url = validateUrl(raw)
            val options = HostNativeImageOptions.parse(rawOptions, validateUrl)
            val identity = buildString {
                append(url).append('\u0000')
                options.session?.let { append(it).append('\u0000') }
                options.headers.toSortedMap().forEach { (key, value) -> append(key).append(':').append(value).append('\u0000') }
                options.decrypt?.let { append(it.algorithm).append('\u0000').append(it.key).append('\u0000').append(it.iv) }
            }
            val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val cached = synchronized(lock) { entries[key]?.takeIf { it.file.isFile }?.resource }
            if (cached != null) {
                checkEpoch(epoch)
                success(cached)
                return
            }
            val job = ImageJob(url, options, key, epoch, success, failure)
            pending.add(job)
            if (generation.get() != epoch) job.fail(HostNativeImageException("cancelled", "图片加载已取消"))
            else if (closed.get()) job.fail(HostNativeImageException("closed", "图片会话已关闭"))
            else try { executor.execute(job) }
            catch (_: RejectedExecutionException) { job.fail(HostNativeImageException("busy", "图片加载队列已满，请稍后重试")) }
        } catch (error: Exception) { failure(error) }
    }

    fun resolve(src: String): File? {
        checkActive()
        val token = token(src) ?: return null
        return synchronized(lock) {
            val found = entries.values.firstOrNull { it.token == token && it.file.isFile } ?: return@synchronized null
            entries[found.key]
            found.file
        }
    }

    fun ownsFile(src: String): Boolean {
        checkActive()
        val uri = Uri.parse(src)
        if (uri.scheme != "file" || !uri.authority.isNullOrEmpty() || uri.query != null || uri.fragment != null) return false
        return synchronized(lock) { entries.values.any { it.file.absolutePath == uri.path && it.file.isFile } }
    }

    fun release(src: String) {
        val token = token(src) ?: return
        synchronized(lock) {
            val entry = entries.values.firstOrNull { it.token == token } ?: return
            entries.remove(entry.key)
            cachedBytes -= entry.file.length()
            entry.file.delete()
        }
    }

    /** Cached display files survive ordinary backgrounding, but pending work does not. */
    fun pause() {
        generation.incrementAndGet()
        pending.toList().forEach { it.fail(HostNativeImageException("cancelled", "图片加载已取消")) }
        executor.queue.clear()
        activeCalls.forEach { it.cancel() }
    }

    fun revoke() {
        pause()
        synchronized(lock) {
            entries.values.forEach { it.file.delete() }
            entries.clear()
            cachedBytes = 0L
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        revoke()
        executor.shutdownNow()
        // Running jobs remove their private work directories in finally.
        synchronized(lock) { directory.deleteRecursively() }
    }

    private fun checkActive() {
        if (closed.get()) throw HostNativeImageException("closed", "图片会话已关闭")
        requireActive()
    }

    private fun checkEpoch(epoch: Long) {
        if (generation.get() != epoch) throw HostNativeImageException("cancelled", "图片加载已取消")
        checkActive()
    }

    private fun token(src: String): String? {
        val prefix = "phub-image://$session/"
        if (!src.startsWith(prefix)) return null
        return src.removePrefix(prefix).takeIf { TOKEN.matches(it) }
    }

    private inner class ImageJob(
        val url: HttpUrl, val options: HostNativeImageOptions, val key: String, val epoch: Long,
        val success: (HostNativeImageResource) -> Unit, val failure: (Throwable) -> Unit,
    ) : Runnable {
        private val finished = AtomicBoolean(false)
        fun fail(error: Throwable) {
            if (finished.compareAndSet(false, true)) {
                pending.remove(this)
                runCatching { failure(error) }
            }
        }

        private fun check() {
            if (finished.get()) throw HostNativeImageException("cancelled", "图片加载已取消")
            checkEpoch(epoch)
        }

        override fun run() {
            val work = File(directory, "work-${UUID.randomUUID()}")
            try {
                check()
                if (!work.mkdirs()) throw IOException("无法创建图片临时文件")
                val request = Request.Builder().url(url).tag(HostNativeImageOptions::class.java,options).apply {
                    options.headers.forEach { (name, value) -> header(name, value) }
                }.build()
                val call = calls.newCall(request)
                val downloaded = File(work, "download")
                val diskKey = "image:${System.currentTimeMillis() / 21600000L}:$key"
                val cached = disk?.find(diskKey)
                var persist = false
                val byteLength = if (cached != null) {
                    checkCached(url.toString())
                    cached.inputStream().use { input ->
                        downloaded.outputStream().use { HostNativeImagePolicy.copyBounded(input, it, checkActive = ::check) }
                    }
                } else try {
                    activeCalls.add(call)
                    check()
                    call.execute().use { response ->
                        if (!response.isSuccessful) throw HostNativeImageException("http_error", "图片返回 ${response.code}")
                        persist = response.code == 200 && !response.cacheControl.noStore &&
                            !response.cacheControl.noCache && response.cacheControl.maxAgeSeconds == -1
                        val body = response.body ?: throw HostNativeImageException("image_invalid_format", "图片内容为空")
                        if (body.contentLength() > HostNativeImagePolicy.MAX_DOWNLOAD_BYTES)
                            throw HostNativeImageException("image_too_large", "图片超过 200 MB 下载上限")
                        FileOutputStream(downloaded).use { output ->
                            body.byteStream().use { input -> HostNativeImagePolicy.copyBounded(input, output, checkActive = ::check) }
                        }
                    }
                } finally { activeCalls.remove(call) }
                check()
                val decoded = File(work, "decoded")
                HostNativeImagePolicy.decodeFile(downloaded, decoded, options, ::check)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(decoded.absolutePath, bounds)
                val sample = HostNativeImagePolicy.sampleSize(bounds.outWidth, bounds.outHeight)
                val bitmap = BitmapFactory.decodeFile(decoded.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample })
                    ?: throw HostNativeImageException("image_invalid_format", "图片无法解码")
                val display = File(work, "display.png")
                val width = bitmap.width
                val height = bitmap.height
                try {
                    // Recheck actual decoder output too; declared dimensions are untrusted.
                    if (width.toLong() * height > 4_194_304L || maxOf(width, height) > 4096)
                        throw HostNativeImageException("image_dimensions_invalid", "图片解码尺寸超过限制")
                    check()
                    FileOutputStream(display).use { output ->
                        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("图片缓存写入失败")
                    }
                } finally { bitmap.recycle() }
                decoded.delete()
                if (persist) runCatching { disk?.store(diskKey, byteLength) { downloaded.copyTo(it, overwrite = true) } }
                downloaded.delete()
                check()
                val result = synchronized(lock) {
                    check()
                    val existing = entries[key]?.takeIf { it.file.isFile }
                    if (existing != null) existing.resource else {
                        val size = display.length()
                        if (size <= 0L || size > HostNativeImagePolicy.MAX_CACHE_BYTES) throw IOException("图片缓存大小无效")
                        while (entries.isNotEmpty() && (cachedBytes + size > HostNativeImagePolicy.MAX_CACHE_BYTES || entries.size >= 64)) {
                            val oldest = entries.entries.iterator().next()
                            entries.remove(oldest.key)
                            cachedBytes -= oldest.value.file.length()
                            oldest.value.file.delete()
                        }
                        val token = UUID.randomUUID().toString()
                        val target = File(directory, "$token.png")
                        if (!display.renameTo(target)) throw IOException("图片缓存写入失败")
                        val resource = HostNativeImageResource("phub-image://$session/$token", width, height, byteLength)
                        entries[key] = Entry(key, token, target, resource)
                        cachedBytes += size
                        resource
                    }
                }
                check()
                if (finished.compareAndSet(false, true)) {
                    pending.remove(this)
                    runCatching { success(result) }
                }
            } catch (error: Throwable) { fail(error) }
            finally {
                work.deleteRecursively()
                if (closed.get()) directory.delete()
            }
        }
    }

    companion object {
        private val TOKEN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val cleaned = AtomicBoolean(false)
        private fun cleanAbandonedDirectories(context: Context) {
            synchronized(cleaned) {
                if (cleaned.compareAndSet(false, true)) File(context.cacheDir, "workbench-images").deleteRecursively()
            }
        }
    }
}
