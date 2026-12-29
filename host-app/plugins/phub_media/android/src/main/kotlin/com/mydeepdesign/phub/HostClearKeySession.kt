package com.mydeepdesign.phub

import android.net.Uri
import androidx.annotation.Keep
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.Request

/** Each player owns one bounded native movie. A new view or grant never reuses it.
 * close() cancels transport synchronously; disposal runs off the UI thread. */
internal class HostClearKeySession(
    private val src:String, kid:String, key:String, private val client:Call.Factory,
    private val checkGrant:()->Unit
) : Closeable {
    companion object {
        val supported = try {
            System.loadLibrary("phub_clear_key")
            ClearKeyBridge.available()
        } catch (_:LinkageError) { false }
        private val cleanup = Executors.newSingleThreadExecutor()
        private val hex = Regex("[0-9a-fA-F]{32}")
        private const val limit = 64 * 1024 * 1024
    }

    init {
        require(supported && kid.matches(hex) && key.matches(hex))
        require(src.startsWith("https://") && !src.substringBefore('?').endsWith(".m3u8",true))
    }

    private val closed = AtomicBoolean()
    @Volatile private var current:Call? = null
    private val lock = Any()
    private val license = (kid + key).toByteArray(Charsets.US_ASCII)
    private var handle = 0L
    private var size = 0L

    private fun authorized() {
        if (closed.get() || Thread.currentThread().isInterrupted) throw IOException("Playback stopped")
        try { checkGrant() } catch (_:Exception) {
            close()
            throw IOException("Playback authorization expired")
        }
    }

    private fun load() {
        authorized()
        if (size > 0) return
        val pending = ClearKeyBridge.create()
        if (pending == 0L) throw IOException("Playback unavailable")
        try {
            val call = client.newCall(Request.Builder().url(src).header("Accept-Encoding","identity")
                .header("Range","bytes=0-").build())
            current = call
            authorized()
            call.execute().use { response ->
                val body = requireNotNull(response.body)
                val length = body.contentLength()
                require(length in 1L..limit.toLong())
                require(response.code == 200 || (response.code == 206 &&
                    response.header("Content-Range") == "bytes 0-${length-1}/$length"))
                val input = body.byteStream()
                val buf = ByteArray(65536)
                var remaining = length
                while (remaining > 0) {
                    authorized()
                    val n = input.read(buf,0,minOf(buf.size.toLong(),remaining).toInt())
                    check(n > 0 && ClearKeyBridge.append(pending,buf,n))
                    remaining -= n
                }
            }
            authorized()
            val bytes = ClearKeyBridge.prepare(pending,license,closed)
            authorized()
            check(bytes in 1L..limit.toLong())
            handle = pending
            size = bytes
            license.fill(0)
        } catch (_:Exception) {
            throw IOException("Authorized MP4 unavailable")
        } finally {
            current = null
            if (handle != pending) ClearKeyBridge.dispose(pending)
        }
    }

    fun dataSource():DataSource = object:BaseDataSource(false) {
        private var opened = false
        private var position = 0L
        private var remaining = 0L
        override fun getUri():Uri? = if (opened) Uri.parse(src) else null
        override fun open(dataSpec:DataSpec):Long {
            if (dataSpec.uri.toString() != src || opened) throw IOException("Invalid playback source")
            transferInitializing(dataSpec)
            synchronized(lock) {
                load()
                position = dataSpec.position
                if (position !in 0L..size) throw IOException("Invalid media range")
                remaining = size-position
                if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining,dataSpec.length)
                authorized()
                opened = true
            }
            transferStarted(dataSpec)
            return remaining
        }
        override fun read(buffer:ByteArray, offset:Int, length:Int):Int {
            if (!opened || length < 0 || offset < 0 || offset > buffer.size - length)
                throw IOException("Invalid media read")
            if (length == 0) return 0
            val n = synchronized(lock) {
                authorized()
                if (remaining == 0L) return C.RESULT_END_OF_INPUT
                val count = minOf(remaining,length.toLong(),65536L).toInt()
                if (!ClearKeyBridge.read(handle,position,buffer,offset,count)) throw IOException("Playback stopped")
                if (closed.get()) {
                    buffer.fill(0,offset,offset+count)
                    throw IOException("Playback stopped")
                }
                remaining -= count
                position += count
                count
            }
            bytesTransferred(n)
            return n
        }
        override fun close() {
            if (opened) { opened = false; transferEnded() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        current?.cancel()
        cleanup.execute {
            synchronized(lock) {
                license.fill(0)
                if (handle != 0L) ClearKeyBridge.dispose(handle)
                handle = 0L
                size = 0
            }
        }
    }
}

@Keep
private object ClearKeyBridge {
    external fun available():Boolean
    external fun create():Long
    external fun append(handle:Long, data:ByteArray, length:Int):Boolean
    external fun prepare(handle:Long, license:ByteArray, closed:AtomicBoolean):Long
    external fun read(handle:Long, position:Long, out:ByteArray, offset:Int, length:Int):Boolean
    external fun dispose(handle:Long)
}
