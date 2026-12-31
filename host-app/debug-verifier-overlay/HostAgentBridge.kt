package __PACKAGE__

import androidx.activity.ComponentActivity
import org.json.JSONObject

/** Experimental reverse channel. Production builds never attach a provider. */
internal fun HostAgentContext.installPull(send: (Long) -> Unit) {
    if (!BuildConfig.DEBUG) return
    val main = android.os.Handler(android.os.Looper.getMainLooper())
    attachPull(send) { ms, callback -> main.postDelayed({ callback() }, ms) }
}

/** One ordered request stream per native page. Always dispatch on the Activity main queue. */
internal class AgentContextBridge(private val page: HostAgentContext?) {
    private var lastId = 0L

    fun installPull(send: (Long) -> Unit) { page?.installPull(send) }

    fun handle(raw: String): JSONObject {
        if (raw.length > 16_384) return failure(0, "too_large", "消息过长")
        val packet = try { JSONObject(raw) } catch (_: Exception) { return invalid(0) }
        return handle(packet)
    }

    fun handle(packet: JSONObject, available: Boolean = true): JSONObject {
        val number = packet.opt("id")
        if (number !is Int && number !is Long) return invalid(0)
        val id = (number as Number).toLong()
        if (id !in 1L..9_007_199_254_740_991L || id <= lastId || packet.length() != 4 ||
            packet.opt("v") != 1) return invalid(id)
        val data = packet.optJSONObject("data") ?: return invalid(id)
        lastId = id
        // Registration carries no application data. An unsubscribe during pause must
        // take effect before the first question after resume.
        val control = packet.opt("op") == "registerPull"
        if (page == null || !page.isCurrentPage() || (!control && (!available || !page.isForeground()))) {
            return failure(id, "closed", "页面不可用")
        }
        val result = JSONObject().put("id", id).put("ok", true)
        try {
            when (packet.opt("op")) {
                "registerPull" -> {
                    val enabled = data.opt("enabled") as? Boolean ?: return invalid(id)
                    if (data.length() != 1) return invalid(id)
                    if (!page.registerPull(enabled)) return failure(id, "unsupported", "不支持按需拉取")
                }
                "pullResult" -> {
                    val request = data.opt("requestId")
                    if (request !is Int && request !is Long || data.length() != 2 || !data.has("context")) return invalid(id)
                    page.resolvePull((request as Number).toLong(), data.optJSONObject("context"))
                }
                "setRecentProgress" -> {
                    val progress = VisitProgress.explicit(data) ?: return invalid(id)
                    val report = page.onRecentProgress ?: return failure(id, "unsupported", "本页不记录进度")
                    report(progress)
                }
                "init" -> page.init(data)
                "updateContext" -> page.replace(data)
                "emit" -> result.put("status", page.emit(data).wire)
                else -> return invalid(id)
            }
        } catch (error: AgentContextException) {
            return failure(id, error.code, error.message.orEmpty())
        }
        return result
    }

    private fun invalid(id: Long) = failure(id, "invalid_argument", "上下文请求无效")
    private fun failure(id: Long, code: String, message: String) = JSONObject().put("id", id)
        .put("ok", false).put("error", JSONObject().put("code", code).put("message", message))
}

/**
 * A user-visible native agent turn was rejected or interrupted. [code] is forwarded to the
 * miniapp as a capability error code; the message must not contain account or chat content.
 */
internal class HostAgentTurnException(val code: String, message: String) : Exception(message)

/** One in-flight native-mediated turn; cancelling it closes the native UI and settles nothing. */
internal interface HostAgentTurn {
    /** Idempotent. Cancels network work and dismisses the turn UI. */
    fun cancel()
}

/**
 * Native side of `agent.play(scenario)`. The implementation owns the character chooser, the
 * per-turn confirmation and the local transcript; it hands back only the current reply.
 */
internal interface HostAgentPlayback {
    fun play(
        activity: ComponentActivity,
        userId: String,
        appId: String,
        releaseId: String,
        scenario: String,
        onFinished: (Result<String>) -> Unit,
    ): HostAgentTurn
}

/**
 * Bridges the miniapp capability into the shared [HostChat] component. The short-lived access
 * token is captured from the home page at launch; HostChat never refreshes it or reads the
 * shared session store from the miniapp page. HostChat scopes native history to home vs
 * `app:<appId>` plus the chosen character and returns only the current turn's reply.
 */
internal class HostChatAgentPlayback(
    private val accessToken: String?,
    private val route: CompanionRoute,
) : HostAgentPlayback {
    val account get() = route.account
    fun companion(activity: ComponentActivity, appId: String, title: String, scope: String): HostGameCompanion? =
        if (route.admitted(accessToken)) HostGameCompanion(activity, route, appId, title, scope) else null

    override fun play(
        activity: ComponentActivity,
        userId: String,
        appId: String,
        releaseId: String,
        scenario: String,
        onFinished: (Result<String>) -> Unit,
    ): HostAgentTurn {
        val token = accessToken
        if (token.isNullOrBlank()) {
            onFinished(Result.failure(HostAgentTurnException("account_required", "请先在宿主中登录")))
            return NoopTurn
        }
        val handle = try {
            HostChat.open(activity, userId, appId, releaseId, scenario, token) { result ->
                val error = result.exceptionOrNull()
                onFinished(if (error == null) result else Result.failure(mapFailure(error)))
            }
        } catch (error: Throwable) {
            throw mapFailure(error)
        }
        return object : HostAgentTurn {
            override fun cancel() = handle.cancel()
        }
    }

    private fun mapFailure(error: Throwable): Throwable = when (error) {
        is HostAgentTurnException -> error
        is HostChatCancelledException ->
            HostAgentTurnException("cancelled", "用户已取消角色扮演回合")
        is HostChatException -> HostAgentTurnException(
            when (error.code) {
                "not_signed_in" -> "account_required"
                "unconfigured" -> "unavailable"
                "network" -> "network_error"
                "character_unavailable" -> "character_required"
                "inference_failed" -> "inference_failed"
                else -> error.code
            },
            error.message ?: "角色回复失败",
        )
        is HostAuthMissingException ->
            HostAgentTurnException("account_required", "请先在宿主中登录")
        is HostAuthHttpException -> HostAgentTurnException(
            if (error.status == 401) "session_expired" else "inference_failed",
            if (error.status == 401) "登录状态已过期，请回到宿主重新登录" else "角色回复失败",
        )
        is HostNetworkException ->
            HostAgentTurnException("network_error", "网络连接失败，请重试")
        is HostApiStreamException ->
            HostAgentTurnException("inference_failed", error.message ?: "角色回复失败")
        is HostApiException -> HostAgentTurnException(
            if (error.status == 401) "session_expired" else "inference_failed",
            if (error.status == 401) "登录状态已过期，请回到宿主重新登录" else "角色回复失败",
        )
        is HostApiProtocolException ->
            HostAgentTurnException("inference_failed", "角色回复无效，请重试")
        is HostChatInputException ->
            HostAgentTurnException("invalid_scenario", error.message ?: "角色扮演场景无效")
        else -> error
    }

    private object NoopTurn : HostAgentTurn {
        override fun cancel() = Unit
    }
}
