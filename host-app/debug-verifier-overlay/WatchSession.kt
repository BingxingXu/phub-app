package __PACKAGE__

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import com.lynx.react.bridge.Callback
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

internal data class WatchParticipant(val id:String, val name:String)

// Source is a host-scoped digest of the stable playback ID (or the URL when
// no ID exists). The page's episode label alone cannot grant cloud access.
internal data class WatchMediaScope(val episode: String, val source: String, val role: String)
internal class WatchCloudGrant(
    private val scope: WatchMediaScope, private val loginId: String?,
    private val endpoint: HostCustomModel.Endpoint
) {
    fun matches(media: WatchMediaScope?, login: String?, model: HostCustomModel.Endpoint?): Boolean =
        media == scope && login == loginId && model != null && endpoint.url == model.url &&
            endpoint.model == model.model && endpoint.key == model.key
}

/** Media time, shared by the online and downloaded players. Also cancel an
 * HTTP call that is still waiting for a response or hasn't attached yet. */
internal fun HostChatCall.expireVideoTurn(at: Long, now: Long): Boolean {
    if (!isCancelled && at >= 0 && now >= at && now - at <= 12_000L) return false
    cancel()
    return true
}

/** Native, episode-scoped cues use media time. Never catch up across a seek. */
internal data class WatchCue(val atMs:Long, val text:String)

internal class WatchCueTrack(cues:List<WatchCue>) {
    private val ordered=cues.sortedBy { it.atMs }
    private var previous:Long?=null
    fun reset() { previous=null }
    fun advance(now:Long):WatchCue? {
        val last=previous
        previous=now
        if(last==null || now<=last || now-last>2000) return null
        val index=ordered.binarySearchBy(now) { it.atMs }
        return ordered.getOrNull(if(index>=0) index else -index-2)?.takeIf { it.atMs>last }
    }
}

internal class WatchSession(
    private val owner: HostMiniappActivity, private val account:String, app:String, private val permitted:()->Boolean,
    private val avatar:()->AvatarMount?,
    private val tools:PageMcp,
    private val changed:()->Unit
) {
    private val legacy = owner.getSharedPreferences("watch-role-"+HostMediaFiles.digest(account),Context.MODE_PRIVATE)
    private val prefs = owner.getSharedPreferences("watch-app-"+HostMediaFiles.digest("$account:$app"),Context.MODE_PRIVATE)
    private val defaultCard = BuiltinRole.card(owner)
    private var cards = listOf(defaultCard)
    private var selected = defaultCard
    private val watchRole get() = WatchParticipant(selected.id,selected.name)
    private var loading = false
    private var pendingMenu = false
    private fun audio() = prefs.getBoolean("voice",legacy.getBoolean("voice",false))
    private fun reactions() = prefs.getBoolean("reactions",true)
    private val main=Handler(Looper.getMainLooper())
    private val worker=Executors.newSingleThreadExecutor()
    private val members=mutableMapOf("user" to WatchParticipant("user","我"))
    private val voice=HostVoicePlayer(owner)
    private val history=ArrayDeque<String>()
    private var automaticAt: Long? = null
    private var current:HostChatCall?=null
        set(value) {
            field=value
            automaticAt=null
            chat.generating=value!=null
            chat.partial=""
        }
    private var releaseContext: (() -> Unit)? = null
    private var contextTurn: AgentContextTurn? = null
    private val hideNotice = Runnable { owner.showCompanionReply("") }

    private fun cancelContext() {
        main.removeCallbacks(hideNotice)
        hideNotice.run()
        if (contextTurn != null) {
            contextTurn = null
            current?.cancel()
            current = null
        }
    }

    private fun respond(turn: AgentContextTurn) {
        val page = owner.agentContext ?: return
        if (!enabled || !registered || !foreground() || !permitted() || current != null || episode.isNotEmpty()) {
            page.complete(turn)
            return
        }
        val prompt = runCatching {
            HostPromptComposer.compose(PromptRole(selected.name, persona(), null), turn.frame)
        }.getOrNull()
        if (prompt == null) {
            page.complete(turn)
            return
        }
        ask(prompt.user, auto = true, contextRequest = turn)
    }

    private var cloud: WatchCloudGrant? = null
    private fun mediaScope(): WatchMediaScope? {
        if (!registered || !enabled || episode.isBlank()) return null
        val source = player?.watchSourceKey() ?: return null
        return WatchMediaScope(episode,source,selected.id)
    }
    private var next=0L
    private val search = RigSearch(owner, account)
    private var title=""
    private var prepared:WatchCueTrack?=null
    private var episode=""
    private val preparation=WatchPreparation(owner,account,app,{ foreground() && registered && !loading && permitted() },
        { watchRole },{ prepared=it },{ event("preparation",JSONObject().put("label",it)) })
    suspend fun videoInfo(full: Boolean = true): JSONObject? {
        if (!registered || !foreground() || !permitted() || episode.isBlank()) return null
        val before = episode
        val video = player
        val data = try { tools.videoInfo() } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) { null } ?: return null
        if (before != episode || video !== player || !registered || !foreground() || !permitted()) return null
        val result = VideoBackground.snapshot(data, before) ?: return null
        if (!full) return result
        fun current() = before == episode && video === player && registered && foreground() && permitted()
        kotlinx.coroutines.withTimeoutOrNull(90000L) { tools.prepareTracks(data,before,result,::current) }
        return result.takeIf { current() }
    }
    fun sourceChanged(sameMedia: Boolean = false) {
        if (!sameMedia) cloud = null
        preparation.media(episode)
        positionChanged()
    }
    fun revokeMedia() {
        cloud = null
        suspendPage()
        history.clear()
        chat.forgetMessages()
    }
    fun suspendPage() { pendingMenu=false;settings?.dismiss();chat.dismiss();preparation.stop(); invalidate() }
    internal fun attachTrack(view:HostVideoView,track:WatchCueTrack) {
        check(!closed && view===player)
        track.reset()
        prepared=track
    }
    private var dialog:HostPrompt?=null
    private var closed=false
    var player:HostVideoView?=null
        private set
    val enabled get() = members.containsKey(watchRole.id)
    var registered=false
        private set
    private fun event(kind:String,p:JSONObject=JSONObject()) {
        if(!closed) owner.agentEvent("phubCompanionV1",p.put("kind",kind).toString())
    }
    private fun foreground() = !closed && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        owner.agentContext?.isCurrentPage()==true && !owner.isFinishing
    private fun show(builder:HostPrompt) {
        dialog?.dismiss()
        dialog=builder.show()
    }
    private var settings:HostSheet?=null
    private val chat: WatchChatDrawer=WatchChatDrawer(owner, { selected.name }, ::interruptPlayback) { text ->
        if(enabled && foreground()) {
            message(members.getValue("user"),text,false)
            ask(text,false, typed=true)
        }
    }
    fun openChat(): Boolean {
        if(!enabled || !registered || !foreground()) return false
        chat.show()
        return true
    }
    private fun setWatching(active:Boolean) {
        if(active==enabled || !foreground()) return
        if(active) {
            members[watchRole.id]=watchRole
            owner.agentContext?.setRole(selected.id, selected)
            next=SystemClock.elapsedRealtime()+15000
        } else {
            cloud = null
            members.remove(watchRole.id)
            owner.agentContext?.setRole(null)
            preparation.stop()
            invalidate()
            history.clear()
            chat.clear()
        }
        avatar()?.activate(active)
        if(active && reactions()) avatar()?.reaction("companion.start")
        changed()
        event("state",JSONObject().put("active",active))
        player?.watchActive(active)
    }
    private fun loadCards() {
        if (loading) return
        loading = true
        worker.execute {
            val saved = runCatching { savedRoleCards(owner, account) }.getOrDefault(emptyList())
            main.post {
                loading = false
                if (closed || !registered || owner.agentContext?.isCurrentPage() != true) return@post
                cards = saved.ifEmpty { listOf(defaultCard) }
                val id = prefs.getString("role", null)
                val card = cards.firstOrNull { it.id == id } ?: defaultCard
                bind(card)
                resume()
                if (pendingMenu) configure()
            }
        }
    }

    fun resume() {
        if (registered && !loading && foreground() && prefs.getBoolean("enabled", false)) {
            if (enabled) owner.agentContext?.setRole(selected.id, selected) else setWatching(true)
        }
    }

    private fun bind(card: HostCharacter) {
        val active = enabled
        if (active) setWatching(false)
        selected = card
        avatar()?.bindRole(RoleLibrary(owner,account).visibleAvatar(card.id))
        sourceChanged()
        if (active) setWatching(true)
    }

    fun configure() {
        if (!foreground() || !registered || settings?.isShowing == true) return
        pendingMenu = loading
        if (loading) return
        val style = VoiceChoice.saved(owner)
        val menu = CompanionMenu(owner, cards, selected, { enabled },
            enable = { active, _ ->
                setWatching(active)
                prefs.edit().putBoolean("enabled", enabled).apply()
            },
            select = { card ->
                prefs.edit().putString("role",card.id).apply()
                bind(card)
            },
            voiceAvailable = style.mode != VoiceStyle.CLOUD && style.pack.installed(owner),
            voice = ::audio,
            setVoice = { speak ->
                prefs.edit().putBoolean("voice",speak).apply()
                if (!speak) voice.stop()
            },
            reactions = ::reactions,
            setReactions = { prefs.edit().putBoolean("reactions",it).apply() },
            account = account,
            chat = { sheet.dismiss(); openChat() },
            extra = {
                card {
                    val endpoint = if (VideoPrepAgent.available) HostCustomModel(owner, account).saved else null
                    val scope = mediaScope()
                    if (endpoint != null && scope != null) {
                        val login = HostSessionStore(owner).load()
                        val valid = (login?.userId ?: HOST_GUEST) == account && permitted()
                        if (!valid || cloud?.matches(scope,login?.loginId,endpoint) != true) cloud = null
                        toggle("本集使用云端陪看", "将角色设定、观影状态、近期对白、解说、分析轨道、对话和页面工具信息发送至 ${endpoint.url.host} 的 ${endpoint.model}，可能产生费用。切集或换角色后需重新开启。", cloud != null, valid) {
                            invalidate()
                            history.clear()
                            cloud = if (it && valid && permitted() && foreground() && scope == mediaScope())
                                WatchCloudGrant(scope,login?.loginId,endpoint) else null
                        }
                    }
                }
                note("默认本机陪看 · 双击角色可聊天。切换角色或关闭陪伴会清空本次聊天记录。")
            })
        settings = menu.sheet
        menu.sheet.show()
    }

    private fun persona(): String {
        val profile = PromptRole.load(owner,account,selected)
        return """你是${profile.name}。
${profile.effective}
只根据已提供的画面和字幕回答，避免剧透。"""
    }

    fun attach(view:HostVideoView) {
        if(!registered) return
        if(player!==view) sourceChanged()
        player=view
        view.watchActive(enabled)
    }
    fun detach(view:HostVideoView) {
        if(player===view) { player=null; sourceChanged() }
    }
    // Pause and starting a fresh turn keep recent dialogue. A discontinuity
    // cannot reuse even a completed answer from a later position.
    fun positionChanged() {
        history.clear()
        chat.forgetMessages()
        invalidate()
    }
    private fun invalidate() {
        prepared?.reset()
        interruptPlayback()
        dialog?.dismiss()
        dialog=null
    }
    fun interruptPlayback() {
        contextTurn?.let { owner.agentContext?.complete(it) }
        cancelContext()
        voice.stop()
        current?.cancel()
        current=null
        tools.cancel()
        next=SystemClock.elapsedRealtime()+20000
    }
    fun close() { if(closed) return; closed=true; releaseContext?.invoke(); releaseContext=null; suspendPage(); chat.clear(); avatar()?.onAvatarDoubleTap=null; avatar()?.onAvatarReady=null; voice.shutdown(); worker.shutdownNow(); player=null; history.clear() }

    fun request(op:String,p:JSONObject,cb:Callback) {
        when(op) {
            "register" -> {
                val wasWatching = registered
                if(!registered && p.optBoolean("watch")) {
                    releaseContext = owner.agentContext?.bindScoped(::respond, ::cancelContext)
                    avatar()?.activate(false)
                    loadCards()
                }
                registered=p.optBoolean("watch")
                avatar()?.onAvatarDoubleTap=if(registered) ::openChat else null
                avatar()?.onAvatarReady=if(registered) ({ if(voice.isSpeaking) avatar()?.followSpeech(voice) }) else null
                if(wasWatching && !registered) {
                    cloud = null
                    releaseContext?.invoke()
                    releaseContext = null
                    pendingMenu = false
                    settings?.dismiss()
                    chat.clear()
                    preparation.media("")
                    invalidate()
                    members.remove(watchRole.id)
                    player?.watchActive(false)
                    avatar()?.activate(false)
                    history.clear()
                }
                changed()
            }
            "state" -> Unit
            "chat" -> check(openChat())
            "prepare" -> {
                require(registered && foreground() && episode.isNotEmpty())
                Toast.makeText(owner,"下载后请到「我的 → 下载与分析」选择 AI 备课",Toast.LENGTH_LONG).show()
            }
            "media" -> {
                settings?.dismiss()
                if (registered) owner.agentContext?.clearDynamic()
                val previous = episode
                episode=p.optString("episode").take(1024)
                sourceChanged(sameMedia = episode.isNotBlank() && previous == episode)
                title=VideoBackground.displayText(p.opt("title"),160).orEmpty()
                player?.clearComments()
            }
            "send" -> {
                require(foreground())
                val text=p.getString("text").trim().take(400)
                require(text.isNotEmpty())
                if(p.optBoolean("bullet")) message(members.getValue("user"),text,true)
                else { check(enabled); message(members.getValue("user"),text,false) }
                if(enabled) ask(text,false)
            }
            "replay" -> player?.comment(p.getString("text").take(100))
            "visible" -> player?.commentsVisible(p.getBoolean("show"))
            else -> error("unknown operation")
        }
        HostCapabilityJson.success(cb,JSONObject().put("active",enabled))
    }
    /** A trusted native companion turn. Page and user comments stay silent. */
    internal fun presentReply(text:String,bullet:Boolean,fromTrack:Boolean=false) {
        if(!enabled || !foreground() || text.isBlank() || text=="SILENT") return
        message(watchRole,text.take(if(bullet)100 else 400),bullet,fromTrack)
    }
    private fun message(from:WatchParticipant,text:String,bullet:Boolean,fromTrack:Boolean=false) {
        if(from==watchRole) {
            val mount=avatar()
            if(reactions() && mount?.reaction("companion.reply",text)==false) mount.sdk("playMotion","nod")
            if(audio()) {
                val style=VoiceChoice.saved(owner)
                if(style.mode!=VoiceStyle.CLOUD && style.pack.installed(owner)) {
                    voice.speak(text,style)
                    // speak() creates the player and starts a new speech generation.
                    mount?.followSpeech(voice)
                }
            }
        }
        if(bullet) player?.comment(from.name+" · "+text.take(100),from==watchRole)
        history.addLast(from.name+"："+text.take(300))
        while(history.size>8) history.removeFirst()
        event("message",JSONObject().put("sender",if (from == watchRole) "agent" else "user").put("name",from.name).put("text",text)
            .put("prepared",fromTrack).put("bullet",bullet).put("at",player?.getCurrentPosition() ?: 0L))
        if(enabled) chat.add(from,text,bullet)
    }
    fun tick(view:HostVideoView) {
        if(player!==view || !foreground()) return
        automaticAt?.let { at ->
            if (current?.expireVideoTurn(at,view.getCurrentPosition()) == true) current = null
        }
        preparation.bind(view)
        if(!enabled || !view.isPlaying() || !permitted()) return
        val remaining = view.getDuration() - view.getCurrentPosition()
        if (view.getDuration() > 0 && remaining <= 3000) return
        val track = prepared
        val due = track?.advance(view.getCurrentPosition()) != null
        if (track != null && !due) return
        if (!chat.visible && settings?.isShowing != true && !preparation.running &&
            dialog?.isShowing != true && current == null && !voice.isSpeaking &&
            SystemClock.elapsedRealtime() >= next) {
            ask("", true)
        }
    }
    fun fullscreenInput(bullet:Boolean) {
        val edit=HostTheme(owner).input("",android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        show(HostPrompt(owner).setTitle(if(bullet)"发送弹幕" else "和${selected.name}聊天").setView(edit)
            .setPositiveButton("发送") {
                val text=edit.text.toString().trim().take(200)
                if(text.isNotEmpty() && (bullet || enabled) && foreground()) {
                    message(members.getValue("user"),text,bullet)
                    if(enabled) ask(text,false, typed=true)
                }
            }.setNegativeButton("取消",null))
    }
    fun pageTurn(actor:String, valid:()->Boolean):PageToolTurn? =
        tools.snapshot { name,args,allow ->
            if(foreground() && valid()) {
                show(HostPrompt(owner).setTitle("允许$actor 调用页面工具？").setMessage("$name\n$args")
                    .setPositiveButton("允许一次") { if(foreground() && valid()) allow() }
                    .setNegativeButton("取消",null))
            }
        }

    private fun ask(input:String,auto:Boolean,toolResult:JSONObject?=null,contextRequest:AgentContextTurn?=null,typed:Boolean=false) {
        if(!enabled || !foreground() || !permitted()) return
        invalidate()
        next=SystemClock.elapsedRealtime() + if (prepared != null) 30000L else 60000L
        val call=HostChatCall()
        contextTurn=contextRequest
        current=call
        val view=player
        val context=view?.watchContext()?.put("title",title) ?: JSONObject().put("title",title)
        val turn=if(!auto && toolResult == null) pageTurn(watchRole.name) { enabled } else null
        val evidence = view?.let { preparation.evidence(it.getCurrentPosition()) }
        evidence?.optJSONArray("analysis")?.let { context.put("analysis",it) }
        val request = JSONObject()
            .put("kind", if (contextRequest != null) "event" else if (auto) "auto" else "chat")
            .put("persona", persona()).put("input", input).put("state", context)
            .put("history", history.joinToString("\n").takeLast(900))
            .put("tools", turn?.let { JSONArray(it.definitions) }).put("toolResult", toolResult)
            .put("evidence", evidence)
        if (auto && contextRequest == null && view != null) automaticAt = context.getLong("positionMs")
        val scope = mediaScope()
        val grant = cloud?.takeIf { contextRequest == null && scope != null }
        val frame = if (grant == null) view?.watchFrame() else null
        worker.execute {
            val answer=runCatching {
                val delta: ((String) -> Unit)? = if(auto || turn != null) null else { chunk ->
                    main.post {
                        if(current===call && enabled && foreground()) chat.appendPartial(chunk)
                    }
                }
                val web = when {
                    typed -> search.lookup("chat", input, call)
                    auto && contextRequest == null && view != null -> search.lookup("video", context.optString("title"), call)
                    else -> ""
                }
                if (web.isNotEmpty()) request.put("webContext", web)
                RigWatchTurn.run(request, call) { body ->
                    if (grant == null) RigWatchTurn.local(owner, body, call, auto, frame, delta)
                    else {
                        val login = HostSessionStore(owner).load()
                        val endpoint = HostCustomModel(owner,account).saved
                        if (!permitted() || (login?.userId ?: HOST_GUEST) != account ||
                            !grant.matches(scope,login?.loginId,endpoint)) {
                            main.post { if (cloud === grant) revokeMedia() }
                            error("watch authorization changed")
                        }
                        VideoPrepAgent.request(requireNotNull(endpoint), call, body)
                    }
                }
            }
            frame?.recycle()
            main.post {
                if(current!==call || !foreground() || !enabled) return@post
                contextTurn=null
                current=null
                if (contextRequest != null && (owner.agentContext?.complete(contextRequest) != true ||
                    SystemClock.elapsedRealtime() >= contextRequest.deadlineMs || !permitted())) return@post
                val reply = answer.getOrNull()
                if (reply == null) {
                    if (!auto) Toast.makeText(owner, when {
                        !VideoPrepAgent.available -> "当前版本未启用 Rig 陪看"
                        grant != null -> "云端陪看失败，请检查模型配置"
                        else -> "本地推理不可用，请检查本地模型"
                    }, Toast.LENGTH_LONG).show()
                    return@post
                }
                if (auto && contextRequest == null && view != null &&
                    (!view.isPlaying() || call.expireVideoTurn(context.getLong("positionMs"),view.getCurrentPosition()))) return@post
                if (!permitted()) return@post
                val tool = reply.tool
                if (tool != null) {
                    // The page snapshot owns the approval and cancels on navigation.
                    turn?.invoke(tool) { data ->
                        if (!closed && enabled && foreground() && player === view &&
                            current == null && cloud === grant && permitted()) {
                            ask(input, false, toolResult = data)
                        }
                    }
                    return@post
                }
                val text = reply.text
                if (text.isBlank()) return@post
                if (contextRequest != null) {
                    val line = text.take(100)
                    if (line.isNotBlank()) {
                        presentReply(line, false)
                        owner.showCompanionReply(line)
                        main.postDelayed(hideNotice, 8000)
                    }
                    return@post
                }
                presentReply(text, view != null && reply.bullet)
            }
        }
    }
}
