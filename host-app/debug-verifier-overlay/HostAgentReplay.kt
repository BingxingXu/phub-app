package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject

/** Stored record envelope. Only the app defines its public event and result contents. */
internal data class PublicReplay(val game: String,val title: String,val created: Long,val steps: JSONArray,
                                 val result: JSONObject,val watch: Boolean,val hasMemories: Boolean = false,
                                 val bindings: JSONObject = JSONObject()) {
    fun memoryPlan(cards: List<HostCharacter>, args: Map<*, *>): JSONObject {
        val roles = JSONArray()
        for (card in cards) roles.put(JSONObject().put("id", card.id).put("name", card.name)
            .put("version", card.marketVersion))
        return HostCore.call("replayMemory", JSONObject().put("title", title).put("bindings", bindings)
            .put("roles", roles).put("events", steps).put("save", args["action"] == "saveMemory")
            .put("seat", args["seat"]).put("text", args["text"]))
    }
}
