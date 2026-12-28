package com.mydeepdesign.phub

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback
import com.lynx.tasm.LynxView
import com.lynx.tasm.LynxViewBuilder
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

// Only the bundled, debug-only page receives this module. No remote loader,
// account, persistent grant, BLE binding or general purpose host port.
class ExampleModule(context: Context, param: Any?) : LynxModule(context, param) {
    private val page = param as ExampleActivity
    @LynxMethod fun servicesOpen(json: String, callback: Callback) = page.authorize(json, callback)
    @LynxMethod fun servicesInvoke(json: String, callback: Callback) = page.request("invoke", json, callback)
    @LynxMethod fun servicesClose(json: String, callback: Callback) = page.request("close", json, callback)
}

class ExampleActivity : Activity() {
    private lateinit var view: LynxView
    private val executor = Executors.newSingleThreadExecutor()
    private val runtime by lazy { HostServiceRuntime(applicationContext) }
    // Only one request is in flight on the serial executor. Enqueue even if
    // the worker resolves the Promise before dispatch returns Pending.
    private val replies = ArrayBlockingQueue<JSONObject>(1)
    private var worker: ServiceWorkerHandle? = null
    private var session = ""
    private var prompt: AlertDialog? = null

    private fun asset(name: String) = assets.open(name).use { it.readBytes() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = LynxViewBuilder().apply {
            registerModule("MiniAppService", ExampleModule::class.java, this@ExampleActivity)
        }.build(this)
        setContentView(view)
        view.renderTemplate(asset("example-miniapp/main.lynx.bundle"), emptyMap<String, Any>())
    }

    private fun deny(callback: Callback) {
        callback.invoke("""{"ok":false,"error":{"code":"permission_denied","message":"Local session denied"}}""")
    }

    fun authorize(json: String, callback: Callback) {
        runOnUiThread {
            if (isDestroyed || isFinishing || prompt?.isShowing == true) return@runOnUiThread deny(callback)
            prompt = AlertDialog.Builder(this)
                .setMessage("Allow this page to read and stop the local demo service?")
                .setPositiveButton(android.R.string.ok) { _, _ -> request("open", json, callback) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> deny(callback) }
                .setOnCancelListener { deny(callback) }.show()
        }
    }

    private fun start(req: JSONObject): JSONObject {
        check(worker == null)
        val manifest = HostServiceManifestParser.parse(asset("example-service/manifest.json"),
            "https://apk.invalid", androidApi = Build.VERSION.SDK_INT)
        val contract = JSONObject(String(asset("example-miniapp/service-dependencies.json")))
        val dependencies = contract.getJSONArray("dependencies")
        check(contract.getInt("schemaVersion") == 1 && dependencies.length() == 1)
        val dependency = dependencies.getJSONObject(0)
        check(manifest.version == "1.0.0" && manifest.apiVersion == 1)
        check(manifest.capabilities == ServiceBleCapabilities(emptyList(), emptyList(), emptyList(), emptyList()))
        check(manifest.file("api.json")?.sha256 == dependency.getString("digest"))
        for (input in listOf(dependency, req)) {
            check(input.getString("serviceId") == manifest.serviceId)
            check(input.getString("versionRange") == "^1.0.0" && input.getInt("apiVersion") == 1)
        }
        check(manifest.files.map { it.path }.sorted() == listOf("api.json", "service.js"))
        val files = manifest.files.associate { file ->
            val bytes = asset("example-service/" + file.path)
            check(bytes.size == file.bytes && HostServicePolicy.sha256Hex(bytes) == file.sha256)
            file.path to bytes
        }
        session = UUID.randomUUID().toString()
        val instance = "demo_" + UUID.randomUUID().toString().replace("-", "")
        worker = runtime.start(ServiceInstanceSpec(instance, bootstrapSessionId = session),
            files.getValue("service.js"), object : ServiceHostPort {
                override fun onEvent(eventJson: String) {
                    runCatching { JSONObject(eventJson).optJSONObject("response") }
                        .getOrNull()?.let { replies.offer(it) }
                }
                override fun onFailure(code: String, message: String) {
                    replies.offer(JSONObject().put("failure", code))
                }
            })
        return JSONObject().put("serviceId", manifest.serviceId).put("version", manifest.version)
            .put("apiVersion", manifest.apiVersion).put("deviceId", "virtual")
            .put("sessionId", session).put("instanceId", instance)
    }

    fun request(operation: String, json: String, callback: Callback) {
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            executor.execute {
                val response = runCatching {
                    val req = JSONObject(json)
                    check(req.getString("operation") == operation && req.getInt("protocolVersion") == 1)
                    val id = UUID.fromString(req.getString("requestId")).toString()
                    val result = if (operation == "open") start(req) else {
                        val current = checkNotNull(worker)
                        check(req.getString("sessionId") == session && req.getString("instanceId") == current.instanceName)
                        if (operation == "close") {
                            close()
                            JSONObject()
                        } else {
                            val method = req.getString("method")
                            check(method == "getState" || method == "stop")
                            replies.clear()
                            current.setSession(session, id)
                            val reply = current.dispatch(ServiceWireRequest(id, session, method,
                                SystemClock.elapsedRealtime() + 2000, "{}"))
                            when (reply) {
                                is ServiceWireResponse.Ok -> {
                                    check(reply.sessionId == session && reply.requestId == id)
                                    JSONObject(reply.resultJson)
                                }
                                is ServiceWireResponse.Pending -> {
                                    check(reply.sessionId == session && reply.requestId == id)
                                    val event = replies.poll(2, TimeUnit.SECONDS) ?: error("Service timed out")
                                    check(!event.has("failure")) { event.getString("failure") }
                                    check(event.getString("sessionId") == session && event.getString("requestId") == id)
                                    check(event.getBoolean("ok")) { "Service rejected the request" }
                                    event.getJSONObject("result")
                                }
                                is ServiceWireResponse.Error -> error(reply.code + " " + reply.message)
                            }
                        }
                    }
                    JSONObject().put("ok", true).put("requestId", id).put("result", result)
                }.getOrElse {
                    close()
                    JSONObject().put("ok", false).put("error", JSONObject()
                        .put("code", "runtime_failed").put("message", it.message ?: "Local service failed"))
                }
                runOnUiThread { if (!isDestroyed) callback.invoke(response.toString()) }
            }
        }
    }

    private fun close() {
        val old = worker
        worker = null
        session = ""
        old?.close("page_closed")
    }

    override fun onDestroy() {
        prompt?.dismiss()
        view.destroy()
        executor.execute { close() }
        executor.shutdown()
        super.onDestroy()
    }
}
