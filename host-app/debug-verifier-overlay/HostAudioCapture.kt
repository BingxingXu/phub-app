package __PACKAGE__

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.lynx.react.bridge.Callback
import org.json.JSONObject
import java.util.UUID

/** One controller per verified miniapp session. A projection grant never crosses the JS bridge. */
internal class HostAudioCapture(private val activity:ComponentActivity, private val name:String) {
    private val key=UUID.randomUUID().toString()
    private var pending:Callback?=null
    private var session:CaptureState?=null
    private var dialog:HostPrompt?=null
    private val handler=Handler(Looper.getMainLooper())
    private val projection=activity.activityResultRegistry.register("projection-$key",
        ActivityResultContracts.StartActivityForResult()) { result ->
        val s=session ?: return@register
        if(pending==null) return@register
        if(result.resultCode!=Activity.RESULT_OK || result.data==null) fail(tr(R.string.host_capture_denied))
        else try {
            activity.startForegroundService(Intent(activity,when(SlotProcess.index) {
                0 -> CaptureSlot0::class.java
                1 -> CaptureSlot1::class.java
                else -> HostAudioCaptureService::class.java
            })
                .putExtra("id",s.id).putExtra("grant",result.data))
            handler.postDelayed({ if(session===s && pending!=null) fail(tr(R.string.host_capture_timeout)) },15000)
        } catch (_:Exception) { fail(tr(R.string.host_capture_failed)) }
    }
    private fun requestProjection() {
        if(pending==null) return
        try {
            projection.launch(activity.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        } catch (_:Exception) { fail(tr(R.string.host_capture_request)) }
    }
    private val permissions=activity.activityResultRegistry.register("capture-$key",
        ActivityResultContracts.RequestMultiplePermissions()) {
        if(activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
            requestProjection()
        else fail(tr(R.string.host_capture_permission))
    }

    fun command(op:String, raw:String, cb:Callback) {
        val data=try { require(raw.length<=4096); JSONObject(raw) }
            catch (_:Exception) { return HostCapabilityJson.error(cb,"invalid_value",tr(R.string.host_capture_invalid)) }
        if(op=="support") return HostCapabilityJson.success(cb,JSONObject().put("version",1).put("background",true))
        if(op=="start") {
            if(CaptureState.active!=null || pending!=null) return HostCapabilityJson.error(cb,"busy",tr(R.string.host_capture_busy))
            val rule=try { HostAudioRule.parse(data) }
                catch (_:Exception) { return HostCapabilityJson.error(cb,"invalid_value",tr(R.string.host_capture_settings)) }
            val s=CaptureState(name,rule)
            session=s
            CaptureState.active=s
            pending=cb
            s.onStarted={ error ->
                if(error!=null) fail(error)
                else {
                    val reply=pending
                    pending=null
                    if(reply!=null) HostCapabilityJson.success(reply,JSONObject().put("sessionId",s.id))
                }
            }
            val target=if(rule.source=="self") tr(R.string.host_capture_self) else tr(R.string.host_capture_all)
            val effect=if(rule.vibrate) tr(R.string.host_capture_vibrate) else tr(R.string.host_capture_no_vibration)
            try {
                dialog=HostPrompt(activity)
                    .setTitle(tr(R.string.host_capture_title))
                    .setMessage(tr(R.string.host_capture_disclosure, name.take(48), target, effect))
                    .setNegativeButton(tr(R.string.host_cancel)){fail(tr(R.string.host_capture_cancel))}
                    .setOnCancelListener { fail(tr(R.string.host_capture_cancel)) }
                    .setPositiveButton(tr(R.string.host_capture_once)){
                        val asks=mutableListOf(Manifest.permission.RECORD_AUDIO)
                        if(Build.VERSION.SDK_INT>=33) asks.add(Manifest.permission.POST_NOTIFICATIONS)
                        try { permissions.launch(asks.toTypedArray()) }
                        catch (_:Exception) { fail(tr(R.string.host_capture_record)) }
                    }.show()
            } catch (_:Exception) { fail(tr(R.string.host_capture_prompt)) }
            return
        }
        val s=session
        if(s==null || data.optString("sessionId")!=s.id || pending!=null)
            return HostCapabilityJson.error(cb,"closed",tr(R.string.host_capture_closed))
        when(op) {
            "stop" -> s.stop()
            "pause" -> s.pause(true)
            "resume" -> s.pause(false)
            "status" -> Unit
            else -> return HostCapabilityJson.error(cb,"invalid_value",tr(R.string.host_capture_unknown))
        }
        HostCapabilityJson.success(cb,s.status())
    }
    private fun fail(reason:String) {
        val reply=pending ?: return
        pending=null
        session?.stop()
        HostCapabilityJson.error(reply,"capture_failed",reason)
    }
    fun close() {
        dialog?.dismiss()
        handler.removeCallbacksAndMessages(null)
        fail(tr(R.string.host_capture_page_closed))
        session?.stop()
        projection.unregister()
        permissions.unregister()
    }
}
