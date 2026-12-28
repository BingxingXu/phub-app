package __PACKAGE__

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.sin

/** Bounded, offline game music. Only named cues cross the bridge. */
internal class GameAudio(private val tracks: JSONObject?) {
    internal class Track(val beat: Int, val frequencies: IntArray)
    companion object {
        fun parse(raw: JSONObject?): Track? {
            val step = raw?.opt("stepMs") as? Int ?: return null
            if (step !in 50..2000) return null
            val values = raw.optJSONArray("frequencies") ?: return null
            if (values.length() !in 1..256) return null
            val notes = IntArray(values.length())
            for (i in notes.indices) {
                val hz = values.opt(i) as? Int ?: return null
                if (hz !in 0..8000) return null
                notes[i] = hz
            }
            return Track(step * 24, notes)
        }
    }
    private var song: String? = null
    private var playing: Player? = null

    fun command(name: String) {
        when (name) {
            "off" -> { song = null; pause() }
            "jump","hit","hurt","win","pick","tap" -> playing?.cue = name
            else -> {
                if (name.length !in 1..64 || parse(tracks?.optJSONObject(name)) == null) return
                if (song != name) pause()
                song = name
                resume()
            }
        }
    }

    fun pause() {
        playing?.running = false
        playing = null
    }

    fun resume() {
        val track = parse(tracks?.optJSONObject(song ?: return)) ?: return
        if (playing != null) return
        playing = Player(track).also { Thread(it, "phub-game-music").start() }
    }

    private class Player(track: Track) : Runnable {
        @Volatile var running = true
        @Volatile var cue: String? = null
        private val rate = 24000
        private val riff = track.frequencies
        private val beat = track.beat

        override fun run() {
            val format = AudioFormat.CHANNEL_OUT_MONO
            val pcm = AudioFormat.ENCODING_PCM_16BIT
            var output: AudioTrack? = null
            try {
                val player = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(format).setEncoding(pcm).build())
                    .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate,format,pcm),1920)).build()
                output = player
                player.play()
                val chunk = ShortArray(480)
                var step = 0
                var age = rate
                var hz = 0
                var slide = 0
                while (running) {
                    cue?.let {
                        cue = null
                        age = 0
                        hz = when (it) { "hurt" -> 240; "hit" -> 660; "win" -> 784; "pick" -> 880; "tap" -> 440; else -> 320 }
                        slide = when (it) { "hurt" -> -540; "win" -> 2600; "jump" -> 1700; else -> 520 }
                    }
                    for (i in chunk.indices) {
                        val n = step / beat
                        val t = (step % beat).toDouble() / beat
                        val phase = 2*PI*(step % beat)/rate
                        val envelope = minOf(1.0,t*36)*(1-t)*(1-t)
                        val lead = 1650*sin(phase*riff[n])
                        val bass = 970*sin(phase*riff[n/4*4]/2)
                        val a = age.toDouble()/rate
                        val effect = if (age < rate/5) 4200*(1-5*a)*sin(2*PI*a*(hz+slide*a)) else 0.0
                        chunk[i] = ((lead+bass)*envelope+effect).toInt().toShort()
                        if (age < rate) age++
                        step = (step+1)%(riff.size*beat)
                    }
                    if (player.write(chunk,0,chunk.size)<=0) break
                }
            } catch (_: RuntimeException) {
                android.util.Log.w("GameAudio","Game audio unavailable")
            } finally { output?.release() }
        }
    }
}
