package __PACKAGE__

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.*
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

internal fun godotGames(activity: Activity) = activity.assets.list("godot").orEmpty()
    .filter { it.matches(Regex("[a-z0-9][a-z0-9_-]{0,63}\\.pck")) }
    .map { it.removeSuffix(".pck") }

// Keep the main process schedulable while the separate Godot Activity is visible.
// Launch grants one private socket. The service binding carries no capabilities.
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
    private var gamePipe: RigGamePipe? = null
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
        val sessions = HostSessionStore(this)
        unwatchAccount = sessions.watchLogin(identity.signedIn, sessions.load()?.loginId) { closeTask() }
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
        gamePipe?.close()
        gamePipe = null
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
        val pinned = if (remote != null) null else withContext(Dispatchers.IO) { dialogueLocalModel() }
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
                    putString("model", pinned?.first?.name)
                    putString("title", request.info.name)
                    putString("version", request.info.version)
                    putString("built", request.info.builtAt)
                    putString("published", request.info.publishedAt)
                    putBoolean("development", identity.preview)
                    putString("agentConfig", request.agentConfig.toJson().toString())
                    request.download?.let { putString("download", it.encode()) }
                }.pack(applicationContext)
                var client: ParcelFileDescriptor? = null
                try {
                    if (pinned != null || remote != null) {
                        val sockets = ParcelFileDescriptor.createSocketPair()
                        client = sockets[1]
                        gamePipe = RigGamePipe.server(sockets[0], selection.engine, pinned,
                            { ticket == epoch }, remote?.let { it::send })
                        // Descriptors must live outside pack(), which may marshal large game metadata.
                        packed.putParcelable("rigPipe", client)
                    }
                    reply.send(Message.obtain(null, GODOT_GRANTED).apply {
                        data = packed
                        replyTo = endpoint
                    })
                } finally {
                    client?.close()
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
internal const val WATCH_ACCOUNT = 4
internal const val ACCOUNT_CHANGED = 5

internal data class GodotListing(
    val name: String, val about: String, val version: String, val build: String,
    val deviceOrientation: String?
)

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
        value("buildId", "$id@${BuildConfig.VERSION_CODE}"),
        value("deviceOrientation", "").takeIf { it == "landscape" || it == "portrait" })
}
