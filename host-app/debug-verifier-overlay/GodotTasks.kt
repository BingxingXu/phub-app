package __PACKAGE__

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.UUID

internal data class GodotIdentity(
    val owner: String, val signedIn: String?, val appId: String,
    val releaseId: String?, val buildId: String, val preview: Boolean,
) {
    fun matchesAccount(currentOwner: String, currentSignedIn: String?) =
        currentOwner == owner && currentSignedIn == signedIn
}

internal enum class GodotChoice { OPEN, FOCUS, REPLACE }

internal fun chooseGodotTask(running: GodotIdentity?, next: GodotIdentity) = when (running) {
    null -> GodotChoice.OPEN
    next -> GodotChoice.FOCUS
    else -> GodotChoice.REPLACE
}

/** Single outstanding capability, consumed only on the main queue. */
internal class GodotTickets<T : Any>(private val now: () -> Long) {
    private var token: String? = null
    private var expires = 0L
    var pending: T? = null
        private set

    fun issue(value: T): String {
        check(pending == null)
        pending = value
        expires = now() + 30_000
        return UUID.randomUUID().toString().also { token = it }
    }

    fun revoke(id: String): T? {
        if (id != token) return null
        token = null
        return pending.also { pending = null }
    }

    fun take(id: String): T? = revoke(id)?.takeIf { now() < expires }
}

internal data class GodotRequest(
    val identity: GodotIdentity,
    val game: String,
    val info: HostGameInfo,
    val download: MiniGamePackage? = null,
    val agentConfig: AgentConfig = AgentConfig(),
) {
    init {
        require(info.appId == identity.appId && info.buildId == identity.buildId &&
            info.releaseId == identity.releaseId && info.development == identity.preview)
        if (download == null) require(info.bundled && info.appId == "godot-$game")
        else require(!info.bundled && download.appId == game && download.appId == info.appId &&
            download.releaseId == info.releaseId && download.buildId == info.buildId &&
            download.spec.mode == "godot" && download.spec.engineVersion == GODOT_VERSION)
    }

    fun current(context: Context): Boolean {
        val store = HostSessionStore(context)
        val signedIn = store.load()?.userId
        return identity.matchesAccount(store.activeLocalAccountId(signedIn), signedIn)
    }

    fun cancel(code: String = "cancelled") = with(identity) {
        HostRuntimeRegistry.shared.cancel(owner, signedIn, appId, preview, code)
    }
}

/** One dedicated document. The verified package and account never enter the recents Intent. */
internal object GodotTasks {
    private val tickets = GodotTickets<GodotRequest>(SystemClock::elapsedRealtime)
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var root: GodotSessionActivity? = null
    private var switching = false

    fun openBundled(activity: Activity, id: String, owner: String): Boolean {
        if (id !in godotGames(activity)) return false
        val listing = activity.godotListing(id)
        val info = HostGameInfo(listing.name, "godot-$id", null, listing.build, listing.version, null, null,
            development = false, bundled = true)
        return open(activity, GodotRequest(identity(activity, owner, info), id, info))
    }

    fun identity(activity: Activity, owner: String, info: HostGameInfo) = GodotIdentity(owner,
        HostSessionStore(activity).load()?.userId, info.appId, info.releaseId, info.buildId, info.development)

    fun open(activity: Activity, request: GodotRequest): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        fun done() { if (activity is HostMiniappActivity) activity.finish() }
        fun reject(code: String): Boolean {
            request.cancel(code)
            done()
            return false
        }
        if (!request.current(activity)) return reject("account_changed")
        val pending = tickets.pending
        if (pending?.identity == request.identity) { done(); return true }
        if (switching || pending != null) return reject("busy")
        val active = root
        fun launch(): Boolean {
            if (activity.isDestroyed || activity.isFinishing || !request.current(activity)) return reject("cancelled")
            // Process death may have left a document with a consumed, unrecoverable ticket.
            for (task in activity.getSystemService(ActivityManager::class.java).appTasks) {
                val component = runCatching { task.taskInfo?.baseIntent?.component?.className }.getOrNull()
                if (component == GodotSessionActivity::class.java.name) runCatching { task.finishAndRemoveTask() }
            }
            val id = tickets.issue(request)
            main.postDelayed({ tickets.revoke(id)?.cancel("timeout") }, 30_000)
            try {
                activity.startActivity(Intent(activity, GodotSessionActivity::class.java).apply {
                    data = Uri.parse("phub-godot://task/$id")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                    putExtra("name", request.info.name.take(64))
                })
            } catch (_: RuntimeException) {
                tickets.revoke(id)
                return reject("launch_failed")
            }
            done()
            return true
        }
        when (chooseGodotTask(active?.identity, request.identity)) {
            GodotChoice.OPEN -> return launch()
            GodotChoice.FOCUS -> {
                if (active?.focusTask() != true) return reject("busy")
                done()
                return true
            }
            GodotChoice.REPLACE -> {
                checkNotNull(active)
                switching = true
                fun cancel() { switching = false; reject("cancelled") }
                fun replace() {
                    if (!request.current(activity) || (root != null && root !== active)) return cancel()
                    active.closeTask()
                    fun waitForClose(attempts: Int) {
                        if (root === active && attempts > 0) {
                            main.postDelayed({ waitForClose(attempts - 1) }, 50)
                        } else {
                            switching = false
                            if (root == null) launch() else reject("busy")
                        }
                    }
                    waitForClose(100)
                }
                if (!active.current()) { replace(); return true }
                var confirmed = false
                val dialog = HostPrompt(activity)
                    .setTitle(tr(R.string.host_godot_switch))
                    .setMessage(tr(R.string.host_godot_switch_message, request.info.name, active.gameTitle))
                    .setNegativeButton(tr(R.string.host_cancel), null)
                    .setPositiveButton(tr(R.string.host_open)) { confirmed = true; replace() }
                val lifecycle = (activity as? LifecycleOwner)?.lifecycle
                val observer = object : DefaultLifecycleObserver {
                    override fun onDestroy(owner: LifecycleOwner) { dialog.dismiss() }
                }
                dialog.setOnDismissListener {
                    lifecycle?.removeObserver(observer)
                    if (!confirmed) cancel()
                }
                lifecycle?.addObserver(observer)
                dialog.show()
                return true
            }
        }
    }

    fun claim(activity: GodotSessionActivity): GodotRequest? {
        val uri = activity.intent.data ?: return null
        if (!activity.isTaskRoot || uri.scheme != "phub-godot" || uri.host != "task" || root != null) return null
        val waiting = tickets.pending ?: return null
        val request = tickets.take(uri.lastPathSegment ?: return null)
        if (request == null) {
            if (tickets.pending == null) waiting.cancel("timeout")
            return null
        }
        if (!request.current(activity)) {
            request.cancel("account_changed")
            return null
        }
        root = activity
        return request
    }

    fun release(activity: GodotSessionActivity) {
        if (root === activity) root = null
    }
}
