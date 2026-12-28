package com.mydeepdesign.phub

import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.net.LocalServerSocket
import android.os.SystemClock
import android.util.Base64
import android.widget.Button
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class RigDevice(private val activity: ComponentActivity, private val score: (JSONObject, (JSONObject)->JSONObject)->JSONObject) {
    private val inst = InstrumentationRegistry.getInstrumentation()
    fun serve(name: String, microphone: Boolean) {
        require(name.matches(Regex("phub-rig-[a-f0-9]{24}")))
        LocalServerSocket(name).use { server ->
            val timer = thread(isDaemon = true) { try { Thread.sleep(60000); server.close() } catch (_: InterruptedException) {} }
            server.accept().use { socket ->
                timer.interrupt()
                require(socket.peerCredentials.uid == 2000)
                socket.soTimeout = 75000
                val input = socket.inputStream.bufferedReader()
                val output = socket.outputStream.bufferedWriter()
                fun send(v: JSONObject) = synchronized(output) {
                    output.write(v.toString())
                    output.newLine()
                    output.flush()
                }
                fun receive() = JSONObject(checkNotNull(input.readLine()))
                fun relay(event: JSONObject): JSONObject { send(event); return receive() }
                send(JSONObject().put("op","ready"))
                repeat(48) {
                    val req = receive()
                    val result = when (req.getString("mode")) {
                        "exit" -> return
                        "local" -> RigProbe.local(File(activity.cacheDir,"rig-qw08.gguf")).invoke(req)
                        "score" -> score(req, ::relay)
                        "voice" -> audio(req, microphone, ::send, ::relay)
                        "stream", "chat" -> RigTurn(::relay).invoke(req)
                        else -> error("unsupported mode")
                    }
                    send(JSONObject().put("op","done").put("result",result))
                }
            }
        }
    }

    private fun audio(request: JSONObject, micAllowed: Boolean, send: (JSONObject)->Unit,
                      relay: (JSONObject)->JSONObject): JSONObject {
        val live = request.optBoolean("mic")
        require(!live || micAllowed)
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        val started = CountDownLatch(1)
        val track = AudioTrack.Builder().setAudioFormat(AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(24000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(9600,AudioTrack.getMinBufferSize(24000,AudioFormat.CHANNEL_OUT_MONO,2))).build()
        var mic: AudioRecord? = null
        var capture: Thread? = null
        var echo: AcousticEchoCanceler? = null
        var button: Button? = null
        val lock = Any()
        val queue = java.util.concurrent.ArrayBlockingQueue<Pair<Int,ByteArray>>(1024)
        // Limit by PCM duration, not variable upstream packet size. Even if a
        // turn exceeds the playback budget, keep receiving control events.
        val budget = 24_000 * 2 * 25
        var queued = 0
        var clipped = false
        var dropped = 0
        var interruptedBytes = 0
        var generation = 0
        var playback: Thread? = null
        val failed = java.util.concurrent.atomic.AtomicBoolean()
        var bytes = 0
        var played = 0
        var flushes = 0
        var maxFlushUs = 0L
        var speechNs = 0L
        fun flush() = synchronized(lock) {
            generation++
            if (speechNs != 0L) interruptedBytes += queued
            queue.clear()
            queued = 0
            clipped = false
            played += track.playbackHeadPosition
            track.pause()
            track.flush()
            if (speechNs != 0L) {
                maxFlushUs = maxOf(maxFlushUs,(System.nanoTime()-speechNs)/1000L)
                speechNs = 0L
            }
            flushes++
            if (!closed.get()) track.play()
        }
        val observer = object: DefaultLifecycleObserver {
            override fun onPause(owner: LifecycleOwner) { closed.set(true); flush() }
        }
        try {
            inst.runOnMainSync {
                if (live) button = Button(activity).apply {
                    text = "开始 Rig 语音测试（最多 20 秒，发送至云端，不保存）"
                    setOnClickListener {
                        val permission = android.Manifest.permission.RECORD_AUDIO
                        if (activity.checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            text = "授权后再次点击开始，最多 20 秒"
                            activity.requestPermissions(arrayOf(permission), 167)
                        } else {
                            isEnabled = false
                            text = "正在测试 · 退到后台即停麦"
                            started.countDown()
                        }
                    }
                    activity.addContentView(this,android.widget.FrameLayout.LayoutParams(-1,220,android.view.Gravity.CENTER))
                }
            }
            if (live) {
                send(JSONObject().put("op","waiting"))
                check(started.await(120, TimeUnit.SECONDS) && !closed.get())
            }
            inst.runOnMainSync {
                check(activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED)
                activity.lifecycle.addObserver(observer)
            }
            if (live) {
                val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,16000,
                    AudioFormat.CHANNEL_IN_MONO,2,maxOf(12800,AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,2)))
                mic = recorder
                if (AcousticEchoCanceler.isAvailable()) echo = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled=true }
                recorder.startRecording()
                capture = thread {
                    val end = SystemClock.elapsedRealtime()+20000
                    val buf = ByteArray(3200)
                    try {
                        while (!closed.get() && SystemClock.elapsedRealtime()<end) {
                            val n = recorder.read(buf,0,buf.size)
                            if (n<=0 || closed.get()) break
                            send(JSONObject().put("op","mic").put("data",Base64.encodeToString(buf,0,n,Base64.NO_WRAP)))
                        }
                    } finally { recorder.stop() }
                }
            }
            track.play()
            playback = thread {
                while (!closed.get()) {
                    val (stamp,data) = queue.poll(50,TimeUnit.MILLISECONDS) ?: continue
                    var offset = 0
                    while (!closed.get() && offset < data.size) {
                        // A flush and the next nonblocking write share a lock. A stale
                        // partial buffer can never restart after a newer response.
                        val n = synchronized(lock) {
                            if (generation != stamp || closed.get()) null
                            else track.write(data,offset,data.size-offset,AudioTrack.WRITE_NON_BLOCKING).also {
                                if (it > 0) queued -= it
                            }
                        } ?: break
                        if (n < 0) { failed.set(true); return@thread }
                        if (n == 0) SystemClock.sleep(5)
                        offset += n
                        bytes += n
                    }
                }
            }
            val result = RigTurn { event ->
                when(event.getString("op")) {
                    "listen" -> if (closed.get()) JSONObject().put("type","close") else relay(event).also {
                        if (it.optString("type")=="input_audio_buffer.speech_started") {
                            synchronized(lock) { speechNs = System.nanoTime() }
                        }
                    }
                    "play" -> {
                        if (!closed.get()) {
                            val data=Base64.decode(event.getString("data"),Base64.DEFAULT)
                            synchronized(lock) {
                                if (clipped || data.size > budget-queued || !queue.offer(generation to data)) {
                                    clipped = true
                                    dropped += data.size
                                } else queued += data.size
                            }
                        }
                        JSONObject()
                    }
                    "flush" -> {
                        flush()
                        JSONObject()
                    }
                    else -> error("invalid voice command")
                }
            }.invoke(request)
            closed.set(true)
            playback.join()
            check(!failed.get())
            return result.put("dropped",dropped).put("interruptedBytes",interruptedBytes)
                .put("maxFlushUs",maxFlushUs).put("bytes",bytes).put("frames",played).put("flushes",flushes).put("aec",echo?.enabled==true)
        } finally {
            closed.set(true)
            playback?.join()
            capture?.join(1500)
            echo?.release()
            mic?.release()
            inst.runOnMainSync {
                activity.lifecycle.removeObserver(observer)
                button?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
            }
            track.release()
        }
    }
}

/** The lab probe is the only Android caller of the sample counter and USB model. */
internal object RigProbe {
    fun local(file: File) = RigTurn { event ->
        require(event.getString("op") == "model")
        val messages = event.getJSONObject("body").getJSONArray("messages")
        require(messages.length() == 1)
        val prompt = messages.getJSONObject(0).getString("content")
        val req = ChatRequest("", "", listOf(HostChatMessagePayload("user", prompt)), emptyList(), null, null)
        JSONObject().put("local", LocalEngine.run(file, req, 64))
    }

    fun readScore(session: AgentToolSession, event: JSONObject): JSONObject {
        require(event.getString("name") == "score_get" && event.getJSONObject("args").length() == 0)
        val id = java.util.UUID.randomUUID().toString()
        val ctx = checkNotNull(session.beginTurn(id, 1L, 2500L) { !session.revoked })
        try {
            val pending = session.client.call("score_get", JSONObject(), ctx, 2000L)
            val result = try { pending.get(2, TimeUnit.SECONDS).getJSONObject("result") }
            finally { pending.cancel(false) }
            check(!result.getBoolean("isError") && session.isCurrent(ctx))
            val data = result.getJSONObject("structuredContent")
            return JSONObject().put("score", data.getInt("score")).put("revision", data.getInt("revision"))
        } finally { session.endTurn(id) }
    }
}
