package __PACKAGE__

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.mydeepdesign.phub.service.IHostServiceHost
import com.mydeepdesign.phub.service.IHostServiceWorker
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** One isolated instance request. Budgets mirror `shared/contracts/miniservice.ts` §8. */
internal data class ServiceInstanceSpec(
    val instanceName: String,
    val heapBytes: Int = HostServicePolicy.DEFAULT_HEAP_BYTES,
    val stackBytes: Int = HostServicePolicy.DEFAULT_STACK_BYTES,
    val execSliceMs: Int = HostServicePolicy.DEFAULT_EXEC_SLICE_MS,
    val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    /** Trusted instance bootstrap session for onStart-time host ports. */
    val bootstrapSessionId: String = "",
    val restricted: Boolean = false,
) {
    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000L
    }
}

/** Host-side port for asynchronous isolated-worker output. Never carries credentials. */
internal interface ServiceHostPort {
    fun onEvent(eventJson: String)
    fun onFailure(code: String, message: String)

    /**
     * Dedicated termination channel. It fires at most once when the worker process is lost
     * or a Binder call fails. The broker must terminate sessions and run the native stop
     * plan; it must not auto-restart the worker.
     */
    fun onTerminated(code: String, message: String) {}
}

/** Handle to one isolated worker; all methods are safe to call more than once. */
internal interface ServiceWorkerHandle {
    val instanceName: String
    val isAlive: Boolean
    fun dispatch(request: ServiceWireRequest): ServiceWireResponse
    fun hostResolve(payloadJson: String)
    fun hostEvent(payloadJson: String)
    fun setSession(sessionId: String, requestId: String)
    fun close(reason: String)
    fun kill()
}

/**
 * Binds isolated worker processes with API 29 `bindIsolatedService`.
 *
 * The service code never crosses Binder as a byte array: the host writes it to the read end
 * of a pipe and hands the worker a `ParcelFileDescriptor`. Ordinary messages are capped at
 * 64 KiB before they are marshalled (`HostServicePolicy.requireMessage`).
 *
 * Below API 29 `start` throws `host_incompatible`; there is no in-process fallback.
 */
internal class HostServiceRuntime(private val context: Context) {
    private val active = ConcurrentHashMap<String, WorkerHandle>()
    private val connectionExecutor = Executor { command -> command.run() }

    fun start(
        instance: ServiceInstanceSpec,
        code: ByteArray,
        host: ServiceHostPort,
        reclaimSession: (() -> Unit)? = null,
    ): ServiceWorkerHandle {
        val admission = HostServiceAdmissions.evaluate(
            apiLevel = Build.VERSION.SDK_INT,
            activeWorkers = 0, // capacity is checked atomically after input validation
            instanceName = instance.instanceName,
            code = code,
            declaredLength = code.size,
            declaredDigest = HostServicePolicy.sha256Hex(code),
            heapBytes = instance.heapBytes,
            stackBytes = instance.stackBytes,
            execSliceMs = instance.execSliceMs,
        )
        val accepted = when (admission) {
            is HostServiceAdmission.Reject ->
                throw HostServiceException(admission.code, admission.message)

            is HostServiceAdmission.Start -> admission
        }
        val kind = if (instance.restricted) WorkerKind.SESSION else WorkerKind.DEVICE
        val permit = try {
            capacity.reserveWorker(kind, accepted.instanceName, reclaimSession)
        } catch (error: HostServiceException) {
            HostServiceLog.warn("worker admission rejected: ${error.message}")
            throw error
        }
        val handle = WorkerHandle(accepted.instanceName, host, instance.restricted, permit)
        try {
            bind(handle)
            val remote = handle.awaitBinder(instance.connectTimeoutMs)
            remote.start(
                accepted.instanceName,
                instance.heapBytes,
                instance.stackBytes,
                instance.execSliceMs,
                instance.restricted,
            )
            handle.markStarted()
            if (instance.bootstrapSessionId.isNotEmpty()) {
                remote.setSession(instance.bootstrapSessionId, "")
            }
            if (!deliverCode(remote, code, accepted.sha256Hex) && instance.restricted) {
                throw HostServiceException("runtime_failed", "session startup failed")
            }
            return handle
        } catch (error: Throwable) {
            handle.kill()
            throw error
        }
    }

    private fun bind(handle: WorkerHandle) {
        val intent = Intent(context, HostServiceWorker::class.java)
            .putExtras(
                Bundle().apply {
                    putBinder(HostServiceWorker.EXTRA_HOST_CALLBACK, handle.callback.asBinder())
                },
            )
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val remote = service?.let { IHostServiceWorker.Stub.asInterface(it) }
                if (remote == null) {
                    handle.onBindFailed("isolated worker returned no binder")
                } else {
                    handle.onConnected(remote)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                handle.onLost()
            }

            override fun onBindingDied(name: ComponentName?) {
                handle.onLost()
            }
        }
        handle.attach(connection)

        @Suppress("NewApi")
        val bound = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.bindIsolatedService(
                intent,
                Context.BIND_AUTO_CREATE,
                handle.instanceName,
                connectionExecutor,
                connection,
            )
        } else {
            false
        }
        if (!bound) {
            throw HostServiceException(
                "service_unavailable",
                "bindIsolatedService rejected ${handle.instanceName}",
            )
        }

        handle.publish()
    }

    /** Hands the verified package to the worker through a read-only pipe. */
    private fun deliverCode(remote: IHostServiceWorker, code: ByteArray, digest: String): Boolean {
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val failure = AtomicReference<Throwable?>(null)
        val writer = Thread({
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { it.write(code) }
            } catch (error: Throwable) {
                failure.set(error)
            }
        }, "phub-service-code-host")
        writer.isDaemon = true
        writer.start()
        try {
            val loaded = remote.loadService(readEnd, code.size, digest)
            failure.get()?.let {
                throw HostServiceException(
                    "installation_invalid",
                    it.message ?: "service code transfer failed",
                )
            }
            return loaded
        } finally {
            runCatching { readEnd.close() }
            runCatching { writer.join(CODE_WRITE_JOIN_MS) }
        }
    }

    /**
     * Kills every worker owned by this runtime. Used when the whole host goes to the
     * background or the account changes; no session may survive.
     */
    fun killAll(reason: String): Int {
        val handles = synchronized(active) { active.values.toList() }
        handles.forEach { it.kill() }
        HostServiceLog.warn("all workers killed: $reason (${handles.size})")
        return handles.size
    }

    fun activeCount(): Int = active.size

    fun activeInstanceNames(): Set<String> = active.keys.toSet()

    private fun encodeRequest(request: ServiceWireRequest): String {
        val params = try {
            JSONTokener(request.paramsJson.ifBlank { "null" }).nextValue()
        } catch (_: Exception) {
            throw HostServiceException("invalid_params", "params must be JSON")
        }
        // request.deadlineMs is an absolute elapsedRealtime instant; the wire field
        // is the remaining duration the worker may spend on this call.
        val remaining = (request.deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        return JSONObject()
            .put("protocolVersion", 1)
            .put("requestId", request.requestId)
            .put("sessionId", request.sessionId)
            .put("operation", "invoke")
            .put("method", request.method)
            .put("params", params)
            .put("deadlineMs", remaining)
            .toString()
    }

    private fun decodeResponse(reply: String, request: ServiceWireRequest, restricted: Boolean): ServiceWireResponse {
        val json = try {
            JSONObject(reply)
        } catch (_: Exception) {
            return ServiceWireResponse.Error(
                request.requestId,
                request.sessionId,
                "runtime_failed",
                "isolated worker returned a non-JSON response",
            )
        }
        if (json.optBoolean("ok", false)) {
            val requestId = json.optString("requestId", request.requestId)
            val sessionId = json.optString("sessionId", request.sessionId)
            if (json.optBoolean("pending", false)) {
                return ServiceWireResponse.Pending(requestId, sessionId)
            }
            val result = json.opt("result")
            return ServiceWireResponse.Ok(
                requestId,
                sessionId,
                if (restricted && result is String) JSONObject.quote(result) else result?.toString() ?: "null",
            )
        }
        val error = json.optJSONObject("error")
        return ServiceWireResponse.Error(
            json.optString("requestId", request.requestId),
            json.optString("sessionId", request.sessionId),
            error?.optString("code").orEmpty().ifEmpty { "runtime_failed" },
            error?.optString("message").orEmpty().ifEmpty { "isolated worker returned an error" },
            error?.optBoolean("retryable", false) ?: false,
        )
    }

    private inner class WorkerHandle(
        override val instanceName: String,
        private val port: ServiceHostPort,
        val restricted: Boolean,
        private val permit: ServiceCapacity.Permit,
    ) : ServiceWorkerHandle {
        private val lifecycle = HostWorkerLifecycle()
        private val bindLatch = CountDownLatch(1)
        private val bindFailure = AtomicReference<String?>(null)
        private val cleaned = java.util.concurrent.atomic.AtomicBoolean(false)
        private val destroyed = java.util.concurrent.atomic.AtomicBoolean(false)

        override val isAlive: Boolean
            get() = remote != null &&
                lifecycle.phase != HostWorkerPhase.CLOSED &&
                lifecycle.phase != HostWorkerPhase.DESTROYED

        @Volatile
        private var remote: IHostServiceWorker? = null

        @Volatile
        private var connection: ServiceConnection? = null

        val callback: IHostServiceHost.Stub = object : IHostServiceHost.Stub() {
            override fun onEvent(eventJson: String) {
                try {
                    HostServicePolicy.requireMessage(eventJson, "event")
                    if (restricted && JSONObject(eventJson).optString("port") !in SESSION_PORTS)
                        throw HostServiceException("permission_denied", "forbidden session port")
                    port.onEvent(eventJson)
                } catch (error: Throwable) {
                    port.onFailure("runtime_failed", error.message ?: "invalid event")
                }
            }

            override fun onFailure(code: String, message: String) {
                port.onFailure(code, message)
            }
        }

        fun attach(connection: ServiceConnection) {
            this.connection = connection
        }

        @Synchronized fun publish() {
            // A disconnect can run inline before bindIsolatedService returns.
            if (!destroyed.get()) active[instanceName] = this
        }

        @Synchronized fun onConnected(service: IHostServiceWorker) {
            if (destroyed.get()) return
            remote = service
            bindLatch.countDown()
        }

        fun onBindFailed(message: String) {
            bindFailure.compareAndSet(null, message)
            bindLatch.countDown()
        }

        fun onLost() {
            val notify = destroyed.compareAndSet(false, true)
            lifecycle.kill()
            onBindFailed("isolated worker disconnected")
            teardown()
            if (notify) notifyTermination(disconnected = true)
        }

        private fun reportTerminated() {
            if (!destroyed.compareAndSet(false, true)) return
            lifecycle.kill()
            if (remote?.asBinder()?.isBinderAlive != true) {
                teardown()
            } else {
                // A failed transaction does not prove death. Keep the permit until
                // destruction is confirmed without blocking the native stop notification.
                Thread({ destroyWorker() }, "worker-failure-cleanup").start()
            }
            notifyTermination(disconnected = false)
        }

        private fun notifyTermination(disconnected: Boolean) {
            val message = "isolated worker disconnected"
            runCatching { port.onTerminated("service_unavailable", message) }
            if (disconnected) runCatching { port.onFailure("service_unavailable", message) }
        }

        fun awaitBinder(timeoutMs: Long): IHostServiceWorker {
            val connected = bindLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            bindFailure.get()?.let {
                throw HostServiceException("service_unavailable", it)
            }
            if (!connected) {
                throw HostServiceException(
                    "service_unavailable",
                    "timed out after ${timeoutMs}ms waiting for $instanceName",
                )
            }
            return remote ?: throw HostServiceException(
                "service_unavailable",
                "worker $instanceName did not provide a binder",
            )
        }

        fun markStarted() {
            lifecycle.markStarted()
        }

        override fun dispatch(request: ServiceWireRequest): ServiceWireResponse {
            if (
                destroyed.get() ||
                lifecycle.phase == HostWorkerPhase.CLOSED ||
                lifecycle.phase == HostWorkerPhase.DESTROYED
            ) {
                throw HostServiceException("session_closed", "worker $instanceName is closed")
            }
            val current = remote ?: throw HostServiceException(
                "service_unavailable",
                "worker $instanceName is not connected",
            )
            val payload = HostServicePolicy.requireMessage(encodeRequest(request), "request")
            val reply = try {
                current.dispatch(payload)
            } catch (error: Throwable) {
                // A Binder transaction failure means the isolated process is gone or
                // unresponsive. Report the dedicated termination channel once; the broker
                // stops output and closes sessions instead of retrying automatically.
                reportTerminated()
                throw HostServiceException(
                    "service_unavailable",
                    error.message ?: "dispatch failed",
                )
            }
            HostServicePolicy.requireMessage(reply, "response")
            return decodeResponse(reply, request, restricted)
        }

        override fun close(reason: String) {
            if (!destroyed.compareAndSet(false, true)) return
            lifecycle.close()
            runCatching { remote?.close(reason) }
            teardown()
        }

        override fun hostResolve(payloadJson: String) {
            runCatching {
                val payload = HostServicePolicy.requireMessage(payloadJson, "host reply")
                remote?.hostResolve(payload)
            }.onFailure { reportTerminated() }
        }

        override fun hostEvent(payloadJson: String) {
            runCatching {
                val payload = HostServicePolicy.requireMessage(payloadJson, "host event")
                remote?.hostEvent(payload)
            }.onFailure { reportTerminated() }
        }

        override fun setSession(sessionId: String, requestId: String) {
            runCatching {
                if (sessionId.length > 64 || requestId.length > 128) return
                remote?.setSession(sessionId, requestId)
            }.onFailure { reportTerminated() }
        }

        override fun kill() {
            if (!destroyed.compareAndSet(false, true)) return
            lifecycle.kill()
            // Refuse new dispatches before the destroy Binder call. A dispatch that is
            // already inside the worker is safe: nativeDestroy waits on the instance
            // lock and the JNI refcount keeps the runtime alive until it returns.
            destroyWorker()
        }

        private fun destroyWorker() {
            val worker = remote
            try {
                worker?.destroy()
            } catch (error: Exception) {
                val binder = worker?.asBinder()
                if (binder != null && binder.isBinderAlive) {
                    HostServiceLog.warn("worker destroy unconfirmed", error)
                    try {
                        binder.linkToDeath({ teardown() }, 0)
                        unbind()
                        return
                    } catch (_: android.os.RemoteException) {
                        // Already dead.
                    }
                }
            }
            teardown()
        }

        private fun unbind() {
            val bound = synchronized(this) { connection.also { connection = null } }
            bound?.let { runCatching { context.unbindService(it) } }
        }

        private fun teardown() {
            if (!cleaned.compareAndSet(false, true)) return
            synchronized(this) { remote = null }
            unbind()
            active.remove(instanceName, this)
            permit.release()
        }
    }

    private companion object {
        private val capacity = ServiceCapacity()
        val SESSION_PORTS = setOf("event", "response", "timer", "log")
        const val CODE_WRITE_JOIN_MS = 5_000L
    }
}
