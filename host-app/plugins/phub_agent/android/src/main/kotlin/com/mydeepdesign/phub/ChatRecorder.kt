package com.mydeepdesign.phub

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ChatRecording(val key: ThreadKey, val wav: ByteArray, val id: String = UUID.randomUUID().toString())

/** A press owns a single bounded, memory-only PCM stream. A permission dialog
 * ends the gesture, so granting permission never starts a hidden recording. */
internal class ChatRecorder(private val activity: ComponentActivity) {
    private val permission = activity.activityResultRegistry.register(
        "phub.chat.mic." + UUID.randomUUID(), ActivityResultContracts.RequestPermission(),
    ) {}
    private var capture: Capture? = null
    var draft: ChatRecording? = null
        private set

    fun start(key: ThreadKey): Boolean {
        if (capture != null || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            throw BusinessFailure("busy")
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO)
            throw BusinessFailure("microphone")
        }
        draft = null
        val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw BusinessFailure("unavailable")
        val input = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400))
        try {
            input.startRecording()
            check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            capture = Capture(input, key)
        } catch (e: Exception) {
            input.release()
            throw BusinessFailure("microphone")
        }
        return true
    }

    private class Capture(val input: AudioRecord, val key: ThreadKey) {
        @Volatile var running = true
        @Volatile var peak = 0
        val pcm = ByteArrayOutputStream()
        var failed = false
        val worker = thread(name = "PHub-chat-mic") {
            val buffer = ShortArray(640)
            val bytes = ByteBuffer.allocate(buffer.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            try {
                while (running && pcm.size() < 60 * 32000) {
                    val n = input.read(buffer, 0, buffer.size)
                    if (n <= 0) { failed = running; break }
                    bytes.clear()
                    var level = 0
                    for (i in 0 until n) {
                        bytes.putShort(buffer[i])
                        level = maxOf(level, abs(buffer[i].toInt()))
                    }
                    peak = level
                    pcm.write(bytes.array(), 0, n * 2)
                }
            } catch (_: Exception) {
                failed = true
            } finally {
                runCatching { input.stop() }
                input.release()
            }
        }
        fun finish(): ByteArray {
            worker.join()
            if (failed) throw BusinessFailure("failed")
            val size = pcm.size()
            if (size < 16000) throw BusinessFailure("record_short")
            return ByteBuffer.allocate(size + 44).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(size + 36).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000)
                .putShort(2).putShort(16).put("data".toByteArray()).putInt(size)
                .put(pcm.toByteArray()).array()
        }
    }

    fun level() = capture?.peak ?: 0
    suspend fun finish(): Map<String, Any> {
        val active = capture ?: throw BusinessFailure("cancelled")
        active.running = false
        try {
            val wav = withContext(Dispatchers.IO) { active.finish() }
            if (capture !== active) throw BusinessFailure("cancelled")
            val clip = ChatRecording(active.key, wav)
            draft = clip
            return mapOf("token" to clip.id, "wav" to wav)
        } finally {
            if (capture === active) capture = null
        }
    }
    fun cancel() {
        capture?.running = false
        capture = null
        draft = null
    }
    fun dispose() {
        cancel()
        permission.unregister()
    }
}
