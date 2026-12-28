package __PACKAGE__

import android.content.Context
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.File

internal class HostMediaCache private constructor(context: Context) {
    private val root = File(context.cacheDir, "phub-media")
    private val files = File(root, "files")
    fun preload(scope: String) = HostMediaFiles(files, "preload:$scope", grouped = true)
    fun files(scope: String) = HostMediaFiles(files, scope)

    @Suppress("DEPRECATION")
    private val video by lazy {
        SimpleCache(File(root, "stream"), LeastRecentlyUsedCacheEvictor(512L * 1024 * 1024))
    }

    data class Usage(val images: Long, val other: Long, val stream: Long) {
        val total get() = images + other + stream
    }
    fun usage() = HostMediaFiles.sizes(files).let { Usage(it.images, it.other, video.cacheSpace) }

    enum class Section { IMAGES, FILES, STREAM, ALL }
    fun clear(section: Section = Section.ALL) {
        when (section) {
            Section.IMAGES -> HostMediaFiles.clear(files, images = true)
            Section.FILES -> HostMediaFiles.clear(files, images = false)
            Section.ALL -> HostMediaFiles.clear(files)
            Section.STREAM -> Unit
        }
        if (section == Section.STREAM || section == Section.ALL) video.keys.forEach { video.removeResource(it) }
    }

    fun playback(session: HostCapabilitySession, scope: String): DataSource.Factory {
        val network = OkHttpDataSource.Factory(session.mediaCallFactory())
        val cached = DataSource.Factory {
            val upstream = network.createDataSource()
            CacheDataSource.Factory().setCache(video)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .setCacheKeyFactory { spec ->
                    HostMediaFiles.digest("$scope\u0000${System.currentTimeMillis() / 21600000L}\u0000${spec.uri}")
                }
                .setUpstreamDataSourceFactory { upstream }
                .setCacheWriteDataSinkFactory {
                    object : DataSink {
                        private var sink: CacheDataSink? = null
                        override fun open(spec: DataSpec) {
                            val headers = upstream.responseHeaders
                            val control = headers["Cache-Control"].orEmpty().joinToString(",").lowercase()
                            val type = headers["Content-Type"]?.firstOrNull()?.lowercase().orEmpty()
                            // Never persist playlist state, encryption keys or non-cacheable responses.
                            if (!type.startsWith("video/") && !type.startsWith("audio/")) return
                            if ("mpegurl" in type || "no-store" in control || "no-cache" in control || "max-age=" in control) return
                            sink = CacheDataSink(video, CacheDataSink.DEFAULT_FRAGMENT_SIZE).also { it.open(spec) }
                        }
                        override fun write(buffer: ByteArray, offset: Int, length: Int) {
                            sink?.write(buffer, offset, length)
                        }
                        override fun close() { sink?.close(); sink = null }
                    }
                }.createDataSource()
        }
        // The network interceptor alone cannot authorize cache hits.
        return ResolvingDataSource.Factory(cached) { spec ->
            session.checkCachedMedia(spec.uri.toString())
            spec
        }
    }

    companion object {
        @Volatile private var instance: HostMediaCache? = null
        fun get(context: Context): HostMediaCache = instance ?: synchronized(this) {
            instance ?: HostMediaCache(context.applicationContext).also { instance = it }
        }
    }
}
