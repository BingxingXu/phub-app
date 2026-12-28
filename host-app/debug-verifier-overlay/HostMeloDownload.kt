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

internal val meloPack = VoicePack(
    "melotts-zh-en-fp32-v1", "csukuangfj/vits-melo-tts-zh_en/resolve/a0d5c6a264c0ef92d70d8661d8cc502d79627cd6",
    R.string.host_chinese_and_english_female_44_1_khz,
    listOf(
        VoiceFile("LICENSE", 1053L, "88a50e5a02bbc2a5c2f084dc19da751aa97b1690f5fda76cd8005c8634d1ca70"),
        VoiceFile("tokens.txt", 655L, "d18664a7e12bd7ea1022ddaf951e534e136815016c5a809d6b64156bffb4369d"),
        VoiceFile("lexicon.txt", 6837671L, "7236884b02435ac5d10cf69b4be40a61b45aa676b5300f0e412f185748fee528"),
        VoiceFile("phone.fst", 88630L, "1ac2b6fa56b1442320c4de7db08353bab8963a2b57f365eebcdd3a2d3562f8d7"),
        VoiceFile("date.fst", 59154L, "eb8aa079ae3cb81d8f4404992f39d61a0cb990947512b5b8d1e54d1f6980e718"),
        VoiceFile("number.fst", 64482L, "743f402181fcfebf76cc2f0546b71fa26476e626fbe4e460fb7b4c3a7a8bd5bd"),
        VoiceFile("new_heteronym.fst", 21974L, "ca14b2127e27baa571664e4bb791e143e7425f56a6bc29db08d74f97e6aa4e29"),
        VoiceFile("model.onnx", 170429550L, "bf30582eb1b012250a35b1a4a80e7dfbcf8485e7bb9de0d95efbbeef0e4ad86d"),
    ),
    prepare = ::buildLexicon,
)

private const val ZIP_FRONTEND = "https://raw.githubusercontent.com/learnMoresss/ShengSu/e41a31b2cc341641692d6428c89157c03a72f0be/assets/models/zipvoice"
private const val SHERPA_RELEASES = "https://github.com/k2-fsa/sherpa-onnx/releases/download"

internal val zipVoicePack = VoicePack(
    "zipvoice-distill-fp32-v1", "k2-fsa/ZipVoice/resolve/889dd609a42f0de9cf9aac335eae42677becb1b9/zipvoice_distill",
    R.string.host_chinese_and_english_female_24_khz_vocos,
    listOf(
        VoiceFile("tokens.txt", 2570L, "ce98c1afc5f7a20c2484dffdd68a1fff0a4a2cc707328833750c4476c37cdbda",
            "$ZIP_FRONTEND/tokens.txt"),
        VoiceFile("lexicon.txt", 1727147L, "c94b049d970e971acdc2a7e5e7b23ca594222a9d640e417c711f2ad1e7bb7d46",
            "$ZIP_FRONTEND/lexicon.txt"),
        VoiceFile("lexicon-en-us.txt", 6305773L, "8b67ae549a465eee78f92ecb74644ad90c3c58ce65f19c68baf85878a10ef73a",
            "$SHERPA_RELEASES/tts-models/lexicon-en-us.txt"),
        VoiceFile("vocos_24khz.onnx", 54157409L, "bcb3b970e384161c4d634f0bb9e999ff1c471b34c9bc0b1049a5014065ed3cc0",
            "$SHERPA_RELEASES/vocoder-models/vocos_24khz.onnx"),
        VoiceFile("text_encoder.onnx", 17633735L, "495eca2d5f8a911f5c361bcce5bd55cdd2508ccdd26ce3e9bf1d3c29eb974861"),
        VoiceFile("fm_decoder.onnx", 477534010L, "4510d4f5f049f14ef80207fca695e13c820e2cea61635f402954950bc62b1e3c"),
    ),
)

private fun buildLexicon(context: Context, directory: File) {
    val additions = context.assets.open("tts/melo.txt").bufferedReader().use { it.readLines() }
    val words = additions.map { it.substringBefore(' ') }.toSet()
    File(directory, "plus.txt").bufferedWriter().use { writer ->
        File(directory, "lexicon.txt").forEachLine { line ->
            if (line.substringBefore(' ') !in words) writer.appendLine(line)
        }
        additions.forEach { writer.appendLine(it) }
    }
}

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
