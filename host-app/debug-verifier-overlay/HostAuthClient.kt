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
private val refreshes = mutableMapOf<String, java.util.concurrent.CompletableFuture<HostSession>>()

internal interface SessionStorage {
    fun load(): HostSession?
    fun save(session: HostSession)
    fun clear()
}

private val USER_ID_PATTERN = Regex(
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
)

internal class HostSessionStore(context: Context) : SessionStorage {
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
    override fun load(): HostSession? {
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
    override fun save(session: HostSession) {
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
    override fun clear() {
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
    private val store: SessionStorage,
    private val client: OkHttpClient = http,
) {
    @Volatile private var session: HostSession? = null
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

    fun requireSession() = resolve(current() ?: throw HostAuthMissingException(), null)

    fun refreshAfterUnauthorized(usedAccessToken: String) =
        resolve(current() ?: throw HostAuthMissingException(), usedAccessToken)

    private fun snapshot(expected: HostSession): HostSession {
        val live = store.load()
        val decision = HostCore.call("sessionStep", JSONObject().put("phase", "commit")
            .put("expected", expected.loginId).put("current", live?.loginId.orEmpty())
            .put("stale", live?.userId != expected.userId))
        if (live == null || decision.getString("next") != "accept") throw HostAuthMissingException()
        return live
    }

    fun <T> authorized(verify: () -> Unit = {}, send: (HostSession) -> T): T {
        var session = requireSession()
        var attempt = 0
        while (true) {
            verify()
            try {
                return send(session).also { snapshot(session); verify() }
            } catch (error: HostApiException) {
                val step = HostCore.call("sessionStep", JSONObject().put("phase", "authorized")
                    .put("status", error.status).put("attempt", attempt++))
                if (step.getString("next") != "refresh") throw error
                verify()
                session = resolve(session, session.accessToken)
            }
        }
    }

    @Synchronized
    fun signInGoogle(token: String, nonce: String) = login("id_token",
        JSONObject().put("id_token", token).put("nonce", nonce))

    @Synchronized
    fun signIn(email: String, password: String) = login("password",
        JSONObject().put("email", email).put("password", password))

    private fun login(action: String, fields: JSONObject): HostSession {
        val previous = store.load()
        val next = sessionFrom(tokenRequest(action, fields), null) ?: throw HostAuthHttpException(0)
        synchronized(refreshLock) {
            if (store.load()?.loginId != previous?.loginId) throw HostAuthMissingException()
            persistLocked(next)
        }
        return next
    }

    fun requestMail(action: String, email: String, password: String?) {
        require(action == "signup" || action == "recover")
        tokenRequest(action, JSONObject().put("email", email).put("password", password))
    }

    fun signOut() {
        val expected = current() ?: return
        val live = synchronized(refreshLock) {
            val latest = snapshot(expected)
            clearLocked()
            refreshes.remove(expected.loginId)?.completeExceptionally(HostAuthMissingException())
            latest
        }
        runCatching { logout(live.accessToken) }
    }

    // Only the store read and publication are serialized. Never hold a lock across HTTP.
    private fun resolve(expected: HostSession, used: String?): HostSession {
        val key = expected.loginId
        val pending = java.util.concurrent.CompletableFuture<HostSession>()
        val current: HostSession
        val ticket = synchronized(refreshLock) {
            current = snapshot(expected)
            val active = refreshes[key]
            when (HostCore.call("sessionStep", JSONObject().put("phase", "read").put("now", nowSeconds())
                .put("expiry", current.expiresAtEpochSeconds).put("rejected", used != null)
                .put("rotated", current.accessToken != used).put("inflight", active != null)).getString("next")) {
                "use" -> return current.also { session = it }
                "join" -> requireNotNull(active)
                "refresh" -> pending.also { refreshes[key] = it }
                else -> throw HostAuthMissingException()
            }
        }
        if (ticket === pending) {
            try {
                pending.complete(refresh(current))
            } catch (failure: Throwable) {
                pending.completeExceptionally(failure)
            } finally {
                synchronized(refreshLock) { refreshes.remove(key, pending) }
            }
        }
        try {
            ticket.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
        return synchronized(refreshLock) { snapshot(expected).also { session = it } }
    }

    private fun refresh(fallback: HostSession): HostSession {
        if (SlotProcess.index != null) {
            val result = SlotProcess.app.hostCall("refresh", fallback.userId, android.os.Bundle().apply {
                putString("used", fallback.accessToken)
            })
            when (val status = result.getInt("status", -1)) {
                200 -> return snapshot(fallback)
                -1 -> throw HostAuthMissingException()
                -2 -> throw HostNetworkException(IOException("Session refresh unavailable"))
                else -> throw HostAuthHttpException(status)
            }
        }
        val response = runCatching {
            tokenRequest("refresh_token", JSONObject().put("refresh_token", fallback.refreshToken))
        }
        return synchronized(refreshLock) {
            val live = snapshot(fallback)
            val error = response.exceptionOrNull()
            val step = HostCore.call("sessionStep", JSONObject().put("phase", "exchange")
                .put("grant", "refresh_token").put("rotated", live.refreshToken != fallback.refreshToken ||
                    live.accessToken != fallback.accessToken)
                .put("status", (error as? HostAuthHttpException)?.status ?: if (error == null) 200 else 0))
            when (step.getString("next")) {
                "use" -> return@synchronized live
                "clear" -> clearLocked()
            }
            val next = sessionFrom(response.getOrThrow(), live) ?: throw HostAuthHttpException(0)
            persistLocked(next)
            next
        }
    }

    private fun persistLocked(next: HostSession) {
        store.save(next)
        session = next
    }

    private fun clearLocked() {
        HostNewApi.signedOut()
        session = null
        store.clear()
    }

    private fun tokenRequest(grant: String, body: JSONObject): JSONObject {
        val plan = HostCore.grant(grant, body)
        val request = Request.Builder()
            .url(origin.newBuilder().addPathSegments(plan.getString("path").substringBefore('?'))
                .encodedQuery(plan.getString("path").substringAfter('?', "").ifEmpty { null }).build())
            .header("apikey", apiKey)
            .header("Accept", "application/json")
            .post(plan.getJSONObject("body").toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return execute(request, grant)
    }

    private fun exchange(grant: String, status: Int) =
        HostCore.call("sessionStep", JSONObject().put("phase", "exchange").put("grant", grant)
            .put("status", status)).getString("next")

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
            client.hostCall(request).execute().use { }
        } catch (_: IOException) {
            // The local session is still removed; an offline sign-out cannot revoke remotely.
        }
    }

    private fun execute(request: Request, grant: String? = null): JSONObject {
        val text = try {
            client.hostCall(request).execute().use { response ->
                if (grant != null) when (exchange(grant, response.code)) {
                    "discard" -> return JSONObject()
                    "persist" -> Unit
                    else -> throw HostAuthHttpException(response.code)
                }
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

    private fun HostSession.identity() = JSONObject().put("id", userId).put("email", email).put("name", displayName)

    private fun sessionFrom(json: JSONObject, fallback: HostSession?): HostSession? {
        val parsed = try {
            HostCore.call("session", JSONObject().put("response", json).put("previous", fallback?.identity())
                .put("now", nowSeconds()))
        } catch (_: IllegalArgumentException) { return null }
        return HostSession(
            accessToken = parsed.getString("access"),
            refreshToken = parsed.getString("refresh"),
            expiresAtEpochSeconds = parsed.getLong("expiry"),
            userId = parsed.getString("id"),
            email = parsed.getString("email"),
            displayName = parsed.getString("name"),
            loginId = fallback?.loginId ?: java.util.UUID.randomUUID().toString(),
        )
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val http: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
        const val MAX_BODY_BYTES = 512 * 1024
        fun nowSeconds(): Long = System.currentTimeMillis() / 1000L
    }
}
