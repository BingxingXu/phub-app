package __PACKAGE__

import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject

/** Preserve the legacy flat filenames. One publisher stages a complete result, then
 * switches the files together under the reader lock. Removing the restore marker
 * commits the switch. If the process dies earlier the next reader rolls it back. */
internal object AudioOutputs {
    private val tracks = setOf("voice.track","activity.track","whisper.track","events.jsonl")
    const val BINDING = "audio-input-v1.json"
    private val files = tracks + "silent" + BINDING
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

    private fun restore(output: File) {
        val backup = output.resolve(".audio-rollback")
        if (!backup.exists()) return
        val marker = backup.resolve("restore")
        if (marker.isFile) {
            check(marker.length() <= 128)
            val original = marker.readLines().toSet()
            check(files.containsAll(original))
            for (name in files) {
                val target = output.resolve(name)
                val saved = backup.resolve(name)
                if (name !in original) {
                    check(!target.exists() || target.delete())
                } else if (saved.isFile) {
                    check(saved.renameTo(target))
                } else check(target.isFile)
            }
            check(marker.delete())
        }
        backup.deleteRecursively()
    }

    @Synchronized fun <T> read(output: File, block: () -> T): T {
        restore(output)
        return block()
    }

    fun publish(output: File, call: HostChatCall, progress: (Int) -> Unit, write: (File) -> Unit) {
        val stage = output.resolve(".audio-staging")
        synchronized(writers) { check(writers.add(output)) }
        try {
            check(stage.deleteRecursively() && stage.mkdirs())
            write(stage)
            progress(100)
            commit(output,stage) {
                if (call.isCancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
            }
        } finally {
            try { stage.deleteRecursively() } finally { synchronized(writers) { writers.remove(output) } }
        }
    }

    @Synchronized fun commit(output: File, stage: File, checkActive: () -> Unit = {}) {
        restore(output)
        val next = files.filter { stage.resolve(it).isFile }.toSet()
        require(next == tracks || next == tracks + BINDING || next == setOf("silent"))
        val backup = output.resolve(".audio-rollback")
        check(backup.mkdir())
        try {
            val original = files.filter { output.resolve(it).isFile }
            val marker = backup.resolve("restore")
            val temp = backup.resolve("pending")
            FileOutputStream(temp).use {
                it.write(original.joinToString("\n").toByteArray())
                it.fd.sync()
            }
            check(temp.renameTo(marker))
            for (name in original) check(output.resolve(name).renameTo(backup.resolve(name)))
            for (name in next) {
                checkActive()
                check(stage.resolve(name).renameTo(output.resolve(name)))
            }
            checkActive()
            check(marker.delete())
        } finally {
            restore(output)
        }
    }
}
