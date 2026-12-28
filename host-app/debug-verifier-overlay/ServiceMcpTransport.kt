package __PACKAGE__

import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One local exchange per future. Snapshot one JSON object in each direction, never serialize
 * identity. Cancelling that future abandons only its exchange. Executors belong to the host.
 */
internal class ServiceMcpTransport(
    private val server: ServiceMcpServer,
    private val workers: Executor,
    private val timer: ScheduledExecutorService,
) {
    fun exchange(request: JSONObject, context: ToolCallContext, timeoutMs: Long): CompletableFuture<JSONObject> {
        require(timeoutMs > 0)
        val frame = JSONObject(request.toString())
        val expected = frame.get("id")
        val trusted = context.copy(requestId = UUID.randomUUID().toString())
        val response = CompletableFuture<JSONObject>()
        val deadline = timer.schedule({
            response.completeExceptionally(TimeoutException())
        }, timeoutMs, TimeUnit.MILLISECONDS)
        response.whenComplete { _, cause ->
            deadline.cancel(false)
            if ((response.isCancelled || cause is TimeoutException) && frame.opt("method") == "tools/call")
                server.cancel(trusted)
        }
        try {
            workers.execute {
                if (response.isDone) return@execute
                try {
                    val reply = JSONObject(server.dispatch(frame, trusted).toString())
                    check(reply.opt("jsonrpc") == "2.0" && reply.opt("id") == expected)
                    check(reply.has("result") != reply.has("error"))
                    if (reply.has("result")) check(reply.getJSONObject("result").opt("resultType") == "complete")
                    else check(reply.optJSONObject("error") != null)
                    response.complete(reply)
                } catch (_: Exception) {
                    response.completeExceptionally(IllegalStateException("Invalid MCP response"))
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            response.completeExceptionally(e)
        }
        return response
    }
}

internal class ServiceMcpClient(private val port: ServiceMcpTransport) {
    fun discover(ctx: ToolCallContext, timeoutMs: Long) = send("server/discover", ctx, timeoutMs)
    fun list(ctx: ToolCallContext, timeoutMs: Long) = send("tools/list", ctx, timeoutMs)
    fun call(name: String, args: JSONObject, ctx: ToolCallContext, timeoutMs: Long) =
        send("tools/call", ctx, timeoutMs, JSONObject().put("name", name).put("arguments", args))

    private fun send(method: String, ctx: ToolCallContext, timeoutMs: Long, params: JSONObject = JSONObject()):
        CompletableFuture<JSONObject> {
        val meta = JSONObject().put(MCP_PREFIX + "protocolVersion", MCP_VERSION)
            .put(MCP_PREFIX + "clientCapabilities", JSONObject())
            .put(MCP_PREFIX + "clientInfo", JSONObject().put("name", "phub").put("version", "1"))
        val request = JSONObject().put("jsonrpc", "2.0").put("id", UUID.randomUUID().toString())
            .put("method", method).put("params", params.put("_meta", meta))
        return port.exchange(request, ctx, timeoutMs)
    }
}
