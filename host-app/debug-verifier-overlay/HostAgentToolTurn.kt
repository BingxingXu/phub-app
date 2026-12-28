package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal fun toolTurnReply(response: JSONObject): String? =
    (response.opt("reply") as? String)?.trim()?.takeIf { it.isNotEmpty() && response.length() == 1 }

/** Worker thread. Only a pre-inference refusal can fall back to the regular text request. */
internal class HostAgentToolTurn(
    private val session: AgentToolSession,
    private val post: (JSONObject) -> JSONObject,
    private val clock: () -> Long,
    private val current: () -> Boolean,
    private val track: (java.util.concurrent.CompletableFuture<JSONObject>?) -> Unit = {},
) {
    fun run(characterId: String, event: String, eventVersion: Long, deadline: Long,
            systemPrompt: String? = null, agentContext: JSONObject? = null): String? {
        val tools = session.tools()
        val key = tools.firstOrNull()?.key ?: return null
        fun live() = current() && clock() < deadline && !session.revoked
        check(live())
        val allowed = tools.map { it.review.toolName }
        val response = try {
            post(JSONObject().put("characterId", characterId).put("event", event)
                .put("appReleaseId", key.principal.appReleaseId).put("serviceId", key.serviceId)
                .put("releaseId", key.releaseId).put("allowed", JSONArray(allowed))
                .put("systemPrompt", systemPrompt).put("agentContext", agentContext))
        } catch (failure: HostApiException) {
            if (failure.status == 404) {
                session.revoke()
                return null
            }
            if (failure.status == 429) return null
            throw failure
        }
        check(live())
        toolTurnReply(response)?.let { return it }
        require(response.length() == 1)
        val call = response.getJSONObject("call")
        val name = call.get("name") as String
        val args = call.getJSONObject("arguments")
        require(name in allowed && args.toString().toByteArray().size <= 4096)
        val turn = call.get("turnId") as String
        val id = call.get("toolCallId") as String
        val ctx = checkNotNull(session.beginTurn(turn, eventVersion, deadline - clock(), id, ::live))
        var feedback = "未能确认工具结果，请查看游戏状态"
        try {
            val timeout = minOf(2000L, deadline - clock())
            val pending = session.client.call(name, args, ctx, timeout)
            val result = try {
                track(pending)
                check(session.isCurrent(ctx))
                pending.get(timeout, TimeUnit.MILLISECONDS).getJSONObject("result")
            } finally {
                track(null)
                pending.cancel(false)
            }
            val next = JSONObject().put("turnId", turn).put("toolCallId", id)
            if (result.getBoolean("isError")) {
                val error = JSONObject(result.getJSONArray("content").getJSONObject(0).getString("text"))
                val outcome = error.getString("outcome")
                require(outcome == "not_sent" || outcome == "unknown")
                next.put("error", outcome)
                if (outcome == "not_sent") feedback = "工具未执行，继续游戏吧"
            } else {
                val data = result.getJSONObject("structuredContent")
                require(data.toString().toByteArray().size <= 4096)
                next.put("result", data)
                feedback = "工具已执行，角色暂时没有回应"
            }
            check(session.isCurrent(ctx))
            val reply = toolTurnReply(post(next))
            check(session.isCurrent(ctx))
            return reply ?: feedback
        } catch (_: Exception) {
            check(live())
            return feedback
        } finally {
            session.endTurn(turn)
        }
    }
}
