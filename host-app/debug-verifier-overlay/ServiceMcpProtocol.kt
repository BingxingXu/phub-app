package __PACKAGE__

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal const val MCP_VERSION = "2026-07-28"
internal const val MCP_PREFIX = "io.modelcontextprotocol/"
private const val MAX_TOOL_BYTES = 4096

// Host-only identity. Each exchange gets a new requestId independent of JSON-RPC and model IDs.
internal data class ToolCallContext(
    val principal: ToolPrincipal,
    val turnId: String,
    val toolCallId: String,
    val scopeGeneration: Long,
    val eventVersion: Long,
    val requestId: String = UUID.randomUUID().toString(),
) {
    private val cancelled = AtomicBoolean()
    val isCancelled get() = cancelled.get()
    internal fun cancel() = cancelled.compareAndSet(false, true)
}

internal enum class ToolOutcome { NOT_SENT, REJECTED, UNKNOWN }
internal enum class ToolError { INVALID_ARGUMENTS, CONFLICT, DENIED, UNAVAILABLE, EXECUTION_FAILED, INVALID_RESULT, CANCELLED }
internal sealed class ToolResult {
    class Success(val value: JSONObject) : ToolResult()
    class Failure(val code: ToolError, val outcome: ToolOutcome) : ToolResult()
}

internal interface ToolInvoker {
    // Recheck cancellation before dispatch, including after any queue or permission check.
    fun call(binding: ToolBinding, args: JSONObject, callContext: ToolCallContext): ToolResult
    fun cancel(callContext: ToolCallContext)
}

internal class ServiceMcpServer(private val catalog: ToolCatalog, private val invoker: ToolInvoker) {
    fun cancel(context: ToolCallContext) {
        if (context.cancel()) invoker.cancel(context)
    }

    fun dispatch(envelope: JSONObject, trustedContext: ToolCallContext): JSONObject {
        val id = envelope.opt("id")
        // Inspect decimal precision before any rounding, and echo the original integer unchanged.
        val validId = id is String || (id is Number && id.toDouble().isFinite() &&
            id.toString().toBigDecimalOrNull()?.stripTrailingZeros()?.scale()?.let { it <= 0 } == true)
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", if (validId) id else JSONObject.NULL)
        fun error(code: Int, message: String, data: JSONObject? = null) =
            reply.put("error", JSONObject().put("code", code).put("message", message).put("data", data))
        fun invalid() = error(-32602, "Invalid params")
        val method = envelope.opt("method")
        if (!validId || envelope.opt("jsonrpc") != "2.0" || method !is String ||
            envelope.has("result") || envelope.has("error")) return error(-32600, "Invalid Request")
        val params = envelope.optJSONObject("params") ?: return invalid()
        val meta = params.optJSONObject("_meta") ?: return invalid()
        val requested = meta.opt(MCP_PREFIX + "protocolVersion") as? String ?: return invalid()
        if (meta.optJSONObject(MCP_PREFIX + "clientCapabilities") == null) return invalid()
        if (requested != MCP_VERSION) return error(-32022, "Unsupported protocol version",
            JSONObject().put("supported", JSONArray().put(MCP_VERSION)).put("requested", requested))

        val allowed = when (method) {
            "server/discover", "tools/list" -> setOf("_meta")
            "tools/call" -> setOf("_meta", "name", "arguments")
            else -> return error(-32601, "Method not found")
        }
        if (params.keys().asSequence().any { it !in allowed }) return invalid()
        return try {
            val result = when (method) {
                "server/discover" -> JSONObject().put("supportedVersions", JSONArray().put(MCP_VERSION))
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                    .put("_meta", JSONObject().put(MCP_PREFIX + "serverInfo",
                        JSONObject().put("name", "phub").put("version", "1")))
                "tools/list" -> {
                    val tools = JSONArray()
                    bindings(trustedContext).forEach { tools.put(it.definition) }
                    JSONObject().put("tools", tools)
                }
                else -> {
                    val name = params.opt("name") as? String ?: return invalid()
                    val binding = bindings(trustedContext).singleOrNull { it.review.toolName == name } ?: return invalid()
                    val args = if (params.has("arguments")) params.optJSONObject("arguments") else JSONObject()
                    invoke(binding, args, trustedContext)
                }
            }
            reply.put("result", result.put("resultType", "complete"))
        } catch (_: Exception) {
            error(-32603, "Internal error")
        }
    }

    private fun bindings(ctx: ToolCallContext) =
        catalog.list(ctx.principal).filter { it.key.principal == ctx.principal }

    private fun invoke(binding: ToolBinding, args: JSONObject?, ctx: ToolCallContext): JSONObject {
        val tool = binding.definition
        if (args == null || !ServiceSchemaValue.matches(tool.getJSONObject("inputSchema"), args) ||
            HostServicePolicy.utf8Length(args.toString()) > MAX_TOOL_BYTES)
            return failure(ToolError.INVALID_ARGUMENTS, ToolOutcome.NOT_SENT)
        if (ctx.isCancelled) return failure(ToolError.CANCELLED, ToolOutcome.NOT_SENT)
        return try {
            when (val result = invoker.call(binding, args, ctx)) {
                is ToolResult.Failure -> failure(result.code, result.outcome)
                is ToolResult.Success -> {
                    val visible = JSONObject()
                    for (field in binding.review.resultFields) {
                        if (result.value.has(field)) visible.put(field, result.value.get(field))
                    }
                    if (!ServiceSchemaValue.matches(tool.getJSONObject("outputSchema"), visible) ||
                        HostServicePolicy.utf8Length(visible.toString()) > MAX_TOOL_BYTES)
                        return failure(ToolError.INVALID_RESULT, ToolOutcome.UNKNOWN)
                    content(visible, false).put("structuredContent", visible)
                }
            }
        } catch (_: Exception) {
            failure(ToolError.EXECUTION_FAILED, ToolOutcome.UNKNOWN)
        }
    }

    private fun failure(code: ToolError, outcome: ToolOutcome) =
        content(JSONObject().put("code", code.name.lowercase()).put("outcome", outcome.name.lowercase()), true)

    private fun content(value: JSONObject, failed: Boolean) = JSONObject().put("isError", failed)
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", value.toString())))
}
