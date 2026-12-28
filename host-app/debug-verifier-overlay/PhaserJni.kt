package __PACKAGE__

import android.content.res.AssetManager
import android.view.Surface

/** Only interrupt may run off the owning game thread. Callbacks are synchronous. */
internal object PhaserJni {
    interface Host {
        fun read(path: String): ByteArray?
        fun emit(type: String, json: String)
        fun audio(path: String, rate: Double)
    }

    // JNI's modified UTF-8 would corrupt supplementary characters in paths and saved data.
    @androidx.annotation.Keep // JNI calls these methods by name.
    private class Callbacks(private val assets: AssetManager, private val host: Host) {
        fun read(engine: Boolean, path: ByteArray): ByteArray? {
            val name = path.decodeToString()
            if (!engine) return host.read(name)
            return when (name) {
                "environment.js", "phaser.min.js", "adapter.js", "host.js" ->
                    assets.open("phaser-runtime/$name").use { it.readBytes() }
                else -> null
            }
        }

        fun emit(type: ByteArray, json: ByteArray) = host.emit(type.decodeToString(), json.decodeToString())
        fun audio(path: ByteArray, rate: Double) = host.audio(path.decodeToString(), rate)
        fun fail(message: ByteArray) {
            throw IllegalStateException(message.decodeToString())
        }
    }

    fun version(): Int {
        System.loadLibrary("phub_phaser")
        return nativeVersion()
    }

    fun open(assets: AssetManager, host: Host, width: Int, height: Int, hostJson: String): Long {
        check(version() == 1) { "Incompatible Phaser runtime" }
        return nativeOpen(Callbacks(assets, host), width, height, hostJson.encodeToByteArray())
    }

    fun post(handle: Long, type: String, json: String) =
        nativePost(handle, type.encodeToByteArray(), json.encodeToByteArray())

    private external fun nativeVersion(): Int
    private external fun nativeOpen(callbacks: Callbacks, width: Int, height: Int, boot: ByteArray): Long
    private external fun nativePost(handle: Long, type: ByteArray, json: ByteArray)
    /** True only when the target is backed by a current GPU context (Skia or Phaser WebGL). */
    external fun surface(handle: Long, surface: Surface?): Boolean

    /** Each event is [action, pointerId, x, y]. Positive sequence, 0 pending, or -1 for a lost window buffer. */
    external fun step(handle: Long, monotonicUs: Long, events: FloatArray): Long
    external fun visible(handle: Long, visible: Boolean)
    external fun interrupt(handle: Long)
    external fun close(handle: Long)
}
