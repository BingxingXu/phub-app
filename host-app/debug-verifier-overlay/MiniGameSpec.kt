package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal const val GODOT_VERSION = "4.4.1"
internal const val PHASER_VERSION = "3.90.0"
internal const val PHASER_NATIVE = "phaser-native-v1"
internal const val PHASER_WEBGL = "phaser-webgl-v1"
internal val phaserCapabilities = setOf(PHASER_NATIVE, "canvas2d", "image", "touch", "audio")
internal const val MINI_GAME_HEADER = "X-Phub-MiniGame"
internal const val MINI_GAME_LIMIT = 32L * 1024 * 1024

internal data class MiniGameSpec(
    val entrypoint: String,
    val protocol: Int,
    val mode: String,
    val engine: String,
    val engineVersion: String?,
    val renderer: String,
    val deviceOrientation: String,
    val requires: Set<String>,
    val webOnly: Boolean,
) {
    val nativeCapabilities get() = if (renderer == "webgl") phaserCapabilities + PHASER_WEBGL else phaserCapabilities
    val isNativePhaser: Boolean get() = entrypoint == "game.js" && protocol == 1 && mode == "game" &&
        engine == "phaser" && engineVersion == PHASER_VERSION &&
        (renderer == "canvas2d" || renderer == "webgl") && (renderer == "webgl") == (PHASER_WEBGL in requires) &&
        !webOnly && requires.containsAll(nativeCapabilities)

    fun encode() = JSONObject().put("entrypoint", entrypoint).put("miniGame", JSONObject()
        .put("protocol", protocol).put("mode", mode).put("engine", engine)
        .put("engineVersion", engineVersion).put("renderer", renderer)
        .put("deviceOrientation", deviceOrientation).put("requires", JSONArray(requires)).put("webOnly", webOnly))

    // Called only after the two indexed objects pass their length and digest checks.
    fun matchesMetadata(directory: File): Boolean = runCatching {
        val spec = JSONObject(File(directory, "phub-game.json").readText())
        val config = JSONObject(File(directory, "game.json").readText())
        matchesMetadata(spec, config)
    }.getOrDefault(false)

    fun matchesMetadata(spec: JSONObject, config: JSONObject) =
        parseGameSpec(spec) == this && config.opt("deviceOrientation") == deviceOrientation &&
            (!isNativePhaser || !config.has("mediaHosts") || config.optJSONArray("mediaHosts")?.length() == 0)
}

/** The market category alone cannot opt an existing Lynx or VF app into MiniGame. */
internal fun parseMiniGame(manifest: JSONObject): MiniGameSpec? {
    require(!manifest.has("serviceId")) { "小程序清单不得声明 serviceId" }
    if (!manifest.has("artifactType") || manifest.opt("artifactType") == "miniapp") {
        require(!manifest.has("miniGame") && manifest.opt("entrypoint") == "main.lynx.bundle") {
            "旧版小程序入口必须为 main.lynx.bundle"
        }
        return null
    }
    require(manifest.opt("artifactType") == "minigame" && manifest.opt("kind") == "game")
    require(!manifest.has("vfProtocol") && !manifest.has("servicePreviews"))
    if (manifest.has("serviceDependencies")) {
        require(manifest.opt("schemaVersion") == 2 && manifest.optJSONArray("serviceDependencies")?.length() == 0)
    }
    return parseGameSpec(manifest)
}

// Shared by the distribution envelope, phub-game.json and the URL-free IPC payload.
internal fun parseGameSpec(json: JSONObject): MiniGameSpec {
    val game = json.getJSONObject("miniGame")
    require(game.opt("protocol") == 1) { "小游戏协议不兼容，请更新宿主" }
    val mode = game.opt("mode")
    val engine = game.opt("engine")
    val orientation = game.opt("deviceOrientation")
    val webOnly = game.opt("webOnly") as? Boolean ?: error("缺少 webOnly")
    require(orientation == "portrait" || orientation == "landscape")
    when (mode) {
        "godot" -> require(json.opt("entrypoint") == "game.pck" && engine == "godot" &&
            game.opt("renderer") == "native" && !webOnly && game.getJSONArray("requires").length() == 0)
        "html" -> require(json.opt("entrypoint") == "index.html" && game.opt("renderer") == "web" &&
            engine == "none" && webOnly)
        "game" -> require(json.opt("entrypoint") == "game.js" && game.opt("renderer") in listOf("canvas2d", "webgl"))
        else -> error("未知小游戏模式")
    }
    when (engine) {
        "godot" -> require(mode == "godot" && game.opt("engineVersion") == GODOT_VERSION)
        "none" -> require(!game.has("engineVersion"))
        "phaser" -> require(game.opt("engineVersion") == PHASER_VERSION)
        else -> error("未知小游戏引擎")
    }
    val needs = game.getJSONArray("requires")
    val required = linkedSetOf<String>()
    for (i in 0 until needs.length()) {
        val value = needs.opt(i)
        require(value is String && value.isNotEmpty() && value.trim() == value && required.add(value))
    }
    // Keep a bounded Binder payload even with the largest permitted asset index.
    require(needs.toString().length <= 64 * 1024) { "小游戏能力声明过长" }
    val spec = MiniGameSpec(json.getString("entrypoint"), 1, game.getString("mode"), game.getString("engine"),
        game.opt("engineVersion") as? String, game.getString("renderer"), game.getString("deviceOrientation"),
        required, webOnly)
    if (spec.renderer == "webgl" || PHASER_WEBGL in required || PHASER_NATIVE in required || (engine == "phaser" && !webOnly)) {
        require(spec.isNativePhaser) { "原生 Phaser 入口、版本或能力声明冲突" }
    }
    return spec
}

private val gameSegment = Regex("[A-Za-z0-9_@-][A-Za-z0-9_@.-]{0,199}")
private val shaPattern = Regex("[0-9a-f]{64}")

internal data class MiniGameFile(val path: String, val bytes: Long, val sha256: String)

/** Only verified file descriptors cross processes. Never forward asset URLs or QR grants. */
internal data class MiniGamePackage(
    val appId: String,
    val releaseId: String,
    val buildId: String,
    val spec: MiniGameSpec,
    val files: List<MiniGameFile>,
    val canvasApproval: String? = null,
) {
    init {
        require(canvasApproval == null || (spec.isNativePhaser && canvasApproval.length in 1..512))
        require(files.size in 1..256)
        val names = hashMapOf<String, String>()
        val paths = files.map { it.path }.toSet()
        require(paths.size == files.size)
        require(("game.pck" in paths) == (spec.mode == "godot"))
        if (spec.mode == "godot") require("game.js" !in paths && "index.html" !in paths)
        for (file in files) {
            require(file.bytes in 0..MINI_GAME_LIMIT && shaPattern.matches(file.sha256))
            require(file.path.length <= 240)
            val parts = file.path.split('/')
            require(parts.all(gameSegment::matches))
            require(parts.size == 1 || parts.first() in setOf("assets", "src", "libs"))
            require(file.path.lowercase() !in setOf("main.lynx.bundle", "project.config.json"))
            var prefix = file.path
            while (true) {
                val previous = names.put(prefix.lowercase(), prefix)
                require(previous == null || previous == prefix)
                if ('/' !in prefix) break
                prefix = prefix.substringBeforeLast('/')
                require(prefix !in paths)
            }
        }
        require(files.sumOf { it.bytes } <= MINI_GAME_LIMIT)
        for (required in listOf(spec.entrypoint, "game.json", "phub-game.json")) {
            require(files.any { it.path == required && it.bytes > 0 }) { "小游戏缺少 $required" }
        }
    }

    fun matchesMetadata(directory: File): Boolean {
        if (!spec.matchesMetadata(directory)) return false
        if (!spec.isNativePhaser) return true
        val viewport = files.singleOrNull { it.path == PhaserCanvas.PATH } ?: return true
        return runCatching {
            val file = File(directory, viewport.path)
            require(viewport.bytes in 1L..PhaserCanvas.MAX_BYTES.toLong())
            require(file.isFile && file.length() == viewport.bytes)
            require(file.canonicalFile == File(directory.canonicalFile, viewport.path))
            PhaserCanvas.parse(file.readBytes().decodeToString(throwOnInvalidSequence = true))
            true
        }.getOrDefault(false)
    }

    fun encode(): String = spec.encode().put("appId", appId).put("releaseId", releaseId).put("buildId", buildId)
        .put("canvasApproval", canvasApproval)
        .put("files", JSONArray().apply {
            for (file in files) put(JSONArray().put(file.path).put(file.bytes).put(file.sha256))
        }).toString()

    companion object {
        fun decode(raw: String): MiniGamePackage {
            val json = JSONObject(raw)
            val array = json.getJSONArray("files")
            return MiniGamePackage(json.getString("appId"), json.getString("releaseId"), json.getString("buildId"),
                parseGameSpec(json), List(array.length()) {
                    val file = array.getJSONArray(it)
                    MiniGameFile(file.getString(0), file.getLong(1), file.getString(2))
                }, json.opt("canvasApproval") as? String)
        }
    }
}
