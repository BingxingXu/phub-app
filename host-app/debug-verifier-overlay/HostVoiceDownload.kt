package __PACKAGE__

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class VoiceFile(val name: String, val bytes: Long, val hash: String, val url: String? = null)

internal val ltvoxPack = VoicePack(
    "ltvox-u16", "", R.string.host_built_in_chinese_and_english_16_khz, emptyList(), bundled = true,
)

// Both voices use the same 160k checkpoint. Keep the symbol table in sync with this revision.
internal val tinyMixPack = VoicePack(
    "tiny-mix-030-160k", "huyyxy/tiny-voca-mix/resolve/dfde6144d25ba49da9a2f14e95dc0ea26dabf1b2/v0.3.0/best",
    R.string.host_tiny_info,
    listOf(VoiceFile("announcers.onnx", 21546047L, "c1cf7e327d9c39bec712bbf73a5b5a9c5089046d6757b58e30cdaeb2d31125f4")),
)

internal val cloudPack = VoicePack("system-network", "", R.string.host_system_online_voice, emptyList(), bundled = true)

// Apache-2.0: https://huggingface.co/csukuangfj/vits-zh-aishell3
internal val malePack = VoicePack(
    "aishell3-vits-int8-v1", "csukuangfj/vits-zh-aishell3/resolve/ae95e353daa4b3fa413d5ec298532a1ae37300cc",
    R.string.host_chinese_male_8_khz,
    listOf(
        VoiceFile("tokens.txt", 1671L, "50b45a7b7de1752fd3c7b4755661c285f1547f59186eca2281089a81307ad953"),
        VoiceFile("lexicon.txt", 2042943L, "ab2e61d357551e7b24ddd965d924aca784c20165ff58c150794e539c6b5e9e35"),
        VoiceFile("vits-aishell3.int8.onnx", 39870124L, "5ef667dbbe0795688da93d779828cf38e6ad8ef8e82aa7dc5804873a50556057"),
    ),
)

// Unmodified Neuphonic models, NeuTTS Open License 1.1. Fetch the notices with every installation.
private const val NEU_ROOT = "https://phub.mydeepdesign.com/downloads/neutts-mini-1/63e0677c"
internal val neuTtsPack = VoicePack(
    "neutts-mini-1-63e0677c", "neuphonic/neutts-mini-1",
    R.string.host_neutts_info,
    listOf(
        VoiceFile("LICENSE", 11078L, "bd94b97b12bd2f5f70a2d54b51e74a4a9cc057f18684f51492b51f2a8fef2fe9", "$NEU_ROOT/LICENSE"),
        VoiceFile("THIRD_PARTY_NOTICES.md", 2672L, "a1cf8fc7ee62733b4317812413832543aedfdb2b0d86baee39118e7198c697ef", "$NEU_ROOT/THIRD_PARTY_NOTICES.md"),
        VoiceFile("Apache-2.0.txt", 11358L, "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30", "$NEU_ROOT/Apache-2.0.txt"),
        VoiceFile("config.json", 209L, "ec547e9ac8d964987062919bbc89c9d5145ca7190f8dd7f517041ec6805ee574", "$NEU_ROOT/config.json"),
        VoiceFile("neutts-backbone-q8_0.gguf", 54083840L, "03385d49ed39ff33cb560cb996b4d687c2bd504d9f9cc4bc1e829ee6deb7c119", "$NEU_ROOT/neutts-backbone-q8_0.gguf"),
        VoiceFile("neutts-decoder-q8_0.gguf", 24452704L, "3d08dd4dc9ba827b15aa14dc6e3f84bf5fee78d72f4e70ceb204090025bdc72d", "$NEU_ROOT/neutts-decoder-q8_0.gguf"),
        VoiceFile("neutts-voice-encoder-q8_0.gguf", 49207712L, "716fae94ff76eabd4dca162e6b07f37f4c8b020478bf67ee84dc0b7f9a7a4f08", "$NEU_ROOT/neutts-voice-encoder-q8_0.gguf"),
    ),
    prepare = { context, root ->
        // The native text frontend needs real paths, not compressed AssetManager streams.
        fun copyAsset(path: String, target: File) {
            val children = requireNotNull(context.assets.list(path))
            if (children.isEmpty()) {
                context.assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } }
            } else {
                check(target.isDirectory || target.mkdirs())
                children.forEach { copyAsset("$path/$it", File(target, it)) }
            }
        }
        copyAsset("tts/neutts", root)
    },
)

/** Downloads are started explicitly from the profile. Each pack owns its cancellation state. */
internal class VoicePack(
    val folder: String,
    private val source: String,
    private val description: Int,
    private val parts: List<VoiceFile>,
    private val bundled: Boolean = false,
    private val prepare: (Context, File) -> Unit = { _, _ -> },
) {
    private val total = parts.sumOf { it.bytes }
    private val client by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS).followSslRedirects(false).build()
    }
    data class State(val active: Boolean = false, val message: Int, val value: Long? = null) {
        val percent get() = if (active) value?.toInt() else null
        val label get() = if (value == null) tr(message) else tr(message, value)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val status = MutableStateFlow(State(message = R.string.host_about_mib_wi_fi_recommended, value = (total + 524288) / 1048576))
    val state = status.asStateFlow()
    @Volatile private var cancelled = false
    @Volatile private var activeCall: Call? = null

    fun directory(context: Context) = File(context.noBackupFilesDir, folder)
    fun installed(context: Context) = bundled || directory(context).isDirectory

    @Synchronized fun cancel() {
        if (!status.value.active) return
        cancelled = true
        activeCall?.cancel()
    }

    private fun checkActive() {
        if (cancelled) throw InterruptedException()
    }

    @Synchronized fun start(context: Context) {
        val app = context.applicationContext
        if (status.value.active || installed(app)) return
        cancelled = false
        status.value = State(true, R.string.host_checking_downloaded_files)
        scope.launch {
            var message = R.string.host_download_or_verification_failed_tap_to_retry
            try {
                val staging = File(app.noBackupFilesDir, "$folder.partial")
                check(staging.isDirectory || staging.mkdirs())
                var received = 0L
                for (part in parts) {
                    checkActive()
                    val file = File(staging, part.name)
                    if (file.length() != part.bytes || !valid(file, part)) {
                        if (staging.usableSpace < part.bytes - file.length() + 10485760L) {
                            message = R.string.host_insufficient_storage_free_up_space_and_retry
                            return@launch
                        }
                        fetch(file, part, received)
                    }
                    received += part.bytes
                }
                checkActive()
                status.value = State(true, R.string.host_local_prepare)
                prepare(app, staging)
                synchronized(this@VoicePack) {
                    checkActive()
                    check(staging.renameTo(directory(app)))
                    message = description
                }
            } catch (_: Exception) {
                if (cancelled) message = R.string.host_canceled_tap_to_resume
            } finally {
                activeCall = null
                status.value = State(message = message)
            }
        }
    }

    private fun valid(file: File, part: VoiceFile): Boolean {
        status.value = State(true, R.string.host_local_check)
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val block = ByteArray(65536)
            while (true) {
                checkActive()
                val count = input.read(block)
                if (count < 0) break
                hash.update(block, 0, count)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) } == part.hash
    }

    private var preferred = "huggingface.co"

    private fun fetch(file: File, part: VoiceFile, received: Long) {
        val hosts = if (part.url == null) listOf(preferred, "huggingface.co", "hf-mirror.com").distinct() else listOf("")
        for (host in hosts) {
            try {
                val url = part.url ?: "https://$host/$source/${part.name}"
                checkActive()
                // Resume an interrupted large model. A corrupt complete file must restart.
                val offset = file.length().takeIf { it in 1 until part.bytes } ?: 0L
                status.value = State(true, R.string.host_downloading_and_checking, (received + offset) * 100 / total)
                val request = Request.Builder().url(url)
                if (offset > 0) request.header("Range", "bytes=$offset-")
                val call = client.hostCall(request.build())
                activeCall = call
                checkActive()
                call.execute().use { response ->
                    val body = response.body
                    if (!response.isSuccessful || body == null) throw IOException()
                    val append = response.code == 206 && offset > 0
                    if (append && response.header("Content-Range")?.startsWith("bytes $offset-") != true) {
                        throw IOException("Invalid download range")
                    }
                    val input = body.byteStream()
                    java.io.FileOutputStream(file, append).buffered().use { output ->
                        var size = if (append) offset else 0L
                        val block = ByteArray(65536)
                        while (true) {
                            checkActive()
                            val count = input.read(block)
                            if (count < 0) break
                            size += count
                            if (size > part.bytes) throw IOException()
                            output.write(block, 0, count)
                            val percent = (received + size) * 100 / total
                            status.value = State(true, R.string.host_downloading_and_checking, percent)
                        }
                    }
                }
                if (file.length() == part.bytes && valid(file, part)) {
                    if (part.url == null) preferred = host
                    return
                }
            } catch (_: IOException) {
                checkActive()
                // Try the mirror with the same pinned digest.
            }
        }
        throw IOException("Voice data unavailable")
    }
}
