package __PACKAGE__

import android.content.Context
import android.os.Bundle
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Serialize first-use generation in the main process, across all renderer slots. */
internal object AppGuestInstallation {
    @Synchronized fun read(context: Context, appId: String): String {
        HostAppAuthPolicy.id(appId)
        check(SlotProcess.index == null && HostSessionStore(context).load() == null)
        val secure = HostSecureStore(context, "phub_guest_installations", "phub_guest_installations_key")
        secure.readScoped(appId)?.let { return it }
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val value = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        check(secure.writeScoped(appId, value))
        return value
    }
}

internal fun Context.authGrantUri(user: String, app: String) = miniHostUri().buildUpon()
    .appendPath("auth").appendPath(HostMediaFiles.digest("$user\u0000$app")).build()

/** Workbench is configured by the signed APK. Nothing in this client resolves a caller-supplied URL. */
internal class HostAppAuthApi(context: Context, private val owner: String?) {
    private val app = context.applicationContext
    private val store = HostSessionStore(app)
    private val loginId = store.load()?.loginId

    fun current(): Boolean {
        val live = store.load()
        return live?.userId == owner && live?.loginId == loginId
    }

    private fun requireCurrent() {
        if (!current()) throw AppAuthFailure("account_changed")
    }

    private suspend fun exchange(request: Request): JSONObject = suspendCancellableCoroutine { pending ->
        val call = http.hostCall(request)
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = pending.resumeWithException(AppAuthFailure("offline"))
            override fun onResponse(call: Call, response: Response) {
                val value = try {
                    response.use {
                        if (it.code == 401) throw AppAuthFailure("account_required")
                        if (it.code == 429) throw AppAuthFailure("rate_limited")
                        val source = it.body?.source() ?: throw AppAuthFailure("invalid_response")
                        if (source.request(2L * 1024 * 1024 + 1)) throw AppAuthFailure("invalid_response")
                        val result = JSONObject(source.readUtf8())
                        if (!it.isSuccessful) throw AppAuthFailure(result.optString("error")
                            .takeIf { code -> code in errors } ?: "unavailable")
                        result
                    }
                } catch (e: Exception) {
                    return pending.resumeWithException(e as? AppAuthFailure ?: AppAuthFailure("invalid_response"))
                }
                pending.resume(value)
            }
        })
    }

    private suspend fun request(path: String, payload: JSONObject? = null, delete: Boolean = false,
                                scope: String? = null): JSONObject = withContext(Dispatchers.IO) {
        requireCurrent()
        val origin = HostAppAuthPolicy.origin(hostClientConfig.releaseOrigin)
        val url = origin.newBuilder().addPathSegments(path)
        if (scope != null) url.addQueryParameter("scope", scope)
        val request = Request.Builder().url(url.build()).header("Accept", "application/json")
            .header("Cache-Control", "no-store")
        if (delete) request.delete()
        else if (payload != null) request.post(payload.toString().toRequestBody(json))
        val data = if (path == GUEST) {
            if (owner != null) throw AppAuthFailure("permission_denied")
            exchange(request.build())
        } else {
            if (owner == null) throw AppAuthFailure("account_required")
            val client = HostAuthClient(hostClientConfig.authOrigin ?: throw AppAuthFailure("unsupported"),
                hostClientConfig.authKey, store)
            client.restore()
            suspend fun send(session: HostSession): JSONObject {
                ensureActive()
                requireCurrent()
                if (session.userId != owner || session.loginId != loginId) throw AppAuthFailure("account_changed")
                return exchange(request.header("Authorization", "Bearer " + session.accessToken).build())
            }
            val session = client.requireSession()
            try { send(session) } catch (failure: AppAuthFailure) {
                if (failure.code != "account_required") throw failure
                requireCurrent()
                send(client.refreshAfterUnauthorized(session.accessToken))
            }
        }
        requireCurrent()
        data
    }

    suspend fun guest(appId: String, releaseId: String): JSONObject = withContext(Dispatchers.IO) {
        if (owner != null) throw AppAuthFailure("permission_denied")
        requireCurrent()
        val installation = if (SlotProcess.index == null) AppGuestInstallation.read(app, appId)
            else requireNotNull(app.hostCall("guestInstallation", appId, Bundle()).getString("installation"))
        val result = request(GUEST, identity(appId, releaseId).put("installation", installation))
        val anonymous = result.opt("anonymousId") as? String ?: throw AppAuthFailure("invalid_response")
        JSONObject().put("anonymousId", anonymous)
    }

    private fun identity(appId: String, releaseId: String) = JSONObject()
        .put("appId", HostAppAuthPolicy.id(appId)).put("releaseId", HostAppAuthPolicy.id(releaseId))

    suspend fun authorize(appId: String, releaseId: String, scopes: List<String>,
                          hosted: Boolean, exchange: HostGameAuthExchange?, consent: suspend (AppAuthPrompt) -> Boolean): JSONObject {
        val payload = identity(appId, releaseId).put("scopes", JSONArray(scopes))
        val start = if (hosted) "sign-in" else "authorize"
        val confirm = if (hosted) "sign-in/consent" else "consent"
        val initial = request(ROOT + start, payload)
        val prompt = HostAppAuthPolicy.prompt(initial, appId, scopes)
        val result = if (prompt == null) initial else {
            val approve = consent(prompt)
            val final = request(ROOT + confirm, payload.put("revision", prompt.revision)
                .put("decision", if (approve) "approve" else "deny"))
            if (!approve) throw AppAuthFailure("permission_denied")
            final
        }
        val reply = if (hosted) {
            HostAppAuthPolicy.identity(result, appId, scopes)
        } else {
            HostAppAuthPolicy.code(result, appId, scopes).also {
                exchange?.remember(it, result.opt("exchangeUrl") as? String)
            }
        }
        if (prompt != null || initial.optBoolean("grantAdded")) changed(appId)
        return reply
    }

    suspend fun checkSession(appId: String, releaseId: String): Boolean {
        val result = request(ROOT + "check-session", identity(appId, releaseId))
        return result.opt("valid") as? Boolean ?: throw AppAuthFailure("invalid_response")
    }

    suspend fun profile(appId: String): JSONObject =
        HostAppAuthPolicy.profile(request(ROOT + "profile/" + HostAppAuthPolicy.id(appId)))

    suspend fun grants() = HostAppAuthPolicy.grants(request(ROOT + "grants"))

    suspend fun revoke(appId: String, scope: String?) {
        if (scope != null && scope !in HostAppAuthPolicy.scopes) throw AppAuthFailure("invalid_scope")
        val result = request(ROOT + "grants/" + HostAppAuthPolicy.id(appId), delete = true,
            scope = scope?.takeUnless { it == "auth_base" })
        if (result.opt("ok") != true) throw AppAuthFailure("invalid_response")
        changed(appId, revoked = true)
    }

    private fun changed(appId: String, revoked: Boolean = false) {
        val uri = app.authGrantUri(requireNotNull(owner), appId)
        app.contentResolver.notifyChange(if (revoked) uri.buildUpon().appendPath("revoked").build() else uri, null)
    }

    private companion object {
        const val ROOT = "api/host/auth/"
        const val GUEST = "openapi/v1/guest"
        val errors = setOf("account_required", "permission_denied", "invalid_scope", "app_unavailable",
            "phone_unavailable", "authorization_changed", "rate_limited")
        val json = "application/json; charset=utf-8".toMediaType()
        val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(25, TimeUnit.SECONDS).build()
    }
}
