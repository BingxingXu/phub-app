package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject

/** Stored record envelope. Only the app defines its public event and result contents. */
internal data class PublicReplay(val game: String,val title: String,val created: Long,val steps: JSONArray,
                                 val result: JSONObject,val watch: Boolean,val hasMemories: Boolean = false)
