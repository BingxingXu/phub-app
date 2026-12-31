package __PACKAGE__

import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject

/** Preserve the legacy flat filenames. One publisher stages a complete result, then
 * switches the files together under the reader lock. Removing the restore marker
 * commits the switch. If the process dies earlier the next reader rolls it back. */
internal object AudioOutputs {
    const val BINDING = "audio-input-v1.json"
    private val writers = mutableSetOf<File>()

    private fun File.stat() = "${length()}:${lastModified()}"

    // Publish the manifest in the same transaction as all three curves. Older
    // files remain readable but cannot grant reuse without a media fingerprint.
    fun bind(file: File, stage: File, duration: Long) {
        val identity = AnalysisResume.fingerprint(requireNotNull(file.parentFile)) ?: return
        val manifest = JSONObject().put("media",identity).put("video",file.stat()).put("duration",duration)
        for (id in VideoTimeline.audio) {
            val track = stage.resolve("$id.track")
            manifest.put(id,track.stat()).put("$id.sha256",HostMediaFiles.checksum(track))
        }
        FileOutputStream(stage.resolve(BINDING)).use {
            it.write(manifest.toString().toByteArray())
            it.fd.sync()
        }
    }

    private fun manifest(dir: File, output: File): JSONObject {
        val file = output.resolve(BINDING)
        require(file.isFile && file.length() in 1L..2048L && !output.resolve("silent").exists())
        val data = JSONObject(file.readText())
        val video = dir.resolve("video.mp4")
        require(video.isFile && video.length() > 0 && data.get("video") == video.stat())
        require(data.get("media") == AnalysisResume.fingerprint(dir))
        for (id in VideoTimeline.audio) {
            val track = output.resolve("$id.track")
            require(track.isFile && track.length() in 1L..262144L && data.get(id) == track.stat())
        }
        return data
    }

    // Progress polling reads only bounded metadata. Verify content before use.
    fun reusable(dir: File): Boolean {
        val output = dir.resolve("analysis")
        return runCatching { read(output) { manifest(dir,output) } }.isSuccess
    }

    fun inputs(dir: File, duration: Long): List<Pair<String,FloatArray>> {
        val output = dir.resolve("analysis")
        return read(output) {
            val data = manifest(dir,output)
            require(data.getLong("duration") == duration)
            val count = (duration / 500).toInt().coerceIn(1,4096)
            VideoTimeline.audio.map { id ->
                val file = output.resolve("$id.track")
                require(data.get("$id.sha256") == HostMediaFiles.checksum(file))
                val track = VideoTrack.load(file)
                require(track.id == id && track.kind == "curve" && track.values.size == count &&
                    track.source.getString("extension") == VideoTimeline.AUDIO && track.values.all { it in 0f..1f })
                id to track.values
            }
        }
    }

    @Synchronized fun <T> read(output: File, block: () -> T): T {
        if (output.resolve(".audio-rollback").exists()) HostCore.output(output,"recover")
        return block()
    }

    fun publish(output: File, call: HostChatCall, progress: (Int) -> Unit, write: (File) -> Unit) {
        val stage = output.resolve(".audio-staging")
        synchronized(writers) { check(writers.add(output)) }
        try {
            check(stage.deleteRecursively() && stage.mkdirs())
            write(stage)
            progress(100)
            synchronized(this) {
                HostCore.output(output,"audio") {
                    if (call.isCancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
                    true
                }
            }
        } finally {
            try { stage.deleteRecursively() } finally { synchronized(writers) { writers.remove(output) } }
        }
    }
}
