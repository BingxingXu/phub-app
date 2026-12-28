package __PACKAGE__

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
    private val search = RigSearch(activity, account)
    private val api = HostApiClient(requireNotNull(hostClientConfig.releaseOrigin))
    private val store = HostSessionStore(activity)
    private fun token(): String {
        val session = store.load() ?: throw HostAuthMissingException()
        if (session.expiresAtEpochSeconds <= System.currentTimeMillis()/1000)
            throw HostAgentTurnException("session_expired","请回到首页刷新登录状态")
        if (session.userId != account) throw HostAuthMissingException()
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

    fun request(input: JSONObject, role: AgentRole, model: String, call: HostChatCall, correction: Boolean = false, config: AgentConfig? = null, beforeSend: () -> Unit = {}): JSONObject {
        agentCheck(BuildConfig.PHUB_RIG, "unavailable")
        val token = token()
        if (call.isCancelled) throw HostChatCancelledException()
        val profile = PromptRole(role.name, role.persona, rolePromptEdit(activity, account, role.id)
            ?.takeUnless { it == role.persona.trim() })
        val details = if (config != null || model.startsWith(RIG_GAME_PREFIX))
            search.game(config ?: AgentConfig(), title, call) else null
        if (model.startsWith(RIG_GAME_PREFIX)) {
            val pinned = activity.gameModel() ?: throw unavailableGameModel()
            agentCheck(model == RIG_GAME_PREFIX + pinned.first.name, "version_mismatch")
            val provider = DirectGameInference({ pinned })
            provider.prepare()
            return RigSeatChoices(input).decide(profile, details, correction, call, provider,
                { store.load()?.userId == account }, beforeSend)
        }
        val context = details?.let {
            HostPromptComposer.compose(profile, PromptTask.DECISION, AgentFrame(it, emptyMap(), emptyList()),
                HostPromptComposer.CLOUD).context
        }
        if (model != LIVE_MODEL && context != null) api.requireAgentContext(token)
        if (call.isCancelled) throw HostChatCancelledException()
        AgentContract.validateInput(input)
        val result = rigStructuredTurn(input.toString(), call) {
            if (store.load()?.userId != account) throw HostChatCancelledException()
            beforeSend()
            if (model == LIVE_MODEL) liveDecision(token, input, profile, call, details)
            else api.agentAction(token, role, model, input, call, correction, profile.override, context)
        }
        AgentContract.validateChoice(input, result)
        if (call.isCancelled || store.load()?.userId != account) throw HostChatCancelledException()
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
    private val complete: (Result<JSONObject>) -> Unit,
) {
    private val inference by lazy { AgentInference(activity, account, title) }
    private val call = HostChatCall()
    private var dialog: HostPrompt? = null
    private var settled = false

    private fun finish(result: Result<JSONObject>) {
        if (settled) return
        settled = true
        call.cancel()
        dialog?.dismiss()
        complete(result)
    }
    fun cancel() = finish(Result.failure(HostChatCancelledException()))
    private fun <T> work(block: () -> T, success: (T) -> Unit) {
        Thread({
            val result = runCatching(block)
            activity.runOnUiThread {
                if (settled) return@runOnUiThread
                if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) cancel()
                else result.fold(success, { finish(Result.failure(it)) })
            }
        }, "phub-agent-act").start()
    }
    fun start() {
        work({
            AgentContract.validateInput(input)
            catalog?.invoke() ?: inference.selectableCatalog()
        }) { catalog ->
            dialog = HostPrompt(activity).setTitle("选择本轮角色")
                .setItems(catalog.roles.map { it.name }.toTypedArray()) { i ->
                    val role = catalog.roles[i]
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
                                    ?: inference.request(input, role, model, call, config = config)
                                choice.also { AgentContract.validateChoice(input, it) }
                            }) {
                                finish(Result.success(JSONObject().put("choice",it)))
                            }
                        }.setOnCancelListener { cancel() }.show()
                }.setOnCancelListener { cancel() }.show()
        }
    }
}
