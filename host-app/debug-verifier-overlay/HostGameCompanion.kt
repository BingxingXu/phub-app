package __PACKAGE__

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import com.lynx.react.bridge.Callback as LynxCallback
import org.json.JSONObject

// Legacy one-shot and seat selections use the chat endpoint. Reject a full
// candidate list that cannot fit before consuming a grant or starting auth.
internal fun cloudDecisionFits(input: String) = HostChatLimits.characterCount(input) <= HostChatLimits.MAX_USER_CHARS

/** One foreground page. The game never sees the role, response, history or token. */
internal class HostGameCompanion(
    private val activity: ComponentActivity,
    private val route: CompanionRoute,
    private val appId: String,
    private val title: String,
    private val scope: String,
) {
    private val account = route.account
    private val search = RigSearch(activity, account)
    private val local = route.local
    var pageTools: (() -> PageToolTurn?)? = null
    var avatar: () -> AvatarMount? = { null }
    var avatarRelease = ""
    private val choices = activity.getSharedPreferences("game_companion", 0)
    private val key = "$account/$appId"
    private fun disable() { choices.edit().putBoolean("$key/enabled", false).apply() }
    private val main = Handler(Looper.getMainLooper())
    private val api by lazy { HostApiClient(requireNotNull(hostClientConfig.releaseOrigin)) }
    // A cached public release can outlive its launch token. Resolve the same
    // account from native storage on the worker thread for each cloud request.
    private val store = HostSessionStore(activity)
    private val authorization = GameAuthorization(account, { rejected ->
        val auth = HostAuthClient(
            requireNotNull(hostClientConfig.authOrigin),
            hostClientConfig.authKey,
            store,
        )
        if (auth.restore()?.userId != account) throw HostAuthMissingException()
        if (rejected == null) auth.requireSession() else auth.refreshAfterUnauthorized(rejected)
    }, { store.load()?.userId })
    private val voice = HostVoicePlayer(activity)
    // An urgent local cue takes precedence. Keep AI replies visible without talking over it.
    var onActiveChanged: (() -> Unit)? = null
    var localSpeechBusy: () -> Boolean = { false }
    fun stopVoice() = voice.stop()
    private val viewport get() = when (activity) {
        is HostMiniappActivity -> activity.gameViewport
        is MiniGameActivity -> activity.gameViewport
        else -> null
    }
    private val content get() = viewport?.notices ?: activity.findViewById<ViewGroup>(android.R.id.content)
    private var prompt: HostSheet? = null
    private var waiting: LynxCallback? = null
    private var role: HostCharacter? = null
    private var speech: VoiceChoice? = null
    private fun speechChoice() = VoiceChoice.saved(activity).takeIf {
        route.allowVoice(it.mode) && it.pack.installed(activity)
    }
    @Volatile private var runId = ""
    private var toolOffer: ServiceToolOffer? = null
    private var toolSession: AgentToolSession? = null
    private var eventVersion = 0L
    private var toolFuture: java.util.concurrent.CompletableFuture<JSONObject>? = null
    @Volatile private var current: HostChatCall? = null
    private var lastReply = ""
    private val recentLines = ArrayDeque<String>()
    private val transcript = ArrayDeque<String>()
    private val dictionaries by lazy { HostLexiconStore(activity, account) }
    private var actionCall: HostChatCall? = null
    private class Grant(val seat:String, val character:HostCharacter) {
        var remaining = 5
        val until = SystemClock.elapsedRealtime() + 180_000L
    }
    private val grants = mutableMapOf<String,Grant>()
    private var acting: String? = null
    private var controlBar: TextView? = null
    private val expire = Runnable { expireGrants() }
    private val agentContext = requireNotNull(when (activity) {
        is HostMiniappActivity -> activity.agentContext
        is MiniGameActivity -> activity.agentContext
        else -> null
    })
    private fun showReply(text: String) {
        when (activity) {
            is MiniGameActivity -> activity.showCompanionReply(text)
            is HostMiniappActivity -> activity.showCompanionReply(text)
        }
    }
    private val hide = Runnable { showReply("") }
    private fun dp(n: Int) = (activity.resources.displayMetrics.density*n).toInt()
    private fun visible() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        !activity.isFinishing && !activity.isDestroyed && agentContext.isCurrentPage()

    init {
        agentContext.bind(::send, ::cancelCurrent, ::stop)
        agentContext.onGameEvent = { event ->
            if (choices.getBoolean("$key/avatar",true)) avatar()?.reaction(event)
        }
    }

    fun request(op: String, text: String, cb: LynxCallback) {
        fun reject(code: String) {
            android.util.Log.w("GameCompanion", "request rejected: $code")
            HostCapabilityJson.error(cb, code, "陪玩请求未执行")
        }
        if (!agentContext.isCurrentPage()) return reject("inactive")
        when (op) {
            "stop" -> { disable(); stop() }
            "suspend" -> stop()
            "status" -> Unit
            // A delayed legacy priority change must not clear a newer snapshot/turn.
            "invalidate" -> if (!agentContext.usesContextEvents) {
                cancelLocalPrompt()
                invalidate()
            }
            "releaseSeat" -> {
                revoke(text)
                HostCapabilityJson.success(cb,JSONObject())
                return
            }
            "seatAction" -> {
                if (!visible() || waiting != null) return reject("busy")
                if (text.length > 17000) return reject("invalid_actions")
                val packet = runCatching { JSONObject(text) }.getOrNull() ?: return reject("invalid_actions")
                val handle = packet.optString("handle")
                val grant = grants[handle] ?: return reject("inactive")
                if (grant.remaining <= 0 || SystemClock.elapsedRealtime() >= grant.until) {
                    revoke(handle)
                    return reject("inactive")
                }
                val decision = runCatching { Decision.parse(packet.getJSONObject("decision").toString()) }
                    .getOrNull() ?: return reject("invalid_actions")
                if (local == null && !cloudDecisionFits(decision.input)) return reject("budget_exceeded")
                grant.remaining--
                acting = handle
                waiting = cb
                updateControls()
                decide(grant.character,decision,cb)
                return
            }
            "start", "restore", "act", "authorizeSeat" -> {
                val restoring = op == "restore"
                val remembered = choices.getString(key, null)
                val enabled = if (choices.contains("$key/enabled")) choices.getBoolean("$key/enabled", false) else null
                if (restoring && !route.restoreAllowed(enabled, role != null, grants.isNotEmpty())) {
                    HostCapabilityJson.success(cb, JSONObject().put("active", role != null))
                    return
                }
                val seat = if (op == "authorizeSeat") text else null
                if (seat != null && (!seat.matches(Regex("[a-zA-Z0-9_-]{1,40}")) ||
                    grants.size >= 4 || grants.values.any { it.seat == seat })) return reject("invalid_seat")
                val decision = if (op == "act") runCatching { Decision.parse(text) }.getOrNull()
                    ?: return reject("invalid_actions") else null
                if (decision != null && local == null && !cloudDecisionFits(decision.input)) return reject("budget_exceeded")
                if (!visible() || waiting != null) return reject("busy")
                waiting = cb
                val openingMenu = op == "start"
                val prepareModel = openingMenu && role == null
                Thread({
                    val result = runCatching {
                        // Selection remains accessible when the local model is missing.
                        if (prepareModel) local?.prepare()
                        route.cards({ owner -> savedRoleCards(activity, owner) }, openingMenu)
                    }
                    main.post {
                        if (waiting !== cb) return@post
                        val visible = visible()
                        if (waiting !== cb) return@post // Account invalidation may already have cancelled the prompt.
                        val cards = result.getOrNull()
                        if (visible && openingMenu && role != null && !cards.isNullOrEmpty() &&
                            cards.none { it.id == role?.id }) activate(cards.first(), choices.getBoolean("$key/audio",false))
                        val failure = result.exceptionOrNull() as? HostAgentTurnException
                        if (visible && failure != null) {
                            waiting = null
                            Toast.makeText(activity, failure.message, Toast.LENGTH_LONG).show()
                            HostCapabilityJson.error(cb, failure.code, failure.message.orEmpty())
                        } else if (!visible || cards.isNullOrEmpty()) {
                            waiting = null
                            if (visible && !restoring && cards != null) {
                                Toast.makeText(activity, "暂无可用角色，请先在聊天页添加角色", Toast.LENGTH_LONG).show()
                            }
                            reject("character_unavailable")
                        } else if (restoring) {
                            waiting = null
                            val selected = cards.firstOrNull { it.id == remembered } ?: cards.first()
                            activate(selected, choices.getBoolean("$key/audio", false))
                            if (remembered == null) display(if (local != null) "已开启本地陪玩 · 可在角色陪伴中关闭"
                                else "已开启云端陪玩 · 点左上角图标可关闭")
                            HostCapabilityJson.success(cb, JSONObject().put("active",role != null))
                        } else choose(cards, cb, decision, seat)
                    }
                }, "companion-roles").start()
                return
            }
            "event" -> {
                if (role == null || !visible()) return reject("inactive")
                if (text.isBlank() || text.length > 1800) return reject("invalid_event")
                val packet = if (text.startsWith("{")) runCatching { JSONObject(text) }.getOrNull() else null
                val receipt = if (packet?.optString("protocol") == "game.feedback.v1") {
                    val ttl = packet.optLong("ttlMs",0)
                    val promptText = packet.optString("prompt","")
                    if (ttl !in 1000L..30000L || promptText.isBlank()) return reject("invalid_event")
                    agentContext.emitLegacy(promptText, ttl)
                } else agentContext.emitLegacy(text, 20000L)
                when (receipt) {
                    AgentEventStatus.ACCEPTED -> Unit
                    AgentEventStatus.INACTIVE -> return reject("inactive")
                    else -> return reject("busy")
                }
            }
            else -> return reject("invalid_operation")
        }
        HostCapabilityJson.success(cb, JSONObject().put("active",role != null))
    }

    private fun clearTools() {
        runId = ""
        toolOffer?.cancel()
        toolOffer = null
        toolSession?.revoke()
        toolSession = null
    }

    private fun requestTools() {
        val run = java.util.UUID.randomUUID().toString()
        runId = run
        Thread({
            val offer = HostBootstrap.serviceTools?.offer(scope, run) { runId == run }
            main.post {
                if (runId != run || !visible()) {
                    offer?.cancel()
                } else if (offer == null) {
                    display("当前没有可用工具，继续文字陪玩")
                } else {
                    toolOffer = offer
                    HostServiceToolConsent.show(activity, offer) { session ->
                        if (runId == run && visible()) toolSession = session else session?.revoke()
                    }
                }
            }
        }, "companion-tools").start()
    }

    private fun activate(selected: HostCharacter, audio: Boolean) {
        clearTools()
        if (role?.id == selected.id) agentContext.clearDynamic()
        recentLines.clear()
        if (role?.id != selected.id) {
            (activity as? MiniGameActivity)?.setHelping(false)
            transcript.clear()
        }
        role = selected
        agentContext.setRole(selected.id, selected)
        onActiveChanged?.invoke()
        main.removeCallbacks(hide)
        hide.run()
        lastReply = ""
        avatar()?.bindRole(RoleLibrary(activity,account).visibleAvatar(selected.id))
        avatar()?.activate(true)
        if (choices.getBoolean("$key/avatar",true)) avatar()?.reaction("companion.start")
        speech = if (audio) speechChoice() else null
        choices.edit().putString(key, selected.id).putBoolean("$key/audio", audio)
            .putBoolean("$key/enabled", true).apply()
        attach()
    }

    private fun settings(cards: List<HostCharacter>, cb: LynxCallback) {
        val saved = choices.getString(key, null)
        val initial = role ?: cards.firstOrNull { it.id == saved } ?: cards.first()
        fun audio() = choices.getBoolean("$key/audio", false)
        val menu = CompanionMenu(activity, cards, initial, { role != null },
            enable = { enabled, card ->
                if (visible()) {
                    if (enabled && local != null && local.model == null)
                        Toast.makeText(activity, unavailableGameModel().message, Toast.LENGTH_LONG).show()
                    else if (enabled) activate(card, audio())
                    else {
                        disable()
                        deactivate()
                    }
                }
            },
            select = { card ->
                if (visible()) {
                    if (role != null) activate(card, audio())
                    else choices.edit().putString(key, card.id).putBoolean("$key/enabled", false).apply()
                }
            },
            voiceAvailable = speechChoice() != null,
            voice = ::audio,
            setVoice = { enabled ->
                choices.edit().putBoolean("$key/audio", enabled).apply()
                speech = if (enabled) speechChoice() else null
                if (enabled) speech?.let(voice::prewarm) else voice.stop()
            },
            reactions = { choices.getBoolean("$key/avatar", true) },
            setReactions = { choices.edit().putBoolean("$key/avatar", it).apply() },
            account = account,
            chat = {
                val selected = role ?: return@CompanionMenu
                val recent = transcript.joinToString("\n\n")
                val panel = this
                Thread({
                    val savedReplies = runCatching {
                        HostChatStore.get(activity).history(account, HostChatLimits.scopeForApp(appId), selected.id, 120)
                            .filter { it.role == "assistant" }
                            .joinToString("\n\n") { "${selected.name} · ${it.content}" }
                    }
                    main.post {
                        if (!panel.sheet.isShowing || !visible() || selected !== role) return@post
                        val lines = buildList {
                            if (recent.isNotEmpty()) add("本次陪玩\n$recent")
                            val saved = savedReplies.getOrNull()
                            if (!saved.isNullOrEmpty()) add("应用内角色回复\n$saved")
                            if (savedReplies.isFailure) add("暂时无法读取应用内角色回复")
                        }
                        panel.showHistory(lines.joinToString("\n\n").ifEmpty { "本次陪伴暂无回复" })
                    }
                }, "companion-history").start()
            },
            disclosure = if (local == null) "开启后在前台向云端角色发送应用事件和状态，关闭后隐藏 Live2D" else null,
            extra = {
                val game = activity as? MiniGameActivity
                card {
                    if (game != null && (game.canChooseStep || game.autoPlay)) {
                        toggle("让角色操作", "持续选择游戏提供的动作，切到后台或更换角色后停止", game.autoPlay) {
                            game.setHelping(it)
                        }
                    }
                    if (local == null && HostBootstrap.serviceTools != null) {
                        row("使用服务工具", "仅本次陪伴有效，逐项授权后将结果发给云端角色") {
                            clearTools()
                            requestTools()
                        }
                    }
                }
                if (local != null) note("本机推理 · ${local.model}。仅在前台回应应用事件，每分钟最多 8 次。")
                else note("仅在前台将应用提供的事件和状态发给云端角色，每分钟最多 8 次。")
            })
        val sheet = menu.sheet
        prompt = sheet
        val cleanup = sheet.onClosed
        sheet.onClosed = {
            cleanup?.invoke()
            if (prompt === sheet && waiting === cb) {
                waiting = null
                prompt = null
                val result = JSONObject().put("active", role != null)
                HostCapabilityJson.success(cb, result)
            }
        }
        sheet.show()
    }

    private fun choose(cards: List<HostCharacter>, cb: LynxCallback, decision: Decision?, seat: String?) {
        if (decision == null && seat == null) return settings(cards, cb)
        val sheet = HostSheet(activity, HostTheme(activity),
            if (seat != null) "授权角色操作席位" else "让角色选择一步", title)
        prompt = sheet
        val saved = role?.id ?: choices.getString(key, null)
        val selected = sheet.choice("角色", cards.map { it.name }, cards.indexOfFirst { it.id == saved }.coerceAtLeast(0))
        when {
            seat != null && local != null -> sheet.note("由本机模型选择席位 $seat 的操作。最多 5 次，3 分钟内有效。点击收回或离开页面即停止。")
            seat != null -> sheet.note("将席位 $seat 的观察和候选操作发送给云端角色，自动执行选择。最多 5 次，3 分钟内有效。点击收回或离开页面即停止。")
            decision != null && local != null -> sheet.note("由本机模型选择一步，仅执行一次。可选操作：${decision.labels}")
            decision != null -> sheet.note("将当前局面和合法操作发送给云端角色，仅执行一次。可选操作：${decision.labels}")
        }
        sheet.onClosed = { if (prompt === sheet && waiting === cb) cancelPrompt() }
        sheet.action("取消") { sheet.dismiss() }
        sheet.action(if (seat != null) "授权操作" else "选择一步", primary = true) {
            if (waiting !== cb || !visible()) return@action
            val card = cards[selected()]
            prompt = null
            sheet.dismiss()
            if (seat != null) {
                val handle = java.util.UUID.randomUUID().toString()
                grants[handle] = Grant(seat, card)
                waiting = null
                updateControls()
                HostCapabilityJson.success(cb, JSONObject().put("handle", handle).put("limit", 5))
            } else decide(card, requireNotNull(decision), cb)
        }
        sheet.show()
    }

    private fun revoke(handle:String) {
        grants.remove(handle)
        if (acting == handle) cancelPrompt()
        updateControls()
    }

    private fun expireGrants() {
        val now = SystemClock.elapsedRealtime()
        grants.filterValues { it.until <= now }.keys.toList().forEach { revoke(it) }
        updateControls()
    }

    private fun updateControls() {
        main.removeCallbacks(expire)
        if (grants.isEmpty()) {
            controlBar?.let { content.removeView(it) }
            controlBar = null
            return
        }
        if (controlBar == null) {
            controlBar = TextView(activity).apply {
                setTextColor(android.graphics.Color.WHITE)
                setBackgroundColor(0xf0204560.toInt())
                setPadding(dp(10),dp(10),dp(10),dp(10))
                setOnClickListener { grants.keys.toList().forEach { revoke(it) } }
                addNotice(this, 20)
            }
        }
        val label = if (grants.size == 1) grants.values.first().character.name.take(6) else "${grants.size} 席"
        controlBar?.text = "$label · 余 ${grants.values.sumOf { it.remaining }} 次 · 收回"
        main.postDelayed(expire, (grants.values.minOf { it.until } - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
    }

    private fun addNotice(view: TextView, offset: Int) {
        if (viewport != null) {
            content.addView(view, LinearLayout.LayoutParams(-2, -2))
        } else {
            content.addView(view, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(offset)
            })
        }
    }

    private fun attach() {
        local?.prewarm()
        speech?.let(voice::prewarm)
        voice.problemListener = { if (role != null) display("语音暂不可用，继续文字陪玩") }
    }

    private fun display(text: String) {
        showReply(text)
        main.removeCallbacks(hide)
        main.postDelayed(hide, (text.length * 300L).coerceIn(6000L, 24000L))
    }

    private class Decision(val input: String, val ids: Set<String>, val labels: String) {
        companion object {
            fun parse(input: String): Decision {
                require(input.toByteArray().size <= 16384)
                val root = JSONObject(input)
                require(root.keys().asSequence().all { it == "observation" || it == "actions" })
                require(root.getString("observation").isNotBlank())
                val choices = root.getJSONArray("actions")
                require(choices.length() in 1..12)
                val ids = mutableSetOf<String>()
                val labels = (0 until choices.length()).map {
                    val option = choices.getJSONObject(it)
                    require(option.keys().asSequence().all { it == "id" || it == "label" })
                    val id = option.getString("id")
                    require(id.matches(Regex("[A-Za-z0-9_-]{1,40}")) && ids.add(id))
                    option.getString("label").also { label -> require(label.isNotBlank() && label.length <= 50) }
                }
                return Decision(input, ids, labels.joinToString("、"))
            }
        }
    }

    // Only the foreground Godot host can enter this path. Public bridge calls
    // still go through their own single-use or seat authorization.
    fun help(state: JSONObject, cb: LynxCallback) {
        val selected = role
        val game = activity as? GodotGameActivity
        val decision = runCatching { Decision.parse(godotDecisionInput(state)) }.getOrNull()
        if (game?.autoPlay != true || local !is GameInference || selected == null ||
            !visible() || waiting != null || decision == null || !state.optBoolean("paused")) {
            HostCapabilityJson.error(cb, "inactive", "当前无法操作")
            return
        }
        waiting = cb
        decide(selected, decision, cb)
    }

    fun recordAction(label: String) {
        val selected = role ?: return
        transcript.addLast("${selected.name} · 选择了「$label」")
        if (transcript.size > 60) transcript.removeFirst()
    }

    private fun decide(selected: HostCharacter, decision: Decision, cb: LynxCallback) {
        val call = HostChatCall()
        actionCall = call
        val ballot = if (local is GameInference) GodotBallot(JSONObject(decision.input)) else null
        val frame = AgentFrame(agentContext.freeze().config, emptyMap(), emptyList(), ballot?.input ?: decision.input)
        Thread({
            val result = runCatching {
                val profile = PromptRole.load(activity, account, selected)
                val prompt = compose(profile, PromptTask.DECISION, frame.copy(config = search.game(frame.config, title, call)))
                generate(prompt.copy(choiceCount = ballot?.count ?: 0), call) {
                    authorization.run(call) { token ->
                        api.chat(token, selected.id, listOf(HostChatMessagePayload("user", decision.input)),
                            PromptTask.DECISION.instruction, call, systemPrompt = profile.override,
                            agentContext = prompt.context).trim()
                    }
                }
            }
            val id = result.getOrNull()?.let { if (ballot == null) it else ballot.resolve(it.trim()) }
            main.post {
                if (actionCall !== call || waiting !== cb) return@post
                actionCall = null
                waiting = null
                val handle = acting
                acting = null
                val grant = grants[handle]
                val valid = handle == null || (grant != null && SystemClock.elapsedRealtime() < grant.until)
                if (handle != null && (grant?.remaining == 0 || !valid)) revoke(handle)
                if (valid && visible() && id != null && id in decision.ids)
                    HostCapabilityJson.success(cb, JSONObject().put("actionId",id))
                else {
                    val reason = when (val failure = result.exceptionOrNull()) {
                        is HostApiException -> "HTTP ${failure.status}"
                        null -> if (valid) "invalid choice" else "expired"
                        else -> failure.javaClass.simpleName
                    }
                    android.util.Log.w("GameCompanion", "decision failed: $reason")
                    val error = result.exceptionOrNull() as? HostAgentTurnException
                    HostCapabilityJson.error(cb, error?.code ?: "invalid_choice", error?.message ?: "未获得合法操作")
                }
            }
        }, "game-decision").start()
    }

    fun cancelLocalPrompt() {
        if (local != null && waiting != null) cancelPrompt()
    }

    private fun cancelPrompt() {
        acting = null
        actionCall?.cancel()
        actionCall = null
        waiting?.let { HostCapabilityJson.error(it,"cancelled","已取消") }
        waiting = null
        prompt?.dismiss()
        prompt = null
    }

    private fun invalidate() = agentContext.clearDynamic()

    private fun cancelCurrent() {
        lastReply = ""
        current?.cancel()
        current = null
        toolFuture?.cancel(false)
        toolFuture = null
        main.removeCallbacks(hide)
        hide.run()
        voice.stop()
    }

    private fun generate(prompt: HostPromptInput, call: HostChatCall, cloud: () -> String): String {
        return RigGameExchange(prompt, call) { route.generate(it, call, cloud) }.run()
    }

    private fun compose(role: PromptRole, task: PromptTask, frame: AgentFrame): HostPromptInput {
        val budget = if (local == null) HostPromptComposer.CLOUD else HostPromptComposer.LOCAL_BUDGET
        return HostPromptComposer.compose(role, task, frame, budget).also {
            if (BuildConfig.DEBUG && it.omitted.isNotEmpty()) android.util.Log.d("GameCompanion", "omitted=${it.omitted}")
        }
    }

    private fun send(turn: AgentContextTurn) {
        val selected = requireNotNull(role)
        val frame = turn.frame
        val event = requireNotNull(frame.event)
        val deadline = turn.deadlineMs
        val recent = recentLines.toList()
        val previous = lastReply
        val started = SystemClock.elapsedRealtime()
        if (started >= deadline) {
            agentContext.complete(turn)
            return
        }
        val call = HostChatCall()
        current = call
        val session = toolSession?.takeUnless { it.revoked || local != null }
        val pageTurn=if(local!=null) pageTools?.invoke() else null
        val contextEvent = turn.contextEvent
        // Advice requests need a direct answer even when the event matches a generic cheer
        // or the correct advice is unchanged since the player's previous question.
        val tips = if (contextEvent && local != null && activity is MiniGameActivity && pageTurn == null)
            GameTips.from(frame.snapshot) else null
        val advice = tips != null
        val version = ++eventVersion
        val reaction = if (local == null && choices.getBoolean("$key/avatar",true) &&
            RoleLibrary(activity, account).liveEnabled(selected.id))
            avatar()?.agentTurn(account,avatarRelease,version,deadline) else null
        fun live() = current === call && !call.isCancelled && SystemClock.elapsedRealtime() < deadline
        Thread({
            var silent = false
            var fallback: ((String) -> String)? = null
            var textOnly = false
            val result = runCatching {
                check(live())
                val profile = PromptRole.load(activity, account, selected)
                if (tips != null) {
                    val choice = generate(tips.prompt(profile), call) { error("Local game tips cannot leave the device") }
                    return@runCatching tips.resolve(choice)
                }
                val prompt = compose(profile, if (session == null) PromptTask.COMPANION else PromptTask.TOOL,
                    frame.copy(config = search.game(frame.config, title, call)))
                val context = prompt.context ?: if (contextEvent) JSONObject() else null
                val answer = session?.let {
                    HostAgentToolTurn(it, { body ->
                        rigStructuredTurn(body.optString("event", event), call) {
                            authorization.run(call) { token ->
                                check(live() && !it.revoked)
                                api.characterToolTurn(token, body, call, deadline - SystemClock.elapsedRealtime())
                            }
                        }
                    }, SystemClock::elapsedRealtime, ::live, { pending ->
                        main.post {
                            if (current === call) toolFuture = pending else pending?.cancel(false)
                        }
                    }).run(selected.id, event, version, deadline, profile.override, context)
                }
                textOnly = answer == null
                // A tool response owns its protocol. Apply the dictionary only
                // after tools have declined the event, on either text transport.
                if (answer != null) return@runCatching answer.take(80)
                val dictionary = if (advice) null else dictionaries.active()
                val plan = dictionary?.plan(event, profile.override ?: profile.persona, recent)
                if (plan?.immediate != null) {
                    silent = plan.immediate.isEmpty()
                    textOnly = false
                    return@runCatching plan.immediate
                }
                if (dictionary != null && plan != null) {
                    fallback = { line -> dictionary.finish(plan, line, recent) }
                }
                val enhanced = if (pageTurn!=null) prompt.copy(
                    system=prompt.system+"\n"+pageTurn.instruction,
                    user=prompt.user+"\n页面工具："+pageTurn.definitions
                ) else if (plan == null) prompt else prompt.copy(system = prompt.system + "\n" + plan.hint)
                val scene = listOfNotNull(PromptTask.COMPANION.instruction, plan?.hint, reaction?.prompt).joinToString("\n")
                try {
                    generate(enhanced, call) {
                        authorization.run(call) { token ->
                            check(live())
                            api.chat(token, selected.id, buildList {
                                if (previous.isNotEmpty()) add(HostChatMessagePayload("assistant", previous))
                                add(HostChatMessagePayload("user", event))
                            }, scene, call, systemPrompt = profile.override, agentContext = context).trim()
                        }
                    }
                } catch (e: HostAgentTurnException) {
                    if (local == null || plan == null || e.code != "budget_exceeded" || !live()) throw e
                    generate(prompt, call) { error("Expected local companion") }
                }
            }
            val raw = result.getOrNull()
            main.post {
                if (current !== call || !agentContext.complete(turn)) return@post
                current = null
                toolFuture = null
                if (!textOnly && session?.revoked == true) return@post
                if (!visible() || role !== selected || SystemClock.elapsedRealtime() >= deadline) return@post
                if (silent) return@post
                if(raw!=null && pageTurn?.consume(raw) { value ->
                    if(visible() && role===selected && eventVersion==version)
                        display(if(value.has("error")) "页面操作未完成" else "页面操作已完成")
                }==true) return@post
                val spoken = if (textOnly && reaction != null && raw != null) reaction.finish(raw) else raw
                val filtered = spoken?.let { fallback?.invoke(it) ?: it }
                val reply = if (local != null && !filtered.isNullOrBlank())
                    turn.localReply(filtered).ifBlank { return@post } else filtered?.take(80)
                if (reply.isNullOrBlank()) display((result.exceptionOrNull() as? HostAgentTurnException)?.message
                    ?: if (local != null) "本地模型回复失败，请检查模型或稍后重试" else "这次没连上角色，继续游戏吧")
                else {
                    if (!advice && reply == lastReply) return@post
                    // A later text-only request must not carry prior tool data after revocation.
                    lastReply = if (session == null) reply else ""
                    if (session == null) {
                        recentLines.addLast(reply)
                        if (recentLines.size > 30) recentLines.removeFirst()
                    }
                    android.util.Log.d("GameCompanion","textMs=${SystemClock.elapsedRealtime()-started} voice=${speech != null}")
                    if (choices.getBoolean("$key/avatar",true)) {
                        val handled = avatar()?.reaction("companion.reply",reply) == true
                        if (!handled && local != null) avatar()?.sdk("playMotion","nod")
                    }
                    transcript.addLast("${selected.name} · $reply")
                    if (transcript.size > 60) transcript.removeFirst()
                    display(reply)
                    speech?.let { if (!localSpeechBusy()) voice.speak(reply, it) }
                }
            }
        }, "companion-turn").start()
    }

    fun stop() {
        cancelPrompt()
        deactivate()
    }

    private fun deactivate() {
        (activity as? MiniGameActivity)?.setHelping(false)
        avatar()?.activate(false)
        recentLines.clear()
        transcript.clear()
        grants.clear()
        updateControls()
        role = null
        agentContext.setRole(null)
        onActiveChanged?.invoke()
        clearTools()
        invalidate()
        lastReply = ""
        main.removeCallbacks(hide)
        hide.run()
        speech = null
        voice.problemListener = null
        voice.shutdown()
    }
}

/** In a tall window, reserve space for native feedback above both Lynx and its menu.
 * Measure against the actual window, including split screen and display cutouts. */
internal class GameViewport(context: android.content.Context, private val page: View) : FrameLayout(context) {
    val notices = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }

    init {
        addView(page, LayoutParams(-1, -1))
        addView(notices, LayoutParams(-1, -2))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val height = MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom
        val portrait = height > width
        val docked = portrait && notices.childCount > 0
        if (docked) {
            notices.measure(MeasureSpec.makeMeasureSpec(width.coerceAtLeast(0), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height / 3, MeasureSpec.AT_MOST))
        }
        (page.layoutParams as LayoutParams).topMargin =
            if (docked) notices.measuredHeight else 0
        (notices.layoutParams as LayoutParams).height = if (docked) notices.measuredHeight else -2
        (notices.layoutParams as LayoutParams).topMargin =
            if (portrait) 0 else (20 * resources.displayMetrics.density).toInt()
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

// Leave the buddy and both capsule actions reachable in either orientation.
internal fun companionSlot(theme: HostTheme) = FrameLayout.LayoutParams(-1, -1).apply {
    marginStart = theme.dp(if (BuildConfig.RUNTIME_OVERLAY) 12 else COMPANION_WIDTH_DP + 12)
    marginEnd = theme.dp(if (BuildConfig.RUNTIME_OVERLAY) 160 else 112)
}

internal class CompanionNotice(context: android.content.Context) : TextView(context) {
    init {
        setTextColor(android.graphics.Color.WHITE)
        textSize = 14f
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setSingleLine(true)
        ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
        marqueeRepeatLimit = -1
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        val inset = (8 * resources.displayMetrics.density).toInt()
        setPadding(inset, 0, inset, 0)
        background = android.graphics.drawable.InsetDrawable(android.graphics.drawable.GradientDrawable().apply {
            setColor(0xee242335.toInt())
            cornerRadius = inset * 2f
        }, 0, inset, 0, inset)
        visibility = INVISIBLE
    }

    fun showReply(reply: String) {
        isSelected = false
        text = reply
        visibility = if (reply.isEmpty()) INVISIBLE else VISIBLE
        isSelected = reply.isNotEmpty()
    }
}

internal class CompanionBudget {
    private var next = 0L
    fun accept(now: Long): Boolean {
        if (now < next) return false
        next = now + 8_000
        return true
    }
}

// Serialize refresh, never network inference. A 401 is rejected before
// inference, so the one retry remains part of the same seat operation.
internal class GameAuthorization(
    private val account: String,
    private val session: (String?) -> HostSession,
    private val currentAccount: () -> String?,
) {
    private companion object {
        val refreshLock = Any()
    }

    fun <T> run(call: HostChatCall? = null, request: (String) -> T): T {
        fun checkOwner() {
            if (call?.isCancelled == true) throw HostChatCancelledException()
            if (currentAccount() != account) throw HostAuthMissingException()
        }
        fun token(rejected: String?): String = synchronized(refreshLock) {
            checkOwner()
            val fresh = session(rejected)
            if (fresh.userId != account) throw HostAuthMissingException()
            checkOwner()
            fresh.accessToken
        }
        val first = token(null)
        val result = try {
            request(first)
        } catch (failure: HostApiException) {
            if (failure.status != 401) throw failure
            request(token(first))
        }
        checkOwner()
        return result
    }
}
