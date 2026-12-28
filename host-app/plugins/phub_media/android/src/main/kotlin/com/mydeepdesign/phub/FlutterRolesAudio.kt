package com.mydeepdesign.phub

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The activity's main dispatcher owns playback. Cancel the old sample before changing voices. */
internal class FlutterRolesAudio(
    private val activity: HostFlutterActivity,
    private val service: HostChatService,
) {
    private var playback: Job? = null

    fun stop() {
        playback?.cancel()
        playback = null
        service.voice.stop()
    }

    fun dispose() {
        stop()
        service.voice.shutdown()
    }

    suspend fun speak(choice: VoiceChoice) {
        stop()
        if (!choice.pack.installed(activity) || choice.mode == VoiceStyle.CLOUD) throw BusinessFailure("model_missing")
        val done = CompletableDeferred<Unit>()
        service.voice.speak(choice.mode.previewText, choice) { done.complete(Unit) }
        done.await()
    }

    suspend fun play(load: () -> ByteArray) {
        stop()
        val job = currentCoroutineContext()[Job]
        playback = job
        try {
            withContext(Dispatchers.IO) {
                val pcm = load()
                ensureActive()
                require(pcm.size in 48000..720000 && pcm.size % 2 == 0)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(24000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(pcm.size).setTransferMode(AudioTrack.MODE_STATIC).build()
                try {
                    check(track.write(pcm, 0, pcm.size) == pcm.size)
                    ensureActive()
                    track.play()
                    val deadline = SystemClock.elapsedRealtime() + pcm.size / 48 + 1500
                    while (track.playbackHeadPosition < pcm.size / 2 && SystemClock.elapsedRealtime() < deadline) delay(30)
                } finally { track.release() }
            }
        } finally { if (playback === job) playback = null }
    }
}
