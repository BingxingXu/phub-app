package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject

/** Recheck untrusted Lynx messages on the native side before charging for inference. */
internal object AgentContract {
    private fun compact(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().joinToString(",", "{", "}") {
            compact(it) + ":" + compact(value.get(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { compact(value.get(it)) }
        is String -> JSONObject.quote(value).replace("\\/","/")
        else -> value.toString()
    }

    fun inputBytes(input: JSONObject): Int = compact(JSONObject()
        .put("observation", input.get("observation"))
        .put("actions", input.getJSONArray("actions"))).toByteArray(Charsets.UTF_8).size

    fun text(obj: JSONObject, key: String): String =
        requireNotNull(obj.opt(key) as? String).also { require(it.isNotBlank()) }

    fun strings(array: JSONArray): List<String> = (0 until array.length()).map {
        requireNotNull(array.opt(it) as? String).also { name -> require(name.isNotBlank()) }
    }.also { require(it.isNotEmpty() && it.distinct().size == it.size) }

    fun validateInput(input: JSONObject) {
        require(input.keys().asSequence().all { it in setOf("scene","observation","actions","expression") })
        if (input.has("scene")) require(HostChatLimits.characterCount(text(input,"scene")) <= 2000)
        val mode = if (input.has("expression")) text(input,"expression") else "action"
        require(mode in setOf("action","free","lines"))
        val actions = requireNotNull(input.optJSONArray("actions"))
        require(actions.length() in 1..12 && input.has("observation") && inputBytes(input) <= 16384)
        val ids = mutableSetOf<String>()
        for (i in 0 until actions.length()) {
            val a = requireNotNull(actions.optJSONObject(i))
            require(a.keys().asSequence().all { it in setOf("id","label","lineIds") })
            require(ids.add(text(a,"id")))
            text(a,"label")
            if (mode == "lines") strings(requireNotNull(a.optJSONArray("lineIds")))
            else require(!a.has("lineIds"))
        }
    }

    fun validateChoice(input: JSONObject, choice: JSONObject) {
        val actions = input.getJSONArray("actions")
        val id = text(choice,"actionId")
        val action = requireNotNull((0 until actions.length()).map { actions.getJSONObject(it) }
            .firstOrNull { it.getString("id") == id })
        when (input.optString("expression","action")) {
            "free" -> require(choice.length() == 2 && HostChatLimits.characterCount(text(choice,"reply")) <= 200)
            "lines" -> require(choice.length() == 2 && text(choice,"lineId") in strings(action.getJSONArray("lineIds")))
            else -> require(choice.length() == 1)
        }
    }
}
