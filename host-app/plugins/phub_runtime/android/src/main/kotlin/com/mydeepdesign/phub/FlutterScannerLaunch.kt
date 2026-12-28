package com.mydeepdesign.phub

import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import java.io.IOException
import java.util.UUID

/** A QR code is a locator, never an authorization or a verified app. */
internal fun scanManifest(raw: String, origin: HttpUrl): HttpUrl {
    val url = try {
        DebugBundleVerifier.requireScanManifestUrl(raw.trim())
    } catch (_: Exception) {
        throw BusinessFailure("invalid_qr")
    }
    if (url.scheme != origin.scheme || url.host != origin.host || url.port != origin.port) {
        throw BusinessFailure("wrong_origin")
    }
    return url
}

internal class FlutterScannerLaunch(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val auth: HostAuthClient?,
    private val current: () -> Boolean,
) {
    private val store = HostSessionStore(activity)
    private var active = false

    private fun ensureOwner() {
        if (!current() || activity.isDestroyed || activity.isFinishing ||
            owner != HostOwner.read(activity)) throw BusinessFailure("account_changed")
    }

    /** Keep the existing isolated launch ticket, loading progress, retry and slot dispatch. */
    suspend fun open(url: HttpUrl, listing: HostMarketApp? = null): Boolean {
        ensureOwner()
        if (active) throw BusinessFailure("busy")
        scanManifest(url.toString(), hostClientConfig.releaseOrigin ?: throw BusinessFailure("unavailable"))
        val development = DebugBundleVerifier.isDevelopmentManifest(url)
        if (listing != null) {
            require(!development && listing.ownerOnly && listing.manifestUrl == url && owner.signedIn != null)
        }
        if ((development || DebugBundleVerifier.reviewedUrl(url)) && owner.signedIn == null) return true
        val title = tr(if (development) R.string.host_developer_preview else R.string.host_mini_app)
        val done = CompletableDeferred<Boolean>()
        val launcher = activity.activityResultRegistry.register("scan-open-" + UUID.randomUUID(),
            ActivityResultContracts.StartActivityForResult()) {
            done.complete(it.resultCode == HostMiniappActivity.RESULT_SIGN_IN)
        }
        active = true
        try {
            launcher.launch(HostMiniappActivity.launchIntent(activity, listing?.name ?: title, listing?.kind ?: HostAppKind.APP) { reply ->
                activity.lifecycleScope.launch {
                    if (!done.isActive) return@launch
                    val result = try {
                        verify(url, development, listing)
                    } catch (e: Exception) {
                        failure(e, development)
                    }
                    if (done.isActive) reply(result)
                }
            })
            return done.await()
        } finally {
            active = false
            done.cancel()
            launcher.unregister()
        }
    }

    private suspend fun fetch(url: HttpUrl, token: String, hint: String? = null): DebugBundleVerifier.VerifiedRelease {
        ensureOwner()
        val result = CompletableDeferred<DebugBundleVerifier.VerifiedRelease>()
        DebugBundleVerifier.resolveManifest(activity, url, token, HostMiniappActivity.progressReporter(activity),
            canvasHint = hint, onReady = { result.complete(it) }, onError = { result.completeExceptionally(it) })
        return result.await()
    }

    private suspend fun authenticated(url: HttpUrl, hint: String? = null): DebugBundleVerifier.VerifiedRelease {
        val reviewed = hint != null || DebugBundleVerifier.reviewedUrl(url)
        val login = if (reviewed) store.load() ?: throw HostAuthMissingException() else null
        val client = if (reviewed) {
            HostAuthClient(requireNotNull(hostClientConfig.authOrigin), hostClientConfig.authKey, store).also {
                if (it.restore()?.loginId != login?.loginId) throw HostAuthMissingException()
            }
        } else auth ?: throw HostAuthMissingException()
        suspend fun session(rejected: String?): HostSession = withContext(Dispatchers.IO) {
            ensureOwner()
            val session = if (rejected == null) client.requireSession() else client.refreshAfterUnauthorized(rejected)
            if (session.userId != owner.signedIn || (login != null && session.loginId != login.loginId))
                throw BusinessFailure("account_changed")
            session
        }
        val token = session(null).accessToken
        val result = try {
            fetch(url, token, hint)
        } catch (error: DebugBundleVerifier.ManifestHttpException) {
            if (error.status != 401) throw error
            fetch(url, session(token).accessToken, hint)
        }
        if (login != null && store.load()?.loginId != login.loginId) throw BusinessFailure("account_changed")
        return result
    }

    private suspend fun verify(url: HttpUrl, development: Boolean, listing: HostMarketApp?): HostMiniappActivity.LaunchResult.Ready {
        ensureOwner()
        val cached = if (development || listing != null) null else withContext(Dispatchers.IO) {
            runCatching { DebugBundleVerifier.cachedPublicRelease(activity, url, owner.local) }.getOrNull()
        }
        val release = cached ?: if (development || listing != null || DebugBundleVerifier.reviewedUrl(url)) authenticated(url) else try {
            // Public releases must work for guests and never receive an unsolicited bearer token.
            fetch(url, "")
        } catch (challenge: DebugBundleVerifier.CanvasLogin) {
            ensureOwner()
            if (owner.signedIn == null) throw HostAuthMissingException()
            authenticated(url, challenge.hint)
        } catch (error: DebugBundleVerifier.ManifestHttpException) {
            if (error.status !in listOf(401, 403, 404) || owner.signedIn == null) throw error
            authenticated(url)
        }
        ensureOwner()
        check(release.appId == url.pathSegments[3] && release.development == development)
        // Private listings always resolve online. Do not reuse or populate the public download index.
        if (listing != null) {
            check(release.appId == listing.id && release.releaseId == listing.releaseId &&
                release.buildId == listing.buildId && release.kind == listing.kind)
        } else if (!development && cached == null) record(release)
        val session = store.load()
        ensureOwner()
        if (session?.userId != owner.signedIn) throw BusinessFailure("account_changed")
        return HostMiniappActivity.LaunchResult.Ready(release, owner.local, session?.accessToken.orEmpty())
    }

    private suspend fun record(release: DebugBundleVerifier.VerifiedRelease) {
        val unlock = HostRuntimeRegistry.shared.beginDownloadChange(owner.local, owner.signedIn, release.appId)
            ?: return
        try {
            withContext(Dispatchers.IO) {
                ensureOwner()
                val downloads = HostDownloadStore(activity.applicationContext)
                // An indexing failure must not invalidate a successfully verified launch.
                runCatching {
                    val outcome = downloads.recordSuccess(owner.local, release, null) ?: return@runCatching
                    downloads.purgeSuperseded(owner.local, outcome.previous, outcome.record.directory)
                }
            }
        } finally {
            unlock()
        }
    }

    private fun failure(error: Exception, development: Boolean): HostMiniappActivity.LaunchResult.Failed {
        fun failed(message: Int, retry: Boolean = true, login: Boolean = false) =
            HostMiniappActivity.LaunchResult.Failed(tr(message), retry, login)
        val code = (error as? DebugBundleVerifier.ManifestHttpException)?.status
        return when {
            error is BusinessFailure || !current() -> failed(R.string.host_account_changed_close_and_reopen, false)
            error is HostAuthMissingException || error is HostAuthHttpException ||
                (code == 401 && owner.signedIn != null) -> failed(R.string.host_session_expired_sign_in_again, false, true)
            code == 426 -> failed(R.string.host_update_phub_and_try_again, false)
            development && code in listOf(403, 404, 410) ->
                failed(R.string.host_check_that_both_accounts_match_and_generate, false)
            code in listOf(401, 403, 404) -> failed(R.string.host_release_unavailable_check_permissions)
            error is HostNetworkException -> failed(R.string.host_cannot_verify_session_check_your_network)
            error is IOException -> failed(R.string.host_cannot_reach_workbench_check_your_network)
            development -> failed(R.string.host_preview_download_or_verification_failed_try_again)
            else -> failed(R.string.host_release_download_or_verification_failed_try_again)
        }
    }
}
