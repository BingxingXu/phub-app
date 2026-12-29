package __PACKAGE__

import android.content.Context
import android.content.SharedPreferences
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal const val HOST_GUEST = "local-guest"

internal data class HostSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochSeconds: Long,
    val userId: String,
    val email: String,
    val displayName: String?,
    // Stable through token rotation. A fresh login, even by the same account, starts a new page identity.
    val loginId: String = java.util.UUID.randomUUID().toString(),
)

internal class HostAuthMissingException : Exception("no host session")

/** Auth server rejected a request; the message never contains credentials. */
internal class HostAuthHttpException(val status: Int) : Exception("auth http $status")

internal class HostNetworkException(cause: Throwable) : Exception(cause)

private val refreshLock = Any()

private val USER_ID_PATTERN = Regex(
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
)

internal class HostSessionStore(context: Context) {
    private val appContext = context.applicationContext
    private fun invalidateGrants(next: String?) {
        val previous = load()?.userId
        if (previous == next && next != null) return
        val owner = activeLocalAccountId(previous)
        HostNetworkGroups.revokeAll(appContext, owner)
    }
    private val sessionPrefs = context.applicationContext.getSharedPreferences(SESSION_PREFS, Context.MODE_PRIVATE)
    private val secure = HostSecureStore(
        context,
        prefsName = SESSION_PREFS,
        alias = "workbench_host_session_key",
    )
    private val prefs = context.applicationContext.getSharedPreferences(
        LOCAL_ACCOUNT_PREFS,
        Context.MODE_PRIVATE,
    )

    /** Preferences dispatch on the main thread. Keep the listener strongly held until page teardown. */
    fun watchAccount(expected: String?, changed: () -> Unit): () -> Unit = watchLogin(expected, null, changed)

    fun watchLogin(expected: String?, loginId: String?, changed: () -> Unit): () -> Unit {
        fun checkLogin() {
            val live = load()
            if (live?.userId != expected || (loginId != null && live?.loginId != loginId)) changed()
        }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> checkLogin() }
        sessionPrefs.registerOnSharedPreferenceChangeListener(listener)
        checkLogin()
        return { sessionPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    @Synchronized
    fun load(): HostSession? {
        val raw = secure.read() ?: return null
        return try {
            val json = JSONObject(raw)
            val session = HostSession(
                accessToken = json.optString("access_token"),
                refreshToken = json.optString("refresh_token"),
                expiresAtEpochSeconds = json.optLong("expires_at", 0L),
                userId = json.optString("user_id"),
                email = json.optString("email"),
                displayName = json.optString("display_name").takeIf { it.isNotBlank() },
                loginId = json.optString("login_id").ifBlank { json.optString("user_id") },
            )
            if (session.accessToken.isBlank() || session.refreshToken.isBlank() ||
                session.userId.isBlank()
            ) {
                secure.clear()
                null
            } else {
                // Older builds stored only the encrypted token; remember its account so a
                // sign-out before the first refresh can still find the local data.
                rememberAccountLocked(session.userId)
                session
            }
        } catch (_: Exception) {
            secure.clear()
            null
        }
    }

    @Synchronized
    fun save(session: HostSession) {
        val json = JSONObject()
            .put("access_token", session.accessToken)
            .put("refresh_token", session.refreshToken)
            .put("expires_at", session.expiresAtEpochSeconds)
            .put("user_id", session.userId)
            .put("email", session.email)
            .put("display_name", session.displayName ?: "")
            .put("login_id", session.loginId)
        invalidateGrants(session.userId)
        secure.write(json.toString())
        rememberAccountLocked(session.userId)
    }

    // The unified host starts signed-out sessions as a guest. Retain the old offline
    // account only for explicit access through the legacy native profile page.
    fun activeLocalAccountId(signedIn: String?) = signedIn
        ?: HOST_GUEST

    /**
     * Most recent signed-in account UUID, kept after [clear] so local-only device data stays
     * readable. Only the UUID lives here; tokens and profile fields stay in [secure].
     */
    @Synchronized
    fun lastLocalAccountId(): String? {
        val stored = storedAccountId() ?: return null
        return stored.takeIf { USER_ID_PATTERN.matches(it) }
    }

    /** Removes the encrypted session but deliberately keeps [lastLocalAccountId]. */
    @Synchronized
    fun clear() {
        try { invalidateGrants(null) } finally { secure.clear() }
    }

    private fun rememberAccountLocked(userId: String) {
        if (!USER_ID_PATTERN.matches(userId)) return
        if (storedAccountId() == userId) return
        prefs.edit().putString(KEY_LAST_ACCOUNT, userId).commit()
    }

    private fun storedAccountId(): String? = try {
        prefs.getString(KEY_LAST_ACCOUNT, null)
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val SESSION_PREFS = "workbench_host_session"
        const val LOCAL_ACCOUNT_PREFS = "workbench_host_local_account"
        const val KEY_LAST_ACCOUNT = "last_account_id"
    }
}

/**
 * Standalone Supabase Auth client for the debug host. Passwords live only in the request
 * body and the sign-in view; persisted state is an access token, a rotating refresh token,
 * non-secret profile fields and the last signed-in account UUID (kept across sign-out so
 * local-only data stays readable).
 */
internal class HostAuthClient(
    private val origin: HttpUrl,
    private val apiKey: String,
    private val store: HostSessionStore,
) {
    private var session: HostSession? = null
    private var restored = false

    @Synchronized
    fun restore(): HostSession? {
        if (!restored) {
            restored = true
            session = store.load()
        }
        return session
    }

    @Synchronized
    fun current(): HostSession? = session

    @Synchronized
    fun requireSession(): HostSession {
        val current = session ?: throw HostAuthMissingException()
        if (current.expiresAtEpochSeconds > nowSeconds() + EXPIRY_SKEW_SECONDS) return current
        return refreshLocked(current)
    }

    @Synchronized
    fun refreshAfterUnauthorized(usedAccessToken: String): HostSession {
        val current = session ?: throw HostAuthMissingException()
        if (current.accessToken != usedAccessToken &&
            current.expiresAtEpochSeconds > nowSeconds() + EXPIRY_SKEW_SECONDS
        ) {
            return current
        }
        return refreshLocked(current)
    }

    @Synchronized
    fun signInGoogle(token: String, nonce: String): HostSession {
        val json = tokenRequest("id_token", JSONObject().put("provider", "google")
            .put("id_token", token).put("nonce", nonce))
        val next = sessionFrom(json, fallback = null) ?: throw HostAuthHttpException(0)
        persistLocked(next)
        return next
    }

    @Synchronized
    fun signIn(email: String, password: String): HostSession {
        val json = tokenRequest(
            "password",
            JSONObject().put("email", email).put("password", password),
        )
        val next = sessionFrom(json, fallback = null) ?: throw HostAuthHttpException(0)
        persistLocked(next)
        return next
    }

    @Synchronized
    fun refreshProfile(candidate: HostSession): HostSession {
        val json = try {
            execute(getUserRequest(candidate.accessToken))
        } catch (error: HostAuthHttpException) {
            if (error.status in 400..499) clearLocked()
            throw error
        } catch (error: HostNetworkException) {
            throw error
        }
        val returnedId = json.optString("id")
        if (returnedId.isNotBlank() && returnedId != candidate.userId) {
            clearLocked()
            throw HostAuthHttpException(0)
        }
        val updated = candidate.copy(
            email = json.optString("email").ifBlank { candidate.email },
            displayName = displayName(json) ?: candidate.displayName,
        )
        persistLocked(updated)
        return updated
    }

    /** Revoke the current refresh token with local scope, then always clear local state. */
    @Synchronized
    fun signOut() {
        val current = session
        if (current != null) {
            val access = try {
                requireSession().accessToken
            } catch (_: Exception) {
                current.accessToken
            }
            runCatching { logout(access) }
        }
        clearLocked()
    }

    @Synchronized
    fun discardLocalSession() {
        clearLocked()
    }

    // All activities and both renderers share one rotating refresh token.
    private fun refreshLocked(fallback: HostSession): HostSession {
        if (SlotProcess.index != null) {
            val result = SlotProcess.app.hostCall("refresh", fallback.userId, android.os.Bundle().apply {
                putString("used", fallback.accessToken)
            })
            when (val status = result.getInt("status", -1)) {
                200 -> return store.load()?.takeIf { it.userId == fallback.userId }
                    ?.also { session = it } ?: throw HostAuthMissingException()
                -1 -> throw HostAuthMissingException()
                -2 -> throw HostNetworkException(IOException("Session refresh unavailable"))
                else -> throw HostAuthHttpException(status)
            }
        }
        return synchronized(refreshLock) {
            val current = store.load()?.takeIf { it.userId == fallback.userId }
                ?: throw HostAuthMissingException()
            if (current.accessToken != fallback.accessToken &&
                current.expiresAtEpochSeconds > nowSeconds() + EXPIRY_SKEW_SECONDS
            ) return@synchronized current.also { session = it }
            val json = try {
                tokenRequest("refresh_token", JSONObject().put("refresh_token", current.refreshToken))
            } catch (error: HostAuthHttpException) {
                if (error.status in 400..499 && store.load() == current) clearLocked()
                throw error
            }
            if (store.load() != current) throw HostAuthMissingException()
            val next = sessionFrom(json, current) ?: run {
                clearLocked()
                throw HostAuthHttpException(0)
            }
            persistLocked(next)
            next
        }
    }

    private fun persistLocked(next: HostSession) {
        session = next
        store.save(next)
    }

    private fun clearLocked() {
        HostNewApi.signedOut()
        session = null
        store.clear()
    }

    private fun tokenRequest(grant: String, body: JSONObject): JSONObject {
        val url = origin.newBuilder()
            .addPathSegments("auth/v1/token")
            .addQueryParameter("grant_type", grant)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("apikey", apiKey)
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return execute(request)
    }

    private fun getUserRequest(accessToken: String): Request =
        Request.Builder()
            .url(origin.newBuilder().addPathSegments("auth/v1/user").build())
            .header("apikey", apiKey)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

    private fun logout(accessToken: String) {
        val url = origin.newBuilder()
            .addPathSegments("auth/v1/logout")
            .addQueryParameter("scope", "local")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("apikey", apiKey)
            .header("Authorization", "Bearer $accessToken")
            .post("".toRequestBody(null))
            .build()
        try {
            http.hostCall(request).execute().use { }
        } catch (_: IOException) {
            // The local session is still removed; an offline sign-out cannot revoke remotely.
        }
    }

    private fun execute(request: Request): JSONObject {
        val text = try {
            http.hostCall(request).execute().use { response ->
                val body = response.body
                if (body != null && body.contentLength() > MAX_BODY_BYTES) {
                    throw HostAuthHttpException(0)
                }
                val content = body?.string().orEmpty()
                if (!response.isSuccessful) throw HostAuthHttpException(response.code)
                if (content.length > MAX_BODY_BYTES) throw HostAuthHttpException(0)
                content
            }
        } catch (error: IOException) {
            throw HostNetworkException(error)
        }
        return try {
            JSONObject(text)
        } catch (_: Exception) {
            throw HostAuthHttpException(0)
        }
    }

    private fun sessionFrom(json: JSONObject, fallback: HostSession?): HostSession? {
        val access = json.optString("access_token")
        val refresh = json.optString("refresh_token")
        if (access.isBlank() || refresh.isBlank()) return null
        val user = json.optJSONObject("user")
        val userId = user?.optString("id")?.takeIf { it.isNotBlank() }
            ?: fallback?.userId
            ?: return null
        val email = user?.optString("email")?.takeIf { it.isNotBlank() }
            ?: fallback?.email
            ?: ""
        val expiresAt = json.optLong("expires_at", 0L).takeIf { it > 0L }
            ?: (nowSeconds() + json.optLong("expires_in", 3600L))
        return HostSession(
            accessToken = access,
            refreshToken = refresh,
            expiresAtEpochSeconds = expiresAt,
            userId = userId,
            email = email,
            displayName = user?.let(::displayName) ?: fallback?.displayName,
            loginId = fallback?.loginId ?: java.util.UUID.randomUUID().toString(),
        )
    }

    private fun displayName(user: JSONObject): String? {
        val metadata = user.optJSONObject("user_metadata") ?: return null
        for (key in DISPLAY_NAME_KEYS) {
            val value = metadata.optString(key).trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val http: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
        val DISPLAY_NAME_KEYS = listOf("full_name", "name", "display_name", "preferred_username")
        const val MAX_BODY_BYTES = 512 * 1024
        const val EXPIRY_SKEW_SECONDS = 60L
        fun nowSeconds(): Long = System.currentTimeMillis() / 1000L
    }
}
