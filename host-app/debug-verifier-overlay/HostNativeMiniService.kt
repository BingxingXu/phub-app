package __PACKAGE__

import android.os.Looper
import org.json.JSONObject
import java.util.UUID

/** A native provider gets a single, host-created page capability. Never exposed to the JS bridge. */
internal interface NativeMiniService {
    val serviceId: String
    val version: String
    val contract: ByteArray
    fun invoke(method: String, params: JSONObject): JSONObject
    fun shutdown()
}

/** Synchronous main-thread lane for built-ins. No installation, device lease or JS execution. */
internal class NativeServicePage(
    private val owner: HostServicePageScope,
    private val service: NativeMiniService,
) : ServiceBridgeHost {
    private val schema = HostServiceValueValidator(service.contract)
    private val methods = HostServiceApiContractParser.parse(service.contract).methods
    private var session: Handle? = null
    private var closed = false

    private inner class Handle : SessionHandle {
        override val sessionId = UUID.randomUUID().toString()
        override val instanceId = UUID.randomUUID().toString()
        override val version = service.version
        override fun close() {
            if (session !== this) return
            session = null
            service.shutdown()
        }
    }

    override fun dispatch(scope: String, method: String, request: JSONObject, complete: (ServiceBridgeReply) -> Unit) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val result = try {
            if (scope != owner.id) throw HostServiceException("permission_denied", "wrong page")
            if (closed) throw HostServiceException("session_closed", "page released")
            val raw = request.toString()
            HostServicePolicy.requireMessage(raw, "native request")
            ServiceBridgeReply.Success(when (method) {
                "openSession" -> {
                    HostServiceWire.rejectUnknown(request, setOf("serviceId","versionRange","apiVersion"), method)
                    val open = OpenServiceRequest.parse(raw)
                    if (open.serviceId != service.serviceId || open.apiVersion != 1 ||
                        !HostServiceVersions.satisfies(service.version, open.versionRange))
                        throw HostServiceException("version_mismatch", "incompatible native service")
                    if (session != null) throw HostServiceException("resource_exhausted", "already open")
                    val handle = Handle().also { session = it }
                    JSONObject().put("sessionId",handle.sessionId).put("instanceId",handle.instanceId)
                        .put("serviceId",service.serviceId).put("version",handle.version).put("apiVersion",1)
                }
                "invoke" -> {
                    val call = ServiceInvokeRequest.parse(raw)
                    requireHandle(call.sessionId)
                    if (call.method !in methods || !schema.input(call.method,call.paramsJson))
                        throw HostServiceException("invalid_params", "invalid native call")
                    val value = service.invoke(call.method,request.getJSONObject("params"))
                    if (!schema.output(call.method,value.toString()))
                        throw HostServiceException("runtime_failed", "invalid native result")
                    value
                }
                "close" -> {
                    requireHandle(ServiceSessionRef.parse(raw,method).sessionId).close()
                    JSONObject()
                }
                else -> throw HostServiceException("invalid_params", "unsupported native operation")
            })
        } catch (e: HostServiceException) {
            ServiceBridgeReply.Failure(e.code,e.message.orEmpty())
        } catch (_: org.json.JSONException) {
            ServiceBridgeReply.Failure("invalid_params","invalid native payload")
        }
        complete(result)
    }

    private fun requireHandle(id: String) = session?.takeIf { it.sessionId == id }
        ?: throw HostServiceException("session_closed","unknown native session")

    override fun closeScope(scope: String) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (scope != owner.id || closed) return
        closed = true
        session?.close()
    }
}
