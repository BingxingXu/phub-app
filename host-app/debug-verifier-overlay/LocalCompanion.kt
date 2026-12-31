package __PACKAGE__

import android.app.Activity
import android.content.SharedPreferences
import java.io.File
import org.json.JSONObject

internal const val COMPANION_PREFS = "game_companion"
internal const val COMPANION_POLICY_PREFIX = "allow:"

/** The even revisions allow requests. Switching off and back on must not revive a
 * previous prompt, response or persisted per-game consent, even across processes. */
internal class CompanionAccess(private val account: String) {
    val policy = COMPANION_POLICY_PREFIX + account
    val defaultRole = "default:$account"
    fun key(app: String) = "$account/$app"
    fun allowed(revision: Long) = revision >= 0 && revision % 2L == 0L
    fun current(grant: Long, revision: Long) = grant == revision && allowed(revision)
    fun revision(prefs: SharedPreferences) = prefs.getLong(policy, 0)
    fun grants(keys: Set<String>) = keys.filter { key ->
        key.startsWith("$account/") && (key.endsWith("/enabled") || key.endsWith("/engine") || key.endsWith("/grant"))
    }
    fun setAllowed(prefs: SharedPreferences, allowed: Boolean) {
        val before = revision(prefs)
        val edit = prefs.edit()
        if (allowed != this.allowed(before)) edit.putLong(policy, before + 1)
        if (!allowed) grants(prefs.all.keys).forEach { edit.remove(it) }
        check(edit.commit())
    }

    fun preferred(app: String?, fallback: String?, ids: List<String>): String =
        app?.takeIf { it in ids } ?: fallback?.takeIf { it in ids } ?: ids.first()
}

internal enum class CompanionRuntime { LYNX, WEBVIEW, GODOT }

/**
 * Pin both the data owner and the inference transport to the verified page.
 * A public download can still belong to a previous account after sign-out.
 * That storage key never grants access to its roles, edits or companion settings.
 */
internal class CompanionRoute(
    private val runtime: CompanionRuntime,
    storageOwner: String,
    private val signedIn: String?,
    direct: () -> LocalGameInference,
    ipc: LocalGameInference? = null,
    val selection: GameModelSelection = GameModelSelection(if (signedIn == null) "local" else "cloud"),
) {
    val account = signedIn ?: HOST_GUEST
    private val matches = signedIn == null || signedIn == storageOwner
    val local = when {
        selection.engine != "local" -> null
        runtime == CompanionRuntime.GODOT -> requireNotNull(ipc)
        else -> direct()
    }

    fun admitted(launchToken: String?) = matches &&
        (runtime != CompanionRuntime.LYNX || selection.engine != "cloud" || !launchToken.isNullOrBlank())

    fun page(config: AgentConfig, current: () -> String?, now: () -> Long,
             admission: (JSONObject) -> JSONObject = RigGame.Companion::session) =
        HostAgentContext(config, account, {
            if (matches) agentPageOwner(current(), selection.engine != "cloud") else null
        }, now, admission).also { if (runtime == CompanionRuntime.GODOT) it.useGodotDeadline() }

    fun avatarOwner(page: HostAgentContext) = account.takeIf { page.isCurrentPage() }

    fun allowVoice(style: VoiceStyle) = signedIn != null || style != VoiceStyle.CLOUD

    // A default role or a global opt-in does not grant permission to a game.
    fun restoreAllowed(enabled: Boolean?, active: Boolean, granted: Boolean) =
        enabled == true && !active && !granted

    /** Called on the roles worker. A missing model must never select the cloud branch. */
    fun cards(
        installed: (String) -> List<HostCharacter>,
        activeSettings: Boolean = false,
    ): List<HostCharacter> {
        check(matches)
        if (selection.engine == "cloud") {
            check(signedIn != null)
            return installed(account).hostedRoles()
        }
        if (local == null) return installed(account)
        // Keep the stop control accessible even after the active model was removed.
        if (!activeSettings && local.prepare() == null) throw unavailableGameModel()
        return installed(account)
    }

    fun generate(request: JSONObject, call: HostChatCall, cloud: () -> String): String {
        check(matches)
        if (call.isCancelled) throw HostChatCancelledException()
        return if (local != null) local.generate(request, call) else cloud()
    }
}

/** One native game launch. A lifecycle interruption cannot consume the saved opt-in. */
internal class LocalCompanionRestore {
    private var pending = true
    private var running = false

    fun begin(resumed: Boolean): Boolean {
        if (!resumed || !pending || running) return false
        running = true
        return true
    }

    fun complete(resumed: Boolean, reply: JSONObject?): Boolean? {
        if (!running) return null
        running = false
        if (!resumed || reply == null) return null
        val active = when {
            reply.opt("ok") == true -> reply.opt("active") as? Boolean ?: return null
            reply.optJSONObject("error")?.optString("code") in
                listOf("local_model_unavailable", "character_unavailable", "inactive") -> false
            else -> return null
        }
        pending = false
        return active
    }
}

internal fun unavailableGameModel() = HostAgentTurnException("local_model_unavailable",
    "本地模型不可用，请在「我的」下载或重新安装本地语言模型")

/** Both the main-process worker and the Godot IPC endpoint select only pinned text models. */
internal fun Activity.gameModel(): Pair<LocalFiles, File>? {
    if (!LocalFiles.supported(this)) return null
    return selectGameModel(HostCustomModel(this).local, LocalFiles.models) { it.file(applicationContext) }
}

internal fun selectGameModel(preferred: LocalFiles?, models: List<LocalFiles>, file: (LocalFiles) -> File) =
    models.sortedByDescending { it == preferred }.firstNotNullOfOrNull { model ->
        val path = file(model)
        if (model.verified(path)) model to path else null
    }

/** Trusted local access is prepared by the process that owns and verified the file. */
internal fun Pair<LocalFiles, File>.gameAccess(request: JSONObject = JSONObject()): JSONObject {
    val (model, file) = this
    if (!model.verified(file)) throw unavailableGameModel()
    val profile = when {
        model.isCompanion -> "companion"
        model == LocalFiles.miniCPM -> "mini"
        else -> "qwen"
    }
    return request.put("engine", "local").put("path", file.absolutePath).put("profile", profile)
}

internal class DirectGameInference(
    private val select: () -> Pair<LocalFiles, File>?,
    private val run: (JSONObject, HostChatCall) -> String = { request, call -> RigGame(call).turn(request) },
) : LocalGameInference {
    @Volatile private var selected: Pair<LocalFiles, File>? = null
    override val model get() = selected?.first?.name

    override fun prepare(): String? {
        selected = select()
        return model
    }

    override fun generate(request: JSONObject, call: HostChatCall): String {
        if (call.isCancelled) throw HostChatCancelledException()
        val pinned = selected ?: throw unavailableGameModel()
        return run(pinned.gameAccess(JSONObject(request.toString())), call)
    }
}
