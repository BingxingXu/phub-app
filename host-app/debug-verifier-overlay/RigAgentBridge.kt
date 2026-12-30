package __PACKAGE__

import android.app.AlertDialog
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/** One headless Dart isolate per verified foreground app. No Flutter view,
 * activity transitions, credentials or raw filesystem handles in JS/GDScript. */
internal class RigAgentBridge(private val host: ComponentActivity, private val app: String) {
    private val instance = UUID.randomUUID().toString()
    private val store = HostSessionStore(host)
    private val session = store.load()
    private val owner = session?.userId ?: HOST_GUEST
    private val scope = mapOf("app" to app,"owner" to owner,"instance" to instance)
    private val active = mutableMapOf<String,HostChatCall>()
    private var engine: FlutterEngine? = null
    private var channel: MethodChannel? = null
    private var allowed: Boolean? = null
    private var alert: AlertDialog? = null
    private var closed = false
    private var ready = false
    private val backlog = mutableListOf<()->Unit>()
    private val auth by lazy {
        hostClientConfig.takeIf { it.configured && session != null }?.let {
            HostAuthClient(requireNotNull(it.authOrigin), it.authKey, store).apply { restore() }
        }
    }
    private var unwatch: (() -> Unit)? = null
    init {
        val detach = store.watchLogin(session?.userId,session?.loginId) { close() }
        if (closed) detach() else unwatch = detach
    }
    private fun current() = !closed && !host.isFinishing && !host.isDestroyed &&
        store.load()?.loginId == session?.loginId
    fun request(raw: String, done: (String)->Unit) {
        fun fail(code: String) = done(JSONObject().put("ok",false).put("error",code).toString())
        if (!current()) return fail("closed")
        if (raw == "authorizeAgent") {
            fun answer(grant:Boolean) {
                if (grant && current() && !host.hasWindowFocus()) {
                    // AlertDialog's button callback runs before the dialog loses focus.
                    // Deliver consent only once the verified activity regains focus.
                    fun resume(attempt: Int) {
                        when {
                            !current() -> fail("closed")
                            host.hasWindowFocus() -> answer(true)
                            attempt == 0 -> fail("background")
                            else -> host.window.decorView.postDelayed({ resume(attempt - 1) }, 32)
                        }
                    }
                    host.window.decorView.post { resume(50) }
                    return
                }
                allowed = grant && current()
                done(JSONObject().put("ok",true).put("granted",allowed).toString())
            }
            allowed?.let { return answer(it) }
            if (alert != null || !host.hasWindowFocus()) return fail("busy")
            alert = AlertDialog.Builder(host)
                .setTitle("允许此应用在本次使用 AI 工具？")
                .setMessage("应用可保存自己的 Skill 和文件，向模型发送任务、工具结果和所选素材，接收回答和图片。可能调用应用工具、已开启的搜索及生图服务并多次扣费。关闭应用后授权失效。")
                .setPositiveButton("允许本次") { _, _ -> answer(true) }
                .setNegativeButton("拒绝") { _, _ -> answer(false) }
                .setOnCancelListener { answer(false) }.show()
            return
        }
        if (allowed != true) return fail("denied")
        if (!raw.startsWith("v3:") || raw.toByteArray().size>65539) return fail("invalid_request")
        val payload = raw.substring(3)
        val op = runCatching { JSONObject(payload).optString("op") }.getOrNull() ?: return fail("invalid_request")
        if (op !in listOf("poll","cancel","resolve") && !host.hasWindowFocus()) return fail("background")
        fun dispatch(){
            if(!current())return fail("closed")
            channel!!.invokeMethod("request",scope+("raw" to payload),object:MethodChannel.Result{
                override fun success(result: Any?) {
                    if(current() && result is String) done(result) else fail("closed")
                }
                override fun error(code:String,message:String?,details:Any?) = fail("runtime")
                override fun notImplemented() = fail("unsupported")
            })
        }
        if(ready) return dispatch()
        if(backlog.size>=12)return fail("busy")
        backlog.add(::dispatch)
        if(engine==null)start()
    }
    private fun start(){
        val loader=FlutterInjector.instance().flutterLoader()
        val context=host.applicationContext
        loader.startInitialization(context)
        loader.ensureInitializationComplete(context,null)
        val runtime=FlutterEngine(context,null as Array<String>?,false)
        engine=runtime
        val wire=MethodChannel(runtime.dartExecutor.binaryMessenger,"phub/rig/v1")
        channel=wire
        wire.setMethodCallHandler { call, reply ->
            when(call.method){
                "root" -> reply.success(context.filesDir.absolutePath)
                "ready" -> {
                    ready=true
                    reply.success(null)
                    backlog.toList().forEach { it() }
                    backlog.clear()
                }
                "cancel" -> {
                    active.remove(call.argument<String>("task"))?.cancel()
                    reply.success(null)
                }
                "post","search" -> {
                    val id=call.argument<String>("task")
                    val client=auth
                    if(!current() || call.argument<String>("instance")!=instance ||
                        call.argument<String>("owner")!=owner || id==null || client==null || session==null) {
                        reply.error("unauthorized",null,null)
                        return@setMethodCallHandler
                    }
                    if(active.containsKey(id)) {
                        reply.error("busy",null,null)
                        return@setMethodCallHandler
                    }
                    val task=HostChatCall()
                    active[id]=task
                    host.lifecycleScope.launch {
                        try {
                            val value=withContext(Dispatchers.IO) {
                                if(call.method=="search"){
                                    RigSearch(context,HostOwner.read(context).local)
                                        .lookup("chat","/search "+call.argument<String>("query").orEmpty(),task)
                                }else client.forUser(owner){ jwt ->
                                    check(current() && !task.isCancelled)
                                    HostNewApi.shared.studio(jwt,task,requireNotNull(call.argument<String>("op")),
                                        requireNotNull(call.argument<String>("mime")),requireNotNull(call.argument<ByteArray>("body"))) { chunk ->
                                        host.runOnUiThread {
                                            if(current() && !task.isCancelled) wire.invokeMethod("chunk",mapOf("task" to id,"data" to chunk))
                                        }
                                    }
                                }
                            }
                            if(current() && !task.isCancelled)reply.success(value) else if(!closed)reply.error("cancelled",null,null)
                        }catch(e:Exception){
                            val code=when(e){
                                is HostNewApi.StudioRejected -> "http_${e.status}"
                                is java.io.InterruptedIOException -> "timeout"
                                else -> "model_failed"
                            }
                            if(!closed)reply.error(code,null,null)
                        }finally{if(active[id]===task)active.remove(id)}
                    }
                }
                else -> reply.notImplemented()
            }
        }
        runtime.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint(loader.findAppBundlePath(),"rigServiceMain"))
    }
    fun close(){
        if(closed)return
        closed=true
        unwatch?.invoke()
        unwatch = null
        alert?.dismiss()
        active.values.forEach { it.cancel() }
        active.clear()
        backlog.clear()
        channel?.setMethodCallHandler(null)
        engine?.destroy()
        engine=null
    }
}
