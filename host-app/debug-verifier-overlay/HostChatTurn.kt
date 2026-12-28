package __PACKAGE__

import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * Native, user-mediated character turn. A miniapp opens it through the host bridge, the
 * user picks a character and confirms the scenario, and only that single reply string is
 * handed back. Personas, tokens and the local transcript stay in the host.
 */
internal object HostChat {
    private val main = Handler(Looper.getMainLooper())
    private var active: HostChatHandle? = null

    /**
     * @param scenario visible scene text supplied by the miniapp; used as this turn's user
     *   action and never persisted by JS.
     * @param accessToken optional ticket-scoped bearer from the trusted host activity. When
     *   present, storage is never read or written for auth and no refresh can happen.
     * @param onResult always on the main thread, exactly once. Success carries only this
     *   turn's reply. HostChatCancelledException means the user dismissed the turn, a newer
     *   turn superseded it, or the activity was destroyed. Other failures use
     *   [HostChatException] with a stable code.
     */
    fun open(
        activity: ComponentActivity,
        userId: String,
        appId: String,
        releaseId: String,
        scenario: String,
        accessToken: String? = null,
        onResult: (Result<String>) -> Unit,
    ): HostChatHandle {
        val handle = HostChatHandle()
        val launch = {
            val previous = active
            active = null
            previous?.cancel()
            if (activity.isFinishing || activity.isDestroyed) {
                handle.deliver(
                    Result.failure(HostChatCancelledException()),
                    onResult,
                )
            } else {
                startTurn(activity, handle, userId, appId, scenario, accessToken, onResult)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) launch() else main.post(launch)
        return handle
    }

    private fun startTurn(
        activity: ComponentActivity,
        handle: HostChatHandle,
        userId: String,
        appId: String,
        scenario: String,
        accessToken: String?,
        onResult: (Result<String>) -> Unit,
    ) {
        val invalid = runCatching { HostChatLimits.requireText(tr(R.string.host_scene_alt), scenario) }.exceptionOrNull()
        if (invalid != null) {
            handle.deliver(Result.failure(invalid), onResult)
            return
        }
        val service = try {
            serviceFor(activity, userId, accessToken)
        } catch (failure: HostChatException) {
            handle.deliver(Result.failure(failure), onResult)
            return
        }
        val sheet = HostChatTurnSheet(
            activity = activity,
            theme = HostTheme(activity),
            service = service,
            userId = userId,
            scope = HostChatLimits.scopeForApp(appId),
            scenario = scenario,
            onResult = onResult,
            onFinished = {
                if (active === handle) active = null
            },
        )
        active = handle
        sheet.show()
        handle.attach { sheet.cancel() }
    }

    private fun serviceFor(
        activity: ComponentActivity,
        userId: String,
        accessToken: String?,
    ): HostChatService {
        val releaseOrigin = hostClientConfig.releaseOrigin
        if (releaseOrigin == null) {
            throw HostChatException("unconfigured", tr(R.string.host_chatturn_chat_service_unavailable))
        }
        if (!accessToken.isNullOrBlank()) {
            return HostChatService(
                context = activity,
                api = HostApiClient(releaseOrigin),
                auth = null,
                refreshAuth = false,
                fixedAccessToken = accessToken,
                boundUserId = userId,
            )
        }
        val authOrigin = hostClientConfig.authOrigin
        if (authOrigin == null || hostClientConfig.authKey.isEmpty()) {
            throw HostChatException("unconfigured", tr(R.string.host_chatturn_chat_service_unavailable))
        }
        val auth = HostAuthClient(
            authOrigin,
            hostClientConfig.authKey,
            HostSessionStore(activity),
        )
        return HostChatService(activity, HostApiClient(releaseOrigin), auth, refreshAuth = false)
    }
}

/** Cancellation handle. Dismissing the reply keeps working after the turn settled. */
internal class HostChatHandle {
    private val lock = Any()
    private var cancelRequested = false
    private var cancelInvoked = false
    private var callbackDelivered = false
    private var action: (() -> Unit)? = null

    internal fun attach(cancelAction: () -> Unit) {
        val invokeNow = synchronized(lock) {
            when {
                !cancelRequested -> {
                    action = cancelAction
                    false
                }

                cancelInvoked -> false

                else -> {
                    cancelInvoked = true
                    action = null
                    true
                }
            }
        }
        if (invokeNow) cancelAction()
    }

    fun cancel() {
        val pending = synchronized(lock) {
            cancelRequested = true
            if (cancelInvoked) return@synchronized null
            val next = action ?: return@synchronized null
            cancelInvoked = true
            action = null
            next
        }
        pending?.invoke()
    }

    internal fun deliver(result: Result<String>, callback: (Result<String>) -> Unit) {
        val deliver = synchronized(lock) {
            if (callbackDelivered) {
                false
            } else {
                callbackDelivered = true
                true
            }
        }
        if (deliver) callback(result)
    }
}

/**
 * One confirmed turn in a host sheet. The active role and the scene this turn will use stay
 * visible; older turns are folded away as secondary context, and the single send action stays
 * pinned in the footer until the reply arrives.
 */
private class HostChatTurnSheet(
    private val activity: ComponentActivity,
    private val theme: HostTheme,
    private val service: HostChatService,
    private val userId: String,
    private val scope: String,
    private val scenario: String,
    private val onResult: (Result<String>) -> Unit,
    private val onFinished: () -> Unit,
) {
    private val sheet = HostSheet(
        activity = activity,
        theme = theme,
        title = tr(R.string.host_chatturn_character_chat),
        subtitle = tr(R.string.host_chatturn_confirm_before_sending_history_stays),
    )

    private val progress = ProgressBar(
        activity,
        null,
        android.R.attr.progressBarStyleHorizontal,
    ).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(theme.accent)
        visibility = View.GONE
    }

    private val roleInitial = theme.text(17f, theme.accent, medium = true).apply {
        gravity = Gravity.CENTER
        background = theme.rounded(theme.withAlpha(theme.accent, 0.12f), 24f)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val roleName = theme.text(18f, theme.onSurface, medium = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val roleDetail = theme.caption("").apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val roleCopy = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(roleName)
        theme.addRow(this, roleDetail, 3)
    }
    private val changeRole = theme.textButton(tr(R.string.host_chatturn_change), theme.accent).apply {
        contentDescription = tr(R.string.host_chatturn_change_character)
        setOnClickListener { togglePicker() }
    }
    private val roleRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(roleInitial, LinearLayout.LayoutParams(theme.dp(48), theme.dp(48)))
        addView(
            roleCopy,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = theme.dp(12)
            },
        )
        addView(
            changeRole,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = theme.dp(4) },
        )
    }

    private val pickerItems = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val pickerScroll = HorizontalScrollView(activity).apply {
        isHorizontalScrollBarEnabled = false
        clipToPadding = false
        addView(
            pickerItems,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        visibility = View.GONE
    }

    private val status = theme.text(14f, theme.error).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setLineSpacing(0f, 1.15f)
        visibility = View.GONE
    }

    private val sceneLabel = theme.fieldLabel(tr(R.string.host_current_scene)).apply {
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val sceneText = theme.body("").apply {
        text = scenario.ifBlank { tr(R.string.host_chatturn_no_scene_provided) }
        textSize = 15f
        setLineSpacing(0f, 1.25f)
        maxLines = SCENE_COLLAPSED_LINES
        ellipsize = TextUtils.TruncateAt.END
    }
    private val sceneToggle = theme.textButton(tr(R.string.host_chatturn_show_more), theme.onSurfaceVariant).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(theme.dp(2), 0, 0, 0)
        visibility = View.GONE
        setOnClickListener {
            sceneExpanded = !sceneExpanded
            renderScene()
        }
    }
    private val sceneCard = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = theme.rounded(theme.surfaceContainer, 16f)
        setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12))
        addView(sceneText)
        addView(
            sceneToggle,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = theme.dp(2) },
        )
    }

    private val contextLabel = theme.fieldLabel(tr(R.string.host_chatturn_context)).apply {
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val contextSummary = theme.caption("").apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val contextToggle = theme.textButton(tr(R.string.host_chatturn_expand), theme.onSurfaceVariant).apply {
        setOnClickListener { toggleContext() }
    }
    private val contextHeader = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            contextLabel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            contextSummary,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = theme.dp(10)
            },
        )
        addView(
            contextToggle,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }
    private val contextList = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    private val contextSection = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(contextHeader)
        theme.addRow(this, contextList, 4)
    }

    private val replyLabel = theme.text(13f, theme.accent, medium = true).apply {
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val replyText = theme.body("").apply {
        textSize = 16f
        setLineSpacing(0f, 1.25f)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val replyCard = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = theme.rounded(theme.withAlpha(theme.accent, 0.08f), 16f)
        setPadding(theme.dp(14), theme.dp(14), theme.dp(14), theme.dp(14))
        addView(replyText)
    }
    private val replySection = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(replyLabel)
        theme.addRow(this, replyCard, 5)
    }

    private lateinit var secondaryAction: Button
    private lateinit var primaryAction: Button

    private var characters: List<HostCharacter>? = null
    private var selected: HostCharacter? = null
    private var history: List<HostChatMessage> = emptyList()
    private var loading = true
    private var loadingHistory = false
    private var sending = false
    private var loadError: String? = null
    private var sendError: String? = null
    private var notice: String? = null
    private var reply: String? = null
    private var streamingReply = ""
    private var activeCall: HostChatCall? = null
    private var turnVersion = 0
    private var voiceEnabled = true
    private var pickerOpen = false
    private var contextExpanded = false
    private var sceneExpanded = false
    private var sceneOverflow = false
    private var pickerKey: String? = null
    private var closed = false
    private var settled = false
    private var selectionVersion = 0
    private val worker = Handler(Looper.getMainLooper())

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_DESTROY) cancel()
    }

    init {
        sheet.body.apply {
            addView(
                progress,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    theme.dp(3),
                ).apply { topMargin = theme.dp(10) },
            )
            theme.addRow(this, roleRow, 6)
            theme.addRow(this, pickerScroll, 10)
            theme.addRow(this, status, 12)
            theme.addRow(this, sceneLabel, 22)
            theme.addRow(this, sceneCard, 8)
            theme.addRow(this, contextSection, 18)
            theme.addRow(this, replySection, 20)
        }
        secondaryAction = sheet.action(tr(R.string.host_cancel), primary = false) { cancel() }
        primaryAction = sheet.action(tr(R.string.host_chatturn_send_turn), primary = true) { onPrimaryAction() }
        primaryAction.contentDescription = tr(R.string.host_chatturn_send_turn)
        sheet.onClosed = { finishClosed() }

        service.voice.problemListener = { message ->
            worker.post {
                if (!closed) {
                    notice = message
                    render()
                }
            }
        }
        activity.lifecycle.addObserver(lifecycleObserver)
    }

    fun show() {
        try {
            sheet.show()
        } catch (_: Exception) {
            finishClosed()
            return
        }
        render()
        loadCharacters()
        sceneText.post {
            if (!closed) updateSceneOverflow()
        }
    }

    /** Safe from any thread; the host bridge may cancel from the miniapp thread. */
    fun cancel() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            worker.post { cancel() }
            return
        }
        if (closed) return
        turnVersion++
        activeCall?.cancel()
        activeCall = null
        if (sheet.isShowing) {
            runCatching { sheet.dismiss() }
            finishClosed()
        } else {
            finishClosed()
        }
    }

    private fun loadCharacters() {
        if (closed) return
        selectionVersion++
        loading = true
        loadingHistory = false
        pickerOpen = false
        contextExpanded = false
        loadError = null
        sendError = null
        notice = null
        streamingReply = ""
        render()
        Thread({
            val result = runCatching {
                service.requireAccount(userId)
                savedRoleCards(activity, userId).hostedRoles()
            }
            worker.post {
                if (closed) return@post
                loading = false
                result.onSuccess { cards ->
                    characters = cards
                    if (cards.isEmpty()) {
                        selected = null
                        loadError = tr(R.string.host_chatturn_no_characters_available)
                    } else {
                        val saved = runCatching {
                            service.selectedCharacter(userId, scope)
                        }.getOrNull()
                        val preferred = cards.firstOrNull { it.id == saved }
                            ?: cards.first()
                        selected = preferred
                        history = runCatching {
                            service.history(userId, scope, preferred.id)
                        }.getOrDefault(emptyList())
                        voiceEnabled = runCatching {
                            service.voiceEnabled(userId, scope)
                        }.getOrDefault(true)
                    }
                }.onFailure { failure ->
                    characters = null
                    selected = null
                    loadError = describe(failure)
                }
                render()
                if (loadError != null) scrollToStatus()
            }
        }, "host-chat-characters").apply { isDaemon = true }.start()
    }

    private fun select(character: HostCharacter) {
        if (sending || reply != null || loading) return
        pickerOpen = false
        if (character.id == selected?.id) {
            render()
            return
        }
        selected = character
        history = emptyList()
        loadingHistory = true
        sendError = null
        notice = null
        streamingReply = ""
        contextExpanded = false
        val version = ++selectionVersion
        render()
        Thread({
            val loaded = runCatching {
                service.history(userId, scope, character.id)
            }.getOrDefault(emptyList())
            worker.post {
                if (closed || version != selectionVersion) return@post
                history = loaded
                loadingHistory = false
                render()
            }
        }, "host-chat-history").apply { isDaemon = true }.start()
    }

    private fun togglePicker() {
        if (sending || reply != null || loading) return
        pickerOpen = !pickerOpen
        renderRole()
        renderPicker()
        if (pickerOpen) {
            pickerScroll.announceForAccessibility(tr(R.string.host_chatturn_choose_a_character))
            pickerScroll.post { if (!closed) scrollPickerToSelected() }
        }
    }

    private fun scrollPickerToSelected() {
        val index = characters?.indexOfFirst { it.id == selected?.id } ?: -1
        if (index < 0) return
        val child = pickerItems.getChildAt(index) ?: return
        pickerScroll.smoothScrollTo((child.left - theme.dp(8)).coerceAtLeast(0), 0)
    }

    private fun toggleContext() {
        if (loadingHistory) return
        contextExpanded = !contextExpanded
        renderContext()
    }

    private fun onPrimaryAction() {
        val cards = characters
        when {
            reply != null -> finishSuccessfully()
            sending || loading -> Unit
            cards == null || cards.isEmpty() || selected == null ->
                loadCharacters()
            loadingHistory -> Unit
            else -> confirm()
        }
    }

    private fun confirm() {
        if (sending || closed || reply != null || loading || loadingHistory) return
        val character = selected ?: return
        val scenarioText = scenario.trim()
        if (scenarioText.isEmpty()) {
            sendError = tr(R.string.host_chatturn_a_scene_is_required)
            render()
            return
        }
        sending = true
        sendError = null
        notice = null
        pickerOpen = false
        streamingReply = ""
        val version = ++turnVersion
        val call = HostChatCall()
        activeCall = call
        render()
        val page = when (activity) {
            is HostMiniappActivity -> activity.agentContext
            is MiniGameActivity -> activity.agentContext
            else -> null
        }
        fun launch(frame: AgentFrame?) {
            if (closed || version != turnVersion || !sending) return
            if (page != null && frame == null) {
                sending = false
                activeCall = null
                render()
                return
            }
            Thread({
                val result = runCatching {
                    service.selectCharacter(userId, scope, character.id)
                    service.send(
                        account = userId,
                        scope = scope,
                        character = character,
                        scenario = "",
                        userText = scenarioText,
                        frame = frame,
                        call = call,
                        onDelta = { chunk ->
                            worker.post {
                                if (closed || version != turnVersion || !sending) return@post
                                if (streamingReply.isEmpty()) {
                                    streamingReply = chunk
                                    reply = null
                                    renderReply()
                                    scrollToReply()
                                } else {
                                    streamingReply += chunk
                                    updateStreamingReply()
                                }
                            }
                        },
                    )
                }
                worker.post {
                    if (closed || version != turnVersion) return@post
                    sending = false
                    activeCall = null
                    result.onSuccess { text ->
                        streamingReply = ""
                        reply = text
                        history = runCatching {
                            service.history(userId, scope, character.id)
                        }.getOrDefault(history)
                        if (voiceEnabled) {
                            service.voice.speak(text, VoiceChoice.saved(activity))
                        }
                        render()
                        deliverSuccess(text)
                        scrollToReply()
                    }.onFailure { failure ->
                        if (failure is HostChatCancelledException) {
                            streamingReply = ""
                            sendError = null
                            render()
                        } else {
                            sendError = describe(failure)
                            render()
                            if (streamingReply.isEmpty()) scrollToStatus()
                            if (failure is HostChatException && failure.code == "not_signed_in") {
                                deliverFailure(failure)
                                dismissSheet()
                            }
                        }
                    }
                }
            }, "host-chat-turn").apply { isDaemon = true }.start()
        }
        if (page == null) launch(null) else page.pullFrame(::launch)
    }

    /** Updates only the in-flight reply card; the rest of the sheet keeps its state. */
    private fun updateStreamingReply() {
        if (closed || !sending) return
        replyText.text = streamingReply
        replyText.contentDescription = tr(R.string.host_chatturn_writing, streamingReply)
        scrollStreamingReply()
    }

    private fun scrollStreamingReply() {
        val scroll = sheet.body.parent as? ScrollView ?: return
        val nearBottom = scroll.height + scroll.scrollY >= sheet.body.height - theme.dp(96)
        if (!nearBottom) return
        scroll.post {
            if (closed || replySection.visibility != View.VISIBLE) return@post
            scroll.scrollTo(0, sheet.body.height)
        }
    }

    private fun scrollToReply() {
        val scroll = sheet.body.parent as? ScrollView ?: return
        scroll.post {
            if (closed || replySection.visibility != View.VISIBLE) return@post
            scroll.smoothScrollTo(0, (replySection.top - theme.dp(12)).coerceAtLeast(0))
        }
    }

    private fun scrollToStatus() {
        val scroll = sheet.body.parent as? ScrollView ?: return
        scroll.post {
            if (closed || status.visibility != View.VISIBLE) return@post
            scroll.smoothScrollTo(0, (status.top - theme.dp(8)).coerceAtLeast(0))
        }
    }

    private fun finishSuccessfully() {
        if (closed) return
        if (sheet.isShowing) runCatching { sheet.dismiss() }
        finishClosed()
    }

    private fun dismissSheet() {
        if (sheet.isShowing) runCatching { sheet.dismiss() }
        finishClosed()
    }

    private fun finishClosed() {
        if (closed) return
        closed = true
        turnVersion++
        activeCall?.cancel()
        activeCall = null
        worker.removeCallbacksAndMessages(null)
        activity.lifecycle.removeObserver(lifecycleObserver)
        service.voice.problemListener = null
        service.voice.shutdown()
        if (!settled) deliverFailure(HostChatCancelledException())
        onFinished()
    }

    private fun deliverSuccess(text: String) {
        if (settled) return
        settled = true
        onResult(Result.success(text))
    }

    private fun deliverFailure(failure: Throwable) {
        if (settled) return
        settled = true
        onResult(Result.failure(failure))
    }

    private fun render() {
        renderProgress()
        renderRole()
        renderPicker()
        renderStatus()
        renderScene()
        renderContext()
        renderReply()
        renderActions()
    }

    private fun renderProgress() {
        val busy = loading || sending || loadingHistory
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        progress.contentDescription = when {
            sending -> tr(R.string.host_chatturn_sending_turn)
            loading -> tr(R.string.host_chatturn_loading_character)
            loadingHistory -> tr(R.string.host_chatturn_loading_context)
            else -> null
        }
    }

    private fun renderRole() {
        val character = selected
        when {
            character != null -> {
                roleInitial.text = chatInitial(character.name)
                roleName.text = character.name
                roleDetail.text = roleDetailFor(character)
                val canChange = reply == null && !sending &&
                    (characters?.size ?: 0) > 1
                changeRole.visibility = if (canChange) View.VISIBLE else View.GONE
                changeRole.text = if (pickerOpen) tr(R.string.host_chatturn_collapse) else tr(R.string.host_chatturn_change)
                changeRole.contentDescription = if (pickerOpen) {
                    tr(R.string.host_chatturn_hide_character_picker)
                } else {
                    tr(R.string.host_chatturn_change_character_current, character.name)
                }
            }

            loading -> {
                roleInitial.text = "…"
                roleName.text = tr(R.string.host_chatturn_loading_character_detail)
                roleDetail.text = tr(R.string.host_chatturn_scene_ready_to_read)
                changeRole.visibility = View.GONE
            }

            else -> {
                roleInitial.text = tr(R.string.host_chatturn_c)
                roleName.text = tr(R.string.host_chatturn_character_unavailable)
                roleDetail.text = if (loadError != null) tr(R.string.host_chatturn_reload) else tr(R.string.host_chatturn_try_later)
                changeRole.visibility = View.GONE
            }
        }
    }

    private fun renderPicker() {
        val cards = characters
        val show = pickerOpen && cards != null && cards.size > 1 &&
            reply == null && !sending
        if (!show || cards == null) {
            pickerScroll.visibility = View.GONE
            return
        }
        val key = cards.joinToString("|") { "${it.id}:${it.name}:${it.voice}" } +
            "#" + selected?.id
        if (key != pickerKey) {
            pickerKey = key
            pickerItems.removeAllViews()
            for (character in cards) {
                pickerItems.addView(
                    characterChip(character),
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        if (pickerItems.childCount > 0) marginStart = theme.dp(8)
                    },
                )
            }
        }
        pickerScroll.visibility = View.VISIBLE
    }

    private fun characterChip(character: HostCharacter): View {
        val isSelected = character.id == selected?.id
        val chip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = theme.dp(48)
            setPadding(theme.dp(10), theme.dp(6), theme.dp(14), theme.dp(6))
            isClickable = true
            isFocusable = true
            contentDescription = buildString {
                append(character.name)
                append(tr(R.string.host_chatturn_voice))
                append(VoiceChoice.saved(activity).label)
                if (isSelected) append(tr(R.string.host_chatturn_selected))
            }
            background = if (isSelected) {
                theme.ripple(
                    theme.rounded(
                        theme.withAlpha(theme.accent, 0.12f),
                        24f,
                        theme.accent,
                        1.5f,
                    ),
                    0.12f,
                )
            } else {
                theme.ripple(theme.rounded(theme.surfaceContainer, 24f), 0.12f)
            }
            setOnClickListener { select(character) }
        }
        chip.addView(
            theme.text(
                13f,
                if (isSelected) theme.accent else theme.onSurfaceVariant,
                medium = true,
            ).apply {
                text = chatInitial(character.name)
                gravity = Gravity.CENTER
                background = theme.rounded(
                    if (isSelected) {
                        theme.withAlpha(theme.accent, 0.14f)
                    } else {
                        theme.withAlpha(theme.onSurfaceVariant, 0.10f)
                    },
                    14f,
                )
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(theme.dp(28), theme.dp(28)),
        )
        chip.addView(
            theme.text(
                15f,
                if (isSelected) theme.accent else theme.onSurface,
                medium = isSelected,
            ).apply {
                text = character.name
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = theme.dp(7) },
        )
        return chip
    }

    private fun renderScene() {
        sceneText.maxLines = if (sceneExpanded) Int.MAX_VALUE else SCENE_COLLAPSED_LINES
        sceneText.ellipsize = if (sceneExpanded) null else TextUtils.TruncateAt.END
        sceneToggle.text = if (sceneExpanded) tr(R.string.host_chatturn_collapse) else tr(R.string.host_chatturn_show_more)
        sceneToggle.contentDescription = if (sceneExpanded) {
            tr(R.string.host_chatturn_collapse_scene)
        } else {
            tr(R.string.host_chatturn_expand_full_scene)
        }
        sceneToggle.visibility = if (sceneOverflow || sceneExpanded) {
            View.VISIBLE
        } else {
            View.GONE
        }
        sceneCard.setPadding(
            theme.dp(14),
            theme.dp(12),
            theme.dp(14),
            if (sceneToggle.visibility == View.VISIBLE) theme.dp(4) else theme.dp(12),
        )
    }

    private fun updateSceneOverflow() {
        if (sceneExpanded) {
            sceneOverflow = true
            renderScene()
            return
        }
        val layout = sceneText.layout ?: return
        val overflow = layout.lineCount > SCENE_COLLAPSED_LINES ||
            (layout.lineCount == SCENE_COLLAPSED_LINES &&
                layout.getEllipsisCount(SCENE_COLLAPSED_LINES - 1) > 0)
        if (overflow != sceneOverflow) {
            sceneOverflow = overflow
            renderScene()
        }
    }

    private fun renderContext() {
        val items = contextItems()
        if (loadingHistory && items.isEmpty()) {
            contextSection.visibility = View.VISIBLE
            contextSummary.text = tr(R.string.host_chatturn_reading_history)
            contextToggle.visibility = View.GONE
            contextList.visibility = View.GONE
            return
        }
        if (items.isEmpty()) {
            contextSection.visibility = View.GONE
            return
        }
        val hasPrior = contextHistory().isNotEmpty()
        contextSection.visibility = View.VISIBLE
        contextSummary.text = if (hasPrior) {
            tr(R.string.host_chatturn_last_messages, items.size) + if (contextExpanded) "" else tr(R.string.host_chatturn_collapsed)
        } else {
            tr(R.string.host_chatturn_opening_message)
        }
        contextToggle.text = if (contextExpanded) tr(R.string.host_chatturn_collapse) else tr(R.string.host_chatturn_expand)
        contextToggle.contentDescription = if (contextExpanded) {
            tr(R.string.host_chatturn_collapse_context)
        } else {
            tr(R.string.host_chatturn_expand) + " · " + contextSummary.text
        }
        contextToggle.visibility = View.VISIBLE
        if (contextExpanded) {
            contextList.visibility = View.VISIBLE
            contextList.removeAllViews()
            for ((index, line) in items.withIndex()) {
                theme.addRow(contextList, contextRow(line), if (index == 0) 0 else 10)
            }
        } else {
            contextList.visibility = View.GONE
        }
    }

    private fun contextItems(): List<ContextLine> {
        val character = selected
        val prior = contextHistory().takeLast(CONTEXT_LIMIT)
        if (prior.isEmpty()) {
            val greeting = character?.greeting?.trim().orEmpty()
            return if (greeting.isEmpty() || greeting == reply?.trim()) {
                emptyList()
            } else {
                listOf(ContextLine(character?.name ?: tr(R.string.host_characters), greeting))
            }
        }
        return prior.mapNotNull { message ->
            val text = message.content.trim()
            if (text.isEmpty()) {
                null
            } else {
                ContextLine(
                    speaker = if (message.role == "user") tr(R.string.host_self) else character?.name ?: tr(R.string.host_characters),
                    text = text,
                )
            }
        }
    }

    /**
     * The current turn is persisted as user-scenario + assistant-reply. Once the reply is in,
     * drop that trailing pair so the scene and the reply are never repeated as “前情”.
     */
    private fun contextHistory(): List<HostChatMessage> {
        var end = history.size
        val currentReply = reply?.trim()
        if (end > 0 && currentReply != null) {
            val last = history[end - 1]
            if (last.role == "assistant" && last.content.trim() == currentReply) end--
        }
        if (end > 0) {
            val last = history[end - 1]
            if (last.role == "user" && last.content.trim() == scenario.trim()) end--
        }
        return history.subList(0, end)
    }

    private fun contextRow(line: ContextLine): View {
        val row = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        row.addView(
            theme.text(12f, theme.onSurfaceVariant, medium = true).apply {
                text = line.speaker
            },
        )
        row.addView(
            theme.text(14f, theme.onSurface).apply {
                text = line.text
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.15f)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = theme.dp(2) },
        )
        return row
    }

    private fun renderReply() {
        val finalText = reply
        val partialText = streamingReply
        if (finalText == null && partialText.isEmpty()) {
            replySection.visibility = View.GONE
            return
        }
        val characterName = selected?.name ?: tr(R.string.host_characters)
        replyLabel.text = when {
            finalText != null -> tr(R.string.host_chatturn_reply_from, characterName)
            sending -> tr(R.string.host_chatturn_is_replying, characterName)
            else -> tr(R.string.host_chatturn_incomplete_reply_not_saved)
        }
        replySection.visibility = View.VISIBLE
        val shown = finalText ?: partialText
        if (replyText.text.toString() != shown) replyText.text = shown
        replyText.contentDescription = when {
            finalText != null -> "$characterName：$shown"
            sending -> tr(R.string.host_chatturn_writing, shown)
            else -> tr(R.string.host_chatturn_incomplete_reply_not_saved_detail, shown)
        }
        // Live-region spam on every provider token would swamp TalkBack; announce the label
        // and the settled reply instead, while the error stays in its own live region.
        replyText.accessibilityLiveRegion = if (sending) {
            View.ACCESSIBILITY_LIVE_REGION_NONE
        } else {
            View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
    }

    private fun renderStatus() {
        val problem = sendError ?: loadError ?: notice
        if (problem == null) {
            if (status.text.toString().isNotEmpty()) status.text = ""
            status.visibility = View.GONE
        } else {
            status.visibility = View.VISIBLE
            if (status.text.toString() != problem) status.text = problem
        }
    }

    private fun renderActions() {
        val hasReply = reply != null
        secondaryAction.visibility = if (hasReply) View.GONE else View.VISIBLE
        val cards = characters
        val label: String
        val enabled: Boolean
        when {
            hasReply -> {
                label = tr(R.string.host_done)
                enabled = true
            }

            sending -> {
                label = tr(R.string.host_chatturn_sending)
                enabled = false
            }

            loading -> {
                label = tr(R.string.host_chatturn_loading)
                enabled = false
            }

            cards == null || cards.isEmpty() || selected == null -> {
                label = tr(R.string.host_reload)
                enabled = true
            }

            loadingHistory -> {
                label = tr(R.string.host_chatturn_send_turn)
                enabled = false
            }

            else -> {
                label = if (sendError != null) tr(R.string.host_chatturn_retry_turn) else tr(R.string.host_chatturn_send_turn)
                enabled = true
            }
        }
        if (primaryAction.text.toString() != label) primaryAction.text = label
        primaryAction.isEnabled = enabled
        primaryAction.contentDescription = if (hasReply) tr(R.string.host_chatturn_finish_and_close) else label
    }

    private fun roleDetailFor(character: HostCharacter): String {
        val voice = tr(R.string.host_chatturn_voice_detail, VoiceChoice.saved(activity).label)
        val description = character.description.trim()
        return if (description.isEmpty()) voice else "$voice · $description"
    }

    private fun describe(failure: Throwable): String = when {
        failure is HostChatInputException -> failure.message ?: tr(R.string.host_invalid_input)
        failure is HostChatException -> failure.message ?: tr(R.string.host_no_reply_yet)
        failure is HostApiStreamException -> failure.message ?: tr(R.string.host_no_reply_try_again)
        failure is HostNetworkException -> tr(R.string.host_cannot_reach_workbench_check_your_network)
        failure is HostApiProtocolException -> tr(R.string.host_chatturn_invalid_character_data_try_later)
        failure is HostApiException && failure.status == 401 -> tr(R.string.host_chatturn_session_expired_sign_in_again)
        failure is HostApiException && failure.status == 403 -> tr(R.string.host_you_cannot_use_this_character)
        failure is HostApiException && failure.status == 404 -> tr(R.string.host_character_no_longer_available)
        failure is HostApiException && failure.status == 422 -> tr(R.string.host_chatturn_invalid_scene_or_chat)
        failure is HostApiException && failure.status == 429 -> tr(R.string.host_too_many_requests_try_again_later)
        failure is HostApiException && failure.status == 503 -> tr(R.string.host_chatturn_chat_service_unavailable_detail)
        failure is HostApiException && failure.status >= 500 -> tr(R.string.host_character_service_temporarily_unavailable)
        failure is HostAuthMissingException || failure is HostAuthHttpException ->
            tr(R.string.host_chatturn_session_unavailable_sign_in_again)
        else -> tr(R.string.host_no_reply_try_again)
    }

    private fun chatInitial(value: String): String {
        val clean = value.trimStart()
        if (clean.isEmpty()) return tr(R.string.host_chatturn_c)
        val end = Character.charCount(clean.codePointAt(0))
        return clean.substring(0, end).uppercase(java.util.Locale.ROOT)
    }

    private data class ContextLine(val speaker: String, val text: String)

    private companion object {
        const val SCENE_COLLAPSED_LINES = 6
        const val CONTEXT_LIMIT = 4
    }
}
