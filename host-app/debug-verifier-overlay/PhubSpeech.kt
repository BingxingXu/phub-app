package __PACKAGE__

import android.content.Context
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
