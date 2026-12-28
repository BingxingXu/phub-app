package __PACKAGE__

import android.content.res.AssetManager
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import org.json.JSONObject

/** Versioned, application-owned business descriptions. No role or authority fields. */
internal data class AgentConfig(
    val version: Int = 1,
    val description: String? = null,
    val rules: String? = null,
    val instructions: String? = null,
) {
    fun toJson() = JSONObject().put("version", version).apply {
        description?.let { put("description", it) }
        rules?.let { put("rules", it) }
        instructions?.let { put("instructions", it) }
    }

    companion object {
        private const val FILE = "agent.json"
        private const val MAX_BYTES = 16 * 1024 // Exceeds the maximum canonical 1000-code-point config.
        private val keys = setOf("version", "description", "rules", "instructions")
        private val godotId = Regex("[a-z0-9][a-z0-9_-]{0,63}")

        // Android's org.json parser is lenient. Recognize the strict, flat JSON
        // object grammar here before handing the verified text to JSONObject.
        private const val WS = "[ \\t\\r\\n]*"
        private const val STRING = "\"(?:[^\"\\\\\\x00-\\x1f]|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*+\""
        private const val NUMBER = "-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?"
        private const val FIELD = "$STRING$WS:$WS(?:$STRING|$NUMBER)"
        private val strictObject = Regex("$WS\\{$WS(?:$FIELD(?:$WS,$WS$FIELD){0,3})?$WS\\}$WS")

        fun parse(raw: JSONObject): AgentConfig {
            require(raw.keys().asSequence().all { it in keys }) { "agent.json contains unknown fields" }
            require((raw.opt("version") as? Number)?.toDouble() == 1.0) { "agent.json version must be 1" }
            fun field(name: String): String? {
                if (!raw.has(name)) return null
                return requireNotNull(raw.opt(name) as? String) { "$name must be a string" }
            }
            val config = AgentConfig(1, field("description"), field("rules"), field("instructions"))
            require(listOfNotNull(config.description, config.rules, config.instructions).sumOf {
                it.codePointCount(0, it.length)
            } <= 1000) { "agent.json exceeds 1000 code points" }
            return config
        }

        private fun parseFile(input: InputStream): AgentConfig {
            val bytes = input.use {
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(1024)
                while (true) {
                    val count = it.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= MAX_BYTES)
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                .removePrefix("\uFEFF")
            require(strictObject.matches(text))
            return parse(JSONObject(text))
        }

        /** The caller has already verified the build manifest and all indexed digests. */
        fun read(directory: File, verifiedPaths: Collection<String>): AgentConfig {
            if (FILE !in verifiedPaths || verifiedPaths.count { it.equals(FILE, ignoreCase = true) } != 1) return AgentConfig()
            return runCatching {
                val file = File(directory.canonicalFile, FILE)
                require(file.canonicalFile == file && file.isFile && file.length() in 1L..MAX_BYTES.toLong())
                parseFile(file.inputStream())
            }.getOrDefault(AgentConfig())
        }

        /** Only an APK-owned sample ID may select an APK-owned configuration. */
        fun readGodotAsset(assets: AssetManager, id: String): AgentConfig {
            if (!godotId.matches(id)) return AgentConfig()
            return runCatching { parseFile(assets.open("godot/$id.agent.json")) }.getOrDefault(AgentConfig())
        }
    }
}
