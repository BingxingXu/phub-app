package __PACKAGE__

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import org.json.JSONObject

// Keep server action versions and model capabilities, but show only saved characters.
internal fun AgentCatalog.forSavedRoles(cards: List<HostCharacter>): AgentCatalog {
    val byId = roles.associateBy { it.id }
    val available = cards.mapNotNull { card -> byId[card.id]?.copy(name = card.name) }
    agentCheck(available.isNotEmpty(), "unavailable")
    return copy(roles = available)
}

/** Only the trusted host holds credentials. Resolve the account on every worker call. */
internal class AgentInference(private val activity: ComponentActivity, private val account: String, private val title: String = "") {
    private val decisions = RigGameSession()
    private var current: HostChatCall? = null
    private val search = RigSearch(activity, account)
    private val api = HostApiClient(requireNotNull(hostClientConfig.releaseOrigin))
    private val store = HostSessionStore(activity)
    private val login = store.load()?.loginId
    private fun currentSession() = store.load()?.takeIf { it.userId == account && it.loginId == login }
    private fun token(): String {
        val session = currentSession() ?: throw HostAuthMissingException()
        if (session.expiresAtEpochSeconds <= System.currentTimeMillis()/1000)
            throw HostAgentTurnException("session_expired","请回到首页刷新登录状态")
        return session.accessToken
    }
    fun catalog(allowLocal: Boolean = true): AgentCatalog {
        agentCheck(BuildConfig.PHUB_RIG, "unavailable")
        val catalog = api.agentCatalog(token())
        val model = if (allowLocal) activity.gameModel()?.first?.name else null
        return catalog.withGameProviders(model)
    }
    fun selectableCatalog(allowLocal: Boolean = false): AgentCatalog {
        val cards = savedRoleCards(activity, account).hostedRoles()
        agentCheck(cards.isNotEmpty(), "unavailable")
        return catalog(allowLocal).forSavedRoles(cards)
    }

    // The worker and UI share only the short policy transitions. Never hold this lock over I/O.
    fun cancel(call: HostChatCall) = synchronized(decisions) {
        if (current === call) {
            current = null
            decisions.cancel()
        }
    }

    fun request(input: JSONObject, role: AgentRole, model: String, call: HostChatCall,
                correction: Boolean = false, config: AgentConfig? = null, beforeSend: () -> Unit = {}): JSONObject {
        agentCheck(BuildConfig.PHUB_RIG, "unavailable")
        val token = token()
        fun active() = !call.isCancelled && !activity.isFinishing && !activity.isDestroyed &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val ticket = synchronized(decisions) {
            if (!active()) throw HostChatCancelledException()
            val grant = decisions.begin("decision", SystemClock.elapsedRealtime(), 60_000L,
                active = true, busy = current != null)
            agentCheck(grant.status == "accepted", grant.status)
            current = call
            grant.ticket
        }
        try {
            val result = choose(token, input, role, model, call, correction, config, beforeSend)
            val owner = currentSession() != null
            synchronized(decisions) {
                if (current !== call) throw HostChatCancelledException()
                current = null
                if (!decisions.finish(ticket, SystemClock.elapsedRealtime(), owner && active()))
                    throw HostChatCancelledException()
            }
            return result
        } finally {
            cancel(call)
        }
    }

    private fun choose(token: String, input: JSONObject, role: AgentRole, model: String, call: HostChatCall,
                       correction: Boolean, config: AgentConfig?, beforeSend: () -> Unit): JSONObject {
        if (call.isCancelled) throw HostChatCancelledException()
        // The server pins the action version. Resolve the account's current installed
        // card again for resumed seats, which refresh their catalog between moves.
        val card = savedRoleCards(activity, account).hostedRoles().firstOrNull { it.id == role.id }
            ?: throw HostAgentTurnException("character_unavailable", "当前角色不可用")
        val profile = PromptRole.load(activity, account, card)
        val details = if (config != null || model.startsWith(RIG_GAME_PREFIX))
            search.game(config ?: AgentConfig(), title, call) else null
        if (model.startsWith(RIG_GAME_PREFIX)) {
            val pinned = activity.gameModel() ?: throw unavailableGameModel()
            agentCheck(model == RIG_GAME_PREFIX + pinned.first.name, "version_mismatch")
            val provider = DirectGameInference({ pinned })
            provider.prepare()
            return RigSeatChoices(input).decide(profile, details, correction, call, provider,
                { currentSession() != null }, beforeSend)
        }
        val context = details?.let {
            AgentFrame(it, emptyMap(), emptyList()).gameContext()
        }
        if (model != LIVE_MODEL && context != null) api.requireAgentContext(token)
        if (call.isCancelled) throw HostChatCancelledException()
        AgentContract.validateInput(input)
        val result = rigStructuredTurn(input.toString(), call) {
            if (currentSession() == null) throw HostChatCancelledException()
            beforeSend()
            if (model == LIVE_MODEL) liveDecision(token, input, profile, call, details)
            else api.agentAction(token, role, model, input, call, correction, profile.override, context)
        }
        AgentContract.validateChoice(input, result)
        if (call.isCancelled || currentSession() == null) throw HostChatCancelledException()
        return result
    }
}

internal fun agentErrorCode(error: Throwable) = when (error) {
    is HostAgentTurnException -> error.code
    is HostChatCancelledException -> "cancelled"
    is HostAuthMissingException -> "account_required"
    is HostAuthHttpException -> "session_expired"
    is HostNetworkException, is java.io.IOException -> "network_error"
    is IllegalArgumentException, is org.json.JSONException -> "invalid_value"
    else -> "unavailable"
}

/** A native one-shot confirmation. The caller owns mutual exclusion with legacy play(). */
internal class HostAgentAction(
    private val activity: ComponentActivity,
    private val account: String,
    private val input: JSONObject,
    private val catalog: (() -> AgentCatalog)? = null,
    private val decide: ((AgentRole,String,HostChatCall) -> JSONObject)? = null,
    private val title: String = "",
    private val preferred: ((List<String>) -> String)? = null,
    private val allowed: () -> Boolean = { true },
    private val complete: (Result<JSONObject>) -> Unit,
) {
    private val inference = lazy { AgentInference(activity, account, title) }
    private val call = HostChatCall()
    private var dialog: HostPrompt? = null
    private var settled = false

    private fun finish(result: Result<JSONObject>) {
        if (settled) return
        settled = true
        call.cancel()
        if (inference.isInitialized()) inference.value.cancel(call)
        dialog?.dismiss()
        complete(result)
    }
    fun cancel() = finish(Result.failure(HostChatCancelledException()))
    private fun <T> work(block: () -> T, success: (T) -> Unit) {
        Thread({
            val result = runCatching {
                if (!allowed()) throw HostChatCancelledException()
                block()
            }
            activity.runOnUiThread {
                if (settled) return@runOnUiThread
                if (!allowed() || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) cancel()
                else result.fold(success, { finish(Result.failure(it)) })
            }
        }, "phub-agent-act").start()
    }
    fun start() {
        work({
            AgentContract.validateInput(input)
            catalog?.invoke() ?: inference.value.selectableCatalog()
        }) { catalog ->
            val first = if (catalog.roles.isEmpty()) null else preferred?.invoke(catalog.roles.map { it.id })
            val roles = catalog.roles.sortedByDescending { it.id == first }
            dialog = HostPrompt(activity).setTitle("选择本轮角色")
                .setItems(roles.map { it.name }.toTypedArray()) { i ->
                    val role = roles[i]
                    val model = catalog.models.first()
                    val actions = input.getJSONArray("actions")
                    val labels = (0 until actions.length()).joinToString("、") { actions.getJSONObject(it).getString("label") }
                    dialog = HostPrompt(activity).setTitle("让 "+role.name+" 做一次选择")
                        .setMessage(input.getString("scene")+"\n\n"+labels+"\n\n将向 "+model+" 发送本席角色、观察和选项。\n"+input.get("observation"))
                        .setNegativeButton("取消") { cancel() }
                        .setPositiveButton("确认一次") {
                            val config = activity.promptFrame()?.config
                            work({
                                val choice = decide?.invoke(role, model, call)
                                    ?: inference.value.request(input, role, model, call, config = config)
                                choice.also { AgentContract.validateChoice(input, it) }
                            }) {
                                finish(Result.success(JSONObject().put("choice",it)))
                            }
                        }.setOnCancelListener { cancel() }.show()
                }.setOnCancelListener { cancel() }.show()
        }
    }
}
