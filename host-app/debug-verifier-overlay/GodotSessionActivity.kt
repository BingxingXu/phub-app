package __PACKAGE__

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.*
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import dev.irisui.buttons.IrisPrimaryButton
import dev.irisui.buttons.IrisSecondaryButton
import dev.irisui.core.IrisText
import dev.irisui.core.IrisTheme
import kotlinx.coroutines.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

internal fun godotGames(activity: Activity) = activity.assets.list("godot").orEmpty()
    .filter { it.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}\\.pck")) }
    .map { it.removeSuffix(".pck") }

// Keep the main process schedulable while the separate Godot Activity is visible.
// The binder carries no capabilities. Only the per-launch Messenger accepts requests.
class GodotInferenceService : android.app.Service() {
    private val binding = Binder()
    override fun onBind(intent: Intent): IBinder = binding
}

// Keep model weights and the existing serialized inference queue in the host process.
class GodotSessionActivity : ComponentActivity() {
    private lateinit var request: GodotRequest
    internal val identity get() = request.identity
    internal val gameTitle get() = request.info.name
    private var sessionId: String? = null
    private var active: HostChatCall? = null
    private var serial = 0
    private var unwatchAccount: (() -> Unit)? = null
    private var observer: Messenger? = null
    private var closing = false
    @Volatile private var epoch = 0
    private val runner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        revoke()
        if (it.resultCode == RESULT_OK && current()) {
            if (sessionId == null && !attach()) closeTask() else launchGame()
        } else closeTask()
    }

    internal fun current() = !closing && !isFinishing && !isDestroyed &&
        ::request.isInitialized && request.current(this)

    internal fun focusTask(): Boolean {
        if (!current()) return false
        return runCatching {
            getSystemService(ActivityManager::class.java).appTasks.first {
                it.taskInfo?.baseIntent?.data == intent.data
            }.moveToFront()
        }.isSuccess
    }

    internal fun closeTask(): Boolean {
        if (closing || isDestroyed) return false
        closing = true
        revoke()
        state("closing")
        finishAndRemoveTask()
        return true
    }

    private fun state(value: String, error: String? = null) {
        sessionId?.let { HostRuntimeRegistry.shared.state(it, value, error) }
    }

    private fun attach(): Boolean = with(identity) {
        val registry = HostRuntimeRegistry.shared
        registry.bindAccount(owner, signedIn)
        sessionId = registry.attach(owner, signedIn, appId, preview, taskId, ::focusTask, ::closeTask)
        sessionId != null
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(HostEnvironment.themedContext(newBase))
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null) return finishAndRemoveTask()
        request = GodotTasks.claim(this) ?: return finishAndRemoveTask()
        applyMiniTaskLabel(gameTitle)
        if (!attach()) return finishAndRemoveTask()
        unwatchAccount = HostSessionStore(this).watchAccount(identity.signedIn) { closeTask() }
        if (!current()) return finishAndRemoveTask()
        if (request.download == null) {
            launchGame()
            return
        }
        val theme = HostTheme(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        theme.applySystemBars(window.decorView, background = theme.pageBackground)
        setContent {
            PhubTheme(theme) {
                var opening by remember { mutableStateOf(false) }
                BackHandler { closeTask() }
                if (opening) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    GodotWarning(gameTitle, onCancel = { closeTask() }, onOpen = {
                        if (!opening) {
                            opening = true
                            launchGame()
                        }
                    })
                }
            }
        }
    }

    private fun revoke() {
        epoch++
        active?.cancel()
        active = null
        runCatching { observer?.send(Message.obtain(null, ACCOUNT_CHANGED)) }
        observer = null
    }

    private fun failed(code: String) {
        state("failed", code)
        sessionId = null
    }

    private fun launchGame(): Job = lifecycleScope.launch {
        if (!current()) { closeTask(); return@launch }
        val ticket = ++epoch
        val manager = getSystemService(ActivityManager::class.java)
        // Activity results can arrive before the previous engine has exited.
        for (attempt in 0..100) {
            if (manager.runningAppProcesses.orEmpty().none {
                    it.uid == android.os.Process.myUid() && it.processName == "$packageName:godot"
                }) break
            if (attempt == 100) {
                failed("engine_busy")
                closeTask()
                return@launch
            }
            delay(50)
        }
        val selection = gameSelection(identity.signedIn)
        val remote = if (selection.engine == "local") null
            else GameRemote(this@GodotSessionActivity, identity.signedIn ?: HOST_GUEST, selection)
        val model = if (remote != null) null else withContext(Dispatchers.IO) { dialogueLocalModel()?.first }
        if (ticket != epoch || !current()) { closeTask(); return@launch }
        val endpoint = Messenger(Handler(mainLooper) { msg ->
            if (msg.sendingUid != android.os.Process.myUid() || ticket != epoch) return@Handler true
            if (!current()) { closeTask(); return@Handler true }
            when (msg.what) {
                WATCH_ACCOUNT -> observer = msg.replyTo
                GODOT_READY -> {
                    state("ready")
                    if (BuildConfig.DEBUG) {
                        val pid = manager.runningAppProcesses.orEmpty().firstOrNull {
                            it.uid == android.os.Process.myUid() && it.processName == "$packageName:godot"
                        }?.pid
                        if (pid != null) getSharedPreferences("mini-runtime-errors", MODE_PRIVATE).edit()
                            .putString("godot-ready", pid.toString()).apply()
                    }
                }
                GODOT_HIDDEN -> state("background")
                GODOT_FAILED -> failed("engine_failed")
                else -> if (model != null || remote != null) handle(msg, model, remote, identity.signedIn)
            }
            true
        })
        // No replayable package or inference endpoint in either Activity's Intent.
        val grants = GodotTickets<Unit>(SystemClock::elapsedRealtime)
        val id = grants.issue(Unit)
        val broker = Messenger(Handler(mainLooper) { msg ->
            if (msg.sendingUid != android.os.Process.myUid() || msg.what != GODOT_CLAIM ||
                ticket != epoch || !current()) return@Handler true
            val reply = msg.replyTo ?: return@Handler true
            if (grants.take(msg.data.getString("id").orEmpty()) == null) return@Handler true
            try {
                val packed = Bundle().apply {
                    putString("game", request.game)
                    putString("owner", identity.owner)
                    putString("companionAccount", identity.signedIn)
                    putString("engine", selection.engine)
                    putString("cloudModel", selection.cloudModel)
                    putString("model", model?.name)
                    putString("title", request.info.name)
                    putString("version", request.info.version)
                    putString("built", request.info.builtAt)
                    putString("published", request.info.publishedAt)
                    putBoolean("development", identity.preview)
                    putString("agentConfig", request.agentConfig.toJson().toString())
                    request.download?.let { putString("download", it.encode()) }
                }.pack(applicationContext)
                try {
                    reply.send(Message.obtain(null, GODOT_GRANTED).apply {
                        data = packed
                        replyTo = endpoint
                    })
                } finally {
                    packed.getParcelable<ParcelFileDescriptor>("file")?.close()
                }
            } catch (_: Exception) {
                failed("delivery_failed")
                closeTask()
            }
            true
        })
        runner.launch(Intent(this@GodotSessionActivity, GodotGameActivity::class.java)
            .putExtra("name", gameTitle.take(64)).putExtra("id", id).putExtra("broker", broker))
    }

    private fun handle(msg: Message, model: LocalFiles?, remote: GameRemote?, signedIn: String?) {
        if (msg.what == 3) {
            if (model == null) return
            val ticket = epoch
            lifecycleScope.launch(Dispatchers.Default) {
                runCatching {
                    val file = model.file(applicationContext)
                    if (model.verified(file)) LocalEngine.prewarm(file) { ticket == epoch }
                }
            }
            return
        }
        val id = msg.arg1
        if (msg.what == 2) {
            if (id == serial) active?.cancel()
            return
        }
        val target = msg.replyTo ?: return
        val body = msg.data
        if (msg.what != 1) return
        fun fail(code: String) {
            runCatching { target.send(Message.obtain().apply {
                arg1 = id
                data = Bundle().apply { putString("error", code) }
            }) }
        }
        val prompt = body.getString("prompt") ?: return
        val input = body.getString("input") ?: return
        if (remote != null && prompt.length + input.length + body.getString("scene").orEmpty().length +
            body.getString("previous").orEmpty().length + body.getString("context").orEmpty().length > 65536) return fail("budget_exceeded")
        if (remote == null && prompt.codePointCount(0, prompt.length) + input.codePointCount(0, input.length) >
            HostPromptComposer.LOCAL_BUDGET) return fail("budget_exceeded")
        val count = body.getInt("choiceCount")
        if (count !in 0..12 || (count != 0 && !body.getBoolean("decision"))) return fail("invalid_actions")
        val ticket = epoch
        active?.cancel()
        val call = HostChatCall()
        active = call
        serial = id
        val decision = body.getBoolean("decision")
        val request = ChatRequest(prompt, "", listOf(HostChatMessagePayload("user", input)), emptyList(),
            call, null, gameTask = if (decision) PromptTask.DECISION else PromptTask.COMPANION, choiceCount = count)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    if (remote != null) {
                        val message = GameMessage(prompt, input, body.getString("scene").orEmpty(),
                            body.getString("previous").orEmpty(), body.getString("context")?.let { org.json.JSONObject(it) })
                        return@runCatching remote.send(message, call)
                    }
                    requireNotNull(model)
                    val file = model.file(applicationContext)
                    if (!model.verified(file)) throw unavailableGameModel()
                    LocalEngine.run(file, request, if (count > 0) 4 else if (decision) 16 else 40) {
                        Log.i("PhubGodot", "local model=${model.name} decision=$decision tokens=$it")
                    }
                }
            }
            if (ticket != epoch || active !== call || call.isCancelled ||
                HostSessionStore(this@GodotSessionActivity).load()?.userId != signedIn) return@launch
            active = null
            runCatching {
                target.send(Message.obtain().apply {
                    arg1 = id
                    data = Bundle().apply {
                        putString("result", result.getOrNull().orEmpty())
                        putString("error", (result.exceptionOrNull() as? HostAgentTurnException)?.code)
                    }
                })
            }
        }
    }

    override fun onDestroy() {
        revoke()
        unwatchAccount?.invoke()
        state("closed")
        GodotTasks.release(this)
        super.onDestroy()
    }
}

@Composable
private fun GodotWarning(gameTitle: String, onCancel: () -> Unit, onOpen: () -> Unit) {
    val colors = IrisTheme.colors
    val type = IrisTheme.typography
    val warning = colorResource(R.color.host_splash_accent)
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
        colors.accent.copy(alpha = .09f), Color.Transparent
    ))), contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { onCancel() } })
        Surface(
            modifier = Modifier.safeDrawingPadding().padding(16.dp).widthIn(max = 420.dp).fillMaxWidth(),
            shape = RoundedCornerShape(28.dp), color = colors.surface, shadowElevation = 6.dp,
        ) {
            Column(Modifier.padding(22.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Icon(painterResource(R.drawable.godot_warning), null,
                            Modifier.size(46.dp).background(warning.copy(alpha = .12f), CircleShape).padding(10.dp),
                            tint = warning)
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            IrisText(stringResource(R.string.host_godot_warning), style = type.label, color = warning)
                            IrisText(gameTitle, Modifier.semantics { heading() },
                                style = type.title.copy(fontWeight = FontWeight.Bold),
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    IrisText(stringResource(R.string.host_godot_risk), Modifier.padding(top = 18.dp),
                        style = type.subtitle.copy(lineHeight = 24.sp), color = colors.contentSecondary)
                    IrisText(stringResource(R.string.host_godot_trust), Modifier.padding(top = 10.dp), style = type.headline)
                }
                BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 22.dp)) {
                    val cancel = stringResource(R.string.host_cancel)
                    val open = stringResource(R.string.host_open)
                    if (maxWidth < 250.dp * LocalDensity.current.fontScale) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            IrisSecondaryButton(cancel, onCancel, Modifier.fillMaxWidth())
                            IrisPrimaryButton(open, onOpen, Modifier.fillMaxWidth())
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            IrisSecondaryButton(cancel, onCancel, Modifier.weight(1f))
                            IrisPrimaryButton(open, onOpen, Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

internal const val GODOT_CLAIM = 6
internal const val GODOT_GRANTED = 7
internal const val GODOT_READY = 8
internal const val GODOT_HIDDEN = 9
internal const val GODOT_FAILED = 10
private const val WATCH_ACCOUNT = 4
private const val ACCOUNT_CHANGED = 5

internal class GameInference(private val endpoint: Messenger, override val model: String?) : LocalGameInference {
    private val ids = java.util.concurrent.atomic.AtomicInteger()

    fun watchAccount(changed: () -> Unit) {
        runCatching {
            endpoint.send(Message.obtain(null, WATCH_ACCOUNT).apply {
                replyTo = Messenger(Handler(Looper.getMainLooper()) {
                    if (it.what == ACCOUNT_CHANGED && it.sendingUid == android.os.Process.myUid()) changed()
                    true
                })
            })
        }.onFailure { changed() }
    }

    override fun prewarm() {
        runCatching { endpoint.send(Message.obtain(null, 3)) }
    }

    // Called only on the companion worker. A late reply has its own mailbox.
    override fun generate(prompt: HostPromptInput, call: HostChatCall, decision: Boolean): String {
        check(model != null)
        return exchange(call, Bundle().apply {
            putString("prompt", prompt.system)
            putString("input", prompt.user)
            putBoolean("decision", decision)
            putInt("choiceCount", prompt.choiceCount)
        })
    }

    fun remote(message: GameMessage, call: HostChatCall) = exchange(call, Bundle().apply {
        putString("prompt", message.system)
        putString("input", message.input)
        putString("scene", message.scene)
        putString("previous", message.previous)
        putString("context", message.context?.toString())
    })

    private fun exchange(call: HostChatCall, payload: Bundle): String {
        if (call.isCancelled) throw HostChatCancelledException()
        val replies = ArrayBlockingQueue<Bundle>(1)
        val id = ids.incrementAndGet()
        endpoint.send(Message.obtain(null, 1, id, 0).apply {
            replyTo = Messenger(Handler(Looper.getMainLooper()) {
                if (it.sendingUid == android.os.Process.myUid() && it.arg1 == id && !call.isCancelled) {
                    replies.offer(it.data)
                }
                true
            })
            data = payload
        })
        val until = SystemClock.elapsedRealtime() + 55000
        while (!call.isCancelled && SystemClock.elapsedRealtime() < until) {
            val reply = replies.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (call.isCancelled) break
            when (reply.getString("error")) {
                "budget_exceeded" -> throw localPromptOverflow()
                "local_model_unavailable" -> throw unavailableGameModel()
            }
            return reply.getString("result").orEmpty().trim()
        }
        runCatching { endpoint.send(Message.obtain(null, 2, id, 0)) }
        if (call.isCancelled) throw HostChatCancelledException()
        throw HostAgentTurnException("inference_timeout", "模型推理超时，请稍后重试")
    }
}

internal data class GodotListing(val name: String, val about: String, val version: String, val build: String)

// Optional APK-owned listing. No network or game-controlled paths are accepted.
internal fun Activity.godotListing(id: String): GodotListing {
    require(id in godotGames(this))
    val metadata = runCatching {
        assets.open("godot/$id.json").bufferedReader().use {
            org.json.JSONObject(it.readText())
        }
    }.getOrNull()
    fun value(key: String, fallback: String) =
        (metadata?.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
    return GodotListing(value("name", id.replace('-', ' ').replaceFirstChar { it.uppercase() }),
        value("description", tr(R.string.host_download_missing)), value("version", BuildConfig.VERSION_NAME),
        value("buildId", "$id@${BuildConfig.VERSION_CODE}"))
}
