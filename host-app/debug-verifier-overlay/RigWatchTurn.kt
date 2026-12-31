package __PACKAGE__

import android.app.Activity
import android.graphics.Bitmap
import org.json.JSONObject

/** Only the host sees credentials, local model files, images and cancellation handles. */
internal object RigWatchTurn {
    data class Reply(val text: String, val bullet: Boolean, val tool: JSONObject?)

    fun run(input: JSONObject, call: HostChatCall, model: (JSONObject) -> JSONObject): Reply {
        check(VideoPrepAgent.available && !call.isCancelled)
        var invoked = false
        val result = RigTurn { event ->
            check(!invoked && !call.isCancelled && event.getString("op") == "model")
            invoked = true
            val messages = event.getJSONObject("body").getJSONArray("messages")
            check(messages.length() == 2 && messages.getJSONObject(1).getString("role") == "user")
            val system = messages.getJSONObject(0)
            check(system.getString("role") == "system")
            system.optJSONArray("content")?.let { system.put("content", it.getJSONObject(0).getString("text")) }
            model(JSONObject().put("messages", messages).put("stream", false))
        }.invoke(input.put("mode", "watch"))
        check(invoked && !call.isCancelled && !result.has("error"))
        return Reply(result.getString("text"), result.getBoolean("bullet"), result.optJSONObject("tool"))
    }

    fun local(owner: Activity, body: JSONObject, call: HostChatCall, auto: Boolean,
              frame: Bitmap?, delta: ((String) -> Unit)?): JSONObject {
        val (model, file) = owner.gameModel() ?: throw unavailableGameModel()
        val projector = model.projector?.takeIf { frame != null && it.verified(it.file(owner)) }
        val messages = body.getJSONArray("messages")
        val request = ChatRequest(messages.getJSONObject(0).getString("content"), "",
            listOf(HostChatMessagePayload("user", messages.getJSONObject(1).getString("content"))),
            emptyList(), call, delta, if (projector != null && frame != null) ({ frame }) else null)
        return JSONObject().put("local", LocalEngine.run(file, request, if (auto) 64 else 256))
    }
}
