package __PACKAGE__

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import org.json.JSONObject

/** One explicit, user-mediated host task at a time. Register before STARTED. */
internal class ImageStudioLauncher(private val host: ComponentActivity) {
    private var pending: ((Boolean) -> Unit)? = null
    private val result = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val done = pending
        pending = null
        done?.invoke(it.resultCode == Activity.RESULT_OK)
    }
    private var decision: Boolean? = null
    private var asking = false
    private var scope: Any? = null
    private var owner: String? = null
    fun rig(session: Any, raw: String, source: String, done: (Boolean) -> Unit): Boolean {
        if (asking || host.isFinishing || host.isDestroyed || !host.hasWindowFocus()) return false
        val user = HostSessionStore(host).load()?.userId
        if (scope !== session || owner != user) {
            scope = session
            owner = user
            decision = null
        }
        if (raw != "authorize") return decision == true && open(raw, source, done, true)
        decision?.let { done(it); return true }
        asking = true
        fun answer(allowed: Boolean) {
            asking = false
            decision = allowed && !host.isFinishing && HostSessionStore(host).load()?.userId == user
            done(decision == true)
        }
        AlertDialog.Builder(host)
            .setTitle("允许本次使用 AI 助手？")
            .setMessage("你主动点击运行后，任务、Skill 规则和所选照片会发送给模型，可能多次调用并扣费。照片和结果只在宿主展示。拒绝后仍可使用离线功能。")
            .setPositiveButton("允许本次") { _, _ -> answer(true) }
            .setNegativeButton("暂不使用") { _, _ -> answer(false) }
            .setOnCancelListener { answer(false) }
            .show()
        return true
    }
    fun open(raw: String, source: String, done: (Boolean) -> Unit, rig: Boolean = false): Boolean {
        if (pending != null || raw.toByteArray().size > 65536 || !host.hasWindowFocus() || host.isFinishing) return false
        return runCatching {
            val request = JSONObject(raw)
            if (rig) {
                require(request.length() == 4 && request.get("version") == 2 && request.has("skill"))
                request.getJSONObject("skill").getJSONObject("files").getString("SKILL.md")
            } else require(request.length() == 3 && request.get("version") == 1)
            for (name in listOf("analysis","edit")) {
                val text = request.get(name) as String
                require((text.isNotBlank() || rig && name == "edit" && text.isEmpty()) && text.length <= 2000)
            }
            pending = done
            result.launch(Intent(host, ImageStudioActivity::class.java)
                .putExtra("request",request.toString()).putExtra("source",source.take(64))
                .putExtra("owner",HostSessionStore(host).load()?.userId))
            true
        }.getOrElse { pending = null; false }
    }
}
