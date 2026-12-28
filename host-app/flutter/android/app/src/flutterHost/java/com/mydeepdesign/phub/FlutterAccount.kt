package com.mydeepdesign.phub

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.activity.result.contract.ActivityResultContracts
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Engine-scoped account operations. Flutter supplies editable fields and a revision,
 * never an account id, callback URL, file URI or token. HostChannel observes sign-in
 * and replaces the engine before the new identity can issue another command.
 */
internal class FlutterAccount(
    private val activity: HostFlutterActivity,
    private val owner: HostOwner,
    private val auth: HostAuthClient?,
    private val current: () -> Boolean,
) {
    private val store = HostSessionStore(activity)
    private val api by lazy { HostApiClient(hostClientConfig.releaseOrigin ?: unavailable()) }
    private val grants by lazy { HostAppAuthApi(activity, owner.signedIn) }
    private val gate = Mutex()
    private var selectedPhoto: Pair<String, ByteArray>? = null

    private fun unavailable(): Nothing = throw BusinessFailure("unavailable")
    private fun invalid(): Nothing = throw BusinessFailure("invalid")
    private fun requireOwner() {
        if (!current() || store.load()?.userId != owner.signedIn) throw BusinessFailure("account_changed")
    }

    suspend fun call(args: Map<*, *>): Map<String, Any?> {
        // Cached snapshots are immutable and must not wait behind a network request.
        val locked = args["action"] != "cached"
        if (locked) {
            if (args["action"] == "read" || args["action"] == "pick" || args["page"] == "profile.profile") gate.lock()
            else if (!gate.tryLock()) throw BusinessFailure("busy")
        }
        try {
            val action = args["action"] as? String ?: invalid()
            val page = args["page"] as? String ?: invalid()
            requireOwner()
            if (page == "login") return login(action, args)
            if (page == "profile.account" && action == "read") {
                val session = store.load()
                requireOwner()
                return mapOf("configured" to (auth != null), "email" to session?.email.orEmpty(),
                    "signedIn" to (owner.signedIn != null))
            }
            val user = owner.signedIn ?: throw BusinessFailure("unauthorized")
            if (auth == null) unavailable()
            if (page == "profile.profile" && action == "pick") return pick()
            return withContext(Dispatchers.IO) {
                requireOwner()
                val result = if (action == "cached" && page in setOf("profile.profile", "profile.redeem")) {
                    cached(user, page)
                } else when (page) {
                    "profile.auth" -> appGrants(action, args)
                    "profile.profile" -> profile(user, action, args)
                    "profile.redeem" -> credits(user, action, args)
                    else -> invalid()
                }
                requireOwner()
                result
            }
        } catch (e: AppAuthFailure) {
            throw BusinessFailure(when (e.code) {
                "account_required" -> "unauthorized"
                "account_changed", "rate_limited", "offline" -> e.code
                else -> "failed"
            })
        } catch (e: HostAuthHttpException) {
            throw BusinessFailure(when (e.status) {
                429 -> "rate_limited"
                400, 401, 403, 422 -> if (args["page"] == "login") "auth_rejected" else "unauthorized"
                else -> "offline"
            })
        } catch (e: HostApiException) {
            throw BusinessFailure(when (e.status) {
                401, 403 -> "unauthorized"
                409 -> "profile_conflict"
                422 -> if (args["page"] == "profile.redeem") "invalid_code" else "invalid"
                429 -> "rate_limited"
                else -> "failed"
            })
        } finally {
            if (locked) gate.unlock()
        }
    }

    private suspend fun appGrants(action: String, args: Map<*, *>): Map<String, Any?> {
        when (action) {
            "marketLogin" -> {
                val enabled = args["enabled"] as? Boolean ?: invalid()
                requireOwner()
                check(activity.getSharedPreferences("market-auto-login", 0).edit().putBoolean(owner.local, enabled).commit())
                return mapOf("marketLogin" to enabled)
            }
            "read" -> Unit
            "revoke" -> {
                val appId = args["appId"] as? String ?: invalid()
                val permission = args["permission"] as? String ?: invalid()
                if (permission !in HostAppAuthPolicy.scopes) invalid()
                grants.revoke(appId, permission)
            }
            else -> invalid()
        }
        return mapOf("marketLogin" to marketLoginEnabled(activity, owner), "grants" to grants.grants().map {
            mapOf("appId" to it.appId, "name" to it.name, "granted" to it.granted)
        })
    }

    private suspend fun login(action: String, args: Map<*, *>): Map<String, Any?> {
        val client = auth ?: unavailable()
        if (owner.signedIn != null) unavailable()
        val google = hostClientConfig.googleWebClientId
        if (action == "read") return mapOf("google" to (google != null))
        val task = activity.taskId
        fun resumeLogin(session: HostSession) {
            if (args["resumeScan"] == true) FlutterScanner.signedIn(activity, task, session.userId)
            if (args["resumeMarket"] == true) HostWebMarket.login.signedIn(activity, task, session.loginId)
        }
        if (action == "google") {
            val webId = google ?: unavailable()
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) unavailable()
            val exchange = try {
                requestGoogleSession(activity, webId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: GetCredentialCancellationException) {
                throw BusinessFailure("cancelled")
            } catch (_: Exception) {
                throw BusinessFailure("google_unavailable")
            }
            withContext(Dispatchers.IO) { requireOwner(); resumeLogin(exchange(client)) }
        } else {
            val email = (args["email"] as? String)?.trim()
                ?.takeIf { it.length <= 320 && android.util.Patterns.EMAIL_ADDRESS.matcher(it).matches() }
                ?: invalid()
            val password = if (action == "recover") null else
                (args["password"] as? String)?.takeIf { it.length in 1..4096 } ?: invalid()
            withContext(Dispatchers.IO) {
                requireOwner()
                when (action) {
                    "password" -> resumeLogin(client.signIn(email, requireNotNull(password)))
                    "signup", "recover" -> requestMail(action, email, password)
                    else -> invalid()
                }
            }
        }
        return emptyMap()
    }

    // Supabase may create a session on signup. Discard that response and let the
    // normal login flow establish the scoped session after email confirmation.
    private fun requestMail(action: String, email: String, password: String?) {
        val origin = hostClientConfig.authOrigin ?: unavailable()
        val payload = JSONObject().put("email", email)
        if (action == "signup") payload.put("password", requireNotNull(password))
        val request = Request.Builder()
            .url(origin.newBuilder().addPathSegments("auth/v1").addPathSegment(action).build())
            .header("apikey", hostClientConfig.authKey)
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        mailClient.hostCall(request).execute().use {
            if (!it.isSuccessful) throw HostAuthHttpException(it.code)
        }
    }

    private fun <T> authorized(block: (String) -> T): T {
        val client = auth ?: unavailable()
        val session = client.requireSession()
        requireOwner()
        if (session.userId != owner.signedIn) throw BusinessFailure("account_changed")
        return try {
            block(session.accessToken)
        } catch (e: HostApiException) {
            if (e.status != 401) throw e
            val fresh = client.refreshAfterUnauthorized(session.accessToken)
            requireOwner()
            if (fresh.userId != owner.signedIn) throw BusinessFailure("account_changed")
            block(fresh.accessToken)
        }
    }

    private suspend fun pick(): Map<String, Any?> {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) unavailable()
        val pending = CompletableDeferred<Uri?>()
        val launcher = activity.activityResultRegistry.register(
            "profile-photo-" + UUID.randomUUID(), ActivityResultContracts.GetContent(),
        ) { pending.complete(it) }
        val uri = try {
            launcher.launch("image/*")
            pending.await() ?: throw BusinessFailure("cancelled")
        } finally {
            launcher.unregister()
        }
        requireOwner()
        val bytes = withContext(Dispatchers.IO) {
            try {
                val image = readHostAvatar(activity, uri)
                ByteArrayOutputStream().use { out ->
                    check(image.compress(Bitmap.CompressFormat.JPEG, 90, out))
                    out.toByteArray()
                }
            } catch (_: Exception) {
                throw BusinessFailure("invalid_image")
            }
        }
        requireOwner()
        val id = UUID.randomUUID().toString()
        selectedPhoto = id to bytes
        return mapOf("preview" to bytes, "selection" to id)
    }

    private val summaries = activity.getSharedPreferences("profile-summary-v1", 0)

    private fun cached(user: String, page: String): Map<String, Any?> {
        if (page == "profile.redeem") {
            val points = activity.getSharedPreferences("credit-balances", 0)
                .getString(user, null)?.toBigDecimalOrNull() ?: return emptyMap()
            return mapOf("balance" to DecimalFormat("#,##0.####", DecimalFormatSymbols(HostLanguage.locale())).format(points), "stale" to true)
        }
        val row = runCatching { JSONObject(summaries.getString(user, null) ?: return emptyMap()) }
            .getOrNull() ?: return emptyMap()
        return mapOf("name" to row.optString("name"), "bio" to row.optString("bio"),
            "version" to row.optString("version"), "hasPhoto" to row.optBoolean("hasPhoto"),
            "preview" to row.optString("photo").takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.NO_WRAP) })
    }

    private fun profile(user: String, action: String, args: Map<*, *>): Map<String, Any?> {
        val changes = when (action) {
            "read" -> null
            "save" -> {
                val version = (args["version"] as? String)?.takeIf { it.length in 1..128 } ?: invalid()
                val name = (args["name"] as? String)?.trim()?.takeIf { it.length <= 40 } ?: invalid()
                val bio = (args["bio"] as? String)?.trim()?.takeIf { it.length <= 200 } ?: invalid()
                JSONObject().put("id", user).put("updated_at", version)
                    .put("display_name", name).put("bio", bio).apply {
                        when {
                            args["remove"] == true -> put("avatar_url", "")
                            args["selection"] != null -> {
                                val bytes = selectedPhoto?.takeIf { it.first == args["selection"] }?.second ?: invalid()
                                put("avatar_url", JPEG + Base64.encodeToString(bytes, Base64.NO_WRAP))
                            }
                        }
                    }
            }
            else -> invalid()
        }
        val data = authorized { api.personalProfile(it, changes) }
        if (data.getString("id") != user) throw BusinessFailure("account_changed")
        if (changes != null) selectedPhoto = null
        val value = if (data.isNull("avatar_url")) "" else data.optString("avatar_url")
        val preview = runCatching {
            val bytes = when {
                value.startsWith(JPEG) -> Base64.decode(value.removePrefix(JPEG), Base64.NO_WRAP)
                value.isNotBlank() -> api.googleAvatar(value)
                else -> return@runCatching null
            }
            require(bytes.size <= 256 * 1024)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            require(opts.outWidth in 1..2048 && opts.outHeight in 1..2048)
            bytes
        }.getOrNull()
        requireOwner()
        val summary = JSONObject().put("name", data.optString("display_name")).put("bio", data.optString("bio"))
            .put("version", data.getString("updated_at")).put("hasPhoto", value.isNotBlank())
            .put("photo", preview?.let { Base64.encodeToString(it, Base64.NO_WRAP) })
        summaries.edit().putString(user, summary.toString()).apply()
        return mapOf("name" to data.optString("display_name"), "bio" to data.optString("bio"),
            "version" to data.getString("updated_at"), "preview" to preview, "hasPhoto" to value.isNotBlank())
    }

    private fun credits(user: String, action: String, args: Map<*, *>): Map<String, Any?> {
        val code = when (action) {
            "read" -> null
            "redeem" -> (args["code"] as? String)?.trim()?.takeIf { it.length in 1..128 } ?: invalid()
            else -> invalid()
        }
        val cache = activity.getSharedPreferences("credit-balances", 0)
        var redeemed = false
        val format = DecimalFormat("#,##0.####", DecimalFormatSymbols(HostLanguage.locale()))
        try {
            fun fetch(input: String?) = authorized { api.credits(it, user, input) }.also {
                if (it.getString("id") != user) throw BusinessFailure("account_changed")
            }
            var result = fetch(code)
            if (code != null) {
                if (!result.optBoolean("redeemed")) throw BusinessFailure("invalid_code")
                redeemed = true
                if (result.isNull("points")) result = fetch(null)
            }
            val points = result.getString("points").toBigDecimal()
            requireOwner()
            cache.edit().putString(user, points.toPlainString()).apply()
            return mapOf("balance" to format.format(points), "redeemed" to redeemed, "stale" to false)
        } catch (e: Exception) {
            if (e is CancellationException || e is BusinessFailure || e is HostAuthMissingException ||
                e is HostAuthHttpException || (e is HostApiException && e.status in listOf(401, 403, 422)) ||
                (code != null && !redeemed)) throw e
            val cached = cache.getString(user, null)?.toBigDecimalOrNull()
            if (!redeemed && cached == null) throw e
            return mapOf("balance" to cached?.let { format.format(it) }, "redeemed" to redeemed, "stale" to true)
        }
    }

    private companion object {
        const val JPEG = "data:image/jpeg;base64,"
        val mailClient by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(25, TimeUnit.SECONDS).build()
        }
    }
}
