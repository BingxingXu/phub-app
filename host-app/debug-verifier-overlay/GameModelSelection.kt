package __PACKAGE__

import android.app.Activity
import android.content.Context
import java.io.File
import org.json.JSONObject

/** Snapshot the chat setting at game launch. No endpoint or credential crosses the game IPC. */
internal data class GameModelSelection(val engine: String, val cloudModel: String? = null) {
    init { require(engine in setOf("local", "cloud", "custom")) }
}

internal fun Context.gameSelection(signedIn: String?): GameModelSelection {
    val account = signedIn ?: HOST_GUEST
    val settings = getSharedPreferences("chat-settings", 0)
    return when (settings.getString("rig-engine-$account", null)) {
        "cloud" -> if (signedIn != null) GameModelSelection("cloud", settings.getString("model-$account", null))
            else GameModelSelection("local")
        "custom" -> GameModelSelection("custom")
        else -> GameModelSelection("local")
    }
}

// Match BusinessChat.installed: do not silently replace a selected model whose file disappeared.
internal fun Activity.dialogueLocalModel(): Pair<LocalFiles, File>? {
    if (!LocalFiles.supported(this)) return null
    val spec = HostCustomModel(this).local ?: LocalFiles.models.firstOrNull { it.ready(this) } ?: return null
    val file = spec.file(applicationContext)
    return if (spec.verified(file)) spec to file else null
}

internal data class GameMessage(val system: String, val input: String)

/** Only the host process resolves account credentials. A failed turn never retries on another engine. */
internal class GameRemote(private val activity: Activity, private val account: String,
                          private val selection: GameModelSelection) {
    private val store = HostSessionStore(activity)
    private val login = store.load()?.loginId
    val authorization = GameAuthorization(account, { rejected ->
        val auth = HostAuthClient(requireNotNull(hostClientConfig.authOrigin), hostClientConfig.authKey, store)
        val current = auth.restore()
        if (current?.userId != account || current.loginId != login) throw HostAuthMissingException()
        if (rejected == null) auth.requireSession() else auth.refreshAfterUnauthorized(rejected)
    }, { store.load()?.takeIf { it.loginId == login }?.userId })

    fun turn(request: JSONObject, call: HostChatCall): String {
        check(selection.engine != "local" && !request.has("path") && !request.has("profile"))
        return RigGame(call) { send(it, call) }.turn(JSONObject(request.toString()).put("engine", selection.engine))
    }

    fun send(message: GameMessage, call: HostChatCall): String {
        fun checkCurrent() {
            val session = store.load()
            val signedIn = session?.userId
            if (call.isCancelled || session?.loginId != login || account != (signedIn ?: HOST_GUEST) ||
                selection != activity.gameSelection(signedIn)) throw HostChatCancelledException()
        }
        checkCurrent()
        val answer = when (selection.engine) {
            "cloud" -> authorization.run(call) { token ->
                checkCurrent()
                selection.chat(HostNewApi.shared, token, message, call)
            }
            "custom" -> {
                val endpoint = requireNotNull(HostCustomModel(activity, account).saved)
                RigGameProvider.send("custom", endpoint.model, message, call) { body ->
                    endpoint.chatCall(body, false)
                }
            }
            else -> error("Offline game")
        }
        checkCurrent()
        return answer.trim()
    }
}

internal fun GameModelSelection.chat(api: HostNewApi, token: String, message: GameMessage, call: HostChatCall): String {
    check(engine == "cloud")
    return api.game(token, cloudModel, message, call)
}

/** Game turns are non-streaming. Rust handles the provider JSON and complete SSE responses.
 * Android owns credentials, the proxy-aware HTTP call and cancellation. */
@androidx.annotation.Keep
internal object RigGameProvider {
    init { System.loadLibrary("phub_rig") }
    private external fun transform(input: ByteArray): ByteArray?

    private fun codec(input: JSONObject, status: Int = 0): JSONObject {
        val bytes = transform(input.toString().toByteArray())
            ?: throw HostChatException("model", "模型服务不可用。")
        val result = JSONObject(bytes.decodeToString())
        if (!result.has("error")) return result
        val code = result.getString("error")
        if (status != 0 && status !in 200..299) {
            if (input.getString("route") == "cloud") {
                // Only an actual rejection by the model may refresh its key.
                if (status == 401) {
                    if (code == "unauthorized") throw HostNewApi.ModelUnauthorized()
                    throw HostChatException("model_auth", "模型服务认证失败，请检查账户。")
                }
                throw HostApiException(status)
            }
            throw HostChatException("custom_http", "自定义模型请求失败（HTTP $status），请检查配置。")
        }
        throw HostChatException(code, "未能读取模型回复，请检查网络或模型配置。")
    }

    fun send(route: String, model: String, message: GameMessage, call: HostChatCall,
             start: (JSONObject) -> okhttp3.Call): String {
        if (call.isCancelled) throw HostChatCancelledException()
        val body = codec(JSONObject().put("op", "request").put("route", route).put("model", model)
            .put("system", message.system).put("input", message.input).put("stream", false)).getJSONObject("body")
        val task = start(body)
        call.attach(task)
        try {
            task.execute().use { response ->
                val raw = if (response.isSuccessful) {
                    val source = checkNotNull(response.body).source()
                    check(!source.request(2_097_153L))
                    source.readUtf8()
                } else ""
                if (call.isCancelled) throw HostChatCancelledException()
                return codec(JSONObject().put("op", "response").put("route", route)
                    .put("status", response.code).put("body", raw), response.code).getString("text")
            }
        } catch (error: Exception) {
            if (call.isCancelled) throw HostChatCancelledException()
            if (error is HostNewApi.ModelUnauthorized || error is HostApiException || error is HostChatException) throw error
            if (route == "cloud") throw HostChatException("network", "未能读取模型回复，请检查网络或模型配置。")
            throw HostChatException("custom_api", "无法获取回复，请检查网络、API 地址和模型返回格式。")
        } finally {
            call.detach(task)
        }
    }
}
