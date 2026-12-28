package __PACKAGE__

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal class AppAuthFailure(val code: String) : Exception(code)
internal class AppAuthCommand(
    val op: String, val scopes: List<String> = emptyList(), val authCode: String? = null,
)
internal data class AppAuthGrant(val appId: String, val name: String, val granted: List<String>)
internal data class AppAuthPrompt(
    val name: String, val required: List<String>, val purpose: String,
    val privacyUrl: HttpUrl, val revision: String,
)

/** The page supplies an operation and optional scopes, never an identity or a URL. */
internal object HostAppAuthPolicy {
    val scopes = setOf("auth_base", "auth_user", "auth_email", "auth_phone", "auth_union")
    private val operations = setOf("getSetting", "openSetting", "getUserInfo", "checkSession", "logout", "getAnonymousId")
    private fun fail(code: String = "invalid_response"): Nothing = throw AppAuthFailure(code)

    fun id(value: String): String {
        if (runCatching { UUID.fromString(value).toString() }.getOrNull() != value) fail("app_unavailable")
        return value
    }

    fun origin(endpoint: HttpUrl?): HttpUrl = endpoint?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.encodedPath == "/" &&
            it.query == null && it.fragment == null
    } ?: fail("unsupported")

    private fun names(array: JSONArray?, code: String = "invalid_response"): List<String> {
        if (array == null || array.length() > scopes.size) fail(code)
        val values = List(array.length()) { array.opt(it) as? String ?: fail(code) }
        if (!scopes.containsAll(values) || values.distinct().size != values.size) fail(code)
        return values
    }

    fun parse(raw: String): AppAuthCommand {
        if (raw.length > 512) fail("invalid_argument")
        val input = runCatching { JSONObject(raw) }.getOrNull() ?: fail("invalid_argument")
        val op = input.opt("op") as? String ?: fail("invalid_argument")
        if (input.length() == 1) return when (op) {
            "getPhoneNumber" -> AppAuthCommand(op, listOf("auth_phone"))
            "revoke", in operations -> AppAuthCommand(op)
            else -> fail("invalid_argument")
        }
        if (input.length() != 2) fail("invalid_argument")
        return when (op) {
            "exchangeCode" -> {
                val code = (input.opt("authCode") as? String)?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,256}")) }
                    ?: fail("invalid_code")
                AppAuthCommand(op, authCode = code)
            }
            "signIn", "authorize" -> {
                val requested = names(input.optJSONArray("scopes"), "invalid_scope")
                if (requested.isEmpty() || "auth_phone" in requested) fail("invalid_scope")
                if (op == "signIn" && requested.any { it != "auth_base" && it != "auth_user" }) fail("invalid_scope")
                AppAuthCommand(op, (listOf("auth_base") + requested).distinct())
            }
            "revoke" -> {
                val scope = input.opt("scope") as? String ?: fail("invalid_scope")
                if (scope !in scopes) fail("invalid_scope")
                AppAuthCommand(op, listOf(scope))
            }
            else -> fail("invalid_argument")
        }
    }

    // Hide control characters in publisher-provided labels. Keep permission names host-owned.
    private fun label(data: JSONObject, key: String, max: Int) =
        (data.opt(key) as? String)?.replace(Regex("[\\p{Cc}\\p{Cf}]"), " ")?.trim()
            ?.takeIf { it.length in 1..max } ?: fail()

    fun grants(data: JSONObject): List<AppAuthGrant> {
        val rows = data.optJSONArray("grants") ?: fail()
        return List(rows.length()) {
            val row = rows.optJSONObject(it) ?: fail()
            AppAuthGrant(id(row.optString("appId")), label(row, "name", 256), names(row.optJSONArray("granted")))
        }
    }

    fun prompt(data: JSONObject, appId: String, requested: List<String>): AppAuthPrompt? {
        if (data.opt("appId") != appId) fail("authorization_changed")
        val required = names(data.optJSONArray("required"))
        if (!requested.containsAll(required) || ("auth_phone" in requested && required != listOf("auth_phone"))) fail()
        if (required.isEmpty()) return null
        val url = data.optString("privacyUrl").toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty()
        } ?: fail()
        val revision = (data.opt("revision") as? String)?.takeIf { it.length in 1..512 } ?: fail()
        return AppAuthPrompt(label(data, "name", 256), required, label(data, "purpose", 4096), url, revision)
    }

    // Reconstruct every response. Never serialize a Workbench payload directly into a page.
    fun code(data: JSONObject, appId: String, requested: List<String>): JSONObject {
        if (data.has("appId") && data.opt("appId") != appId) fail("authorization_changed")
        val code = (data.opt("authCode") as? String)?.takeIf { it.length in 1..1024 } ?: fail()
        val expiry = data.opt("expiresIn") as? Int ?: fail()
        val granted = names(data.optJSONArray("authSuccessScopes"))
        val errors = names(data.optJSONArray("authErrorScopes") ?: JSONArray())
        if (expiry !in 1..300 || granted.isEmpty() || !requested.containsAll(granted + errors) ||
            granted.any { it in errors }) fail()
        return JSONObject().put("authCode", code).put("expiresIn", expiry)
            .put("authSuccessScopes", JSONArray(granted)).put("authErrorScopes", JSONArray(errors))
    }

    fun identity(data: JSONObject, appId: String, requested: List<String>): JSONObject {
        if (data.opt("appId") != appId) fail("authorization_changed")
        val openId = data.opt("openId") as? String ?: fail()
        val granted = names(data.optJSONArray("authSuccessScopes"))
        val denied = names(data.optJSONArray("authErrorScopes"))
        if (!openId.matches(Regex("open_[a-zA-Z0-9_-]{1,128}")) || "auth_base" !in granted ||
            requested.any { it != "auth_base" && it != "auth_user" } ||
            granted.size + denied.size != requested.size || !(granted + denied).containsAll(requested)) fail()
        val result = if ("auth_user" in granted) profile(data) else JSONObject()
        return result.put("openId", openId).put("authSuccessScopes", JSONArray(granted))
            .put("authErrorScopes", JSONArray(denied))
    }

    fun profile(data: JSONObject): JSONObject = JSONObject()
        .put("nickname", data.opt("nickname") as? String ?: fail())
        .put("avatarUrl", data.opt("avatarUrl") as? String ?: fail())
}
