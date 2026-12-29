package __PACKAGE__

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.*
import android.util.Log
import android.view.Gravity
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LynxSlot0 : HostMiniappActivity()
class LynxSlot1 : HostMiniappActivity()
class WebGameSlot0 : MiniGameActivity()
class WebGameSlot1 : MiniGameActivity()
class CaptureSlot0 : HostAudioCaptureService()
class CaptureSlot1 : HostAudioCaptureService()

internal object SlotProcess {
    var index: Int? = null
        private set
    lateinit var app: Application
        private set

    // This verifier is the launch-scoped Binder already owned by MiniTaskActivity.
    // The forwarding Lynx Activity can finish before its game first renders.
    const val READY = 10
    const val HIDDEN = 11
    const val FAILED = 12
    const val RETRY = 13
    const val VIDEO = 14
    private class Reporter(val task: Int, val endpoint: Messenger) {
        var observer: DefaultLifecycleObserver? = null
        fun send(what: Int, appId: String? = null) {
            if (reporter !== this) return
            try {
                endpoint.send(Message.obtain(null, what).apply {
                    if (appId != null) data = Bundle().apply { putString("app", appId) }
                })
            } catch (_: RemoteException) { /* The owning task was removed. */ }
        }
    }
    private var reporter: Reporter? = null

    fun video(activity: Activity, owner: String, source: String, endpoint: Messenger?) {
        if (index == null) {
            OnlineSources.update(activity.taskId, owner, source, endpoint)
            return
        }
        val channel = reporter?.takeIf { it.task == activity.taskId } ?: return
        try {
            channel.endpoint.send(Message.obtain(null, VIDEO).apply {
                data = Bundle().apply { putString("source", source) }
                replyTo = endpoint
            })
        } catch (_: RemoteException) { /* The parent task is gone. */ }
    }

    fun connect(activity: Activity, endpoint: IBinder) {
        if (index != null) reporter = Reporter(activity.taskId, Messenger(endpoint))
    }

    fun ready(activity: ComponentActivity, id: String, renderer: String = "lynx") {
        if (BuildConfig.DEBUG && index != null) {
            app.getSharedPreferences("mini-runtime-errors", 0).edit()
                .putString("ready:$index", "$id:${Process.myPid()}")
                .putString("renderer:$index", "$renderer:${Process.myPid()}").apply()
        }
        val channel = reporter?.takeIf { it.task == activity.taskId } ?: return
        channel.observer?.let { activity.lifecycle.removeObserver(it) }
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) { channel.send(READY, id) }
            override fun onPause(owner: LifecycleOwner) { channel.send(HIDDEN, id) }
            override fun onDestroy(owner: LifecycleOwner) {
                if (reporter === channel && channel.observer === this) reporter = null
            }
        }
        channel.observer = observer
        activity.lifecycle.addObserver(observer)
    }

    fun failed(activity: ComponentActivity) {
        val channel = reporter?.takeIf { it.task == activity.taskId } ?: return
        channel.observer?.let { activity.lifecycle.removeObserver(it) }
        channel.observer = null
        channel.send(FAILED)
    }

    fun retry(activity: Activity) {
        reporter?.takeIf { it.task == activity.taskId }?.send(RETRY)
    }

    fun initialize(application: Application, process: String?) {
        app = application
        val slot = (0..1).firstOrNull { process == "${application.packageName}:miniapp$it" } ?: return
        index = slot
        if (Build.VERSION.SDK_INT >= 28) android.webkit.WebView.setDataDirectorySuffix("miniapp$slot")
    }
}

internal object MiniDiagnostics {
    fun record(context: Context, app: String, stage: String, code: Int = 0, fatal: Boolean = true) {
        // Never retain JS text, URLs, manifests, prompts or credentials.
        val key = "${SlotProcess.index ?: "host"}:$stage"
        val event = "${System.currentTimeMillis()} ${app.take(64)} $code fatal=$fatal"
        Log.w("MiniRuntime","$key $event")
        context.applicationContext.getSharedPreferences("mini-runtime-errors",0).edit().putString(key,event).apply()
    }
}

@Suppress("DEPRECATION")
internal fun Activity.applyMiniTaskLabel(name: String) {
    val label = name.take(64)
    setTaskDescription(if (Build.VERSION.SDK_INT >= 28)
        ActivityManager.TaskDescription(label, applicationInfo.icon, 0xff33256a.toInt())
    else ActivityManager.TaskDescription(label))
}

internal data class MiniSlot(val index: Int, val key: String)
internal sealed interface SlotChoice {
    data class Launch(val index: Int) : SlotChoice
    data class Resume(val index: Int) : SlotChoice
    object Full : SlotChoice
}

internal fun chooseMiniSlot(slots: List<MiniSlot>, key: String): SlotChoice {
    slots.firstOrNull { it.key == key }?.let { return SlotChoice.Resume(it.index) }
    return (0..1).firstOrNull { i -> slots.none { it.index == i } }?.let(SlotChoice::Launch) ?: SlotChoice.Full
}

/** The main-process task root outlives its renderer. Only opaque identity goes in recents. */
internal object MiniTasks {
    private data class Running(val slot: MiniSlot, val task: ActivityManager.AppTask, val name: String)
    private val pending = mutableMapOf<String, Pair<MiniSlot, Bundle>>()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    fun take(id: String, slot: MiniSlot): Bundle? = pending.remove(id)?.takeIf { it.first == slot }?.second

    private fun running(context: Context) = context.getSystemService(ActivityManager::class.java).appTasks.mapNotNull { task ->
        val base = runCatching { task.taskInfo?.baseIntent }.getOrNull() ?: return@mapNotNull null
        if (base.component?.className != MiniTaskActivity::class.java.name) return@mapNotNull null
        val slot = descriptor(base) ?: return@mapNotNull null
        Running(slot, task, base.getStringExtra("name").orEmpty())
    }

    fun descriptor(intent: Intent): MiniSlot? {
        val data = intent.data ?: return null
        val index = data.host?.toIntOrNull()?.takeIf { it in 0..1 } ?: return null
        return MiniSlot(index, data.lastPathSegment ?: return null)
    }

    fun identity(owner: String, signedIn: String?, app: String, preview: Boolean, game: String? = null) =
        HostMediaFiles.digest("$owner|${signedIn.orEmpty()}|$app|$preview" + (game?.let { "|$it" } ?: ""))

    fun open(source: Activity, release: Bundle, recent: String?, update: Boolean) {
        if (release.containsKey("agentToken")) release.putString("agentToken", "")
        val app = requireNotNull(release.getString("app"))
        val owner = requireNotNull(release.getString("user"))
        val store = HostSessionStore(source)
        val signedIn = store.load()?.userId
        val preview = release.getBoolean("development")
        val fresh = source.intent.getStringExtra("freshGame")
        val game = recent ?: fresh
        val key = identity(owner,signedIn,app,preview,game)
        val active = running(source)
        val slots = active.map { it.slot } + pending.values.map { it.first }
        val choice = chooseMiniSlot(slots,key)
        val registry = HostRuntimeRegistry.shared
        val opening = registry.pendingId(owner, signedIn, app, preview, game)
        fun cancel(code: String = "cancelled") {
            if (opening != null && opening == registry.pendingId(owner, signedIn, app, preview, game)) registry.fail(opening, code)
        }
        fun current(): Boolean {
            if (source.isDestroyed || source.isFinishing) return false
            val signed = store.load()?.userId
            if (signed != signedIn || owner != store.activeLocalAccountId(signed)) return false
            return opening == null || opening == registry.pendingId(owner, signedIn, app, preview, game)
        }
        fun launch(index: Int) {
            if (!current()) { cancel(); source.finish(); return }
            if (running(source).any { it.slot.index == index } || pending.values.any { it.first.index == index }) {
                cancel("busy")
                android.widget.Toast.makeText(source,"小程序正在切换，请稍后重试",android.widget.Toast.LENGTH_SHORT).show()
                source.finish()
                return
            }
            val id = UUID.randomUUID().toString()
            pending[id] = MiniSlot(index,key) to release
            main.postDelayed({ if (pending.remove(id) != null) cancel("timeout") }, 30000)
            try {
                source.startActivity(Intent(source,MiniTaskActivity::class.java).apply {
                    data = Uri.parse("phub-task://$index/$key")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                    putExtra("launch",id)
                    putExtra("name",release.getString("name"))
                    putExtra("app",app)
                    putExtra("preview",preview)
                    putExtra("recentGame",recent)
                    putExtra("freshGame",fresh)
                })
            } catch (e: Exception) {
                pending.remove(id)
                cancel("launch_failed")
                throw e
            }
            source.finish()
        }
        fun replace(old: Running) {
            // The chooser may have outlived its account or the selected document.
            // Never find a replacement by slot number after the user has chosen.
            if (!current() || !runCatching {
                check(old.task.taskInfo?.baseIntent?.let(::descriptor) == old.slot)
                old.task.finishAndRemoveTask()
            }.isSuccess) {
                cancel()
                source.finish()
                return
            }
            fun waitForClose(remaining: Int) {
                if (source.isDestroyed || source.isFinishing) return cancel()
                if (remaining > 0 && running(source).any { it.slot == old.slot })
                    main.postDelayed({ waitForClose(remaining-1) },100)
                else launch(old.slot.index)
            }
            main.postDelayed({ waitForClose(20) }, 150)
        }
        when (choice) {
            is SlotChoice.Launch -> launch(choice.index)
            is SlotChoice.Resume -> {
                val old = active.firstOrNull { it.slot.index == choice.index }
                if (old != null && (update || preview)) replace(old)
                else {
                    old?.task?.moveToFront()
                    source.finish()
                }
            }
            SlotChoice.Full -> {
                val sheet = HostSheet(source,HostTheme(source),"两个小程序都在运行","选择要关闭的小程序，未保存的进度可能丢失。")
                var chosen = false
                sheet.onClosed = { if (!chosen) { cancel(); source.finish() } }
                active.forEach { old ->
                    sheet.row("关闭 ${old.name}") {
                        if (!chosen) {
                            chosen = true
                            sheet.dismiss()
                            replace(old)
                        }
                    }
                }
                sheet.action("取消") { sheet.dismiss() }
                sheet.show()
            }
        }
    }
}

class MiniTaskActivity : ComponentActivity() {
    private lateinit var slot: MiniSlot
    private lateinit var account: HostSessionStore
    private var unwatch: (() -> Unit)? = null
    private var data: Bundle? = null
    private var renderer: IBinder? = null
    private var launching = false
    private var generation = 0
    private var died = false
    private var sessionId: String? = null
    private val registry get() = HostRuntimeRegistry.shared
    private fun state(value: String, code: String? = null) {
        if (value != "ready") OnlineSources.clear(this)
        sessionId?.let { registry.state(it, value, code) }
        if (value == "failed" || value == "closed") sessionId = null
    }

    @Suppress("DEPRECATION")
    private fun focusTask(): Boolean {
        if (!valid()) return false
        val task = getSystemService(ActivityManager::class.java).appTasks.firstOrNull { task ->
            val info = runCatching { task.taskInfo }.getOrNull() ?: return@firstOrNull false
            val id = if (Build.VERSION.SDK_INT >= 29) info.taskId else info.id
            id == taskId && MiniTasks.descriptor(info.baseIntent) == slot
        } ?: return false
        task.moveToFront()
        return true
    }

    private fun closeTask(): Boolean {
        if (isDestroyed || isFinishing) return false
        finishAndRemoveTask()
        return true
    }

    private fun attachSession(): Boolean {
        if (!valid()) return false
        val user = owner()
        val signed = account.load()?.userId
        registry.bindAccount(user, signed)
        sessionId = registry.attach(user, signed, appId, preview, taskId, ::focusTask, ::closeTask, gameKey)
        return sessionId != null
    }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val death = IBinder.DeathRecipient {
        main.post {
            if (renderer?.isBinderAlive == false && !isFinishing && !isDestroyed) {
                died = true
                state("failed", "renderer_died")
                MiniDiagnostics.record(this, appId, "slot${slot.index}-death")
            }
        }
    }
    private val gameKey get() = intent.getStringExtra("recentGame") ?: intent.getStringExtra("freshGame")
    private val appId get() = intent.getStringExtra("app").orEmpty()
    private val preview get() = intent.getBooleanExtra("preview",false)
    private val runner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        detach()
        launching = false
        if (result.resultCode == RESULT_OK) {
            state("closing")
            finishAndRemoveTask()
        }
        else if (!isFinishing) {
            MiniDiagnostics.record(this, appId,"slot${slot.index}-exit",result.resultCode)
            failure("小程序已停止，可重新打开。")
        }
    }

    private fun detach() {
        OnlineSources.clear(this)
        generation++
        renderer?.let { runCatching { it.unlinkToDeath(death,0) } }
        renderer = null
    }

    private fun owner(): String {
        val signed = account.load()?.userId
        return account.activeLocalAccountId(signed)
    }
    private fun valid() = !isDestroyed && !isFinishing &&
        slot.key == MiniTasks.identity(owner(),account.load()?.userId,appId,preview,gameKey)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        slot = MiniTasks.descriptor(intent) ?: return finishAndRemoveTask()
        account = HostSessionStore(this)
        if (!attachSession()) return finishAndRemoveTask()
        val name = intent.getStringExtra("name").orEmpty()
        applyMiniTaskLabel(name)
        unwatch = account.watchAccount(account.load()?.userId) {
            registry.bindAccount(owner(), account.load()?.userId)
            if (!isFinishing) finishAndRemoveTask()
        }
        data = MiniTasks.take(intent.getStringExtra("launch").orEmpty(),slot)
        val ready = data
        if (ready != null) startRenderer(ready,restoring=false)
        else if (state?.getBoolean("running") == true) {
            // Android restores the top Activity first. Its consumed ticket will fail closed.
            launching = true
        } else recover()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("running",launching)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (!::slot.isInitialized || isFinishing) return
        if (!valid()) return finishAndRemoveTask()
        if (launching && (died || data == null)) {
            launching = false
            detach()
            if (died) failure("小程序进程已退出") else recover()
        }
    }

    private fun recover() {
        if (!valid()) return finishAndRemoveTask()
        if (preview) return failure("预览已失效，请从工作台重新打开。",false)
        val user = owner()
        val epoch = ++generation
        setContentView(HostTheme(this).body("正在校验小程序…").apply { gravity=Gravity.CENTER })
        lifecycleScope.launch {
            val release = withContext(Dispatchers.IO) {
                runCatching {
                    listOf("v1","v2").firstNotNullOfOrNull { version ->
                        hostClientConfig.releaseOrigin?.resolve("/distribution/$version/apps/$appId/manifest")
                            ?.let { DebugBundleVerifier.cachedPublicRelease(applicationContext,it,user) }
                    }
                }.getOrNull()
            }
            if (epoch != generation || !valid()) return@launch
            if (release == null || release.appId != appId || release.playerDigest != null || release.miniGame?.spec?.mode == "godot") {
                failure("请返回 PHub 重新验证此小程序。",false)
                return@launch
            }
            val token = "" // Filled at delivery from the current session.
            startRenderer(HostMiniappActivity.verifiedBundle(HostMiniappActivity.LaunchResult.Ready(release,user,token)))
        }
    }

    private fun failure(message: String, retry: Boolean = true) {
        state("failed", "launch_failed")
        val theme = HostTheme(this)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(theme.body(message))
            if (retry) addView(theme.button("重新打开",primary=true).apply {
                setOnClickListener {
                    isEnabled = false
                    if (data != null && !preview && valid()) startRenderer(requireNotNull(data)) else recover()
                }
            })
            addView(theme.textButton("关闭").apply { setOnClickListener { finishAndRemoveTask() } })
        })
    }

    private fun startRenderer(release: Bundle, restoring: Boolean = true) {
        if (launching || !valid()) return
        if (sessionId == null && !attachSession()) return finishAndRemoveTask()
        val epoch = ++generation
        died = false
        data = release
        val verifier = Messenger(Handler(Looper.getMainLooper()) { request ->
            if (request.sendingUid != Process.myUid() || epoch != generation || !valid()) return@Handler true
            if (request.what != HostMiniappActivity.VERIFY) {
                if (renderer == null) return@Handler true
                when (request.what) {
                    SlotProcess.VIDEO -> {
                        val source = request.data.getString("source") ?: return@Handler true
                        if (source.length == 36 && sessionId != null)
                            OnlineSources.update(this, owner(), source, request.replyTo)
                    }
                    SlotProcess.READY -> if (request.data.getString("app") == appId) state("ready")
                    SlotProcess.HIDDEN -> if (request.data.getString("app") == appId) state("background")
                    SlotProcess.FAILED -> state("failed", "renderer_failed")
                    SlotProcess.RETRY -> if (sessionId == null) attachSession()
                }
                return@Handler true
            }
            val reply = request.replyTo ?: return@Handler true
            try {
                if (renderer == null) {
                    renderer = reply.binder
                    reply.binder.linkToDeath(death,0)
                }
                val packed = Bundle(release).apply {
                    if (containsKey("agentToken")) putString("agentToken",account.load()?.accessToken.orEmpty())
                }.pack(applicationContext)
                try {
                    reply.send(Message.obtain().apply {
                        what = HostMiniappActivity.VERIFIED
                        data = packed
                    })
                } finally {
                    packed.getParcelable<ParcelFileDescriptor>("file")?.close()
                }
            } catch (_: Exception) {
                state("failed", "delivery_failed")
                MiniDiagnostics.record(this,appId,"delivery")
            }
            true
        })
        val ticket = File.createTempFile("host-launch-", ".ticket",cacheDir)
        val target = if (slot.index == 0) LynxSlot0::class.java else LynxSlot1::class.java
        launching = true
        runner.launch(Intent(this,target).apply {
            putExtra("ticket",ticket.name)
            putExtra("taskRestore",restoring)
            putExtra("kind",release.getString("kind"))
            putExtra("name",release.getString("name"))
            putExtra("recentGame",intent.getStringExtra("recentGame"))
            putExtra("freshGame",intent.getStringExtra("freshGame"))
            putExtras(Bundle().apply { putBinder("verifier",verifier.binder) })
        })
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) state("closed")
        detach()
        unwatch?.invoke()
        data = null
        super.onDestroy()
    }
}
