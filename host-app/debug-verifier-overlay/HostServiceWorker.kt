package __PACKAGE__

import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.mydeepdesign.phub.service.IHostServiceHost
import com.mydeepdesign.phub.service.IHostServiceWorker
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal object HostServiceLog {
    private const val TAG = "WorkBenchService"
    fun warn(message: String, error: Throwable? = null) {
        if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
    }
}

/**
 * Isolated worker process. The host binds this component with `bindIsolatedService` and
 * hands over its `IHostServiceHost` callback as a Binder extra; the worker owns a dedicated
 * pump thread that drains QuickJS jobs and forwards outbound events to that callback.
 *
 * The service is `exported=false` and runs with `android:isolatedProcess="true"` (see the
 * debug manifest injection), so no other app can bind it and it has no access to host data.
 */
class HostServiceWorker : Service() {
    private val lifecycle = HostWorkerLifecycle()
    private val running = AtomicBoolean(false)
    @Volatile private var sessionOnly = false

    /** Guards [handle] and [stopping]; shutdown sets stopping before interrupting. */
    private val gate = Any()

    @Volatile
    private var stopping = false

    @Volatile
    private var handle = 0L

    @Volatile
    private var pumpThread: Thread? = null

    @Volatile
    private var host: IHostServiceHost? = null

    private val binder = object : IHostServiceWorker.Stub() {
        @Synchronized override fun start(instanceName: String, heapBytes: Int, stackBytes: Int, execSliceMs: Int, restricted: Boolean) {
            try {
                HostServicePolicy.requireApiSupported(Build.VERSION.SDK_INT)
                val name = HostServicePolicy.sanitizeInstanceName(instanceName)
                HostServicePolicy.requireBudgets(heapBytes, stackBytes, execSliceMs)
                if (handle != 0L) {
                    throw HostServiceException("runtime_failed", "worker already started")
                }
                sessionOnly = restricted
                val created = HostQuickJs.nativeCreate(name, heapBytes, stackBytes, execSliceMs, restricted)
                if (created == 0L) {
                    throw HostServiceException("runtime_failed", "nativeCreate returned 0")
                }
                synchronized(gate) {
                    handle = created
                    stopping = false
                }
                lifecycle.markStarted()
                startPump()
            } catch (error: HostServiceException) {
                fail(error.code, error.message ?: "start failed")
            } catch (error: Throwable) {
                fail("runtime_failed", error.message ?: "start failed")
            }
        }

        override fun loadService(code: ParcelFileDescriptor?, length: Int, sha256Hex: String): Boolean {
            try {
                lifecycle.requireLoadedTarget()
                if (code == null) {
                    throw HostServiceException("installation_invalid", "service code descriptor is null")
                }
                if (length !in 0..HostServicePolicy.MAX_CODE_BYTES) {
                    throw HostServiceException(
                        "resource_exhausted",
                        "service code length $length is outside 0..${HostServicePolicy.MAX_CODE_BYTES}",
                    )
                }
                val bytes = readExact(code, length)
                HostServicePolicy.validateCode(bytes, length, sha256Hex)
                val result = loadIntoRuntime(bytes, sha256Hex)
                val parsed = JSONObject(result.ifBlank { "{}" })
                if (!parsed.optBoolean("ok", false)) {
                    val error = parsed.optJSONObject("error")
                    throw HostServiceException(
                        error?.optString("code").orEmpty().ifEmpty { "installation_invalid" },
                        error?.optString("message").orEmpty().ifEmpty { "nativeLoad failed" },
                    )
                }
                lifecycle.markLoaded()
                LockSupport.unpark(pumpThread)
                return true
            } catch (error: HostServiceException) {
                fail(error.code, error.message ?: "load failed")
            } catch (error: Throwable) {
                fail("installation_invalid", error.message ?: "load failed")
            }
            return false
        }

        override fun dispatch(requestJson: String): String = try {
            HostServicePolicy.requireMessage(requestJson, "request")
            lifecycle.requireDispatchable()
            val current = synchronized(gate) {
                if (stopping) {
                    throw HostServiceException("session_closed", "worker is shutting down")
                }
                handle
            }
            if (current == 0L) {
                throw HostServiceException("runtime_failed", "worker is not started")
            }
            val response = HostQuickJs.nativeDispatch(current, requestJson)
            LockSupport.unpark(pumpThread)
            HostServicePolicy.requireMessage(response, "response")
        } catch (error: HostServiceException) {
            errorEnvelope(error.code, error.message ?: "dispatch failed")
        } catch (error: Throwable) {
            errorEnvelope("runtime_failed", error.message ?: "dispatch failed")
        }

        override fun hostResolve(payloadJson: String) {
            try {
                HostServicePolicy.requireMessage(payloadJson, "host reply")
                val current = handle
                if (current != 0L) HostQuickJs.nativeHostResolve(current, payloadJson)
                LockSupport.unpark(pumpThread)
            } catch (error: Throwable) {
                HostServiceLog.warn("invalid host resolve", error)
            }
        }

        override fun hostEvent(payloadJson: String) {
            try {
                HostServicePolicy.requireMessage(payloadJson, "host event")
                val current = handle
                if (current != 0L) HostQuickJs.nativeHostEvent(current, payloadJson)
                LockSupport.unpark(pumpThread)
            } catch (error: Throwable) {
                HostServiceLog.warn("invalid host event", error)
            }
        }

        override fun setSession(sessionId: String, requestId: String) {
            try {
                if (sessionId.length > 64 || requestId.length > 128) return
                val current = handle
                if (current != 0L) HostQuickJs.nativeSetSession(current, sessionId, requestId)
            } catch (error: Throwable) {
                HostServiceLog.warn("invalid host session", error)
            }
        }

        override fun close(reason: String) {
            shutdown(reason, destroyNative = false)
        }

        override fun destroy() {
            if (!sessionOnly) return shutdown("destroyed", destroyNative = true)
            // A stalled native teardown must never retain an isolated session process.
            val finished = java.util.concurrent.CountDownLatch(1)
            Thread({
                if (!finished.await(2, java.util.concurrent.TimeUnit.SECONDS)) Process.killProcess(Process.myPid())
            }, "session-exit-watchdog").start()
            shutdown("destroyed", destroyNative = true)
            finished.countDown()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        val callback = intent?.extras?.getBinder(EXTRA_HOST_CALLBACK)
        host = callback?.let { IHostServiceHost.Stub.asInterface(it) }
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        host = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown("service_destroyed", destroyNative = true)
        host = null
        super.onDestroy()
    }

    // -----------------------------------------------------------------------
    // Internals
    // -----------------------------------------------------------------------

    private fun readExact(descriptor: ParcelFileDescriptor, length: Int): ByteArray {
        val bytes = ByteArray(length)
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            var offset = 0
            while (offset < length) {
                val read = input.read(bytes, offset, length - offset)
                if (read < 0) {
                    throw HostServiceException(
                        "installation_invalid",
                        "service code ended after $offset of $length bytes",
                    )
                }
                offset += read
            }
        }
        return bytes
    }

    /**
     * The C side wants a read-only descriptor, so re-pipe the verified bytes and hand over
     * only the read end. The writer runs off the Binder thread because the pipe buffer is
     * smaller than the 2 MiB package limit.
     */
    private fun loadIntoRuntime(bytes: ByteArray, sha256Hex: String): String {
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val failure = AtomicReference<Throwable?>(null)
        val writer = Thread({
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { it.write(bytes) }
            } catch (error: Throwable) {
                failure.set(error)
            }
        }, "phub-service-code")
        writer.isDaemon = true
        writer.start()
        try {
            val result = HostQuickJs.nativeLoad(handle, readEnd.fd, bytes.size, sha256Hex)
            failure.get()?.let { throw it }
            return result
        } finally {
            runCatching { readEnd.close() }
            runCatching { writer.join(CODE_WRITE_JOIN_MS) }
        }
    }

    private fun startPump() {
        running.set(true)
        val thread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND + 1) }
            while (running.get()) {
                val current = handle
                if (current == 0L) break
                val events = try {
                    HostQuickJs.nativePump(current, PUMP_TIMEOUT_MS)
                } catch (error: Throwable) {
                    fail("runtime_failed", error.message ?: "native pump failed")
                    running.set(false)
                    break
                }
                // nativePump's timeout is a JS execution budget, not a blocking
                // wait. Park outside the QuickJS lock on an empty queue. Binder
                // work wakes us immediately, timers run even without a caller.
                if (events == "[]") {
                    LockSupport.parkNanos(IDLE_POLL_NS)
                    continue
                }
                try {
                    forward(events)
                } catch (error: HostServiceException) {
                    fail(error.code, error.message ?: "event rejected")
                    running.set(false)
                    break
                } catch (error: Throwable) {
                    fail("runtime_failed", error.message ?: "event delivery failed")
                    running.set(false)
                    break
                }
            }
        }, "phub-service-pump")
        thread.isDaemon = true
        thread.start()
        pumpThread = thread
    }

    private fun forward(eventsJson: String) {
        if (eventsJson.isBlank()) return
        val array = JSONArray(eventsJson)
        if (array.length() > HostServiceLimits.MAX_OUTBOUND_COMMANDS_PER_PUMP) {
            throw HostServiceException(
                "resource_exhausted",
                "worker emitted more than ${HostServiceLimits.MAX_OUTBOUND_COMMANDS_PER_PUMP} host commands in one pump",
            )
        }
        val callback = host ?: throw HostServiceException("session_closed", "host callback is gone")
        for (index in 0 until array.length()) {
            val event = array.optString(index)
            if (event.isBlank()) continue
            HostServicePolicy.requireMessage(event, "event")
            callback.onEvent(event)
        }
    }

    private fun shutdown(reason: String, destroyNative: Boolean) {
        val transitioned = if (destroyNative) lifecycle.kill() else lifecycle.close()
        if (!transitioned) return

        // 1. Stop the pump and refuse new dispatches before touching the runtime.
        running.set(false)
        LockSupport.unpark(pumpThread)
        val current = synchronized(gate) {
            stopping = true
            handle
        }

        // 2. Break a running JS slice and wait for the pump thread to leave JNI.
        if (current != 0L) {
            runCatching { HostQuickJs.nativeInterrupt(current) }
        }
        pumpThread?.let { runCatching { it.join(PUMP_JOIN_MS) } }
        pumpThread = null

        if (current == 0L) {
            HostServiceLog.warn("worker stopped: $reason")
            return
        }

        // 3. Now no JNI pump/dispatch is in flight from this process; close or free.
        if (destroyNative) {
            synchronized(gate) { handle = 0L }
            if (sessionOnly) runCatching { HostQuickJs.nativeClose(current) }
            runCatching { HostQuickJs.nativeDestroy(current) }
        } else {
            runCatching { HostQuickJs.nativeClose(current) }
        }
        HostServiceLog.warn("worker stopped: $reason")
    }

    private fun fail(code: String, message: String) {
        if (!sessionOnly) HostServiceLog.warn("worker failure: $code: $message")
        runCatching { host?.onFailure(code, message) }
            .onFailure { HostServiceLog.warn("could not report failure to host", it) }
    }

    private fun errorEnvelope(code: String, message: String): String = JSONObject()
        .put("requestId", "")
        .put("sessionId", "")
        .put("ok", false)
        .put(
            "error",
            JSONObject()
                .put("code", code)
                .put("message", message)
                .put("retryable", false),
        )
        .toString()

    companion object {
        /** Binder extra carrying the host `IHostServiceHost` callback stub. */
        const val EXTRA_HOST_CALLBACK = "com.mydeepdesign.phub.service.HOST_CALLBACK"

        private const val IDLE_POLL_NS = 10_000_000L // JS timers have a 100 ms minimum.
        private const val PUMP_TIMEOUT_MS = 50
        private const val PUMP_JOIN_MS = 1_000L
        private const val CODE_WRITE_JOIN_MS = 5_000L
    }
}

/**
 * `loadService` is valid after `start` but before the first successful load; the lifecycle
 * keeps that distinction explicit instead of conflating it with `dispatch`.
 */
private fun HostWorkerLifecycle.requireLoadedTarget() {
    if (phase != HostWorkerPhase.STARTED) {
        throw HostServiceException("runtime_failed", "worker must be started before load")
    }
}
