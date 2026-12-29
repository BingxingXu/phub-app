package com.mydeepdesign.phub

import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

// Uses the generated test-only assets from plugins/phub_media/native/tests/fixture.sh.
class ClearKeyDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val src = "https://media.example.org/video.mp4"
    private val kid = "00112233445566778899aabbccddeeff"
    private val key = "0123456789abcdef0123456789abcdef"

    @Test fun licensedPlaybackAndRevocation() {
        org.junit.Assume.assumeTrue(HostClearKeySession.supported)
        assertEquals(1,HostDirectPolicy.capabilities["clearKey"])
        val bytes = inst.context.assets.open("licensed.mp4").use { it.readBytes() }
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            check(chain.request().url.toString() == src)
            Response.Builder().request(chain.request()).code(206).message("Partial Content")
                .protocol(Protocol.HTTP_1_1).header("Content-Range","bytes 0-${bytes.size-1}/${bytes.size}")
                .body(bytes.toResponseBody()).build()
        }.build()
        val granted = java.util.concurrent.atomic.AtomicBoolean(true)
        fun session(id:String) = HostClearKeySession(src,id,key,client) { if (!granted.get()) throw IOException("revoked") }
        val spec = DataSpec.Builder().setUri(src).setPosition(4).setLength(4).build()
        val buf = ByteArray(4)
        session(key).use { wrong ->
            assertThrows(IOException::class.java) { wrong.dataSource().open(spec) }
        }
        session(kid).use { movie ->
            val range = movie.dataSource()
            assertEquals(4L,range.open(spec))
            assertEquals(4,range.read(buf,0,4))
            assertEquals("ftyp",String(buf))
            range.close()
            lateinit var player:ExoPlayer
            val failure = java.util.concurrent.atomic.AtomicBoolean()
            val frames = AtomicInteger()
            val done = java.util.concurrent.CountDownLatch(1)
            inst.runOnMainSync {
                player = ExoPlayer.Builder(inst.targetContext).build()
                player.volume = 0F
                player.addListener(object:Player.Listener {
                    override fun onPlaybackStateChanged(state:Int) {
                        if (state == Player.STATE_ENDED) {
                            frames.set(player.videoDecoderCounters?.queuedInputBufferCount ?: 0)
                            done.countDown()
                        }
                    }
                    override fun onPlayerError(error:androidx.media3.common.PlaybackException) {
                        failure.set(true)
                        done.countDown()
                    }
                })
                player.setMediaSource(ProgressiveMediaSource.Factory { movie.dataSource() }
                    .createMediaSource(MediaItem.fromUri(src)))
                player.prepare()
                player.play()
            }
            try {
                SystemClock.sleep(540)
                inst.runOnMainSync { player.seekTo(800L) }
                assertTrue(done.await(12,java.util.concurrent.TimeUnit.SECONDS))
                assertFalse(failure.get())
                assertTrue("no video decoder input",frames.get() > 0)
            } finally { inst.runOnMainSync { player.release() } }
            assertEquals(4L,range.open(spec))
            granted.set(false)
            assertThrows(IOException::class.java) { range.read(buf,0,4) }
            range.close()
            granted.set(true)
            movie.close()
            assertThrows(IOException::class.java) { movie.dataSource().open(spec) }
            assertEquals(2,calls.get())
            inst.sendStatus(0,Bundle().apply { putString("stream",
                "ClearKey: frames=${frames.get()} seek/end/cache OK, wrong KID and revoked reads blocked\n") })
        }
    }
}
