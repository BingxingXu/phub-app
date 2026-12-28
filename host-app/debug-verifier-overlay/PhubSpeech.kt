package __PACKAGE__

import android.content.Context
import android.media.AudioFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File

internal fun <T> HostAuthClient.forUser(user: String, request: (String) -> T): T {
    val session = requireSession()
    check(session.userId == user)
    return try {
        request(session.accessToken)
    } catch (e: HostApiException) {
        if (e.status != 401) throw e
        val refreshed = refreshAfterUnauthorized(session.accessToken)
        check(refreshed.userId == user)
        request(refreshed.accessToken)
    }
}

/** The synthesizer runs on the voice player's serial worker. No role audio is uploaded. */
internal data class PhubSpeech(val user: String, val model: String, private val auth: HostAuthClient) {
    fun synthesize(context: Context, text: String, call: HostChatCall): SpeechAudio {
        val session = HostSessionStore(context)
        fun checkActive() = check(!call.isCancelled && session.load()?.userId == user)
        val api = HostApiClient(requireNotNull(hostClientConfig.releaseOrigin))
        val tmp = File.createTempFile("phub-speech-", ".audio", context.cacheDir)
        try {
            checkActive()
            auth.forUser(user) { token ->
                checkActive()
                api.speech(token, model, text, call, tmp)
            }
            checkActive()
            return decodeCloudSpeech(tmp, call).also { checkActive() }
        } finally {
            tmp.delete()
        }
    }
}

internal fun decodeCloudSpeech(tmp: File, call: HostChatCall): SpeechAudio {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(tmp.path)
        require(extractor.trackCount == 1)
        val format = extractor.getTrackFormat(0)
        require(format.getString(MediaFormat.KEY_MIME) in setOf("audio/raw", "audio/mpeg"))
        extractor.selectTrack(0)
        // A PCM WAV is already decoded. Some devices have no MediaCodec for audio/raw.
        val pcm = !format.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
            format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT
        if (format.getString(MediaFormat.KEY_MIME) == "audio/raw" && pcm) {
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val hz = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            require(channels in 1..2 && hz in 8000..96000)
            val frame = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.LITTLE_ENDIAN)
            var samples = FloatArray(hz * 4)
            var count = 0
            while (true) {
                check(!call.isCancelled)
                frame.clear()
                val length = extractor.readSampleData(frame, 0)
                if (length < 0) break
                require(length > 0 && length % (2 * channels) == 0)
                frame.position(0)
                frame.limit(length)
                val end = count + length / (2 * channels)
                require(end <= hz * 120)
                if (end > samples.size) samples = samples.copyOf(minOf(hz * 120, maxOf(end, samples.size * 2)))
                while (count < end) {
                    val left = frame.short.toInt()
                    samples[count++] = if (channels == 1) left / 32768f else (left + frame.short) / 65536f
                }
                if (!extractor.advance()) break
            }
            require(count > 0)
            return SpeechAudio(samples.copyOf(count), hz)
        }
        val rate = 24000
        var samples = FloatArray(rate * 4)
        var count = 0
        HostAudioAnalyzer.decode(extractor, format, rate, { check(!call.isCancelled) }) { sample ->
            require(count < rate * 120)
            if (count == samples.size) samples = samples.copyOf(minOf(samples.size * 2, rate * 120))
            samples[count++] = sample
        }
        require(count > 0)
        return SpeechAudio(samples.copyOf(count), rate)
    } finally {
        extractor.release()
    }
}
