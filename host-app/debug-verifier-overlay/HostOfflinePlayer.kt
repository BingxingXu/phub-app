package __PACKAGE__

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineTts
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

internal object LtVox {
    init { System.loadLibrary("phub_ltvox") }

    fun ensureLoaded() = Unit
    private external fun render(utf8: ByteArray, timeline: Array<ByteArray?>): FloatArray?

    fun synthesize(text: String): SpeechAudio {
        val timeline = arrayOfNulls<ByteArray>(1)
        val pcm = checkNotNull(render(text.toByteArray(),timeline))
        return SpeechAudio(pcm,16000,timeline[0]?.let { ltVoxPhones(it,pcm.size) }.orEmpty())
    }
}

/** One model per player. Synthesis can run one sentence ahead of audio output. */
internal class HostOfflinePlayer(context: Context, val choice: VoiceChoice) {
    private val app = context.applicationContext
    private var tinyLoaded = false
    private val style = choice.mode
    @Volatile private var speechCall: HostChatCall? = null
    private val cloud = if (style == VoiceStyle.CLOUD && choice.phub == null) HostCloudVoice(context) else null
    private val directory by lazy { style.pack.directory(context) }
    private var neu: NeuTts? = null
    private val synthesis = Executors.newSingleThreadExecutor()
    private val playback = Executors.newSingleThreadExecutor()
    private val buffers = Semaphore(2)
    private val main = Handler(Looper.getMainLooper())
    private var model: OfflineTts? = null
    @Volatile private var generation = 0
    // A progress sample belongs to a single playback generation.
    @Volatile private var position = -1
    @Volatile private var positionTurn = -1
    fun positionPermille() = if (positionTurn == generation) position else -1
    @Volatile var speed = 1f
    @Volatile private var pose = MouthPose.rest
    @Volatile private var cloudSpeaking = false

    // Render thread reads only this playback generation. Never capture the microphone.
    fun speechPose(): () -> MouthPose {
        val turn = generation
        return {
            when {
                turn != generation -> MouthPose.rest
                cloudSpeaking -> MouthPose(0.55f + 0.43f * kotlin.math.sin(SystemClock.elapsedRealtime() * 0.028f))
                else -> pose
            }
        }
    }

    private fun prepareModel(): OfflineTts? {
        if (choice.phub != null) return null
        if (style == VoiceStyle.LTVOX) {
            LtVox.ensureLoaded()
            return null
        }
        if (style.tinySpeaker >= 0) {
            if (!tinyLoaded) {
                TinyMix.acquire(app)
                tinyLoaded = true
            }
            return null
        }
        if (style == VoiceStyle.NEUTTS) {
            if (neu == null) neu = NeuTts(app, choice)
            return null
        }
        model?.let { return it }
        val start = SystemClock.elapsedRealtime()
        return style.open(directory).also {
            model = it
            android.util.Log.d("HostVoice", "${style.modelName} loadMs=${SystemClock.elapsedRealtime() - start}")
        }
    }

    fun prepare() {
        if (cloud != null) return
        val turn = generation
        synthesis.execute {
            if (turn != generation) return@execute
            // A failed warm-up is retried and reported by the first queued sentence.
            try {
                prepareModel()
            } catch (_: Exception) {
            } catch (_: LinkageError) {
            }
        }
    }

    fun enqueue(text: String, started: () -> Unit, done: (Boolean) -> Unit) {
        val turn = generation
        if (cloud != null) return cloud.enqueue(text, speed, {
            if (turn == generation) { cloudSpeaking = true; started() }
        }) { ok ->
            if (turn == generation) { cloudSpeaking = false; done(ok) }
        }
        fun complete(ok: Boolean) {
            main.post { if (turn == generation) done(ok) }
        }
        synthesis.execute {
            if (turn != generation) return@execute
            buffers.acquire()
            var submitted = false
            try {
                if (turn != generation) return@execute
                val tts = prepareModel()
                if (turn != generation) return@execute
                val start = SystemClock.elapsedRealtime()
                val audio = when {
                    choice.phub != null -> {
                        val call = HostChatCall()
                        speechCall = call
                        try {
                            if (turn != generation) return@execute
                            choice.phub.synthesize(app, text, call)
                        } finally { speechCall = null }
                    }
                    tinyLoaded -> TinyMix.synthesize(text, style.tinySpeaker)
                    style == VoiceStyle.NEUTTS -> checkNotNull(neu).synthesize(text)
                    tts != null -> style.synthesize(tts, text)
                    else -> LtVox.synthesize(text)
                }
                android.util.Log.d("HostVoice", "${style.modelName} audioMs=${audio.samples.size * 1000L / audio.sampleRate} synthesisMs=${SystemClock.elapsedRealtime() - start}")
                // Silent punctuation chunks must finish in queue order without stopping later sentences.
                check(tinyLoaded || style == VoiceStyle.LTVOX || audio.samples.isNotEmpty())
                check(audio.samples.all { it.isFinite() })
                playback.execute {
                    try {
                        if (turn == generation) play(audio, turn, started)
                        complete(true)
                    } catch (_: Exception) {
                        complete(false)
                    } finally {
                        buffers.release()
                    }
                }
                submitted = true
            } catch (_: Exception) {
                complete(false)
            } catch (_: LinkageError) {
                complete(false)
            } finally {
                if (!submitted) buffers.release()
            }
        }
    }

    private fun play(audio: SpeechAudio, turn: Int, started: () -> Unit) {
        val samples = audio.samples
        val sampleRate = audio.sampleRate
        if (samples.isEmpty()) return
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 4)
            .build()
        try {
            check(track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING) == samples.size)
            if (turn != generation) return
            val rate = speed
            if (rate != 1f) track.playbackParams = android.media.PlaybackParams().setSpeed(rate)
            track.play()
            android.util.Log.d("HostVoice", "lipSync=${if (audio.phones.isEmpty()) "rms" else "phones"} count=${audio.phones.size}")
            position = 0
            positionTurn = turn
            main.post { if (turn == generation) started() }
            val deadline = SystemClock.elapsedRealtime() + 2000L + (samples.size * 1000L / sampleRate).toLong()
            while (turn == generation && track.playbackHeadPosition < samples.size) {
                if (SystemClock.elapsedRealtime() > deadline) break
                val head = track.playbackHeadPosition.coerceIn(0,samples.size)
                position = (head * 1000L / samples.size).toInt()
                if (turn == generation) pose = audio.mouthAt(head)
                SystemClock.sleep(20)
            }
        } finally {
            pose = MouthPose.rest
            track.release()
        }
    }

    fun stop() {
        generation++
        speechCall?.cancel()
        pose = MouthPose.rest
        cloudSpeaking = false
        cloud?.stop()
    }

    fun shutdown() {
        stop()
        cloud?.shutdown()
        synthesis.execute {
            if (tinyLoaded) {
                TinyMix.release()
                tinyLoaded = false
            }
            neu?.close()
            neu = null
            model?.release()
            model = null
            playback.shutdown()
        }
        synthesis.shutdown()
    }
}

internal class NeuTts(context: Context, choice: VoiceChoice) : java.io.Closeable {
    companion object {
        val supported get() = android.os.Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
    }

    private external fun open(root: ByteArray, transcript: ByteArray, audio: ByteArray, path: ByteArray): Long
    private external fun render(handle: Long, text: ByteArray): FloatArray?
    private external fun close(handle: Long)
    private var handle: Long

    init {
        check(supported)
        System.loadLibrary("phub_neutts")
        val sample = choice.reference?.read(context) ?: choice.sample?.let { VoiceSamples.read(context, it) }
        val temporary = sample?.let { java.io.File.createTempFile("neu-", ".mtv", context.cacheDir) }
        try {
            handle = open(neuTtsPack.directory(context).path.toByteArray(),
                sample?.first.orEmpty().toByteArray(), sample?.second ?: byteArrayOf(),
                temporary?.path.orEmpty().toByteArray())
            check(handle != 0L)
        } finally {
            temporary?.delete()
        }
    }

    fun synthesize(text: String): SpeechAudio {
        check(handle != 0L)
        return SpeechAudio(checkNotNull(render(handle, text.toByteArray())), 24000)
    }

    override fun close() {
        if (handle != 0L) close(handle)
        handle = 0L
    }
}
