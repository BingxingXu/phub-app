package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject

/**
 * The local model chooses between grounded lines. This is a text response only:
 * no game action, authorization, callback into the game or synthetic model success.
 */
internal class GameTips private constructor(private val lines: List<String>) {
    fun prompt(role: PromptRole): HostPromptInput {
        val choices = JSONArray()
        lines.forEachIndexed { i, text -> choices.put(JSONObject().put("id",i+1).put("label",text)) }
        val input = JSONObject().put("observation", "选择最符合你性格、能帮玩家看清当前局面的那句提示。")
            .put("actions", choices).toString()
        val frame = AgentFrame(AgentConfig(), emptyMap(), emptyList(), input)
        return HostPromptComposer.compose(role, PromptTask.DECISION, frame).copy(choiceCount = lines.size)
    }

    fun resolve(answer: String): String {
        val id = answer.trim()
        val index = id.toIntOrNull()
        if (index == null || index !in 1..lines.size || index.toString() != id)
            throw HostAgentTurnException("invalid_choice","伙伴未选中有效提示，请再问一次")
        return lines[index - 1]
    }

    companion object {
        private val locale = Regex("[a-z]{2,3}(-[A-Za-z0-9]{2,8}){0,2}")
        private val forbidden = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]""")

        // One immutable event, two public labels. Never execute a returned choice.
        fun from(snapshot: Map<String, Any>): GameTips? {
            val tag = snapshot["phubAdviceV1"] as? String ?: return null
            if (!locale.matches(tag)) return null
            val lines = listOf("phubTip1", "phubTip2").map { key ->
                val text = snapshot[key] as? String ?: return null
                if (text.isBlank() || text.codePointCount(0, text.length) > 80 ||
                    forbidden.containsMatchIn(text)) return null
                text
            }
            return if (lines[0].trim() == lines[1].trim()) null else GameTips(lines)
        }
    }
}
