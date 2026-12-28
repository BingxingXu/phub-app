package __PACKAGE__

import android.media.MediaCodec
import android.media.MediaMuxer
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import java.io.File
import java.nio.ByteBuffer

/** Feed contiguous segments to one parser. A TS packet or a video access unit can span files. */
private class Rendition(parts: List<List<File>>, private val types: Set<Int>) {
    private val init = parts.first().dropLast(1)
    private val files = init + parts.map { it.last() }
    init {
        if (parts.any { it.dropLast(1) != init }) throw VideoFailure("暂不支持分片中途切换初始化段")
    }

    fun read(probe: Boolean, output: (Int) -> EncodedTrack, progress: () -> Unit) {
        val clock = TimestampAdjuster(0)
        val parser: Extractor = if (init.isNotEmpty()) FragmentedMp4Extractor(0,clock)
            else TsExtractor(TsExtractor.MODE_HLS,clock,DefaultTsPayloadReaderFactory())
        val chosen = mutableMapOf<Int,Int>()
        val tracks = mutableMapOf<Int,EncodedTrack>()
        parser.init(object: ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                if (type !in types || chosen.getOrPut(type) { id } != id) return DiscardingTrackOutput()
                return tracks.getOrPut(type) { output(type) }
            }
            override fun endTracks() {}
            override fun seekMap(seekMap: SeekMap) {}
        })
        val sources = files.iterator()
        val probeLimit = files.take(init.size+1).sumOf { it.length() }
        var current: java.io.InputStream? = null
        val reader = DataReader { data, off, len ->
            while (true) {
                if (current == null) {
                    if (!sources.hasNext()) return@DataReader -1
                    val file = sources.next()
                    if (!probe && file !in init) progress()
                    current = file.inputStream().buffered()
                }
                val read = current!!.read(data,off,len)
                if (read >= 0) return@DataReader read
                current!!.close()
                current = null
            }
            @Suppress("UNREACHABLE_CODE")
            -1
        }
        try {
            val input = DefaultExtractorInput(reader,0,C.LENGTH_UNSET.toLong())
            val position = PositionHolder()
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                when (parser.read(input,position)) {
                    Extractor.RESULT_END_OF_INPUT -> break
                    Extractor.RESULT_SEEK -> throw VideoFailure("分片需要随机访问")
                }
                if (probe && input.position >= probeLimit && tracks.isNotEmpty() &&
                    tracks.values.all { it.format != null }) break
            }
        } finally {
            current?.close()
            parser.release()
        }
    }
}

/** TrackOutput may deliver the next sample's prefix before the current metadata. */
private class EncodedTrack(private val emit: ((ByteBuffer,MediaCodec.BufferInfo) -> Unit)? = null) : TrackOutput {
    var format: Format? = null
    private var data = ByteArray(16384)
    private var used = 0
    private val info = MediaCodec.BufferInfo()
    private var annex = ByteBuffer.allocate(0)

    // Media3 TS supplies a mixture of 3- and 4-byte Annex B start codes.
    // Some Android MPEG4 writers treat a 3-byte prefix as an invalid NAL length.
    private fun videoBuffer(start: Int, size: Int): ByteBuffer {
        if (annex.capacity() < size*2) annex = ByteBuffer.allocateDirect(size*2)
        annex.clear()
        var cursor = start
        val end = start+size
        var i = start
        while (i+2 < end) {
            if (data[i].toInt()==0 && data[i+1].toInt()==0 && data[i+2].toInt()==1) {
                if (i == start || data[i-1].toInt()!=0) {
                    annex.put(data,cursor,i-cursor)
                    annex.put(0.toByte())
                    cursor = i
                }
                i += 3
            } else i++
        }
        annex.put(data,cursor,end-cursor)
        annex.flip()
        return annex
    }
    override fun format(format: Format) { this.format = format }
    private fun reserve(n: Int) {
        require(n in 0..(8*1024*1024-used))
        if (used+n > data.size) data = data.copyOf(maxOf(used+n,data.size*2))
    }
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        reserve(length)
        val n = input.read(data,used,length)
        if (n == -1 && !allowEndOfInput) throw java.io.EOFException()
        if (n > 0) used += n
        return n
    }
    override fun sampleData(source: ParsableByteArray, length: Int, sampleDataPart: Int) {
        reserve(length)
        source.readBytes(data,used,length)
        used += length
    }
    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        require(cryptoData == null && offset >= 0 && size >= 0 && size+offset <= used)
        if (emit != null && size > 0) {
            val start = used-offset-size
            val buffer = when (format?.sampleMimeType) {
                "video/avc", "video/hevc" -> videoBuffer(start,size)
                else -> ByteBuffer.wrap(data,start,size).slice()
            }
            info.set(0,buffer.remaining(),timeUs.coerceAtLeast(0),flags and C.BUFFER_FLAG_KEY_FRAME)
            emit(buffer,info)
        }
        if (offset > 0) data.copyInto(data,0,used-offset,used)
        used = offset
    }
}

internal fun muxVideo(streams: List<List<List<File>>>, output: File, progress: (Int) -> Unit) {
    val video = C.TRACK_TYPE_VIDEO
    val audio = C.TRACK_TYPE_AUDIO
    val renditions = streams.mapIndexed { i, parts ->
        Rendition(parts,if (streams.size == 1) setOf(video,audio) else setOf(if (i==0) video else audio))
    }
    val probes = mutableMapOf<Int,EncodedTrack>()
    renditions.forEach { it.read(true,{ type -> EncodedTrack().also { track -> probes[type] = track } },{}) }
    check(video in probes && (streams.size == 1 || audio in probes))
    val mux = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    try {
        val indices = probes.mapValues { (_,track) ->
            val format = requireNotNull(track.format)
            mux.addTrack(MediaFormatUtil.createMediaFormatFromFormat(format))
        }
        mux.start()
        var count = 0
        val written = mutableSetOf<Int>()
        for (rendition in renditions) {
            rendition.read(false,{ type ->
                val index = indices.getValue(type)
                EncodedTrack { buffer, info ->
                    mux.writeSampleData(index,buffer,info)
                    written.add(type)
                }
            },{ progress(++count) })
        }
        check(written == indices.keys)
        mux.stop()
    } finally { runCatching { mux.release() } }
}
