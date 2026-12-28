package __PACKAGE__

import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** One foreground consent flow per verified page. All UI and completion callbacks run on main. */
internal class HostAppAuth(
    private val activity: ComponentActivity,
    userId: String,
    private val appId: String,
    private val releaseId: String,
    private val preview: Boolean,
    private val exchange: HostGameAuthExchange? = null,
    private val active: () -> Boolean,
    private val emit: (String) -> Unit,
) {
    private val owner = userId.takeUnless { it == HOST_GUEST }
    private val api = HostAppAuthApi(activity, owner)
    private var running: Job? = null
    private var operation: String? = null
    private var closed = false
    private val changes = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (closed || !api.current()) return
            if (uri?.lastPathSegment == "revoked") {
                exchange?.clear()
                if (operation !in setOf("revoke", "logout", "openSetting")) running?.cancel()
            }
            emit("grants_changed")
        }
    }
    private var unwatch: (() -> Unit)? = null

    init {
        if (owner != null && !preview) {
            activity.contentResolver.registerContentObserver(activity.authGrantUri(owner, appId), true, changes)
        }
        unwatch = HostSessionStore(activity).watchAccount(owner, ::accountChanged)
        if (closed) unwatch?.invoke()
    }

    fun accountChanged() {
        if (!closed) {
            emit("account_changed")
            close()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        running?.cancel()
        exchange?.clear()
        unwatch?.invoke()
        unwatch = null
        if (owner != null && !preview) activity.contentResolver.unregisterContentObserver(changes)
    }

    private fun requirePage() {
        if (closed || activity.isFinishing || activity.isDestroyed) throw AppAuthFailure("closed")
        if (!active() || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            throw AppAuthFailure("inactive")
        if (!api.current()) throw AppAuthFailure("account_changed")
        if (preview) throw AppAuthFailure("app_unavailable")
    }

    private fun error(code: String): String {
        val text = tr(when (code) {
            "account_required" -> R.string.auth_sign_in
            "permission_denied" -> R.string.auth_denied
            "phone_unavailable" -> R.string.auth_phone_unavailable
            "account_changed", "authorization_changed" -> R.string.auth_changed
            "rate_limited", "busy" -> R.string.auth_retry
            else -> R.string.auth_unavailable
        })
        if (code == "account_required" && !closed) {
            Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
        }
        return HostCapabilityJson.errorString(code, text)
    }

    fun request(raw: String, reply: (String) -> Unit) {
        val command = try {
            requirePage()
            HostAppAuthPolicy.parse(raw)
        } catch (failure: AppAuthFailure) {
            return reply(error(failure.code))
        }
        if (running != null) {
            if (command.op == "logout" || command.op == "revoke") running?.cancel()
            else return reply(error("busy"))
        }
        val job = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                val data = execute(command)
                requirePage()
                HostCapabilityJson.successString(data)
            } catch (_: CancellationException) {
                error("closed")
            } catch (failure: AppAuthFailure) {
                error(failure.code)
            } catch (_: HostAuthMissingException) {
                error("account_required")
            } catch (_: HostAuthHttpException) {
                error("account_required")
            } catch (_: Exception) {
                error("unavailable")
            }
            if (running === coroutineContext[Job]) running = null
            if (!activity.isDestroyed) runCatching { reply(result) }
        }
        operation = command.op
        running = job
        job.start()
    }

    private suspend fun execute(command: AppAuthCommand): JSONObject {
        if (command.op == "getAnonymousId") return api.guest(appId, releaseId)
        if (owner == null) {
            if (command.op == "checkSession") return JSONObject().put("valid", false)
            throw AppAuthFailure("account_required")
        }
        return when (command.op) {
            "signIn", "authorize", "getPhoneNumber" -> api.authorize(
                appId, releaseId, command.scopes, command.op == "signIn", exchange, ::consent
            )
            "exchangeCode" -> exchange?.send(requireNotNull(command.authCode)) ?: throw AppAuthFailure("unsupported")
            "getUserInfo" -> api.profile(appId)
            "checkSession" -> JSONObject().put("valid", api.checkSession(appId, releaseId))
            "getSetting" -> setting(grant())
            "openSetting" -> manage()
            "logout" -> {
                exchange?.clear()
                api.revoke(appId, null)
                requirePage()
                emit("logged_out")
                JSONObject()
            }
            "revoke" -> {
                exchange?.clear()
                api.revoke(appId, command.scopes.singleOrNull())
                setting(grant())
            }
            else -> throw AppAuthFailure("invalid_argument")
        }
    }

    private suspend fun grant() = api.grants().firstOrNull { it.appId == appId }

    private fun setting(grant: AppAuthGrant?) = JSONObject().put("granted", JSONArray(grant?.granted.orEmpty()))

    private fun label(name: String) = tr(when (name) {
        "auth_base" -> R.string.auth_base
        "auth_phone" -> R.string.auth_phone
        "auth_user" -> R.string.auth_user
        "auth_email" -> R.string.auth_email
        "auth_union" -> R.string.auth_union
        else -> throw AppAuthFailure("invalid_scope")
    })

    private suspend fun <T> show(sheet: HostSheet, cancelled: T, setup: (finish: (T) -> Unit) -> Unit): T {
        requirePage()
        val response = CompletableDeferred<T>()
        sheet.onClosed = { response.complete(cancelled) }
        setup { response.complete(it) }
        try {
            sheet.show()
            return response.await().also { requirePage() }
        } finally {
            sheet.dismiss()
        }
    }

    private suspend fun consent(prompt: AppAuthPrompt): Boolean {
        val theme = HostTheme(activity)
        val phone = "auth_phone" in prompt.required
        val sheet = HostSheet(activity, theme, tr(R.string.auth_title))
        return show(sheet, false) { finish ->
            sheet.section(prompt.name, topMarginDp = 0)
            sheet.note(tr(R.string.host_servicepanels_app_id, appId))
            for (name in prompt.required) theme.addRow(sheet.body, theme.body(label(name)), 12)
            if (phone) sheet.note(tr(R.string.auth_phone_once))
            sheet.section(tr(R.string.auth_purpose))
            sheet.note(prompt.purpose)
            sheet.row(tr(R.string.auth_privacy), prompt.privacyUrl.toString()) {
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(prompt.privacyUrl.toString()))
                        .addCategory(Intent.CATEGORY_BROWSABLE))
                }.onFailure { Toast.makeText(activity, tr(R.string.auth_no_browser), Toast.LENGTH_SHORT).show() }
            }
            sheet.action(tr(R.string.host_servicepanels_deny)) { finish(false) }
            sheet.action(tr(if (phone) R.string.auth_once else R.string.auth_allow), primary = true) {
                finish(true)
            }.apply {
                filterTouchesWhenObscured = true
                isEnabled = false
                postDelayed({ isEnabled = true }, 500)
            }
        }
    }

    private suspend fun manage(): JSONObject {
        var current = grant()
        while (true) {
            val theme = HostTheme(activity)
            val sheet = HostSheet(activity, theme, tr(R.string.auth_manage), current?.name)
            val displayed = current
            val selected = show<String?>(sheet, null) { finish ->
                if (displayed == null) sheet.note(tr(R.string.auth_none))
                else {
                    for (name in displayed.granted) {
                        if (name != "auth_base") sheet.row(label(name), tr(R.string.auth_revoke)) { finish(name) }
                        else sheet.note(label(name))
                    }
                    sheet.action(tr(R.string.auth_revoke_all), destructive = true) { finish("auth_base") }
                }
                sheet.action(tr(R.string.host_done), primary = true) { finish(null) }
            } ?: return setting(current)
            val all = selected == "auth_base"
            val confirm = HostSheet(activity, theme, tr(if (all) R.string.auth_revoke_all else R.string.auth_revoke),
                current?.name)
            val approved = show(confirm, false) { finish ->
                if (!all) confirm.section(label(selected), topMarginDp = 0)
                confirm.note(tr(R.string.auth_revoke_effect))
                confirm.action(tr(R.string.host_cancel)) { finish(false) }
                confirm.action(tr(R.string.auth_revoke), destructive = true) { finish(true) }
            }
            if (approved) {
                exchange?.clear()
                api.revoke(appId, selected)
                current = grant()
            }
        }
    }
}
