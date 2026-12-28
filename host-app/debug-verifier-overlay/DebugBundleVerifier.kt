package __PACKAGE__

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Debug-only main-page resolver for the disposable Sparkling verifier.
 *
 * Input priority:
 *   1. Intent extras workbench_bundle_url / workbench_manifest_url (+ workbench_token,
 *      workbench_clear). Values are persisted in debug-only SharedPreferences.
 *   2. Persisted extras from a previous launch.
 *   3. The official Sparkling Dev URL / packaged `main.lynx.bundle`.
 *
 * Manifest mode enforces the distribution contract: schemaVersion 1 or 2 (v2 binds
 * build-declared service dependencies), absolute same-origin URLs, a protocol-specific
 * entrypoint, and exact SHA-256/byte-count matches.
 * Verified files are served from a loopback HTTP server so Lynx can resolve relative
 * assets without a file:// scheme assumption.
 */
object DebugBundleVerifier {
    private const val TAG = "WorkBenchVerify"

    private const val PREFS = "workbench_verifier"
    private const val KEY_MODE = "mode"
    private const val KEY_BUNDLE_URL = "bundle_url"
    private const val KEY_MANIFEST_URL = "manifest_url"
    private const val KEY_TOKEN = "token"

    private const val EXTRA_BUNDLE_URL = "workbench_bundle_url"
    private const val EXTRA_MANIFEST_URL = "workbench_manifest_url"
    private const val EXTRA_TOKEN = "workbench_token"
    private const val EXTRA_CLEAR = "workbench_clear"

    private const val MODE_BUNDLE = "bundle"
    private const val MODE_MANIFEST = "manifest"
    private const val ENTRYPOINT = "main.lynx.bundle"
    private const val MAX_MANIFEST_BYTES = 1024L * 1024L
    private const val MAX_FILE_BYTES = 128L * 1024L * 1024L
    private const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L
    private const val MAX_FILES = 256

    private val SHA256_PATTERN = Regex("[0-9a-fA-F]{64}")
    private val UUID_PATTERN = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val PREVIEW_PROOF = Regex("[0-9]{1,16}\\.[A-Za-z0-9_-]{43}(?:\\.(?:[1-9]|1[0-5]))?")
    private val SAFE_ID_PATTERN = Regex("[A-Za-z0-9._-]+")

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            .build()
    }

    fun hasAdbSource(activity: Activity): Boolean =
        activity.intent?.let { it.hasExtra(EXTRA_BUNDLE_URL) || it.hasExtra(EXTRA_MANIFEST_URL) } == true

    fun clearAdbConfigIfRequested(activity: Activity) {
        if (activity.intent?.getBooleanExtra(EXTRA_CLEAR, false) == true) {
            activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }
    }

    fun resolve(
        activity: Activity,
        defaultBundle: () -> String,
        onReady: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        val config = try {
            readConfig(activity)
        } catch (error: Throwable) {
            onError(error.message ?: error.javaClass.simpleName)
            return
        }

        when (config.mode) {
            null -> {
                val source = defaultSource(activity, defaultBundle())
                if (source == null) {
                    onError(
                        "未配置 WorkBench 加载源，且 APK 未打包 main.lynx.bundle。\n" +
                            "请用 --bundle-url 或 --manifest-url 启动验证器。",
                    )
                    return
                }
                Log.i(TAG, "no verifier config; using Sparkling debug source=$source")
                onReady(source)
            }

            MODE_BUNDLE -> {
                val url = try {
                    requireHttpUrl(config.bundleUrl.orEmpty(), "bundle URL")
                } catch (error: Throwable) {
                    onError(error.message ?: error.javaClass.simpleName)
                    return
                }
                Log.i(TAG, "loading direct bundle from ${url.scheme}://${url.host}:${url.port}")
                toast(activity, "WorkBench bundle: ${url.host}")
                onReady(url.toString())
            }

            MODE_MANIFEST -> {
                val manifestUrl = try {
                    requireManifestUrl(config.manifestUrl.orEmpty())
                } catch (error: Throwable) {
                    onError(error.message ?: error.javaClass.simpleName)
                    return
                }
                resolveManifest(activity, manifestUrl, config.token, onReady = { release ->
                    try {
                        if (release.miniGame != null) {
                            onError("请从 Phub 小游戏入口打开此清单")
                            return@resolveManifest
                        }
                        onReady(VerifiedAssetServer.start(release.directory) + ENTRYPOINT)
                    } catch (error: Exception) {
                        onError("无法启动资源服务：${error.message ?: error.javaClass.simpleName}")
                    }
                }, onError = { error ->
                    onError("Manifest 校验失败：${error.message ?: error.javaClass.simpleName}")
                })
            }

            else -> {
                Log.w(TAG, "unknown verifier mode=${config.mode}; using Sparkling debug source")
                val source = defaultSource(activity, defaultBundle())
                if (source == null) {
                    onError("未知的验证器配置，且 APK 未打包 main.lynx.bundle")
                } else {
                    onReady(source)
                }
            }
        }
    }

    internal fun resolveManifest(
        activity: Activity,
        manifestUrl: HttpUrl,
        token: String,
        onReady: (VerifiedRelease) -> Unit,
        onError: (Exception) -> Unit,
    ) = resolveManifest(activity, manifestUrl, token,
        HostMiniappActivity.progressReporter(activity), onReady, onError)

    // Keep the five-argument entry point for preserved host installations.
    internal fun resolveManifest(
        activity: Activity,
        manifestUrl: HttpUrl,
        token: String,
        onProgress: (LoadingProgress) -> Unit,
        onReady: (VerifiedRelease) -> Unit,
        onError: (Exception) -> Unit,
        canvasHint: String? = null,
    ) {
        Thread({
            try {
                val report: (LoadingProgress) -> Unit = { progress -> post(activity) { onProgress(progress) } }
                report(LoadingProgress("正在连接工作台…"))
                val development = isDevelopmentManifest(manifestUrl)
                val (raw, proof) = fetchManifest(manifestUrl, token, hint = canvasHint)
                val manifest = parseManifest(raw, manifestUrl, authenticated = token.isNotBlank(), canvasApproval = proof)
                val assetToken = if (reviewedUrl(manifestUrl) || canvasHint != null) "" else token
                val directory = materialize(activity.applicationContext, assetToken, raw, manifest, development, report)
                if (manifest.publicRelease && manifest.miniGame?.spec?.isNativePhaser != true) {
                    File(directory, OFFLINE_MANIFEST).writeBytes(raw)
                }
                val release = verifiedRelease(manifest, directory, development)
                Log.i(TAG, "manifest OK appId=${manifest.appId} releaseId=${manifest.releaseId} buildId=${manifest.buildId} files=${manifest.files.size}")
                post(activity) { onReady(release) }
            } catch (error: Exception) {
                Log.e(TAG, "manifest verification failed: ${error.message ?: error.javaClass.simpleName}")
                post(activity) { onError(error) }
            }
        }, "workbench-verify-fetch").apply { isDaemon = true }.start()
    }

    internal fun reviewedUrl(url: HttpUrl) = PhaserNativeGate.reviewedHost &&
        PhaserNativeGate.reviewedUrl(url, hostClientConfig.releaseOrigin)

    // Only the exact, host-pinned manifest URL may receive this session's bearer token.
    // A new login, even for the same user, cannot finish a previous login's request.
    private class ReviewedAccess(context: Context, owner: String? = null) {
        private val store = HostSessionStore(context)
        private val login = store.load()?.takeIf {
            it.accessToken.isNotBlank() && (owner == null || owner == it.userId)
        } ?: throw HostAuthMissingException()

        private fun checked(session: HostSession?) = session?.takeIf {
            it.userId == login.userId && it.loginId == login.loginId && it.accessToken.isNotBlank()
        } ?: throw HostAuthMissingException()

        fun checkCurrent() { checked(store.load()) }

        fun fetch(url: HttpUrl, hint: String? = null): ManifestResponse {
            require(reviewedUrl(url) || CanvasApproval.discovers(url, hostClientConfig.releaseOrigin, hint))
            val auth = HostAuthClient(requireNotNull(hostClientConfig.authOrigin), hostClientConfig.authKey, store)
            checked(auth.restore())
            fun request(session: HostSession): ManifestResponse {
                checkCurrent()
                return fetchManifest(url, checked(session).accessToken, hint = hint).also { checkCurrent() }
            }
            val first = checked(auth.requireSession())
            return try {
                request(first)
            } catch (error: ManifestHttpException) {
                if (error.status != 401) throw error
                checkCurrent()
                request(auth.refreshAfterUnauthorized(first.accessToken))
            }
        }
    }

    /** Only reviewed Phaser manifests require authentication for public market downloads.
     * Run on a worker and require the exact listing selected by the user. */
    internal fun downloadMarket(context: Context, listing: HostMarketApp, checkCurrent: () -> Unit): VerifiedRelease {
        val origin = requireNotNull(hostClientConfig.releaseOrigin)
        val url = requireManifestUrl(requireNotNull(listing.manifestUrl).toString())
        require(sameOrigin(origin, url) && url.pathSegments[3] == listing.id)
        checkCurrent()
        var access = if (reviewedUrl(url)) ReviewedAccess(context) else null
        checkCurrent()
        val (raw, proof) = try {
            access?.fetch(url) ?: fetchManifest(url, "")
        } catch (challenge: CanvasLogin) {
            checkCurrent()
            val login = ReviewedAccess(context)
            access = login
            login.fetch(url, challenge.hint)
        }
        val manifest = parseManifest(raw, url, authenticated = access != null, canvasApproval = proof)
        require(manifest.publicRelease && manifest.releaseId == listing.releaseId &&
            manifest.buildId == listing.buildId && manifest.kind == listing.kind)
        val directory = materialize(context, "", raw, manifest, false) { checkCurrent() }
        access?.checkCurrent()
        checkCurrent()
        if (manifest.miniGame?.spec?.isNativePhaser != true) File(directory, OFFLINE_MANIFEST).writeBytes(raw)
        return verifiedRelease(manifest, directory, false)
    }

    private fun defaultSource(activity: Activity, source: String): String? {
        if (isRemote(source)) return source
        return if (assetExists(activity, source)) source else null
    }

    private fun isRemote(source: String): Boolean {
        val value = source.trim().lowercase()
        return value.startsWith("http://") || value.startsWith("https://")
    }

    private fun assetExists(context: Context, name: String): Boolean =
        try {
            context.assets.open(name).use { true }
        } catch (_: Exception) {
            false
        }

    private fun readConfig(activity: Activity): Config {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val intent = activity.intent

        if (intent?.getBooleanExtra(EXTRA_CLEAR, false) == true) {
            prefs.edit().clear().apply()
            Log.i(TAG, "cleared persisted verifier config")
        }

        val bundleExtra = intent?.getStringExtra(EXTRA_BUNDLE_URL)?.trim().orEmpty()
        val manifestExtra = intent?.getStringExtra(EXTRA_MANIFEST_URL)?.trim().orEmpty()
        val tokenExtra = intent?.getStringExtra(EXTRA_TOKEN)?.trim().orEmpty()

        if (bundleExtra.isNotEmpty() && manifestExtra.isNotEmpty()) {
            throw VerifyException("同时传入 $EXTRA_BUNDLE_URL 与 $EXTRA_MANIFEST_URL 时无法确定加载源")
        }

        if (bundleExtra.isNotEmpty()) {
            val url = requireHttpUrl(bundleExtra, "bundle URL").toString()
            prefs.edit()
                .putString(KEY_MODE, MODE_BUNDLE)
                .putString(KEY_BUNDLE_URL, url)
                .remove(KEY_MANIFEST_URL)
                .remove(KEY_TOKEN)
                .apply()
            return Config(MODE_BUNDLE, url, null, "")
        }

        if (manifestExtra.isNotEmpty()) {
            val url = requireManifestUrl(manifestExtra).toString()
            val previousManifest = prefs.getString(KEY_MANIFEST_URL, null)
            val token = if (intent?.hasExtra(EXTRA_TOKEN) == true) {
                tokenExtra
            } else {
                val previous = prefs.getString(KEY_TOKEN, "").orEmpty()
                if (previous.isNotEmpty() && sameOriginString(previousManifest, url)) previous else ""
            }
            prefs.edit()
                .putString(KEY_MODE, MODE_MANIFEST)
                .putString(KEY_MANIFEST_URL, url)
                .putString(KEY_TOKEN, token)
                .remove(KEY_BUNDLE_URL)
                .apply()
            return Config(MODE_MANIFEST, null, url, token)
        }

        return when (val mode = prefs.getString(KEY_MODE, null)) {
            MODE_BUNDLE -> {
                val url = prefs.getString(KEY_BUNDLE_URL, null)
                if (url.isNullOrBlank()) Config(null, null, null, "") else Config(mode, url, null, "")
            }

            MODE_MANIFEST -> {
                val url = prefs.getString(KEY_MANIFEST_URL, null)
                if (url.isNullOrBlank()) {
                    Config(null, null, null, "")
                } else {
                    Config(mode, null, url, prefs.getString(KEY_TOKEN, "").orEmpty())
                }
            }

            else -> Config(null, null, null, "")
        }
    }

    private fun requireHttpUrl(value: String, label: String): HttpUrl {
        val url = value.toHttpUrlOrNull()
            ?: throw VerifyException("$label 必须是绝对 HTTP(S) URL")
        if (url.scheme != "http" && url.scheme != "https") {
            throw VerifyException("$label 只支持 http/https")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw VerifyException("$label 不能包含用户信息")
        }
        if (url.fragment != null) {
            throw VerifyException("$label 不能包含 fragment")
        }
        return url
    }

    fun requireManifestUrl(value: String): HttpUrl {
        val url = requireHttpUrl(value, "manifest URL")
        if (url.query != null) throw VerifyException("manifest URL 不能包含查询参数")
        val segments = url.pathSegments
        if (segments.size != 5 ||
            segments[0] != "distribution" ||
            (segments[1] != "v1" && segments[1] != "v2") ||
            segments[2] != "apps" ||
            !UUID_PATTERN.matches(segments[3]) ||
            segments[4] != "manifest"
        ) {
            throw VerifyException("manifest URL 必须匹配 /distribution/v1|v2/apps/{uuid}/manifest")
        }
        return url
    }

    internal fun requireScanManifestUrl(value: String): HttpUrl {
        val url = requireHttpUrl(value, "二维码地址")
        if (isDevelopmentManifest(url)) return url
        return requireManifestUrl(value)
    }

    internal fun isDevelopmentManifest(url: HttpUrl): Boolean {
        val parts = url.pathSegments
        return url.query == null && parts.size == 7 &&
            parts[0] == "development" && (parts[1] == "v1" || parts[1] == "v2") &&
            parts[2] == "apps" &&
            UUID_PATTERN.matches(parts[3]) && UUID_PATTERN.matches(parts[4]) &&
            UUID_PATTERN.matches(parts[5].substringBefore('.')) &&
            PREVIEW_PROOF.matches(parts[5].substringAfter('.', "")) && parts[6] == "manifest"
    }

    internal const val OFFLINE_MANIFEST = ".phub-public-manifest"

    // Only account-indexed public releases can be launched without the workbench.
    internal fun cachedPublicRelease(context: Context, url: HttpUrl, owner: String): VerifiedRelease? {
        if (isDevelopmentManifest(url)) return null
        val store = HostDownloadStore(context)
        val record = store.load(owner).firstOrNull { it.appId == url.pathSegments[3] } ?: return null
        if (!store.isPresent(record)) return null
        val directory = File(File(context.cacheDir, cacheDirectory(false)), record.directory)
        if (reviewedUrl(url) || record.nativeCanvas) {
            // Never trust an offline snapshot as evidence of authorization for native code.
            return runCatching {
                val access = ReviewedAccess(context, owner)
                // A local label cannot authorize a bearer request. Rediscover new IDs anonymously.
                val hint = if (reviewedUrl(url)) null else {
                    if (!canvasNegotiation(url)) return null
                    try {
                        fetchManifest(url, "")
                        return null
                    } catch (challenge: CanvasLogin) { challenge.hint }
                }
                val (raw, proof) = access.fetch(url, hint)
                verifyPublicCache(directory, url, record, raw, authenticated = true, canvasApproval = proof)
                    ?.also { access.checkCurrent() }
            }.getOrNull()
        }
        return verifyOfflineSnapshot(directory, url, record)
    }

    internal fun verifyOfflineSnapshot(directory: File, url: HttpUrl, record: HostDownloadRecord): VerifiedRelease? {
        if (record.nativeCanvas || isDevelopmentManifest(url) || url.pathSegments.getOrNull(3) != record.appId) return null
        val snapshot = File(directory, OFFLINE_MANIFEST)
        if (!snapshot.isFile || snapshot.length() !in 1L..MAX_MANIFEST_BYTES.toLong()) return null
        return verifyPublicCache(directory, url, record, snapshot.readBytes(), authenticated = false)
    }

    private fun verifyPublicCache(
        directory: File, url: HttpUrl, record: HostDownloadRecord, raw: ByteArray, authenticated: Boolean,
        canvasApproval: String? = null,
    ): VerifiedRelease? {
        if (sha256(raw) != record.manifestSha256) return null
        val manifest = runCatching { parseManifest(raw, url, authenticated, canvasApproval = canvasApproval) }.getOrNull() ?: return null
        if (!manifest.publicRelease || manifest.appId != record.appId || manifest.releaseId != record.releaseId ||
            manifest.buildId != record.buildId || manifest.entrypoint != record.entrypoint ||
            record.directory != "${manifest.appId}/${manifest.releaseId}/${manifest.buildId}" ||
            !validFiles(directory, manifest)) return null
        return verifiedRelease(manifest, directory, false)
    }

    private fun validFiles(directory: File, manifest: Manifest) = manifest.files.all { file ->
        val cached = File(directory, file.path)
        if (cached.canonicalFile != File(directory.canonicalFile, file.path)) return@all false
        cached.isFile && cached.length() == file.bytes && cached.inputStream().use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            digest.digest().hex() == file.sha256
        }
    } && manifest.miniGame?.matchesMetadata(directory) != false

    private fun verifiedRelease(manifest: Manifest, directory: File, development: Boolean) =
        VerifiedRelease(manifest.appId, manifest.releaseId, manifest.buildId, manifest.name,
            manifest.kind, directory, manifest.files.map(ManifestFile::path), manifest.hosts,
            manifest.storage, manifest.bluetooth, development, manifest.serviceDependencies,
            manifest.serviceDependenciesDigest, manifest.manifestVersion,
            manifest.minHostServiceProtocol, manifest.miniGame).apply {
                if (miniGame == null && "app.json" in paths) navigation = Navigation.read(File(directory, "app.json"))
                playerDigest = manifest.playerDigest
                mediaSession = manifest.mediaSession
                builtAt = manifest.builtAt
                versionName = manifest.versionName
                publishedAt = manifest.publishedAt
                unrestrictedNetwork = manifest.unrestrictedNetwork
            }

    internal class CanvasLogin(val hint: String) : Exception("原生小游戏需要登录")
    private data class ManifestResponse(val bytes: ByteArray, val approval: String?)
    private fun canvasNegotiation(url: HttpUrl) = PhaserNativeGate.reviewedHost &&
        CanvasApproval.key.isNotEmpty() && CanvasApproval.canonical(url, hostClientConfig.releaseOrigin) &&
        PhaserNativeGate.host().available

    private fun fetchManifest(url: HttpUrl, token: String, hint: String? = null): ManifestResponse {
        val negotiate = canvasNegotiation(url)
        require(hint == null || (negotiate && token.isNotBlank() &&
            CanvasApproval.discovers(url, hostClientConfig.releaseOrigin, hint)))
        val builder = Request.Builder()
            .header(MINI_GAME_HEADER, "1")
            .header("X-Phub-Godot", GODOT_VERSION)
            .apply { MediaSessionWire.negotiate(this) }
            .url(url)
            .get()
            .header("Accept", "application/json")
        if (negotiate) builder.header(CanvasApproval.HEADER, "1")
        val requestNative = if (PhaserNativeGate.reviewedHost) {
            token.isNotBlank() && (hint != null || reviewedUrl(url))
        } else isDevelopmentManifest(url) || token.isNotBlank()
        if (requestNative && PhaserNativeGate.host().available) {
            builder.header("X-Phub-Phaser-Native", "1")
            if (BuildConfig.DEBUG && BuildConfig.PHASER_WEBGL_DIGEST.isNotEmpty()) builder.header("X-Phub-Phaser-WebGL", "1")
        }
        if (token.isNotEmpty()) {
            builder.header("Authorization", "Bearer $token")
        }
        http.hostCall(builder.build()).execute().use { response ->
            val proof = if (negotiate) response.headers.values(CanvasApproval.HEADER).singleOrNull() else null
            if (response.code == 426 && !requestNative && proof != null &&
                CanvasApproval.discovers(url, hostClientConfig.releaseOrigin, proof)) throw CanvasLogin(proof)
            if (response.code != 200) {
                throw ManifestHttpException(response.code)
            }
            val body = response.body ?: throw VerifyException("manifest 响应为空")
            if (body.contentLength() > MAX_MANIFEST_BYTES) {
                throw VerifyException("manifest 超过 $MAX_MANIFEST_BYTES 字节")
            }
            val bytes = body.byteStream().use { readLimited(it, MAX_MANIFEST_BYTES) }
            if (bytes.isEmpty()) throw VerifyException("manifest 响应为空")
            // Never substitute a discovery receipt for the authenticated server response.
            if (hint != null) require(proof != null && CanvasApproval.discovers(url, hostClientConfig.releaseOrigin, proof) &&
                CanvasApproval.sameRelease(hint, proof))
            return ManifestResponse(bytes, proof?.takeIf { requestNative && it.length in 1..512 })
        }
    }

    internal fun parseManifest(bytes: ByteArray, manifestUrl: HttpUrl, authenticated: Boolean = false,
                               platform: HttpUrl? = hostClientConfig.releaseOrigin, canvasApproval: String? = null): Manifest {
        val json = try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (error: Throwable) {
            throw VerifyException("manifest 不是有效 JSON：${error.message ?: error.javaClass.simpleName}")
        }

        val schemaVersion = json.optInt("schemaVersion", -1)
        val dependencyInfo = parseServiceDependencies(json, schemaVersion)

        val appId = requiredString(json, "appId")
        val releaseId = requiredString(json, "releaseId")
        val buildId = requiredString(json, "buildId")
        val development = isDevelopmentManifest(manifestUrl)
        if (appId != manifestUrl.pathSegments[3]) throw VerifyException("Manifest 的小程序 ID 与请求不符")
        if (development && (buildId != manifestUrl.pathSegments[4] || releaseId != buildId)) {
            throw VerifyException("开发预览构建 ID 与请求不符")
        }
        val spec = parseMiniGame(json)
        if (PhaserNativeGate.reviewedHost && (spec?.isNativePhaser == true || reviewedUrl(manifestUrl) || canvasApproval != null)) {
            require(!development && spec?.isNativePhaser == true && PhaserNativeGate.reviewedManifest(
                manifestUrl, hostClientConfig.releaseOrigin, json, authenticated, canvasApproval
            )) { "原生 Phaser 仅允许已登录用户运行审核通过的公开版本" }
        } else if (spec?.isNativePhaser == true && !development) {
            val expected = hostClientConfig.releaseOrigin?.newBuilder()
                ?.addPathSegments("distribution/v1/apps/$appId/manifest")?.build()
            require(authenticated && manifestUrl == expected && json.opt("phaserPrivate") == true &&
                json.opt("public") != true) { "原生 Phaser 仅支持开发预览或已授权的私有版本" }
        }
        val capability = json.optJSONObject("capabilities")
        val networkHosts = capability?.optJSONArray("networkHosts")
        val hosts = if (networkHosts == null) emptyList() else {
            if (networkHosts.length() > 16) throw VerifyException("manifest 声明的联网域名过多")
            List(networkHosts.length()) { index ->
                networkHosts.getString(index).also {
                    if (it.length > 253) throw VerifyException("manifest 域名无效")
                }
            }
        }
        val name = json.optString("name", "小程序").take(80)
        // Older manifests have no kind; the server contract treats that as a plain app.
        val kind = hostAppKind(json.optString("kind"))
        val entrypoint = requiredString(json, "entrypoint")
        if (spec != null) {
            require(json.opt("schemaVersion") == schemaVersion && listOf(appId, releaseId, buildId).all(UUID_PATTERN::matches))
            require(capability != null && capability.opt("storage") is Boolean && capability.opt("bluetooth") == false &&
                networkHosts?.length() == 0 && !capability.optBoolean("networkUnrestricted") &&
                !unrestrictedNetworkAllowed(json, development)) { "小游戏权限声明无效" }
        }

        val array = json.optJSONArray("files")
            ?: throw VerifyException("manifest 缺少 files 数组")
        if (array.length() == 0 || array.length() > MAX_FILES) {
            throw VerifyException("manifest files 数量必须在 1..$MAX_FILES 之间")
        }

        val files = ArrayList<ManifestFile>(array.length())
        val paths = HashSet<String>()
        val urls = HashSet<String>()
        var total = 0L

        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index)
                ?: throw VerifyException("files[$index] 不是对象")
            val path = requireSafePath(item.optString("path", ""))
            if (path.substringBefore('/') in setOf(OFFLINE_MANIFEST, ".complete")) throw VerifyException("保留资源路径")
            val url = requireHttpUrl(item.optString("url", ""), "files[$index].url")
            if (!sameOrigin(manifestUrl, url)) {
                throw VerifyException("files[$index].url 必须与 manifest 同源")
            }
            val sha256 = requireSha256(item.optString("sha256", ""), index)
            val size = item.optLong("bytes", -1L)
            if (spec != null || json.has("mediaSession")) {
                val length = item.opt("bytes")
                require((length is Int || length is Long) && item.opt("path") is String && item.opt("sha256") is String)
                // Workbench uses the v1 asset route for both manifest schemas.
                val route = if (development) {
                    "/development/v1/apps/$appId/$buildId/${manifestUrl.pathSegments[5]}/assets/"
                } else "/distribution/v1/apps/$appId/assets/$releaseId/"
                require(url.query == null && url.encodedPath == route + path &&
                    item.opt("url") == url.toString()) { "小游戏资源地址与清单不符" }
            }
            if (size < 0 || size > MAX_FILE_BYTES) {
                throw VerifyException("files[$index].bytes 必须在 0..$MAX_FILE_BYTES 之间")
            }
            if (!paths.add(path)) throw VerifyException("manifest 包含重复路径：$path")
            if (!urls.add(url.toString())) throw VerifyException("manifest 包含重复 URL：$path")

            total += size
            if (total > MAX_TOTAL_BYTES) throw VerifyException("manifest 文件总字节数超过 $MAX_TOTAL_BYTES")
            files.add(ManifestFile(path, url, sha256, size))
        }

        val entry = files.firstOrNull { it.path == entrypoint }
            ?: throw VerifyException("manifest files 缺少 entrypoint：$entrypoint")
        if (entry.bytes <= 0) throw VerifyException("entrypoint 字节数必须大于 0")

        if (spec == null && "phub-game.json" in paths) throw VerifyException("旧版入口不可混用小游戏构建配置")
        val game = spec?.let {
            MiniGamePackage(appId, releaseId, buildId, it, files.map { file ->
                MiniGameFile(file.path, file.bytes, file.sha256)
            }, canvasApproval)
        }
        if (game?.spec?.isNativePhaser == true && !development) {
            PhaserNativeGate.host().requireTrusted(game, privateRelease = !PhaserNativeGate.reviewedHost,
                reviewedRelease = PhaserNativeGate.reviewedHost)
        }
        return Manifest(appId, releaseId, buildId, entrypoint, name, kind, hosts,
            capability?.optBoolean("storage") == true, capability?.optBoolean("bluetooth") == true,
            files, game, !development && json.opt("public") == true).apply {
                require(!json.has("vfProtocol")) { "Unsupported legacy player protocol" }
                if (json.has("mediaSession")) {
                    require(manifestUrl.isHttps && platform != null && sameOrigin(manifestUrl,platform))
                    require(game == null && files.size == 1 && entrypoint == "main.lynx.bundle")
                }
                if (json.has("mediaSession")) {
                    val binding = json.getJSONObject("mediaSession")
                    require(binding.length() == 2 && binding.opt("protocol") == 1 &&
                        binding.opt("playerSha256") == entry.sha256 && kind == HostAppKind.GAME &&
                        listOf(appId, releaseId, buildId).all(UUID_PATTERN::matches) &&
                        dependencyInfo.dependencies.isEmpty() && !json.has("servicePreviews") &&
                        capability != null && capability.opt("storage") == false && capability.opt("bluetooth") == false &&
                        networkHosts?.length() == 0 && !capability.optBoolean("networkUnrestricted"))
                    playerDigest = entry.sha256
                    mediaSession = true
                }
                unrestrictedNetwork = unrestrictedNetworkAllowed(json, isDevelopmentManifest(manifestUrl))
                builtAt = json.optString("builtAt").takeIf { it.length in 1..80 }
                versionName = json.optString("versionName").takeIf { it.length in 1..80 }
                publishedAt = json.optString("publishedAt").takeIf { it.length in 1..80 }
                this.manifestVersion = dependencyInfo.schemaVersion
                this.serviceDependencies = dependencyInfo.dependencies
                this.serviceDependenciesDigest = dependencyInfo.dependenciesDigest
                this.minHostServiceProtocol = dependencyInfo.minHostServiceProtocol
            }
    }

    /**
     * Delegates schema/dependency rules to the pure `HostAppManifestSchema` parser so the
     * same rules are JVM-tested. v1 keeps its dependency-free behaviour; v2 binds the build
     * list and digest; unknown versions fail closed with a stable `schema_unsupported` code.
     */
    private fun parseServiceDependencies(
        json: JSONObject,
        schemaVersion: Int,
    ): AppManifestDependencies {
        val array = if (!json.has("serviceDependencies") || json.isNull("serviceDependencies")) {
            null
        } else {
            json.optJSONArray("serviceDependencies")
                ?: throw VerifyException("invalid_params：serviceDependencies 必须为数组")
        }
        val declaredDigest = when {
            json.has("serviceDependenciesDigest") && !json.isNull("serviceDependenciesDigest") ->
                json.optString("serviceDependenciesDigest")

            json.has("dependenciesDigest") && !json.isNull("dependenciesDigest") ->
                json.optString("dependenciesDigest")

            else -> null
        }
        val minProtocol = if (json.has("minHostServiceProtocol") && !json.isNull("minHostServiceProtocol")) {
            json.optInt("minHostServiceProtocol", -1)
        } else {
            null
        }
        return try {
            HostAppManifestSchema.parse(
                schemaVersion = schemaVersion,
                dependencies = array,
                dependenciesDigest = declaredDigest,
                minHostServiceProtocol = minProtocol,
            )
        } catch (error: HostServiceException) {
            throw VerifyException("${error.code}：${error.message ?: error.code}")
        }
    }

    private fun materialize(
        context: Context,
        token: String,
        rawManifest: ByteArray,
        manifest: Manifest,
        development: Boolean,
        onProgress: (LoadingProgress) -> Unit,
    ): File {
        onProgress(LoadingProgress("正在检查本机缓存…"))
        val stamp = sha256(rawManifest)
        val root = File(context.cacheDir, cacheDirectory(development))
        val target = File(root, "${cacheSegment(manifest.appId)}/${cacheSegment(manifest.releaseId)}/${cacheSegment(manifest.buildId)}")
        val entry = File(target, manifest.entrypoint)
        val marker = File(target, ".complete")

        val cacheComplete = entry.isFile &&
            marker.isFile &&
            marker.readText(Charsets.UTF_8).trim() == stamp &&
            validFiles(target, manifest)
        if (cacheComplete) {
            onProgress(LoadingProgress("已复用本机资源，准备启动…"))
            Log.i(TAG, "reusing verified cache ${target.absolutePath}")
            return target
        }

        if (!root.isDirectory && !root.mkdirs()) throw VerifyException("无法创建缓存目录")
        val tmp = File(root, ".tmp-${System.nanoTime()}")
        if (!tmp.mkdirs()) throw VerifyException("无法创建临时缓存目录")

        try {
            var total = 0L
            val expected = manifest.files.sumOf { it.bytes }
            var reportedAt = 0L
            for (file in manifest.files) {
                onProgress(LoadingProgress("正在下载小程序资源…", total, expected))
                val destination = File(tmp, file.path)
                val parent = destination.parentFile
                    ?: throw VerifyException("无效资源路径：${file.path}")
                if (!parent.isDirectory && !parent.mkdirs()) {
                    throw VerifyException("无法创建资源目录：${file.path}")
                }
                download(file, destination, token) { bytes ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - reportedAt >= 200L || bytes == file.bytes) {
                        reportedAt = now
                        onProgress(LoadingProgress("正在下载小程序资源…", total + bytes, expected))
                    }
                }
                total += file.bytes
            }

            onProgress(LoadingProgress("正在校验并保存资源…", total, expected))

            val downloadedEntry = File(tmp, manifest.entrypoint)
            if (!downloadedEntry.isFile || downloadedEntry.length() <= 0) {
                throw VerifyException("entrypoint 未正确落盘")
            }
            if (manifest.miniGame?.matchesMetadata(tmp) == false) {
                throw VerifyException("小游戏构建配置与清单不符")
            }
            File(tmp, ".complete").writeText(stamp, Charsets.UTF_8)

            val parent = target.parentFile ?: throw VerifyException("无效缓存路径")
            if (!parent.isDirectory && !parent.mkdirs()) throw VerifyException("无法创建缓存父目录")
            // Swap only after the new build is complete. A failed rename still leaves the
            // previous verified build in place instead of destroying a working download.
            val backup = if (target.exists()) File(root, ".old-${System.nanoTime()}") else null
            if (backup != null && !target.renameTo(backup)) {
                throw VerifyException("无法暂存旧缓存")
            }
            try {
                if (!tmp.renameTo(target)) {
                    if (target.exists()) target.deleteRecursively()
                    tmp.copyRecursively(target, overwrite = true)
                    tmp.deleteRecursively()
                }
            } catch (error: Throwable) {
                target.deleteRecursively()
                backup?.let { if (it.exists()) it.renameTo(target) }
                throw error
            }
            backup?.deleteRecursively()

            Log.i(TAG, "verified ${manifest.files.size} files ($total bytes) -> ${target.absolutePath}")
            return target
        } catch (error: Throwable) {
            tmp.deleteRecursively()
            throw error
        }
    }

    private fun download(file: ManifestFile, destination: File, token: String, onProgress: (Long) -> Unit) {
        val builder = Request.Builder().url(file.url).get().header(HostDirectStorage.HEADER, "migrate")
        MediaSessionWire.negotiate(builder)
        if (token.isNotEmpty()) {
            builder.header("Authorization", "Bearer $token")
        }
        http.hostCall(builder.build()).execute().use { response ->
            if (response.code != 200) {
                throw VerifyException("下载 ${file.path} 失败：HTTP ${response.code}")
            }
            val body = response.body ?: throw VerifyException("下载 ${file.path} 失败：响应为空")
            if (response.header(HostDirectStorage.HEADER) == null && body.contentLength() > file.bytes) {
                throw VerifyException("下载 ${file.path} 失败：响应长度超过 manifest")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            destination.outputStream().buffered().use { output ->
                HostDirectStorage.body(response, file.bytes.toLong()).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > file.bytes || total > MAX_FILE_BYTES) {
                            destination.delete()
                            throw VerifyException("下载 ${file.path} 失败：实际字节数超过 manifest")
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        onProgress(total)
                    }
                }
            }

            if (total != file.bytes) {
                destination.delete()
                throw VerifyException("下载 ${file.path} 失败：期望 ${file.bytes} 字节，实际 $total")
            }
            val actual = digest.digest().hex()
            if (actual != file.sha256) {
                destination.delete()
                throw VerifyException("下载 ${file.path} 失败：SHA-256 不匹配")
            }
        }
    }

    internal data class LoadingProgress(val message: String, val loaded: Long = 0L, val total: Long = 0L)

    private fun readLimited(input: InputStream, limit: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) throw VerifyException("响应超过 $limit 字节")
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun requiredString(json: JSONObject, name: String): String {
        if (!json.has(name)) throw VerifyException("manifest 缺少 $name")
        val value = json.optString(name, "")
        if (value.isBlank()) throw VerifyException("manifest $name 不能为空")
        if (value.length > 256) throw VerifyException("manifest $name 过长")
        return value
    }

    private fun cacheSegment(value: String): String {
        if (value.isEmpty() || value.length > 256) throw VerifyException("manifest id 长度非法")
        return if (value.matches(SAFE_ID_PATTERN) && value != "." && value != "..") {
            value
        } else {
            "h-" + sha256(value.toByteArray(Charsets.UTF_8)).take(32)
        }
    }

    private fun requireSafePath(raw: String): String {
        if (raw.isEmpty() ||
            raw.length > 512 ||
            raw != raw.trim() ||
            raw.startsWith("/") ||
            raw.endsWith("/") ||
            raw.contains('\\') ||
            raw.contains('?') ||
            raw.contains('#') ||
            raw.contains('\u0000') ||
            raw.any { it.toInt() < 0x20 }
        ) {
            throw VerifyException("manifest 资源路径非法：$raw")
        }
        val parts = raw.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            throw VerifyException("manifest 资源路径非法：$raw")
        }
        return raw
    }

    private fun requireSha256(value: String, index: Int): String {
        if (!value.matches(SHA256_PATTERN)) {
            throw VerifyException("files[$index].sha256 必须是 64 位十六进制")
        }
        return value.lowercase()
    }

    private fun sameOrigin(left: HttpUrl, right: HttpUrl): Boolean =
        left.scheme == right.scheme && left.host == right.host && left.port == right.port

    private fun sameOriginString(left: String?, right: String): Boolean {
        val parsedLeft = left?.toHttpUrlOrNull() ?: return false
        val parsedRight = right.toHttpUrlOrNull() ?: return false
        return sameOrigin(parsedLeft, parsedRight)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).hex()

    private fun ByteArray.hex(): String {
        val digits = "0123456789abcdef"
        val output = StringBuilder(size * 2)
        for (byte in this) {
            val value = byte.toInt() and 0xFF
            output.append(digits[value ushr 4]).append(digits[value and 0x0F])
        }
        return output.toString()
    }

    private fun post(activity: Activity, block: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) block()
        }
    }

    private fun toast(activity: Activity, message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        Toast.makeText(activity.applicationContext, message, Toast.LENGTH_LONG).show()
    }

    private data class Config(
        val mode: String?,
        val bundleUrl: String?,
        val manifestUrl: String?,
        val token: String,
    )

    internal data class ManifestFile(
        val path: String,
        val url: HttpUrl,
        val sha256: String,
        val bytes: Long,
    )

    internal data class Manifest(
        val appId: String,
        val releaseId: String,
        val buildId: String,
        val entrypoint: String,
        val name: String,
        val kind: HostAppKind,
        val hosts: List<String>,
        val storage: Boolean,
        val bluetooth: Boolean,
        val files: List<ManifestFile>,
        val miniGame: MiniGamePackage?,
        val publicRelease: Boolean,
    ) {
        var playerDigest: String? = null
        var mediaSession = false
        var builtAt: String? = null
        var versionName: String? = null
        var publishedAt: String? = null
        var unrestrictedNetwork: Boolean = false
        var manifestVersion: Int = 1
        var serviceDependencies: List<ServiceDependency> = emptyList()
        var serviceDependenciesDigest: String = HostServiceDependencies.EMPTY_DIGEST
        var minHostServiceProtocol: Int = HostServiceManifestPolicy.HOST_SERVICE_PROTOCOL
    }

    // A preview must use its signed grant. Release policy is read only from capabilities.
    internal fun unrestrictedNetworkAllowed(json: JSONObject, development: Boolean): Boolean =
        if (development) json.optJSONObject("development")?.opt("skipDomainCheck") == true
        else json.optJSONObject("capabilities")?.opt("networkUnrestricted") == true

    internal data class Navigation(
        val custom: Boolean = false,
        val title: String? = null,
        val showMenu: Boolean = true,
        val immersiveGame: Boolean = false,
        val background: String? = null,
        val textStyle: String? = null,
    ) {
        companion object {
            fun read(file: File): Navigation {
                if (file.length() !in 1L..16384L) return Navigation()
                return runCatching {
                    val config = JSONObject(file.readText()).getJSONObject("window")
                    Navigation(
                        config.opt("navigationStyle") == "custom",
                        (config.opt("navigationBarTitleText") as? String)?.takeIf { it.length <= 64 },
                        config.opt("showMenuButton") != false,
                        config.opt("immersiveGame") == true && config.opt("navigationStyle") == "custom",
                        config.optString("navigationBarBackgroundColor").takeIf { it.matches(Regex("#[0-9a-fA-F]{6}")) },
                        config.optString("navigationBarTextStyle").takeIf { it=="black" || it=="white" },
                    )
                }.getOrDefault(Navigation())
            }
        }
    }

    internal data class VerifiedRelease(
        val appId: String,
        val releaseId: String,
        val buildId: String,
        val name: String,
        val kind: HostAppKind,
        val directory: File,
        val paths: List<String>,
        val networkHosts: List<String>,
        val storage: Boolean,
        val bluetooth: Boolean,
        val development: Boolean,
        /** Immutable list from a v2 manifest; always empty for v1. Never from app JS. */
        val serviceDependencies: List<ServiceDependency> = emptyList(),
        val serviceDependenciesDigest: String = HostServiceDependencies.EMPTY_DIGEST,
        val manifestVersion: Int = 1,
        val minHostServiceProtocol: Int = HostServiceManifestPolicy.HOST_SERVICE_PROTOCOL,
        val miniGame: MiniGamePackage? = null,
    ) {
        var playerDigest: String? = null
        var mediaSession = false
        var builtAt: String? = null
        var versionName: String? = null
        var publishedAt: String? = null
        var unrestrictedNetwork: Boolean = false
        var navigation = Navigation()
        val agentConfig = AgentConfig.read(directory, paths)

        val serviceDependenciesJson: String get() = HostServiceDependenciesJson.encode(serviceDependencies)
    }

    internal fun cacheDirectory(development: Boolean): String =
        if (development) "workbench-development" else "workbench-verifier"

    class ManifestHttpException(val status: Int) : Exception("manifest 请求失败：HTTP $status")

    private class VerifyException(message: String) : Exception(message)
}
