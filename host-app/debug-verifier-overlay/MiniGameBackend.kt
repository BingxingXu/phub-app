package __PACKAGE__

import java.io.File
import java.security.MessageDigest
import java.util.UUID

internal interface MiniGameRuntime : AutoCloseable {
    fun onShow()
    fun onHide()
    fun flush(done: () -> Unit) = done()
}

internal interface MiniGameBackend : MiniGameRuntime {
    val id: String
    /** Check protocol, renderer, engine version and every required capability. */
    fun supports(spec: MiniGameSpec): Boolean
    fun mount(session: MiniGameSession)
    fun resize(width: Int, height: Int, pixelRatio: Float)
    override fun close()
}

/** Registration enables a backend. Verification applies to this build and the native candidate only. */
internal fun selectBackend(
    spec: MiniGameSpec,
    available: List<MiniGameBackend>,
    nativeVerified: Boolean,
): MiniGameBackend {
    if (spec.isNativePhaser) {
        check(nativeVerified) { "原生 Phaser 小游戏未通过宿主校验" }
        return available.firstOrNull { it.id == "native" && it.supports(spec) }
            ?: error("缺少兼容的原生 Phaser 运行环境")
    }
    check(PHASER_NATIVE !in spec.requires && (spec.engine != "phaser" || spec.webOnly)) {
        "Phaser 小游戏运行环境声明冲突"
    }
    return available.firstOrNull { it.id == "webview" && it.supports(spec) }
        ?: error("没有兼容的小游戏运行环境，请更新 Phub 和系统 WebView")
}

/** Each launch has a new identity, including a retry on the very same build. */
internal class MiniGameSession(
    cacheRoot: File,
    val userId: String,
    val appId: String,
    val releaseId: String,
    val buildId: String,
    game: MiniGamePackage,
    val storage: Boolean,
) : AutoCloseable {
    val sessionId = UUID.randomUUID().toString()
    val spec = game.spec
    private val files = game.files.associateBy { it.path }
    private val directory = File(cacheRoot.canonicalFile, "$appId/$releaseId/$buildId")
    @Volatile private var closed = false

    init {
        require(userId.isNotBlank() && appId == game.appId && releaseId == game.releaseId && buildId == game.buildId)
        require(listOf(appId, releaseId, buildId).all { UUID.fromString(it).toString() == it })
    }

    fun accepts(id: String): Boolean = !closed && id == sessionId

    fun matches(game: MiniGamePackage): Boolean = !closed && appId == game.appId &&
        releaseId == game.releaseId && buildId == game.buildId && spec == game.spec &&
        files == game.files.associateBy { it.path }

    // Re-check at use time, since the cache can be replaced after verification.
    fun read(path: String): ByteArray {
        check(!closed)
        val descriptor = requireNotNull(files[path]) { "资源不在小游戏清单内" }
        val file = File(directory, path)
        require(file.canonicalFile == file && file.isFile && file.length() == descriptor.bytes)
        val bytes = file.readBytes()
        require(bytes.size.toLong() == descriptor.bytes &&
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } == descriptor.sha256)
        check(!closed)
        return bytes
    }

    override fun close() { closed = true }
}
