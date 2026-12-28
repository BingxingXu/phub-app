package __PACKAGE__

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.net.ProtocolException

/**
 * Media3 retries a failed MP4 sniff from byte zero. A large moov atom can span
 * several prematurely closed connections, so resume below the extractor instead.
 * Each open still runs the normal media authorization and redirect checks.
 */
internal class HostVideoRangeSource(private val http: HttpDataSource) : DataSource by http {
    private data class Range(val tag: String, val end: Long, val size: Long)
    private lateinit var original: DataSpec
    private var range: Range? = null
    private var consumed = 0L
    private var lastResume = 0L
    private var remaining = 0

    override fun open(dataSpec: DataSpec): Long {
        original = dataSpec
        consumed = 0
        lastResume = 0
        remaining = 12
        val length = http.open(dataSpec)
        range = responseRange(dataSpec.position, length)
        return length
    }

    private fun responseRange(position: Long, length: Long): Range? {
        if (http.responseCode != 206 || length <= 0) return null
        fun header(key: String) = http.responseHeaders.entries
            .firstOrNull { it.key.equals(key, true) }?.value?.singleOrNull()
        val tag = header("ETag") ?: return null
        if (!strongTag.matches(tag)) return null
        val fields = contentRange.matchEntire(header("Content-Range") ?: return null)?.groupValues ?: return null
        val end = fields[2].toLongOrNull() ?: return null
        val size = fields[3].toLongOrNull() ?: return null
        if (fields[1].toLongOrNull() != position || end >= size || end - position != length - 1) return null
        return Range(tag, end, size)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        while (true) {
            try {
                val count = http.read(buffer, offset, length)
                if (count > 0) consumed += count
                return count
            } catch (error: IOException) {
                val expected = range ?: throw error
                if (remaining == 0 || consumed <= lastResume || original.position + consumed > expected.end ||
                    Thread.currentThread().isInterrupted || generateSequence<Throwable>(error) { it.cause }.none {
                        it is ProtocolException && it.message == "unexpected end of stream"
                    }) throw error
                remaining--
                lastResume = consumed
                http.close()
                val next = original.subrange(consumed).withAdditionalHeaders(mapOf("If-Range" to expected.tag))
                if (responseRange(next.position, http.open(next)) != expected) {
                    http.close()
                    throw IOException("Media range changed during playback")
                }
            }
        }
    }

    private companion object {
        val strongTag = Regex("\"[!#-~]{1,256}\"")
        val contentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
    }
}
