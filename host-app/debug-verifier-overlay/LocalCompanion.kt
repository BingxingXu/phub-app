package __PACKAGE__

import android.app.Activity
import java.io.File
import org.json.JSONObject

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

    fun page(config: AgentConfig, current: () -> String?, now: () -> Long) =
        HostAgentContext(config, account, {
            if (matches) agentPageOwner(current(), selection.engine != "cloud") else null
        }, now).also { if (runtime == CompanionRuntime.GODOT) it.useGodotDeadline() }

    fun avatarOwner(page: HostAgentContext) = account.takeIf { page.isCurrentPage() }

    fun allowVoice(style: VoiceStyle) = signedIn != null || style != VoiceStyle.CLOUD

    // Lynx has an existing explicit SDK restore. Native games only restore a saved opt-in.
    fun restoreAllowed(enabled: Boolean?, active: Boolean, granted: Boolean) =
        (enabled ?: (runtime == CompanionRuntime.LYNX)) && !active && !granted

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

    fun generate(prompt: HostPromptInput, call: HostChatCall, cloud: () -> String): String {
        check(matches)
        if (call.isCancelled) throw HostChatCancelledException()
        return if (local != null) local.generateWithBudget(prompt, call) else cloud()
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

internal class DirectGameInference(
    private val select: () -> Pair<LocalFiles, File>?,
    private val run: (File, ChatRequest, Int) -> String = { file, request, limit ->
        LocalEngine.run(file, request, limit)
    },
) : LocalGameInference {
    @Volatile private var selected: Pair<LocalFiles, File>? = null
    override val model get() = selected?.first?.name

    override fun prepare(): String? {
        selected = select()
        return model
    }

    override fun generate(prompt: HostPromptInput, call: HostChatCall, decision: Boolean): String {
        val (model, file) = selected ?: throw unavailableGameModel()
        if (!model.verified(file)) throw unavailableGameModel()
        return run(file, prompt.localRequest(call), if (decision) 16 else 64)
    }
}
