package __PACKAGE__

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

internal interface SessionEngine {
    fun attach(handle: SessionRouter.Handle) {}
    fun detach(handle: SessionRouter.Handle) {}
    fun dispatch(handle: SessionRouter.Handle, operation: String, raw: String, reply: (ServiceCallResult) -> Unit) {
        throw HostServiceException("session_closed", "session is not running")
    }
    fun shutdown()
}

/** One session worker per host. A reservation includes callers still authorizing independently. */
internal class SessionRouter(
    private val start: (String, VerifiedSessionBinding, VerifiedAppContext) -> SessionEngine,
) {
    private class Slot(val owner: VerifiedAppContext, val generation: Long, val serviceId: String,
                       var admission: HostPolicyAdmission) {
        val id = UUID.randomUUID().toString()
        val ready = CompletableFuture<SessionEngine>()
        val handles = mutableMapOf<String, Handle>()
        var opening = 0
        var selected: VerifiedServiceInstallation? = null
    }

    private var active: Slot? = null

    inner class Handle(
        override val instanceId: String,
        val engine: SessionEngine,
        val binding: VerifiedSessionBinding,
        // A private caller owns only this handle. Its own approval runs at the worker boundary.
        val guard: ((ServiceInvokeRequest) -> Boolean)? = null,
    ) : SessionHandle {
        internal var established = false
        override val sessionId = UUID.randomUUID().toString()
        override val version = binding.installation.version
        override fun close() {
            val (slot, orphans) = synchronized(this@SessionRouter) {
                val current = active ?: return
                if (current.handles.remove(sessionId) !== this) return
                val children = if (guard == null && current.handles.values.none { it.established })
                    current.handles.values.filter { it.guard != null } else emptyList()
                current to children
            }
            orphans.forEach { it.close() }
            engine.detach(this)
            retire(slot)
        }
    }

    fun open(binding: VerifiedSessionBinding, owner: VerifiedAppContext) =
        open(owner, binding.scopeGeneration, binding.installation.serviceId) { binding }

    fun open(owner: VerifiedAppContext, generation: Long, serviceId: String,
             admission: HostPolicyAdmission = HostPolicyAdmission.PUBLIC,
             authorize: () -> VerifiedSessionBinding): Handle {
        val slot = synchronized(this) {
            val current = active ?: Slot(owner, generation, serviceId, admission).also { active = it }
            if (current.owner != owner || current.generation != generation || current.serviceId != serviceId)
                throw HostServiceException("resource_exhausted", "session worker occupied")
            current.opening++
            current
        }
        try {
            val binding = authorize()
            val service = binding.installation
            val first = synchronized(this) {
                if (active !== slot || binding.scopeGeneration != generation ||
                    service.accountId != owner.accountId || service.serviceId != serviceId) closed()
                val pinned = slot.selected
                if (pinned != null && (pinned.releaseId != service.releaseId || pinned.version != service.version ||
                        pinned.apiVersion != service.apiVersion || pinned.generation != service.generation ||
                        pinned.codeSha256 != service.codeSha256 || !pinned.apiJson.contentEquals(service.apiJson)))
                    throw HostServiceException("version_conflict", "session release already selected")
                slot.selected = service
                pinned == null
            }
            if (first) {
                try {
                    val engine = start(slot.id, binding, owner)
                    if (!slot.ready.complete(engine)) engine.shutdown()
                } catch (error: Throwable) {
                    slot.ready.completeExceptionally(error)
                    endInstance(slot.id)
                    throw error
                }
            }
            val engine = try { slot.ready.get() } catch (e: ExecutionException) { throw e.cause ?: e }
            val handle = Handle(slot.id, engine, binding)
            synchronized(this) {
                if (active !== slot) closed()
                slot.handles[handle.sessionId] = handle
            }
            try {
                engine.attach(handle)
                return synchronized(this) {
                    resolve(owner, handle.sessionId).also { it.established = true }
                }
            } catch (e: Throwable) {
                handle.close()
                throw e
            }
        } finally {
            synchronized(this) { slot.opening-- }
            retire(slot)
        }
    }

    @Synchronized fun resolve(owner: VerifiedAppContext, sessionId: String): Handle {
        val slot = active ?: closed()
        if (owner != slot.owner) throw HostServiceException("permission_denied", "wrong page")
        return slot.handles[sessionId]?.takeIf { it.guard == null } ?: closed()
    }

    data class Existing(val owner: VerifiedAppContext, val instanceId: String, val binding: VerifiedSessionBinding)

    @Synchronized fun existing(scope: String): Existing? {
        val slot = active?.takeIf { it.owner.pageScope == scope } ?: return null
        val sdk = slot.handles.values.firstOrNull { it.established } ?: return null
        return Existing(slot.owner, slot.id, sdk.binding)
    }

    @Synchronized fun attached(handle: Handle): Boolean =
        active?.handles?.get(handle.sessionId) === handle

    fun attachPrivate(target: Existing, grant: HostServiceSessionGrant,
                      guard: (ServiceInvokeRequest) -> Boolean): Handle {
        val child = synchronized(this) {
            val slot = active ?: closed()
            if (existing(target.owner.pageScope) != target) closed()
            val sdk = slot.handles.values.first { it.established }
            Handle(slot.id, sdk.engine, target.binding.copy(grant = grant.copy(events = emptySet())), guard)
                .also { slot.handles[it.sessionId] = it }
        }
        try {
            child.engine.attach(child)
            if (!attached(child)) closed()
            return child
        } catch (error: Throwable) {
            child.close()
            throw error
        }
    }

    private fun retire(slot: Slot) {
        synchronized(this) {
            if (active !== slot || slot.handles.isNotEmpty() || slot.opening > 0) return
            active = null
        }
        dispose(slot)
    }

    fun endScope(scopeId: String, generation: Long) =
        end { it.owner.pageScope == scopeId && it.generation == generation }
    fun endExpiredService(account: String, serviceId: String) =
        end { it.owner.accountId == account && it.serviceId == serviceId && it.selected != null }
    fun endService(account: String, serviceId: String) =
        end { it.owner.accountId == account && it.serviceId == serviceId }
    fun restrictAdmission(account: String, serviceId: String, admission: HostPolicyAdmission) = end {
        if (it.owner.accountId != account || it.serviceId != serviceId) return@end false
        if (it.selected == null) {
            it.admission = admission
            return@end false
        }
        when (admission) {
            HostPolicyAdmission.PUBLIC -> false
            HostPolicyAdmission.ALLOWLIST -> it.admission == HostPolicyAdmission.PUBLIC
            HostPolicyAdmission.OWNER_ONLY -> it.admission != HostPolicyAdmission.OWNER_ONLY
        }
    }
    fun endInstance(id: String) = end { it.id == id }
    fun endAll() = end { true }

    private fun end(matches: (Slot) -> Boolean) {
        val slot = synchronized(this) {
            val current = active?.takeIf(matches) ?: return
            active = null
            current
        }
        dispose(slot)
    }

    private fun dispose(slot: Slot) {
        if (!slot.ready.completeExceptionally(HostServiceException("session_closed", "session ended")) &&
            !slot.ready.isCompletedExceptionally) slot.ready.getNow(null)?.shutdown()
    }

    private fun closed(): Nothing = throw HostServiceException("session_closed", "session ended")
}
