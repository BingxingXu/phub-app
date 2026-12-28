package __PACKAGE__

import androidx.activity.ComponentActivity
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

internal fun agentAdmission(published: Boolean, visible: Boolean, legacy: Boolean, busy: Boolean) = when {
    !published -> "unavailable"
    !visible -> "closed"
    legacy || busy -> "busy"
    else -> null
}

internal class AgentPrompt<T: Any> {
    private val latch = CountDownLatch(1)
    private val result = AtomicReference<Result<T>?>()
    private fun settle(value: Result<T>) { if (result.compareAndSet(null,value)) latch.countDown() }
    fun choose(value: T) = settle(Result.success(value))
    fun close() = settle(Result.failure(HostChatCancelledException()))
    fun await(): T {
        latch.await()
        return requireNotNull(result.get()).getOrThrow()
    }
}

/** Blocking methods are called only from the worker. Every sheet can be dismissed by onPause. */
internal class HostAgentSessionSheet(private val activity: ComponentActivity, private val active: () -> Boolean) {
    private var current: HostSheet? = null
    fun cancel() { current?.dismiss() }

    fun <T: Any> ask(title: String, draw: HostSheet.((T) -> Unit) -> Unit): T {
        val prompt = AgentPrompt<T>()
        activity.runOnUiThread {
            if (!active()) return@runOnUiThread prompt.close()
            runCatching {
                val sheet = HostSheet(activity,HostTheme(activity),title)
                current = sheet
                sheet.onClosed = {
                    if (current === sheet) current = null
                    prompt.close()
                }
                sheet.draw { prompt.choose(it); sheet.dismiss() }
                sheet.show()
            }.onFailure { prompt.close() }
        }
        return prompt.await()
    }

    fun confirm(title: String, message: String, button: String) {
        ask<Boolean>(title) { done ->
            note(message)
            action("取消") { dismiss() }
            action(button,primary=true) { done(true) }
        }
    }

    fun authorize(title: String, spec: JSONObject, catalog: AgentCatalog): JSONObject {
        val seats = agentSeats(spec)
        val agents = seats.filterValues { it == "agent" }.keys
        val watch = agents.size == seats.size
        val budget = spec.getJSONObject("budget")
        agentCheck(catalog.roles.size >= agents.size,"unavailable")
        return ask(if (watch) "旁观 · 选择角色" else "参与 · 选择角色") { done ->
            note(title+" 将按席位处理角色设定、本席观察和候选动作。云端模型会收到这些信息。不会发送日常聊天。")
            val picks = agents.mapIndexed { i,id -> id to choice("席位 "+id,catalog.roles.map { it.name },i) }.toMap()
            seats.filterValues { it == "human" }.keys.forEach { note("席位 "+it+" 由你操作") }
            val model = choice("本局模型",catalog.models.map {
                when {
                    it == LIVE_MODEL -> "千问实时 · 独立参玩"
                    it.startsWith(RIG_GAME_PREFIX) -> "Rig 本地 · " + it.removePrefix(RIG_GAME_PREFIX)
                    else -> it
                }
            },0)
            if (catalog.models.any { it.startsWith(RIG_GAME_PREFIX) })
                note("Rig 本地在设备上决策，仍需联网校验账号和角色版本。模型不可用时不会切换到云端。")
            if (LIVE_MODEL in catalog.models) note("千问实时试用不扣积分。只发送角色名称和本席游戏信息，不打开麦克风。要同时开启语音陪玩，请选普通模型。")
            note("最多 "+budget.getInt("maxRequests")+" 次请求，有效期 "+budget.getLong("ttlMs")/1000+" 秒。超时与纠正均计入。")
            var auto = watch
            toggle("本局自动推进","关闭后每次发送前都要确认",auto) { auto=it }
            val error = note("",true)
            action("取消") { dismiss() }
            action(if (watch) "授权并观看本局" else "授权开局",primary=true) {
                val bindings = picks.mapValues { catalog.roles[it.value()] }
                if (bindings.values.map { it.id }.distinct().size != agents.size) error.text="请为每席选择不同的角色"
                else done(agentGrant(title,bindings,catalog.models[model()],auto,
                    System.currentTimeMillis()+budget.getLong("ttlMs")))
            }
        }
    }

    fun ballot(seat: AgentSeat): JSONObject = ask("密封选择 · "+seat.id) { done ->
        note("所有席位提交后同时揭晓")
        val actions = seat.input.getJSONArray("actions")
        for (i in 0 until actions.length()) {
            val action = actions.getJSONObject(i)
            val lines = action.optJSONArray("lineIds")
            val id = action.getString("id")
            if (lines != null) for (j in 0 until lines.length()) {
                val line = lines.getString(j)
                row(action.getString("label"),line) { done(JSONObject().put("actionId",id).put("lineId",line)) }
            } else if (seat.input.optString("expression") == "free") {
                val field = android.widget.EditText(activity).apply { hint="填写公开发言" }
                body.addView(field)
                row(action.getString("label")) {
                    val text = field.text.toString()
                    if (text.isNotBlank() && HostChatLimits.characterCount(text)<=200)
                        done(JSONObject().put("actionId",id).put("reply",text))
                    else field.error = "请输入 1 至 200 字"
                }
            } else row(action.getString("label")) { done(JSONObject().put("actionId",id)) }
        }
        action("暂停") { dismiss() }
    }
}
