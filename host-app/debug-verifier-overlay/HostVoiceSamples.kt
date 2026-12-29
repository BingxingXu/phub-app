package __PACKAGE__

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class VoiceSample(val id: String, val name: String)
internal data class VoiceChoice(
    val mode: VoiceStyle,
    val sample: VoiceSample? = null,
    val reference: RoleReference? = null,
    val phub: PhubSpeech? = null,
) {
    init {
        require(sample == null || mode.steps > 0)
        require(phub == null || mode == VoiceStyle.CLOUD)
    }

    val key get() = sample?.let { "${mode.name}:${it.id}" } ?: mode.name
    val label get() = if (sample == null) mode.label else tr(R.string.host_steps, sample.name, mode.steps)
    val pack get() = mode.pack

    companion object {
        fun resolve(context: Context, key: String?): VoiceChoice? {
            if (key == null) return null
            val mode = VoiceStyle.from(key.substringBefore(':')) ?: return null
            if (':' !in key) return VoiceChoice(mode)
            if (mode.steps == 0) return null
            val id = key.substringAfter(':')
            val sample = VoiceSamples.lookup(context, id) ?: return null
            return VoiceChoice(mode, sample)
        }

        fun saved(context: Context) = resolve(context, context.getSharedPreferences("chat-settings", 0)
            .getString("meloStyle", null))?.takeIf { it.pack.installed(context) }
            ?: VoiceChoice(VoiceStyle.LTVOX)

        fun role(context: Context, owner: String, roleId: String): VoiceChoice? {
            val prefs = context.getSharedPreferences("home_role_profiles", 0)
            val local = prefs.getString("melo:$owner:$roleId", null)
            return resolve(context, local ?: prefs.getString("marketVoice:$owner:$roleId", null))
        }
    }
}

/** Only the name index is consulted by the UI. Reference PCM and transcript stay in noBackupFilesDir. */
internal object VoiceSamples {
    private const val RATE = 24000
    private const val MAX_SECONDS = 15
    private fun index(context: Context) = context.getSharedPreferences("zipvoice-samples", 0)
    private fun file(context: Context, id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(context.noBackupFilesDir, "voice-$id.ref")
    }

    fun lookup(context: Context, id: String): VoiceSample? =
        index(context).getString(id, null)?.let { VoiceSample(id, it) }

    fun list(context: Context) = index(context).all.map { VoiceSample(it.key, it.value as String) }
        .sortedBy { it.name }

    fun read(context: Context, sample: VoiceSample): Pair<String, ByteArray> =
        java.io.DataInputStream(file(context, sample.id).inputStream().buffered()).use { it.readUTF() to it.readBytes() }

    @Synchronized fun remove(context: Context, sample: VoiceSample) {
        val path = file(context, sample.id)
        check(!path.exists() || path.delete())
        index(context).edit().remove(sample.id).apply()
        val profiles = context.getSharedPreferences("home_role_profiles", 0)
        val edit = profiles.edit()
        for ((key, value) in profiles.all) {
            if (key.startsWith("melo:") && value is String && value.endsWith(":${sample.id}")) edit.remove(key)
        }
        edit.apply()
    }

    suspend fun importAudio(context: Context, uri: Uri, name: String, text: String): VoiceSample {
        require(uri.scheme == "content") { tr(R.string.host_choose_a_local_wav_or_mp3_file) }
        return requireNotNull(context.contentResolver.openInputStream(uri)).use { add(context, it, name, text) }
    }

    suspend fun add(context: Context, input: InputStream, name: String, text: String): VoiceSample {
        require(name.trim().length in 1..24) { tr(R.string.host_enter_a_name_up_to_24_characters) }
        require(text.trim().length in 1..300 && text.any { it.isLetterOrDigit() }) { tr(R.string.host_enter_a_transcript_up_to_300_characters) }
        val job = currentCoroutineContext()
        val tmp = File.createTempFile("voice-", ".audio", context.cacheDir)
        val extractor = MediaExtractor()
        try {
            tmp.outputStream().use { out ->
                val buffer = ByteArray(32768)
                var size = 0
                while (true) {
                    job.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    require(size <= 16 * 1024 * 1024) { tr(R.string.host_file_exceeds_16_mib_trim_the_recording) }
                    out.write(buffer, 0, n)
                }
            }
            extractor.setDataSource(tmp.path)
            require(extractor.trackCount == 1) { tr(R.string.host_choose_a_wav_or_mp3_recording) }
            val format = extractor.getTrackFormat(0)
            require(format.getString(MediaFormat.KEY_MIME) in setOf("audio/raw", "audio/mpeg")) {
                tr(R.string.host_pcm_wav_or_mp3_required)
            }
            extractor.selectTrack(0)
            val pcm = ByteBuffer.allocate(RATE * MAX_SECONDS * 2).order(ByteOrder.LITTLE_ENDIAN)
            var energy = 0.0
            HostAudioAnalyzer.decode(extractor, format, RATE, { job.ensureActive() }) { value ->
                require(pcm.hasRemaining()) { tr(R.string.host_trim_to_15_seconds_or_less) }
                val v = value.coerceIn(-1f, 1f)
                energy += v * v
                pcm.putShort((v * 32767).toInt().toShort())
            }
            require(pcm.position() >= RATE * 2) { tr(R.string.host_choose_a_sample_of_at_least_1) }
            require(energy > pcm.position() / 2 * 0.000001) { tr(R.string.host_recording_too_quiet_choose_a_clear_sample) }
            job.ensureActive()
            return store(context, name.trim(), text.trim(), pcm)
        } finally {
            extractor.release()
            tmp.delete()
        }
    }

    @Synchronized private fun store(context: Context, name: String, text: String, pcm: ByteBuffer): VoiceSample {
        require(list(context).none { it.name.equals(name, true) }) { tr(R.string.host_voice_name_already_in_use) }
        val sample = VoiceSample(UUID.randomUUID().toString(), name)
        val target = file(context, sample.id)
        try {
            java.io.DataOutputStream(target.outputStream().buffered()).use {
                it.writeUTF(text)
                it.write(pcm.array(), 0, pcm.position())
            }
            check(index(context).edit().putString(sample.id, name).commit())
            return sample
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }
}
