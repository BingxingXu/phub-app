package __PACKAGE__

import android.os.Build
import okhttp3.HttpUrl
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/** Injected values are host build inputs, never properties of the downloaded package. */
internal class PhaserNativeGate(
    private val enabled: Boolean,
    private val arm64: Boolean,
    private val abiVersion: Int,
    private val digest: String,
    private val webglDigest: String = "",
    private val reviewedPackages: Map<String, Set<String>>? = null,
    private val canvasKey: String = "",
) {
    val available get() = enabled && arm64 && abiVersion == 1 &&
        (if (reviewedPackages != null) reviewedPackages.isNotEmpty() || canvasKey.isNotEmpty() else digest.matches(Regex("[a-f0-9]{64}")))

    fun verify(game: MiniGamePackage): Boolean = runCatching { requireTrusted(game) }.isSuccess

    fun requireTrusted(game: MiniGamePackage, privateRelease: Boolean = false, reviewedRelease: Boolean = false) {
        require(enabled) { "原生 Phaser 入口未启用" }
        require(arm64) { "原生 Phaser 需要 arm64 设备" }
        require(abiVersion == 1) { "原生 Phaser 运行库缺失或版本不兼容" }
        require(game.spec.isNativePhaser && game.spec.requires == game.spec.nativeCapabilities) { "原生 Phaser 能力不匹配" }
        if (reviewedPackages != null) {
            require(reviewedRelease && !privateRelease && game.releaseId != game.buildId &&
                game.spec.renderer == "canvas2d" && game.spec.deviceOrientation == "landscape") {
                "原生 Phaser 仅允许审核通过的横屏 Canvas 版本"
            }
            val index = indexDigest(game.files)
            require(index in reviewedPackages[game.appId].orEmpty() || CanvasApproval.approves(game, index, canvasKey)) { "原生 Phaser 项目或文件清单不受信任" }
            return
        }
        require(!reviewedRelease)
        if (privateRelease) {
            require(game.releaseId != game.buildId && game.spec.renderer == "webgl") { "原生 Phaser 私有版本无效" }
        } else require(game.buildId == game.releaseId) { "原生 Phaser 仅允许开发构建" }
        val expected = if (game.spec.renderer == "webgl") webglDigest else digest
        require(available && indexDigest(game.files) == expected) { "原生 Phaser 文件清单不受信任" }
    }

    // Retry goes through the same checks even if materialization was skipped.
    fun verifyCache(
        root: File, game: MiniGamePackage, session: MiniGameSession,
        privateRelease: Boolean = false, reviewedRelease: Boolean = false,
    ): PhaserCanvas {
        requireTrusted(game, privateRelease, reviewedRelease)
        require(session.matches(game)) { "原生游戏会话与审核包不匹配" }
        val viewport = game.files.singleOrNull { it.path == PhaserCanvas.PATH }
        if (viewport != null) require(viewport.bytes in 1L..PhaserCanvas.MAX_BYTES.toLong()) { "原生画布配置过大" }
        val directory = File(root.canonicalFile, "${game.appId}/${game.releaseId}/${game.buildId}")
        val paths = game.files.mapTo(mutableSetOf()) { it.path }
        check(directory.isDirectory && directory.canonicalFile == directory) { "原生游戏缓存目录无效" }
        directory.walkTopDown().onFail { _, error -> throw error }.onEnter {
            check(it.canonicalFile == it) { "原生游戏缓存路径无效" }
            true
        }.forEach { file ->
            if (!file.isDirectory) {
                val path = file.relativeTo(directory).invariantSeparatorsPath
                check(file.canonicalFile == file && file.isFile && (path == ".complete" || path in paths)) {
                    "原生游戏缓存含未授权文件"
                }
            }
        }
        var canvas = PhaserCanvas.LEGACY
        for (path in paths) {
            val bytes = runCatching { session.read(path) }.getOrElse { throw IllegalStateException("原生游戏文件校验失败：$path", it) }
            if (path == PhaserCanvas.PATH) canvas = PhaserCanvas.parse(bytes.decodeToString(throwOnInvalidSequence = true))
        }
        check(game.spec.matchesMetadata(JSONObject(session.read("phub-game.json").decodeToString()),
            JSONObject(session.read("game.json").decodeToString()))) { "原生游戏元数据不匹配" }
        return canvas
    }

    companion object {
        // Only the reviewed release variant supplies this classpath resource.
        private val approved: Map<String, Set<String>> by lazy {
            val stream = PhaserNativeGate::class.java.getResourceAsStream("/public-phaser.json")
                ?: return@lazy emptyMap()
            runCatching {
                reviews(JSONObject(stream.bufferedReader().use { it.readText() }))
            }.getOrDefault(emptyMap())
        }

        internal fun reviews(pins: JSONObject): Map<String, Set<String>> =
            pins.keys().asSequence().associateWith { id ->
                require(java.util.UUID.fromString(id).toString() == id)
                val raw = pins.get(id)
                val versions = if (raw is org.json.JSONArray) List(raw.length()) { raw.get(it) } else listOf(raw)
                require(versions.isNotEmpty())
                versions.map { value ->
                    require(value is String && value.matches(Regex("[a-f0-9]{64}")))
                    value
                }.toSet().also { require(it.size == versions.size) }
            }

        val reviewedHost get() = !BuildConfig.DEBUG && BuildConfig.PHASER_REVIEWED_RELEASE

        internal fun reviewedApp(appId: String) = reviewedHost && appId in approved

        internal fun reviewedUrl(url: HttpUrl, origin: HttpUrl?): Boolean {
            val appId = url.pathSegments.getOrNull(3) ?: return false
            return appId in approved && origin != null && origin.isHttps &&
                url == origin.newBuilder().addPathSegments("distribution/v1/apps/$appId/manifest").build()
        }

        internal fun reviewedManifest(url: HttpUrl, origin: HttpUrl?, json: JSONObject, authenticated: Boolean, approval: String? = null) =
            authenticated && (reviewedUrl(url, origin) || CanvasApproval.discovers(url, origin, approval)) && json.opt("appId") == url.pathSegments[3] &&
                json.opt("public") == true && !json.has("phaserPrivate")

        fun host(): PhaserNativeGate {
            val enabled = reviewedHost || (BuildConfig.DEBUG && BuildConfig.PHASER_NATIVE)
            val arm64 = enabled && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" && android.os.Process.is64Bit()
            val version = if (arm64) runCatching { PhaserJni.version() }.getOrDefault(0) else 0
            return PhaserNativeGate(enabled, arm64, version, BuildConfig.PHASER_DIGEST,
                BuildConfig.PHASER_WEBGL_DIGEST, approved.takeIf { reviewedHost }, CanvasApproval.key)
        }

        // MiniGamePackage restricts both paths and hashes to ASCII, without quotes or escapes.
        // JSONObject on Android may escape '/', which would change the canonical JSON bytes.
        internal fun indexDigest(files: List<MiniGameFile>): String {
            val index = files.sortedBy { it.path }.joinToString(",", "[", "]") {
                "[\"${it.path}\",${it.bytes},\"${it.sha256}\"]"
            }
            return MessageDigest.getInstance("SHA-256").digest(index.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }
}

/** Per-process evidence from the actual factories, native handles and successful submissions. */
internal object PhaserNativeStats {
    val opened = AtomicInteger()
    val closed = AtomicInteger()
    val ready = AtomicInteger()
    val pointers = AtomicInteger()
    val webViewCreates = AtomicInteger()
    val framesPresented = AtomicInteger()
    val gpuFrames = AtomicInteger()
    @Volatile var onState: ((String, JSONObject) -> Unit)? = null
    @Volatile var onFrame: ((Long) -> Unit)? = null
}

/** Only the selected factory runs. Native failures are never retried in a browser. */
internal fun createGameBackend(
    spec: MiniGameSpec,
    nativeVerified: Boolean,
    native: () -> MiniGameBackend,
    web: () -> MiniGameBackend,
): MiniGameBackend {
    val backend = if (spec.isNativePhaser) {
        check(nativeVerified) { "原生 Phaser 小游戏未通过宿主校验" }
        native()
    } else web()
    return selectBackend(spec, listOf(backend), nativeVerified)
}
