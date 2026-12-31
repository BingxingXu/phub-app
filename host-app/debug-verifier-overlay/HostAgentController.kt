package __PACKAGE__

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import org.json.JSONObject

/** Owned by one verified publication page. Never accept a scope from JavaScript. */
internal class HostAgentController(
    private val activity: HostMiniappActivity, private val account: String, app: String, release: String,
    private val title: String, private val closed: () -> Boolean,
) {
    private val store = HostAgentStore(activity,account,app,release,activity.intent.getStringExtra("recentGame"),
        activity.intent.getStringExtra("freshGame"))
    private val inference = AgentInference(activity,account,title)
    private val auth = HostSessionStore(activity)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var job: HostChatCall? = null
    @Volatile private var handle: String? = null
    private val coach = LiveCoachPanel(activity,account,title)
    private val voice=LivePanel(activity,account,title)
    private var finished: String? = null
    private var sheet: HostAgentSessionSheet? = null
    private var controls: HostAgentControls? = null
    private var completion: ((Result<JSONObject>) -> Unit)? = null
    val busy get() = job != null || handle != null || coach.active

    fun pause() {
        coach.close()
        voice.close()
        val callback = completion
        completion = null
        job?.let { it.cancel(); inference.cancel(it) }
        job = null
        sheet?.cancel()
        controls?.stop()
        handle = null
        callback?.invoke(Result.failure(HostChatCancelledException()))
    }

    fun close() {
        pause()
        controls?.close()
        controls = null
    }

    fun execute(op: String, input: JSONObject, done: (Result<JSONObject>) -> Unit) {
        val supplied = input.remove("handle") as? String
        fun fail(code: String) = done(Result.failure(HostAgentTurnException(code,"本次操作已失效")))
        if (op == "pause") {
            if (handle != null && supplied != handle) return fail("closed")
            pause()
            return done(Result.success(JSONObject()))
        }
        if (op=="updateLiveCoach" || op=="stopLiveCoach") {
            if (handle!=supplied) return fail("closed")
            return done(runCatching { coach.control(op,input) })
        }
        if (op == "abort" && supplied != null && supplied == handle) {
            job?.let { it.cancel(); inference.cancel(it) }
            job = null
            sheet?.cancel()
            completion?.invoke(Result.failure(HostChatCancelledException()))
        }
        if (job != null) return fail("busy")
        if (!BuildConfig.PHUB_RIG && (op=="live" || op=="startLiveCoach")) return fail("unavailable")
        val standalone = op=="startLiveCoach" && supplied==null && handle==null
        val history = op in setOf("sessionHistory", "publicHistory", "deleteHistory")
        if ((history || input.has("historyId")) && (handle != null || coach.active)) return fail("busy")
        if (!standalone && !history && op !in setOf("createSession","resumeSession") &&
            (supplied == null || supplied != handle && !(op=="finish" && supplied==finished))) return fail("closed")
        if (op=="createSession" && handle != null) return fail("busy")
        if (coach.active && op in setOf("live","startLiveCoach","resumeSession","createSession")) return fail("busy")
        if (op=="abort" || op=="finish") coach.close()
        val call = HostChatCall()
        job = call
        completion = done
        fun live() = job === call && !call.isCancelled && !closed() &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && auth.load()?.userId == account
        val ui = HostAgentSessionSheet(activity,::live)
        sheet = ui
        if (op=="startLiveCoach") {
            fun settle(result: Result<JSONObject>) {
                if (job!==call) return
                val valid=live()
                job=null
                completion=null
                sheet=null
                if (!valid) coach.close()
                done(if(valid) result else Result.failure(HostChatCancelledException()))
            }
            try {
                val until = if (standalone) Long.MAX_VALUE else store.edit(requireNotNull(supplied)) {
                    agentCheck(it.revision==input.agentInt("expectedRevision") &&
                        "human" in agentSeats(it.data.getJSONObject("spec")).values)
                    val grant = it.data.getJSONObject("grant")
                    agentCheck(grant.getString("model")!=LIVE_MODEL,"busy")
                    grant.getLong("until")
                }
                agentCheck(until>System.currentTimeMillis(),"session_expired")
                coach.open(input.getJSONObject("snapshot"),until,::settle)
            } catch (e: Exception) { settle(Result.failure(e)) }
            return
        }
        if (op=="live") {
            try {
                val id=requireNotNull(supplied)
                val revision=input.agentInt("expectedRevision")
                store.edit(id) {
                    agentCheck(it.revision==revision && it.data.optJSONObject("pending")==null &&
                        "human" in agentSeats(it.data.getJSONObject("spec")).values &&
                        it.data.getJSONObject("grant").getLong("until")>System.currentTimeMillis())
                }
                voice.open(input.getJSONObject("input")) { choice ->
                    if (job===call) {
                        val valid=live()
                        job=null
                        completion=null
                        sheet=null
                        done(if(valid) Result.success(JSONObject().put("choice",choice ?: JSONObject.NULL))
                            else Result.failure(HostChatCancelledException()))
                    }
                }
            } catch(e:Exception) {
                job=null; completion=null; sheet=null
                done(Result.failure(e))
            }
            return
        }
        fun post(block: () -> Unit) { main.post { if (live()) block() } }
        fun status(text: String) = post {
            val bar = controls ?: HostAgentControls(activity) {
                activity.agentEvent("hostAgentControl","pause")
                pause()
            }.also { controls = it }
            bar.update(text)
        }
        val config = if (op == "collect") activity.promptFrame()?.config else null
        Thread({
            var candidate: JSONObject? = null
            val response = runCatching {
                agentCheck(live(),"account_required")
                when(op) {
                    "sessionHistory" -> store.sessionHistory()
                    "publicHistory" -> store.publicHistory(input.getString("id"))
                    "deleteHistory" -> {
                        val ended = input.getBoolean("finished")
                        ui.confirm("删除这条记录？", if (ended) "删除本局回放，保留角色经历。" else "删除后无法继续本局。", "删除")
                        agentCheck(live(), "cancelled")
                        store.deleteHistory(input.getString("id"), input.getLong("time"), ended)
                        JSONObject()
                    }
                    "createSession","resumeSession" -> {
                        val view = if (op=="createSession") {
                            input.put("protocolVersion",1)
                            agentSeats(input)
                            val allowLocal = "free" !in AgentContract.strings(input.getJSONArray("expressions"))
                            val grant = ui.authorize(title,input,inference.selectableCatalog(allowLocal))
                            agentCheck(live(),"cancelled")
                            store.create(input,grant,newSession = true)
                        } else {
                            val saved = store.saved(if (input.has("historyId")) input.getString("historyId") else null)
                            if (saved == null) {
                                ui.confirm("没有待恢复的对局","本局已结束。","知道了")
                                throw HostAgentTurnException("closed","暂无存档")
                            }
                            val data = requireNotNull(saved)
                            if (!data.getBoolean("compatible")) {
                                ui.confirm("版本已变更 · 仅供回看",data.getJSONArray("steps").toString(2),"知道了")
                                throw HostAgentTurnException("version_mismatch","发布版本已变化")
                            }
                            val grant = data.getJSONObject("grant")
                            val budget = data.getJSONObject("spec").getJSONObject("budget")
                            val expired = grant.getLong("until")<=System.currentTimeMillis()
                            val limit = grant.optInt("limit",budget.getInt("maxRequests"))
                            val left = limit-data.getInt("used")
                            if (left<=0) {
                                val more = ui.ask<Boolean>("本局额度已用完") { done ->
                                    note("已使用 "+limit+" 次。可以额外授权 2 次，或结束本局。")
                                    action("结束本局",destructive=true) { done(false) }
                                    action("再授权 2 次",primary=true) { done(true) }
                                }
                                agentCheck(live(),"cancelled")
                                if (!more) {
                                    store.discard()
                                    throw HostAgentTurnException("closed","对局已结束")
                                }
                            }
                            ui.confirm("恢复本局",title+" · "+grant.getString("model")+"\n剩余 "+(if (left<=0) 2 else left)+" 次请求。"+
                                if (expired) "授权已到期，继续将续期 "+budget.getLong("ttlMs")/1000+" 秒。" else "沿用本局角色和授权方式。","继续")
                            agentCheck(live(),"cancelled")
                            store.resume().also { restored ->
                                if (expired || left<=0) store.edit(restored.getString("handle")) {
                                    if (left<=0) it.data.getJSONObject("grant").put("limit",limit+2)
                                    if (expired)
                                    it.data.getJSONObject("grant").put("until",System.currentTimeMillis()+budget.getLong("ttlMs"))
                                }
                            }
                        }
                        val play = "human" in agentSeats(view.getJSONObject("spec")).values
                        status(if (play) "参与 · 本局控制" else "旁观 · 本局控制")
                        JSONObject().put("session",view)
                    }
                    "collect" -> collect(requireNotNull(supplied),input,call,ui,::live,::status,config)
                    "commit" -> {
                        val id = requireNotNull(supplied)
                        val events = input.getJSONArray("publicEvents")
                        var fresh = false
                        val receipt = store.edit(id) {
                            agentCheck(live(),"cancelled")
                            val revision = input.agentInt("expectedRevision")
                            fresh = it.revision == revision
                            it.commit(AgentContract.text(input,"proposalId"),revision,events)
                        }
                        if (fresh) post { if (!coach.active) controls?.read(events) }
                        JSONObject().put("receipt",receipt)
                    }
                    "finish" -> {
                        if (supplied != finished) candidate = store.edit(requireNotNull(supplied)) { ledger ->
                            JSONObject().put("game",ledger.data.getString("game")).put("grant",ledger.data.getJSONObject("grant"))
                                .put("records",ledger.records)
                        }
                        agentCheck(live(),"cancelled")
                        JSONObject().put("receipt",store.finish(requireNotNull(supplied),input.get("result")))
                    }
                    "abort" -> {
                        ui.confirm("放弃对局","清除本局临时记录，不会保存角色经历。","确认放弃")
                        agentCheck(live(),"cancelled")
                        store.abort(requireNotNull(supplied))
                        JSONObject()
                    }
                    else -> throw HostAgentTurnException("unavailable","不支持该操作")
                }
            }
            main.post {
                if (job !== call) return@post
                val result = if (live()) response else Result.failure(HostChatCancelledException())
                completion = null
                job = null
                sheet = null
                result.onSuccess {
                    if (it.has("session")) {
                        handle = it.getJSONObject("session").getString("handle")
                        finished = null
                    }
                    if (op=="abort" || op=="finish") {
                        if (op=="finish") finished = supplied
                        handle = null
                        controls?.close()
                        controls = null
                    }
                }
                done(result)
                if (result.isSuccess) candidate?.let { ExperienceEditor(activity,account).offer(it) }
            }
        },"phub-agent-session").start()
    }

    private fun collect(id: String, turn: JSONObject, call: HostChatCall, ui: HostAgentSessionSheet,
                        live: () -> Boolean, status: (String) -> Unit, config: AgentConfig?): JSONObject {
        val runner = AgentScheduler({ work -> store.edit(id,work) },live)
        val remaining = runner.prepare(turn)
        val spec = store.edit(id) { it.data.getJSONObject("spec") }
        val seats = agentSeats(spec)
        val mode = if ("human" in seats.values) "参与" else "旁观"
        val grant = store.edit(id) { it.data.getJSONObject("grant") }
        val max = grant.optInt("limit",spec.getJSONObject("budget").getInt("maxRequests"))
        val local = grant.getString("model").startsWith(RIG_GAME_PREFIX)
        val multiple = turn.getJSONArray("actors").length()>1
        for (actor in remaining) {
            agentCheck(live(),"cancelled")
            val seat = runner.seat(actor,if (seats[actor]=="agent") inference.catalog(local) else AgentCatalog(emptyList(),emptyList()))
            fun display(used: Int) = status(mode+" · "+(if (multiple) "收集中" else actor)+" · "+used+"/"+max)
            display(store.edit(id) { it.data.optInt("used") })
            if (seat.role == null) {
                val choice = turn.optJSONObject("humanChoice") ?: ui.ballot(seat)
                runner.accept(seat,choice)
            } else {
                var correction = false
                while (true) {
                    if (!seat.automatic) ui.confirm("确认本次请求",seat.role.name+" · "+seat.model+
                        (if (local) "\n在本机处理该席观察、角色设定和候选动作，将消耗 1 次请求。"
                         else "\n发送该席观察、角色设定和候选动作，将消耗 1 次请求。"),"确认一次")
                    var request = ""
                    val choice = try {
                        inference.request(seat.input,seat.role,seat.model,call,correction,config) {
                            request = runner.reserve(seat)
                            display(store.edit(id) { it.data.getInt("used") })
                        }
                    } catch (e: HostAgentTurnException) {
                        if (e.code != "invalid_action") throw e
                        runner.invalid(actor,request)
                        correction = true
                        continue
                    }
                    runner.accept(seat,choice,request)
                    break
                }
            }
            val progress = store.edit(id) { requireNotNull(it.progress()) }.put("handle",id).put("turnId",turn.getString("turnId"))
            main.post { if (live()) activity.agentEvent("hostAgentProgress",progress.toString()) }
        }
        return JSONObject().put("proposal",store.edit(id) { requireNotNull(it.proposal()) })
    }
}
