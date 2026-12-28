package __PACKAGE__

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Only text-only PHub Qwen3.5 Q4_K_M releases are compatible with this channel. */
internal object CompanionUpdates {
    private const val root = "https://huggingface.co/BingXingXu/PHub-Qwen3.5-0.8B-Companion-GGUF/resolve"
    private const val limit = 32768L
    private val client by lazy { OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build() }
    @Volatile var models = LocalFiles.bundledCatalog
        private set

    // Retain the same LocalFiles instances so selection, verification and download locks survive refresh.
    fun parse(text: String, known: List<LocalFiles>): List<LocalFiles> {
        val data = JSONObject(text)
        require(data.getInt("schema") == 1)
        val entries = data.getJSONArray("models")
        require(entries.length() in 1..100)
        val result = known.toMutableList()
        var last = 3
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            val version = entry.getInt("version")
            val revision = entry.getString("revision")
            val size = entry.getLong("size")
            val sha = entry.getString("sha256")
            require(version in (last + 1)..9999 && size in 400000000L..800000000L)
            require(revision.matches(Regex("[0-9a-f]{40}")) && sha.matches(Regex("[0-9a-f]{64}")))
            val file = LocalFiles("phub-qwen35-08b-v$version-Q4_K_M", size, sha,
                "$root/$revision", companionVersion = version)
            val existing = known.find { it.companionVersion == version }
            if (existing == null) result.add(file)
            else require(existing.url == file.url && existing.sha == sha && existing.size == size)
            last = version
        }
        // A stale or truncated response must never orphan an installed version.
        require(known.filter { (it.companionVersion ?: 0) >= 4 }.all { model ->
            (0 until entries.length()).any { entries.getJSONObject(it).getInt("version") == model.companionVersion }
        })
        return result
    }

    private fun cache(context: Context) = AtomicFile(File(context.noBackupFilesDir, "companion-v1.json"))

    @Synchronized fun restore(context: Context) {
        val file = cache(context)
        if (file.baseFile.length() !in 1..limit) return
        runCatching { models = parse(file.readFully().decodeToString(), models) }
    }

    fun refresh(context: Context) {
        val request = Request.Builder().url("$root/main/phub-companion-v1.json")
            .header("Cache-Control", "no-cache").build()
        val text = client.hostCall(request).execute().use { response ->
            check(response.isSuccessful)
            val source = checkNotNull(response.body).source()
            require(!source.request(limit + 1))
            source.readUtf8()
        }
        synchronized(this) {
            val next = parse(text, models)
            val file = cache(context)
            val out = file.startWrite()
            try {
                out.write(text.toByteArray())
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
            models = next
        }
    }

    fun latest(catalog: List<LocalFiles>) = catalog.maxBy { it.companionVersion ?: 0 }

    fun upgradeFrom(catalog: List<LocalFiles>, selected: LocalFiles?, ready: (LocalFiles) -> Boolean): LocalFiles? {
        val installed = catalog.filter { it.isCompanion && ready(it) }
        val current = selected?.takeIf { it in installed } ?: installed.maxByOrNull { it.companionVersion!! }
        return current?.takeUnless { it == latest(catalog) }
    }
}
