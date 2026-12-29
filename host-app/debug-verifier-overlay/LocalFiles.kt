package __PACKAGE__

import android.content.Context
import android.net.Uri
import android.os.Build
import java.io.File
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext

internal class LocalFiles(
    val name: String, val size: Long, val sha: String,
    private val base: String = baseSmall,
    val remoteName: String = name,
    val projector: LocalFiles? = null,
    val companionVersion: Int? = null,
) {
    val url get() = "$base/$remoteName.gguf"
    val isCompanion get() = companionVersion != null
    val title get() = companionVersion?.let { tr(R.string.host_local_phub) + " V$it" } ?: when (base) {
        baseMini -> "OpenBMB"
        baseHuihui -> tr(R.string.host_local_huihui)
        else -> "Unsloth"
    }
    val description get() = if (base == baseMini) "MiniCPM5 1B · Q4_K_M" else "Qwen3.5 0.8B · Q4_K_M"
    val label get() = "$title · $description"
    fun file(context: Context) = File(context.noBackupFilesDir, "llm/$name.gguf")
    fun ready(context: Context) = file(context).length() == size

    // Only the installer can replace a model in the private directory, via atomic rename.
    // Hash on a worker at first use, then check the stamp again before each inference.
    private var verifiedFile: Pair<File, Long>? = null

    @Synchronized fun verified(path: File): Boolean {
        if (!path.isFile || path.length() != size) return false
        val stamp = path to path.lastModified()
        if (verifiedFile == stamp) return true
        val valid = try {
            val digest = MessageDigest.getInstance("SHA-256")
            path.inputStream().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            path.length() == size && path.lastModified() == stamp.second &&
                digest.digest().joinToString("") { "%02x".format(it) } == sha
        } catch (_: java.io.IOException) {
            false
        }
        if (valid) verifiedFile = stamp
        return valid
    }

    private val lock = Mutex()

    suspend fun install(context: Context, uri: Uri?, progress: (Int) -> Unit) = lock.withLock {
        if (ready(context)) return@withLock
        val dest = file(context)
        dest.parentFile!!.mkdirs()
        val part = File(dest.path + ".part")
        val coroutine = currentCoroutineContext()
        fun copy(stream: java.io.InputStream, offset: Long) {
            java.io.FileOutputStream(part, offset > 0).use { out ->
                val buf = ByteArray(128 * 1024)
                var total = offset
                var percent = -1
                while (true) {
                    coroutine.ensureActive()
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    check(total <= size) { tr(R.string.host_local_large) }
                    out.write(buf, 0, n)
                    val next = (total * 100 / size).toInt()
                    if (next != percent) { progress(next); percent = next }
                }
            }
        }
        if (uri != null) {
            try {
                checkNotNull(context.contentResolver.openInputStream(uri)).use { copy(it, 0) }
            } catch (e: Exception) {
                part.delete()
                throw e
            }
        } else if (part.length() < size) {
            val offset = part.length()
            val request = Request.Builder().url(url).header("Range","bytes=$offset-").build()
            progress((offset * 100 / size).toInt())
            val call = client.hostCall(request)
            coroutineScope {
                // Stop a pending connect/read as soon as the settings job is cancelled.
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try {
                    call.execute().use { response ->
                        check(response.isSuccessful) { "HTTP ${response.code}" }
                        val from = if (response.code == 206) offset else 0L
                        copy(checkNotNull(response.body).byteStream(), from)
                    }
                } catch (e: java.io.IOException) {
                    coroutine.ensureActive()
                    throw e
                } finally {
                    watcher.cancel()
                }
            }
        }
        progress(100)
        val digest = MessageDigest.getInstance("SHA-256")
        part.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                coroutine.ensureActive()
                val n = input.read(buffer)
                if (n == -1) break
                digest.update(buffer, 0, n)
            }
        }
        if (part.length() != size || digest.digest().joinToString("") { "%02x".format(it) } != sha) {
            part.delete()
            error(tr(R.string.host_local_invalid))
        }
        coroutine.ensureActive()
        check(part.renameTo(dest))
    }

    companion object {
        private const val baseSmall = "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/6ab461498e2023f6e3c1baea90a8f0fe38ab64d0"
        private val client by lazy { OkHttpClient() }
        private const val baseHuihui = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-0.8B-abliterated-GGUF/resolve/a8afb4737641a05ee0d02b0cef43ac3b6404db28"
        private const val baseMini = "https://huggingface.co/openbmb/MiniCPM5-1B-GGUF/resolve/5385560dd3e232bcc3577fd9442c332cad2facbd"
        private const val huihuiPrefix = "Huihui-Qwen3.5-0.8B-abliterated."
        val vision = LocalFiles("mmproj", 204987232,
            "56e4c6cfe73b0c82e3e82bc518d7591997e61d81f723fc41a586f4fa69ea2453",
            remoteName = "mmproj-F16")
        val qwen = LocalFiles("Q4_K_M", 532517120,
            "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517",
            remoteName = "Qwen3.5-0.8B-Q4_K_M", projector = vision)
        val huihuiVision = LocalFiles("Huihui-mmproj", 204987168,
            "97f83d38af8508f8ea48b6fe10f120773b5a8760616a5c43f0f2d049ed4b3c90",
            baseHuihui, huihuiPrefix + "mmproj-f16")
        val huihuiModel = LocalFiles("Huihui-Q4_K_M", 527503840,
            "411e0f945a5d57c63f33bcb5bfa4d5c2711d1ce28cb7635201ac0c311a7dfdf0",
            baseHuihui, huihuiPrefix + "Q4_K_M", huihuiVision)
        val miniCPM = LocalFiles("MiniCPM5-1B-Q4_K_M", 688065920,
            "81b64d05a23b17b34c475f42b3e72fbde62d4b92cc34541f7a8031d0752deafa", baseMini)
        private const val basePhub = "https://huggingface.co/BingXingXu/PHub-Qwen3.5-0.8B-Companion-GGUF/resolve/c8e7c9b46f21abe2158efe69d98e2da15e7276e3"
        val phub = LocalFiles("phub-qwen35-08b-v2-Q4_K_M", 547313824,
            "a9de29b9dac2b82391630e717048ee99cd1a03f2179b1ab643af988966dcfaef", basePhub, companionVersion = 2)
        private const val basePhubV4 = "https://huggingface.co/BingXingXu/PHub-Qwen3.5-0.8B-Companion-GGUF/resolve/eabf967af534b9a6956d312dd5cdc42e8b46b1fa"
        val phubV4 = LocalFiles("phub-qwen35-08b-v4-Q4_K_M", 547313888,
            "9d938078c423ac3ed65f929e70e9563a67efdb8576292104bf235ef7f0c74bf5", basePhubV4, companionVersion = 4)
        val bundledCatalog = listOf(qwen, huihuiModel, miniCPM, phub, phubV4)
        val models get() = CompanionUpdates.models
        fun supported(context: Context) = cpuSupported &&
            File(context.applicationInfo.nativeLibraryDir, "libphub_llm.so").isFile

        private val cpuSupported by lazy {
            Build.VERSION.SDK_INT >= 26 && Build.SUPPORTED_ABIS.first() == "arm64-v8a" &&
                runCatching { File("/proc/cpuinfo").readText().contains("asimddp") }.getOrDefault(false)
        }
    }
}

internal fun readLocalImage(context: Context, uri: Uri, maxEdge: Int = 512): android.graphics.Bitmap {
    val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    fun decode() = checkNotNull(context.contentResolver.openInputStream(uri)).use {
        android.graphics.BitmapFactory.decodeStream(it, null, options)
    }
    decode()
    val edge = maxOf(options.outHeight, options.outWidth)
    require(edge in 1..65536) { tr(R.string.host_local_image_failed) }
    require(edge <= minOf(options.outHeight, options.outWidth) * 32) { tr(R.string.host_local_image_failed) }
    options.inJustDecodeBounds = false
    while (edge / options.inSampleSize.coerceAtLeast(1) > maxEdge * 2) {
        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    }
    val bitmap = checkNotNull(decode()) { tr(R.string.host_local_image_failed) }
    val ratio = minOf(1f, maxEdge.toFloat() / maxOf(bitmap.width, bitmap.height))
    return android.graphics.Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt().coerceAtLeast(1),
        (bitmap.height * ratio).toInt().coerceAtLeast(1), true)
}
