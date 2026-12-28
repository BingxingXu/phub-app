package __PACKAGE__

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

internal class HostClientConfig(
    releaseOrigin: String,
    authOrigin: String,
    val authKey: String,
    googleWebClientId: String,
) {
    val releaseOrigin = releaseOrigin.toHttpUrlOrNull()
    val authOrigin = authOrigin.toHttpUrlOrNull()
    val configured = this.releaseOrigin != null && this.authOrigin != null && authKey.isNotBlank()
    val googleWebClientId = googleWebClientId.takeIf { configured && it.isNotBlank() }

    fun proxyTestRequest(): Request? = releaseOrigin?.let {
        Request.Builder().url(it.newBuilder().addPathSegment("workspace").build()).head().build()
    }
}

internal val hostClientConfig = HostClientConfig(
    BuildConfig.WORKBENCH_RELEASE_ORIGIN,
    BuildConfig.WORKBENCH_AUTH_ORIGIN,
    BuildConfig.WORKBENCH_AUTH_KEY,
    BuildConfig.GOOGLE_WEB_CLIENT_ID,
)
