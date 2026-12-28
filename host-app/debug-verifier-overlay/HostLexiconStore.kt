package __PACKAGE__

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/** UTF-8, one record per line. Supports the exported three-column library and keyword,reply. */
internal object LexiconCsv {
    private const val LIMIT = 2 * 1024 * 1024
    private val separators = Regex("[\\s|、]+")
    private val reserved = Regex("""[\p{Cc}<>\[\]{}]|[\u2028\u2029]""")
    class BadRow(val number: Int) : IllegalArgumentException()

    fun read(stream: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            require(out.size() + n <= LIMIT)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun fields(line: String): List<String> {
        val sep = if ('\t' in line) '\t' else ','
        val result = mutableListOf<String>()
        var i = 0
        while (true) {
            val field = StringBuilder()
            if (line.getOrNull(i) == '"') {
                i++
                while (true) {
                    require(i < line.length)
                    val c = line[i++]
                    if (c != '"') field.append(c)
                    else if (line.getOrNull(i) == '"') { field.append('"'); i++ }
                    else break
                }
            } else {
                while (i < line.length && line[i] != sep) {
                    require(line[i] != '"')
                    field.append(line[i++])
                }
            }
            result.add(field.toString().trim())
            if (i == line.length) return result
            require(line[i++] == sep && result.size < 3)
        }
    }

    fun parse(bytes: ByteArray): Map<String,List<String>> {
        val groups = linkedMapOf<String,MutableSet<String>>()
        var total = 0
        val text = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        text.lineSequence().forEachIndexed { index, line ->
            if (line.isBlank()) return@forEachIndexed
            try {
                require(line.length <= 1024)
                val row = fields(line)
                if (index == 0 && (row == listOf("关键词","回复") ||
                    row == listOf("场景","候选回复","场景检索词") || row == listOf("keywords","reply"))) return@forEachIndexed
                require(row.size in 2..3 && ++total <= 10000)
                val reply = row[1]
                val keys = (if (row.size == 2) row[0] else row[2]).split(separators).distinct()
                require(keys.size in 1..32 && keys.all { it.length in 2..40 && !reserved.containsMatchIn(it) })
                require(reply.length in 1..80 && !reserved.containsMatchIn(reply))
                keys.forEach { groups.getOrPut(it) { linkedSetOf() }.add(reply) }
                require(groups.size <= 10000)
            } catch (_: IllegalArgumentException) {
                throw BadRow(index + 1)
            }
        }
        require(groups.isNotEmpty())
        return groups.mapValues { it.value.toList() }
    }
}

/** Read on a worker. Private files are shared with the Godot process, not across accounts. */
internal class HostLexiconStore(context: Context, account: String) {
    private val app = context.applicationContext
    private val dir = File(app.noBackupFilesDir, "lexicons/" + HostServicePolicy.sha256Hex(account.toByteArray()))
    private val enabledFile = File(dir, "enabled")
    private val csv = File(dir, "custom.csv")

    fun enabled() = enabledFile.isFile
    fun setEnabled(on: Boolean) {
        if (on) {
            dir.mkdirs()
            check(enabledFile.createNewFile() || enabled())
        } else check(!enabled() || enabledFile.delete())
    }

    fun install(uri: Uri): Int {
        val bytes = checkNotNull(app.contentResolver.openInputStream(uri)).use(LexiconCsv::read)
        val parsed = LexiconCsv.parse(bytes)
        val file = AtomicFile(csv)
        dir.mkdirs()
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
        synchronized(Companion) { cache = null }
        return parsed.size
    }

    fun remove() {
        AtomicFile(csv).delete()
        check(!csv.exists())
        synchronized(Companion) { cache = null }
    }

    private fun library(): CompanionLexicon = synchronized(Companion) {
        val stamp = Triple(csv, csv.lastModified(), csv.length())
        cache?.takeIf { it.first == stamp }?.second ?: run {
            val custom = if (csv.isFile) runCatching {
                LexiconCsv.parse(AtomicFile(csv).openRead().use(LexiconCsv::read))
            }.getOrDefault(emptyMap()) else emptyMap()
            CompanionLexicon(app.assets.open("companion.lex").bufferedReader(), custom).also { cache = stamp to it }
        }
    }

    fun keywordCount() = library().custom.size
    fun active(): CompanionLexicon? = if (!enabled()) null else runCatching { library() }
        .onFailure { android.util.Log.w("GameCompanion", "Lexicon unavailable", it) }.getOrNull()

    private companion object {
        var cache: Pair<Triple<File, Long, Long>, CompanionLexicon>? = null
    }
}
