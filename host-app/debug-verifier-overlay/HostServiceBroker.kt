package __PACKAGE__

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One RPC result delivered to a bridge/native caller exactly once.
 *
 * `outcome` follows `shared/contracts/miniservice.ts`: `not_sent` when the broker rejected
 * before a BLE write, `confirmed` when the service returned a result, `unknown` when the
 * command may have reached the device but no trustworthy settlement exists.
 */
internal sealed class ServiceCallResult {
    data class Ok(val resultJson: String = "null") : ServiceCallResult()

    /** Already-serialized `{"kind":"event"}` envelope for a subscription callback. */
    data class Event(val json: String) : ServiceCallResult()

    /** Already-serialized dedicated termination envelope. */
    data class Terminated(val json: String) : ServiceCallResult()

    data class Failed(
        val code: String,
        val message: String,
        val retryable: Boolean = false,
        val outcome: String = "not_sent",
    ) : ServiceCallResult()
}

/** Public handle returned by [HostServiceBroker.open]. */
internal interface ServiceSession {
    val sessionId: String
    val instanceId: String
    val serviceId: String
    val deviceId: String
    val version: String
    val apiVersion: Int

    fun invoke(request: ServiceInvokeRequest, callback: (ServiceCallResult) -> Unit)
    fun subscribe(
        request: ServiceSubscribeRequest,
        events: ServiceEventSink?,
        callback: (ServiceCallResult) -> Unit,
    )

    fun unsubscribe(sessionId: String, subscriptionId: String, callback: (ServiceCallResult) -> Unit)
    fun cancel(sessionId: String, requestId: String, callback: (ServiceCallResult) -> Unit)
    fun acquireControl(callback: (ServiceCallResult) -> Unit)
    fun releaseControl(callback: (ServiceCallResult) -> Unit)
    fun close(callback: (ServiceCallResult) -> Unit)
    fun onTerminated(listener: (code: String, message: String) -> Unit)

    /** Dedicated control-channel listener for `stop_unconfirmed` after any stop path. */
    fun onStopFailure(listener: (json: String) -> Unit)
}

/**
 * Interface consumed by `HostServiceModule` (task 7). The module owns the native page
 * scope and passes it back on every dispatch; the broker never reads appId/accountId from
 * the request JSON.
 *
 * `callback` is invoked once with a `{"kind":"reply"}` envelope for the operation, and may
 * be invoked again with `{"kind":"event"}` for a subscription created by `subscribe`, or
 * `{"kind":"terminated","event":"sessionTerminated"}` when the worker/session dies.
 */
/**
 * MiniService broker: verified open, isolated worker lifecycle, event fan-out, exclusive
 * control leases and the native stop sequence (spec §7, §8, §9, §10).
 *
 * Authorization runs before any worker start or BLE write. A session is bound to the
 * native [VerifiedAppContext.pageScope]; a JS request that names another page's session is
 * rejected. One driver instance exists per physical address, while read sessions from two
 * apps stay isolated.
 */
internal class HostServiceBroker(
    private val context: Context,
    internal val installer: HostServiceInstaller,
    private val policy: HostServicePolicyMachine,
    private val runtime: HostServiceRuntime,
    private val ble: HostBleBroker = HostBleBroker.get(context),
    addresses: HostDeviceAddressStore = HostDeviceAddressStore(context),
    private val readAddresses: (String) -> Map<String, String> = addresses::read,
    private val connectGatt: (String, String, GattSessionListener) -> BrokerConnectResult = ble::connect,
    confirmation: HostControlConfirmation = HostControlPanelStub(),
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val wallClock: () -> Long = System::currentTimeMillis,
) : ServiceBridgeHost {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val leases = HostControlLeaseMachine()
    private val deviceOpens = DeviceOpenQueue()

    /**
     * Native confirmation/install hooks. The composition root replaces the fail-closed
     * defaults with the real host sheets; a JS call alone can never grant control or start
     * an install.
     */
    @Volatile
    internal var confirmation: HostControlConfirmation = confirmation

    @Volatile
    internal var installCoordinator: HostServiceInstallCoordinator = HostServiceInstallUnavailable()

    internal var authorizeSession: ((VerifiedAppContext, VerifiedServiceInstallation, String) -> HostServiceSessionGrant)? = null
    internal var authorizeSessionService: ((VerifiedAppContext, VerifiedServiceInstallation) -> HostServiceSessionGrant)? = null
    internal val sessionConfirmation = HostSessionConfirmation { foregroundActivity() }
    internal val avatarContract by lazy {
        context.assets.open("miniservices/avatar/api.json").use { it.readBytes() }
    }

    // Only host UI can supply a surface. Never route an untrusted openSession to this registry.
    internal fun nativePage(scope: HostServicePageScope, serviceId: String,
                            surface: android.widget.FrameLayout, scene: String,
                            binding: RoleAvatar = RoleAvatar(AvatarTexture.model(surface.context))): NativeServicePage {
        val provider = when (serviceId) {
            HostAvatarService.ID -> HostAvatarService(surface, scene, avatarContract, binding)
            else -> throw HostServiceException("service_not_installed", "unknown native service")
        }
        return NativeServicePage(scope, provider)
    }

    // Video decoding blocks, so this provider runs on the prep worker, never on the JS/main lane.
    internal fun videoPage(id:String, video:java.io.File, models:java.io.File, pts:List<Int>,
                           offset:Int, duration:Int, guard:Runnable, status:java.util.function.Consumer<String>):VideoService {
        check(Looper.myLooper()!=Looper.getMainLooper())
        require(id==VideoService.ID && offset>=0 && duration in 1..90000)
        return VideoService(video,models,pts,offset,duration,guard,status)
    }

    internal val sessionRouter = SessionRouter(::startSession)
    // A session authorization may refresh this clock, never a physical device's policy lease.
    private val sessionPolicy = HostServicePolicyMachine(wallClock)

    internal fun sessionPolicyRevision(account: String, service: String): Long =
        sessionPolicy.revision(account, service)

    private fun sessionPolicyLive(account: String, service: String): Boolean {
        val now = wallClock()
        val decision = sessionPolicy.decision(account, service, now)
        return decision.allowsInvoke && (decision.leaseEndsAtEpochMs ?: 0L) > now
    }

    private fun enforceSessionPolicy(account: String, service: String) {
        val now = wallClock()
        val snapshot = sessionPolicy.snapshot(account, service)
        val deadline = sessionPolicy.decision(account, service, now).leaseEndsAtEpochMs
        if (snapshot == null || deadline == null || !sessionPolicyLive(account, service)) {
            sessionRouter.endService(account, service)
            return
        }
        sessionRouter.restrictAdmission(account, service, snapshot.admission)
        // Handler delays use uptime, while a policy deadline uses wall time. An early
        // wake must re-arm this check unless a newer refresh already replaced it.
        val watch = object : Runnable {
            override fun run() {
                val current = sessionPolicy.decision(account, service, wallClock())
                if (current.leaseEndsAtEpochMs != deadline) return
                val remaining = deadline - wallClock()
                if (!current.allowsInvoke || remaining <= 0L) sessionRouter.endService(account, service)
                else main.postDelayed(this, remaining)
            }
        }
        main.postDelayed(watch, deadline - now)
    }

    private fun authorizeForegroundSession(
        app: VerifiedAppContext, installation: VerifiedServiceInstallation, opening: Boolean,
    ): HostServiceSessionGrant {
        val account = app.accountId
        val service = installation.serviceId
        val before = sessionPolicy.snapshot(account, service)
        val expiredAtOpen = opening && !sessionPolicyLive(account, service)
        val grant = authorizeSessionService?.invoke(app, installation)
            ?: throw HostServiceException("unavailable", "session authorization unavailable")
        val now = wallClock()
        if (clock() >= grant.expiresAtMs) throw HostServiceException("policy_expired", "expired grant")
        if (!sessionPolicyLive(account, service) && !expiredAtOpen) {
            sessionRouter.endService(account, service)
            throw HostServiceException("policy_expired", "session policy expired during authorization")
        }
        grant.canonicalPolicy?.let { snapshot ->
            if (snapshot.state != HostServicePolicyState.ACTIVE ||
                (snapshot.validUntilEpochMs ?: Long.MAX_VALUE) <= now ||
                !sessionPolicy.applySessionSnapshot(account, service, snapshot, now,
                    authenticatedOpen = expiredAtOpen && before == sessionPolicy.snapshot(account, service))) {
                throw HostServiceException("permission_denied", "stale session policy")
            }
            enforceSessionPolicy(account, service)
        }
        if (!sessionPolicyLive(account, service)) throw HostServiceException("policy_expired", "session policy expired")
        sessionPolicy.requireOpenAllowed(account, service, now)
        return grant
    }

    private val sessionOpens = java.util.concurrent.ThreadPoolExecutor(
        2, 2, 0L, TimeUnit.MILLISECONDS, java.util.concurrent.ArrayBlockingQueue(32),
    )

    private inner class PendingOpen(
        val page: PageState, val id: String, val raw: String, val receive: (String) -> Unit,
    ) : Runnable {
        val generation = page.visibilityGeneration
        private val deadline = clock() + 30_000L
        val timeout = Runnable { fail("timeout") }

        fun checkActive() = synchronized(lock) {
            if (page.opens[id] !== this) throw HostServiceException("cancelled", "open cancelled")
            if (clock() >= deadline) throw HostServiceException("timeout", "open expired")
            if (pages[page.context.pageScope] !== page || page.visibilityGeneration != generation || !page.visible)
                throw HostServiceException("permission_denied", "inactive page")
        }

        // Cancellation and delivery compete for the same entry. Only its owner may publish.
        fun finish(reply: String, handle: SessionHandle? = null) {
            val result = synchronized(lock) {
                if (page.opens[id] !== this) null else {
                    val response = try {
                        if (handle != null) checkActive()
                        reply
                    } catch (e: HostServiceException) {
                        HostServiceWire.replyError(e.code, "open no longer active")
                    }
                    page.opens.remove(id)
                    response
                }
            }
            if (result != reply) handle?.close()
            if (result == null) return
            main.removeCallbacks(timeout)
            sessionOpens.remove(this)
            receive(result)
        }

        fun fail(code: String) = finish(HostServiceWire.replyError(code, "session open ended"))

        override fun run() {
            dispatchWire(page.context.pageScope, "openSession", raw, { finish(it) }, this)
        }
    }

    internal fun sessionCurrent(target: SessionRouter.Existing, grantRevision: Long): Boolean {
        val app = target.owner
        val service = target.binding.installation
        return synchronized(lock) {
            val page = pages[app.pageScope]
            page != null && page.context == app && page.visible &&
                page.visibilityGeneration == target.binding.scopeGeneration && currentActivity != null
        } && sessionPolicyLive(app.accountId, service.serviceId) &&
            sessionPolicyRevision(app.accountId, service.serviceId) <= grantRevision &&
            runCatching { installer.requireCurrent(service) }.isSuccess
    }

    private fun startSession(id: String, binding: VerifiedSessionBinding, app: VerifiedAppContext): SessionEngine {
        val service = binding.installation
        val target = SessionRouter.Existing(app, id, binding)
        fun current() = sessionCurrent(target, Long.MAX_VALUE)
        fun verifyFiles() {
            val dependency = app.dependencyFor(service.serviceId)
                ?: throw HostServiceException("permission_denied", "dependency missing")
            val pinned = installer.verifyInstalled(app.accountId, dependency, service.releaseId, requireOpenPolicy = false)
            if (pinned.generation != service.generation || pinned.codeSha256 != service.codeSha256 ||
                pinned.manifestDigest != service.manifestDigest || !pinned.apiJson.contentEquals(service.apiJson) ||
                pinned.profileJson.isNotEmpty()) {
                throw HostServiceException("installation_invalid", "session installation changed")
            }
        }
        val engine = HostSessionService(id, service, clock, ::current, {
            authorizeForegroundSession(app, service, opening = false)
        }, { snapshot, method, valid, done ->
            sessionConfirmation.request(app, snapshot, method, valid, done)
        }, { json -> emitEvent(app.pageScope, json) }, { sessionRouter.endInstance(id) }, ::verifyFiles,
            mayRenew = { sessionPolicy.snapshot(app.accountId, service.serviceId)?.state != HostServicePolicyState.WITHDRAWN })
        try {
            if (!current() || clock() >= binding.grant.expiresAtMs)
                throw HostServiceException("permission_denied", "inactive session")
            return engine.bind(runtime.start(ServiceInstanceSpec(instanceName(id), restricted = true),
                service.code, engine) { sessionRouter.endInstance(id) })
        } catch (e: Throwable) {
            engine.shutdown()
            throw e
        }
    }

    private val authorizationExecutor = Executors.newFixedThreadPool(2)

    /** Current foreground activity, used by the native sheets. */
    @Volatile
    private var currentActivity: android.app.Activity? = null

    private val pages = HashMap<String, PageState>()
    private val instances = HashMap<String, Instance>()
    private val instanceByAddress = HashMap<String, Instance>()
    private val sessionsById = HashMap<String, ServiceSessionImpl>()
    private val sessionOwners = HashMap<String, String>()
    private val policyWatches = HashSet<String>()
    private val eventSinks = ConcurrentHashMap<String, (String) -> Unit>()
    private val stopResults = ConcurrentHashMap<String, HostStopResult>()
    private val startedActivities = AtomicInteger(0)
    private val backgroundCheck = Runnable {
        if (startedActivities.get() <= 0) onHostBackground()
    }

    init {
        // The installer is the only online component that observes a new policy snapshot
        // today; notify the broker after it commits/applies a policy.
        installer.policyListener = { accountId, serviceId -> onPolicyChanged(accountId, serviceId) }
    }

    private inner class PageState(val context: VerifiedAppContext, var visible: Boolean) {
        val opens = mutableMapOf<String, PendingOpen>()
        val sessions = LinkedHashSet<String>()
        var visibilityGeneration = 0L
    }

    /** Registers the native page that owns subsequent service calls and visibility changes. */
    fun registerPage(context: VerifiedAppContext, visible: Boolean): String {
        context.requireTrusted()
        synchronized(lock) {
            val existing = pages[context.pageScope]
            if (existing != null && existing.context != context) {
                throw HostServiceException(
                    HostServiceErrors.PERMISSION_DENIED,
                    "page scope is already bound to another app run",
                )
            }
            pages.getOrPut(context.pageScope) { PageState(context, visible) }
        }
        return context.pageScope
    }

    /**
     * Event lane for one page: termination, control revocation, `stop_unconfirmed` and
     * subscription events all leave through the page's `hostServiceEvent` sink. It is never
     * the one-shot RPC callback.
     */
    override fun setEventSink(scope: String, sink: ((String) -> Unit)?) {
        if (sink == null) eventSinks.remove(scope) else eventSinks[scope] = sink
    }

    private fun emitEvent(scope: String, json: String) {
        val sink = eventSinks[scope] ?: return
        runCatching { sink(json) }
    }

    /** Foreground activity for native sheets; null when the app is backgrounded. */
    fun foregroundActivity(): android.app.Activity? = currentActivity

    // -----------------------------------------------------------------------
    // Open
    // -----------------------------------------------------------------------

    fun openSession(context: VerifiedAppContext, request: OpenServiceRequest): SessionHandle =
        openSession(context, request, null)

    private fun openSession(context: VerifiedAppContext, request: OpenServiceRequest, pending: PendingOpen?): SessionHandle {
        context.requireTrusted()
        if (request.deviceId != null || request.sessionId != null) {
            throw HostServiceException("invalid_params", "unexpected session identity")
        }
        val dependency = HostAppServiceDependencies.requireDeclared(context.dependencies, request.serviceId)
        if (dependency.versionRange != request.versionRange || dependency.apiVersion != request.apiVersion) {
            throw HostServiceException("version_mismatch", "request does not match verified dependency")
        }
        val page = synchronized(lock) { pages[context.pageScope] }
            ?: throw HostServiceException("permission_denied", "unknown page")
        val generation = synchronized(lock) { page.visibilityGeneration }
        fun checkPage() = synchronized(lock) {
            pending?.checkActive()
            if (pages[context.pageScope] !== page || page.context != context || !page.visible ||
                page.visibilityGeneration != generation || currentActivity == null
            ) throw HostServiceException("permission_denied", "session page inactive")
            // Recheck before authorization and publication: a withdrawal can race an in-flight open.
            val snapshot = sessionPolicy.snapshot(context.accountId, request.serviceId)
            if (snapshot != null && snapshot.state != HostServicePolicyState.ACTIVE)
                sessionPolicy.requireOpenAllowed(context.accountId, request.serviceId, wallClock())
        }
        checkPage()
        if (!sessionPolicyLive(context.accountId, request.serviceId))
            sessionRouter.endExpiredService(context.accountId, request.serviceId)
        val admission = sessionPolicy.snapshot(context.accountId, request.serviceId)?.admission ?: HostPolicyAdmission.PUBLIC
        val handle = sessionRouter.open(context, generation, request.serviceId, admission) {
            checkPage()
            val installation = installer.verifyInstalled(context.accountId, dependency, requireOpenPolicy = false)
            if (installation.profileJson.isNotEmpty() || installation.profile.profileId.isNotEmpty()) {
                throw HostServiceException("permission_denied", "device services require open")
            }
            checkPage()
            val grant = authorizeForegroundSession(context, installation, opening = true)
            checkPage()
            if (clock() >= grant.expiresAtMs) throw HostServiceException("policy_expired", "grant expired")
            installer.requireCurrent(installation)
            pending?.checkActive()
            VerifiedSessionBinding(installation, grant, generation)
        }
        fun checkCurrent() {
            checkPage()
            if (clock() >= handle.binding.grant.expiresAtMs) throw HostServiceException("policy_expired", "grant expired")
            installer.requireCurrent(handle.binding.installation)
            sessionRouter.resolve(context, handle.sessionId)
        }
        try {
            checkCurrent()
            return handle
        } catch (error: Throwable) {
            handle.close()
            throw error
        }
    }

    /**
     * Opens one verified app session. May block on GATT readiness and the initial
     * `getState`; callers (including the task 7 bridge) must dispatch this off the main
     * thread.
     */
    fun open(context: VerifiedAppContext, request: OpenServiceRequest): ServiceSession {
        context.requireTrusted()
        // A JS/forged session id must be rejected before a worker start or GATT connect.
        if (!request.sessionId.isNullOrBlank()) {
            throw HostServiceException(
                HostServiceErrors.INVALID_PARAMS,
                "sessionId is assigned by the host and must not be supplied",
            )
        }
        val dependency = context.dependencyFor(request.serviceId)
            ?: throw HostServiceException(
                HostServiceErrors.SERVICE_NOT_DECLARED,
                "the app build does not declare this service",
            )
        val deviceId = request.deviceId ?: singleBoundDevice(context.accountId)
        val address = readAddresses(context.accountId)[deviceId]
            ?: throw HostServiceException(
                HostServiceErrors.DEVICE_MISMATCH,
                "the account device has no local Bluetooth address",
            )
        // Instances are keyed by the real physical address, not the account label, so a
        // second account cannot open a second GATT session to the same device.
        val key = instanceKey(address)
        var grant: HostServiceSessionGrant? = null
        check(Looper.myLooper() != Looper.getMainLooper()) { "device open requires a background thread" }
        val instance = deviceOpens.run(key) {
            val existing = synchronized(lock) { instances[key] }
            if (existing != null && existing.descriptor.accountId != context.accountId) {
                throw HostServiceException(
                    HostServiceErrors.PERMISSION_DENIED,
                    "the physical device belongs to another account",
                )
            }
            // Reuse the active release when the caller's range allows it. Otherwise a
            // read-only second app would fail version_conflict merely because a newer
            // compatible version is installed.
            val pinned = existing
                ?.takeIf { it.descriptor.serviceId == dependency.serviceId }
                ?.descriptor?.releaseId
            val verified = installer.verifyInstalled(
                context.accountId, dependency, pinned, requireOpenPolicy = false,
            )
            if (!installer.deviceEnabled(context.accountId, dependency.serviceId))
                throw HostServiceException(HostServiceErrors.SERVICE_UNAVAILABLE, "device service disabled")
            val facts = factsOf(verified)
            grant = authorizeSession?.invoke(context, verified, deviceId)
            val decision = grant?.decision(clock())
                ?: policy.decision(context.accountId, request.serviceId, wallClock())
            HostServiceAccess.requireOpen(context, request, dependency, facts, decision)
            val requested = ServiceInstanceDescriptor(
                accountId = context.accountId,
                address = address,
                serviceId = verified.serviceId,
                releaseId = verified.releaseId,
            )
            when (val admission = HostServiceInstances.admit(existing?.descriptor, requested)) {
                is ServiceInstanceAdmission.Reuse -> checkNotNull(existing)
                is ServiceInstanceAdmission.Create -> createInstance(key, context, deviceId, address, verified) {
                    // GATT setup can outlast a page, installation or authorization.
                    if (synchronized(lock) { pages[context.pageScope]?.context != context }) {
                        throw HostServiceException(HostServiceErrors.SESSION_CLOSED, "page closed while opening")
                    }
                    if (!installer.deviceEnabled(context.accountId, dependency.serviceId))
                        throw HostServiceException(HostServiceErrors.SERVICE_UNAVAILABLE, "device service disabled")
                    installer.requireCurrent(verified)
                    val current = grant?.decision(clock())
                        ?: policy.decision(context.accountId, request.serviceId, wallClock())
                    HostServiceAccess.requireOpen(context, request, dependency, facts, current)
                }

                is ServiceInstanceAdmission.Rejected ->
                    throw HostServiceException(admission.code, admission.message)
            }
        }
        if (grant == null) schedulePolicyWatch(context.accountId, instance.descriptor.serviceId)
        val session = try {
            attachSession(instance, context, grant)
        } catch (error: HostServiceException) {
            if (instance.isEmpty()) {
                terminateInstance(instance, error.code, error.message ?: "open failed")
            }
            throw error
        }
        val getState = instance.installation.api.methods["getState"]
        if (getState != null && "getState" in dependency.methods &&
            grant?.methods?.contains("getState") != false
        ) {
            val initial = session.awaitInitialState(
                getState.timeoutMs.coerceAtMost(HostServiceLimits.MAX_RPC_TIMEOUT_MS.toInt()),
            )
            if (initial is ServiceCallResult.Failed) {
                closeSession(session, HostCleanupTrigger.READ_SESSION_CLOSED)
                throw HostServiceException(initial.code, initial.message)
            }
        }
        session.watchAuthorization()
        return session
    }

    private fun factsOf(verified: VerifiedServiceInstallation): ServiceInstallationFacts =
        ServiceInstallationFacts(
            accountId = verified.accountId,
            serviceId = verified.serviceId,
            releaseId = verified.releaseId,
            buildId = verified.buildId,
            version = verified.version,
            apiVersion = verified.apiVersion,
            installationId = verified.installationId,
            generation = verified.generation,
            codeSha256 = verified.codeSha256,
            profileId = verified.profile.profileId,
        )

    private fun singleBoundDevice(accountId: String): String {
        val bound = readAddresses(accountId)
        if (bound.size == 1) return bound.keys.first()
        throw HostServiceException(
            HostServiceErrors.DEVICE_MISMATCH,
            if (bound.isEmpty()) "no bound device for this account" else "deviceId is required",
        )
    }

    private fun createInstance(
        key: String,
        context: VerifiedAppContext,
        deviceId: String,
        address: String,
        verified: VerifiedServiceInstallation,
        validateStart: () -> Unit,
    ): Instance {
        requireBleDeviceProfile(verified.profile)
        val instanceId = UUID.randomUUID().toString()
        val instance = Instance(
            key = key,
            instanceId = instanceId,
            descriptor = ServiceInstanceDescriptor(
                accountId = context.accountId,
                address = address,
                serviceId = verified.serviceId,
                releaseId = verified.releaseId,
            ),
            deviceId = deviceId,
            installation = verified,
            gate = HostXor8FrameGate(verified.profile, verified.profileJson),
            heartbeat = HostDeviceSafety.heartbeatLayout(verified.profile, verified.profileJson),
        )
        try {
            instance.connection = connect(instance)
            validateStart()
            val handle = runtime.start(
                ServiceInstanceSpec(
                    instanceName = instanceName(instanceId),
                    bootstrapSessionId = instanceId,
                ),
                verified.code,
                instance.port,
            )
            instance.attachWorker(handle)
            if (instance.closing) {
                throw HostServiceException(HostServiceErrors.SERVICE_UNAVAILABLE, "worker terminated during start")
            }
        } catch (error: Throwable) {
            runCatching { instance.worker?.kill() }
            runCatching { instance.connection?.let { ble.release(it.address, it.owner) } }
            instance.executor.shutdownNow()
            throw error
        }
        synchronized(lock) {
            instances[key] = instance
            instanceByAddress[address.lowercase()] = instance
        }
        instance.activated = true
        return instance
    }

    private fun instanceName(instanceId: String): String =
        HostServicePolicy.sanitizeInstanceName("svc_" + instanceId.replace("-", "_"))

    private fun instanceKey(address: String) = address.lowercase()

    private fun connect(instance: Instance): GattSession {
        val owner = "service:${instance.descriptor.accountId}:${instance.descriptor.serviceId}"
        when (val result = connectGatt(instance.descriptor.address, owner, instance.listener)) {
            is BrokerConnectResult.Connected -> {
                result.session.setOutboundGate(instance.gate)
                if (!result.session.isProtocolReady) {
                    val ready = instance.readyLatch.await(CONNECT_WAIT_MS, TimeUnit.MILLISECONDS)
                    if (!ready || !result.session.isProtocolReady) {
                        runCatching { ble.release(result.session.address, result.session.owner) }
                        throw HostServiceException(
                            HostServiceErrors.SERVICE_UNAVAILABLE,
                            "device did not become protocol-ready",
                        )
                    }
                }
                return result.session
            }

            is BrokerConnectResult.Busy -> throw HostServiceException(result.code, result.message)
            is BrokerConnectResult.Unavailable -> throw HostServiceException(result.code, result.message)
        }
    }

    private fun attachSession(
        instance: Instance,
        context: VerifiedAppContext,
        grant: HostServiceSessionGrant?,
    ): ServiceSessionImpl {
        val sessionId = UUID.randomUUID().toString()
        synchronized(lock) {
            if (instance.closing) {
                throw HostServiceException(HostServiceErrors.SERVICE_UNAVAILABLE, "instance is stopping")
            }
            val page = pages[context.pageScope]
                ?: throw HostServiceException(HostServiceErrors.SESSION_CLOSED, "page closed while opening")
            val session = ServiceSessionImpl(instance, context, sessionId, grant)
            if (!instance.addSession(session)) {
                throw HostServiceException(HostServiceErrors.SERVICE_UNAVAILABLE, "instance is stopping")
            }
            page.sessions += sessionId
            sessionsById[sessionId] = session
            sessionOwners[sessionId] = context.pageScope
            instance.cancelIdleShutdown()
            return session
        }
    }

    // -----------------------------------------------------------------------
    // ServiceSession
    // -----------------------------------------------------------------------

    private inner class ServiceSessionImpl(
        val instance: Instance,
        val context: VerifiedAppContext,
        override val sessionId: String,
        @Volatile private var grant: HostServiceSessionGrant?,
    ) : ServiceSession {
        override val instanceId: String get() = instance.instanceId
        override val serviceId: String get() = instance.descriptor.serviceId
        override val deviceId: String get() = instance.deviceId
        override val version: String get() = instance.installation.version
        override val apiVersion: Int get() = instance.installation.apiVersion

        private val closedFlag = AtomicBoolean(false)
        private val pendingInvokes = ConcurrentHashMap<String, PendingInvoke>()
        /**
         * Recent invoke request ids issued by this session, used to reject host-port
         * commands that carry a stamp the session never produced (or that belongs to a
         * different session). Bounded so a long-lived page cannot grow it without limit.
         */
        private val issuedRequests = java.util.Collections.synchronizedMap(
            object : LinkedHashMap<String, Boolean>(64, 0.75f, false) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>): Boolean =
                    size > 256
            },
        )
        private val terminationListeners = ArrayList<(String, String) -> Unit>()
        private val stopFailureListeners = ArrayList<(String) -> Unit>()

        fun rememberIssuedRequest(requestId: String) {
            if (requestId.isNotEmpty()) issuedRequests[requestId] = true
        }

        fun hasIssuedRequest(requestId: String): Boolean =
            requestId.isNotEmpty() && issuedRequests.containsKey(requestId)

        @Volatile
        private var leaseId: String? = null

        val isClosed: Boolean get() = closedFlag.get()

        /** Delivers one event through the page's `hostServiceEvent` sink. */
        private fun emit(json: String) = emitEvent(context.pageScope, json)

        fun facts(): ServiceSessionFacts = ServiceSessionFacts(
            accountId = context.accountId,
            appId = context.appId,
            serviceId = instance.descriptor.serviceId,
            pageScope = context.pageScope,
            readOnly = context.readOnly,
            closed = closedFlag.get(),
        )

        /**
         * True only while this session owns the live lease. Expiry is never silently
         * swallowed: it schedules the broker's cleanup path (revoke connection control,
         * notify, stop) even when the trigger is an ordinary IPC call.
         */
        fun holdsControl(): Boolean {
            val currentLeaseId = leaseId ?: return false
            val lease = leases.peek(instance.descriptor.address)
            if (lease == null ||
                lease.leaseId != currentLeaseId ||
                lease.appId != context.appId ||
                lease.sessionId != sessionId
            ) {
                return false
            }
            if (clock() > lease.expiresAtMs) {
                main.post { handleLeaseLost(lease, "lease_expired") }
                return false
            }
            return true
        }

        fun bindLease(lease: ControlLease) {
            leaseId = lease.leaseId
            instance.connection?.authorizeControl(lease.leaseId, sessionId)
        }

        /** Clears local control state; only the holder may revoke connection control. */
        fun clearLocalControl(revokeConnection: Boolean) {
            val wasHolder = leaseId != null || leases.isSessionHolder(instance.descriptor.address, sessionId)
            leaseId = null
            if (revokeConnection && wasHolder) {
                instance.connection?.revokeControl(sessionId)
            }
        }

        fun dropLease() {
            clearLocalControl(revokeConnection = true)
        }

        override fun onTerminated(listener: (code: String, message: String) -> Unit) {
            synchronized(terminationListeners) { terminationListeners += listener }
        }

        override fun onStopFailure(listener: (json: String) -> Unit) {
            synchronized(stopFailureListeners) { stopFailureListeners += listener }
        }

        fun notifyStopFailure(json: String) {
            synchronized(stopFailureListeners) {
                stopFailureListeners.toList().forEach { runCatching { it(json) } }
            }
        }

        fun terminate(code: String, message: String) {
            if (!closedFlag.compareAndSet(false, true)) return
            main.removeCallbacks(refreshAuthorization)
            main.removeCallbacks(expireAuthorization)
            val pending = instance.requests.takeSession(sessionId)
            pending.forEach { requestId ->
                pendingInvokes.remove(requestId)?.let { invoke ->
                    invoke.timeout?.let { main.removeCallbacks(it) }
                    invoke.cancelled.set(true)
                    invoke.future?.cancel(false)
                    val outcome = if (invoke.dispatched.get()) "unknown" else "not_sent"
                    invoke.callback(
                        ServiceCallResult.Failed(
                            HostServiceErrors.SESSION_CLOSED,
                            message,
                            retryable = false,
                            outcome = outcome,
                        ),
                    )
                }
            }
            synchronized(terminationListeners) {
                terminationListeners.toList().forEach { runCatching { it(code, message) } }
            }
            // The SDK learns termination per subscription, through the page event lane.
            val seq = instance.eventBus.currentSeq()
            instance.eventBus.subscriptionsForSession(sessionId).forEach { (subscriptionId, name) ->
                emit(
                    JSONObject()
                        .put("kind", "terminated")
                        .put("event", "sessionTerminated")
                        .put("subscriptionId", subscriptionId)
                        .put("sessionId", sessionId)
                        .put("instanceId", instance.instanceId)
                        .put("seq", seq)
                        .put("name", name)
                        .put("emittedAt", isoNow())
                        .put("code", code)
                        .put("message", message)
                        .put("reason", "terminated")
                        .toString(),
                )
            }
            val held = leaseId != null || leases.isSessionHolder(instance.descriptor.address, sessionId)
            leaseId = null
            // A read-only session's termination must never revoke the controller's link.
            if (held) instance.connection?.let { runCatching { it.revokeControl(sessionId) } }
            instance.eventBus.removeSession(sessionId)
        }

        /** Tells the current controller that its lease was revoked by a stop or policy. */
        fun notifyControlRevoked(reason: String) {
            if (closedFlag.get()) return
            val json = JSONObject()
                .put("kind", "control")
                .put("event", "controlRevoked")
                .put("sessionId", sessionId)
                .put("instanceId", instance.instanceId)
                .put("emittedAt", isoNow())
                .put("reason", reason)
                .toString()
            // Dedicated control lane only: never inject control terminal messages into the
            // driver's stateChanged/connectionChanged event stream.
            emit(json)
            leaseId = null
        }

        private fun requireOpen() {
            if (closedFlag.get()) {
                throw HostServiceException(HostServiceErrors.SESSION_CLOSED, "session is closed")
            }
            HostServiceAccess.requireSession(context, facts())
        }

        private fun decision(): HostServicePolicyDecision =
            grant?.decision(clock())
                ?: policy.decision(context.accountId, instance.descriptor.serviceId, wallClock())

        private val expireAuthorization = Runnable {
            if (!isClosed && !decision().allowsInvoke) endAuthorization()
        }

        private val refreshAuthorization = Runnable {
            if (!isClosed) authorizationExecutor.execute {
                val current = grant ?: return@execute
                if (isClosed || clock() >= current.expiresAtMs) return@execute
                try {
                    val next = authorizeSession?.invoke(context, instance.installation, deviceId)
                        ?: return@execute
                    main.post {
                        if (isClosed || !decision().allowsInvoke) return@post
                        val refreshed = current.renew(next, clock())
                        if (refreshed == null) {
                            endAuthorization()
                            return@post
                        }
                        grant = refreshed
                        watchAuthorization()
                    }
                } catch (_: HostServiceException) {
                    main.post { if (!isClosed) endAuthorization() }
                } catch (_: HostNetworkException) {
                    // The existing expiry timer stays in force during a transport failure.
                } catch (_: java.io.IOException) {
                    // The existing expiry timer stays in force during a transport failure.
                } catch (_: HostApiProtocolException) {
                    main.post { if (!isClosed) endAuthorization() }
                }
            }
        }

        fun watchAuthorization() {
            val current = grant ?: return
            main.removeCallbacks(expireAuthorization)
            main.postDelayed(expireAuthorization, (current.expiresAtMs - clock()).coerceAtLeast(0))
            main.postDelayed(refreshAuthorization, 30_000L)
        }

        private fun endAuthorization() {
            val held = leases.isSessionHolder(instance.descriptor.address, sessionId)
            closeSession(
                this,
                if (held) HostCleanupTrigger.CONTROL_SESSION_CLOSED else HostCleanupTrigger.READ_SESSION_CLOSED,
                code = HostServiceErrors.POLICY_EXPIRED,
            )
        }

        fun canWriteControl(requestId: String): Boolean {
            val pending = pendingInvokes[requestId] ?: return false
            return pending.control && !pending.cancelled.get() && !isClosed &&
                decision().allowsInvoke && holdsControl()
        }

        /** Resolves only after the initial getState method settles (or a stable error). */
        fun awaitInitialState(timeoutMs: Int): ServiceCallResult {
            val latch = CountDownLatch(1)
            var result: ServiceCallResult? = null
            invoke(
                ServiceInvokeRequest(
                    requestId = UUID.randomUUID().toString(),
                    sessionId = sessionId,
                    method = "getState",
                    paramsJson = "null",
                    timeoutMs = timeoutMs,
                ),
            ) { settled ->
                result = settled
                latch.countDown()
            }
            if (!latch.await(timeoutMs.toLong() + 1_000L, TimeUnit.MILLISECONDS)) {
                return ServiceCallResult.Failed(
                    HostServiceErrors.TIMEOUT,
                    "initial getState did not settle",
                    retryable = true,
                    outcome = "unknown",
                )
            }
            return result ?: ServiceCallResult.Failed(
                HostServiceErrors.RUNTIME_FAILED,
                "initial getState returned no result",
            )
        }

        /**
         * Re-hashes the installed files and checks the installation generation on every
         * invoke/subscribe. A deleted, replaced or tampered file invalidates the session
         * immediately and triggers the native stop cleanup.
         */
        private fun recheckInstallation() {
            val dependency = context.dependencyFor(instance.descriptor.serviceId)
                ?: throw HostServiceException(HostServiceErrors.SERVICE_NOT_DECLARED, "dependency missing")
            val verified = try {
                installer.verifyInstalled(
                    context.accountId,
                    dependency,
                    instance.descriptor.releaseId,
                    requireOpenPolicy = false,
                )
            } catch (error: HostServiceException) {
                if (error.code in CLEANUP_CODES) {
                    terminateInstance(instance, error.code, error.message ?: "installation is no longer valid")
                }
                throw error
            }
            if (verified.generation != instance.installation.generation ||
                verified.codeSha256 != instance.installation.codeSha256 ||
                verified.manifestDigest != instance.installation.manifestDigest
            ) {
                terminateInstance(
                    instance,
                    HostServiceErrors.INSTALLATION_INVALID,
                    "installed service changed after open",
                )
                throw HostServiceException(
                    HostServiceErrors.INSTALLATION_INVALID,
                    "installed service changed after open",
                )
            }
        }

        private fun reply(callback: (ServiceCallResult) -> Unit, result: ServiceCallResult) {
            runCatching { callback(result) }
        }

        override fun invoke(request: ServiceInvokeRequest, callback: (ServiceCallResult) -> Unit) {
            try {
                requireOpen()
                if (request.sessionId != sessionId) {
                    throw HostServiceException(
                        HostServiceErrors.PERMISSION_DENIED,
                        "request session id does not match this handle",
                    )
                }
                recheckInstallation()
                val contract = instance.installation.api.methods[request.method]
                    ?: throw HostServiceException(
                        HostServiceErrors.METHOD_NOT_FOUND,
                        "method is not part of the installed api.json",
                    )
                val dependency = context.dependencyFor(instance.descriptor.serviceId)
                    ?: throw HostServiceException(
                        HostServiceErrors.SERVICE_NOT_DECLARED,
                        "dependency disappeared after open",
                    )
                val access = HostServiceAccess.requireMethod(
                    context,
                    facts(),
                    request.method,
                    contract.access,
                    grant?.let { dependency.methods.filter(it.methods::contains) } ?: dependency.methods,
                    decision(),
                    holdsControl(),
                )
                if (access == "stop") {
                    runStop(instance, "method:${request.method}") { result ->
                        if (result.confirmed) {
                            reply(
                                callback,
                                ServiceCallResult.Ok(
                                    JSONObject()
                                        .put("stopped", true)
                                        .apply { result.readback.forEach { (key, value) -> put(key, value) } }
                                        .toString(),
                                ),
                            )
                        } else {
                            reply(
                                callback,
                                ServiceCallResult.Failed(
                                    HostServiceErrors.STOP_UNCONFIRMED,
                                    result.uiMessage,
                                    retryable = true,
                                    outcome = "unknown",
                                ),
                            )
                        }
                    }
                    return
                }
                if (!instance.requests.begin(sessionId, request.requestId)) {
                    throw HostServiceException(
                        HostServiceErrors.RESOURCE_EXHAUSTED,
                        "session already has ${HostServiceLimits.MAX_PENDING_RPCS_PER_SESSION} pending RPCs",
                    )
                }
                val pending = PendingInvoke(callback, control = access == "control")
                pendingInvokes[request.requestId] = pending
                rememberIssuedRequest(request.requestId)
                val timeout = minOf(
                    request.timeoutMs ?: contract.timeoutMs,
                    contract.timeoutMs,
                    HostServiceLimits.MAX_RPC_TIMEOUT_MS.toInt(),
                )
                val deadline = clock() + timeout
                val timeoutRunnable = Runnable { timeoutInvoke(request.requestId) }
                pending.timeout = timeoutRunnable
                main.postDelayed(timeoutRunnable, timeout + 50L)
                val future = instance.executor.submit {
                    // Cancellation before the executor starts must never let a control request reach
                    // the device: check both markers before the Binder dispatch.
                    synchronized(pending) {
                        if (pending.cancelled.get() ||
                            instance.requests.isCancelled(sessionId, request.requestId)
                        ) {
                            instance.requests.finish(sessionId, request.requestId)
                            instance.requests.clearCancelled(sessionId, request.requestId)
                            return@submit
                        }
                        pending.dispatched.set(true)
                    }
                    val result = try {
                        instance.worker?.dispatch(
                            ServiceWireRequest(
                                requestId = request.requestId,
                                sessionId = sessionId,
                                method = request.method,
                                deadlineMs = deadline,
                                paramsJson = request.paramsJson,
                            ),
                        )
                    } catch (error: HostServiceException) {
                        null
                    } catch (error: Throwable) {
                        null
                    }
                    main.post { completeInvoke(request.requestId, pending, result) }
                }
                pending.future = future
            } catch (error: HostServiceException) {
                reply(callback, ServiceCallResult.Failed(error.code, error.message ?: "invoke failed"))
            } catch (error: Throwable) {
                pendingInvokes.remove(request.requestId)?.timeout?.let { main.removeCallbacks(it) }
                instance.requests.abandon(sessionId, request.requestId)
                reply(
                    callback,
                    ServiceCallResult.Failed(
                        HostServiceErrors.SERVICE_UNAVAILABLE,
                        error.message ?: "invoke failed",
                        retryable = false,
                        outcome = "not_sent",
                    ),
                )
            }
        }

        private fun completeInvoke(
            requestId: String,
            pending: PendingInvoke,
            result: ServiceWireResponse?,
        ) {
            if (result is ServiceWireResponse.Pending) return
            if (!pendingInvokes.remove(requestId, pending)) return
            pending.timeout?.let { main.removeCallbacks(it) }
            val wasCancelled = instance.requests.isCancelled(sessionId, requestId)
            instance.requests.finish(sessionId, requestId)
            if (wasCancelled) {
                instance.requests.clearCancelled(sessionId, requestId)
                return
            }
            val replyTo = pending.callback
            when (result) {
                is ServiceWireResponse.Pending -> return

                is ServiceWireResponse.Ok -> reply(replyTo, ServiceCallResult.Ok(result.resultJson))

                is ServiceWireResponse.Error -> reply(
                    replyTo,
                    ServiceCallResult.Failed(
                        result.code,
                        result.message,
                        result.retryable,
                        outcome = "unknown",
                    ),
                )

                null -> reply(
                    replyTo,
                    ServiceCallResult.Failed(
                        HostServiceErrors.SERVICE_UNAVAILABLE,
                        "isolated worker did not answer",
                        retryable = false,
                        outcome = if (pending.dispatched.get()) "unknown" else "not_sent",
                    ),
                )
            }
        }

        /** Settles an async service method from the worker `response` port. */
        fun completeFromWorkerResponse(response: JSONObject): Boolean {
            val requestId = response.optString("requestId")
            val pending = pendingInvokes.remove(requestId) ?: return false
            pending.timeout?.let { main.removeCallbacks(it) }
            val wasCancelled = instance.requests.isCancelled(sessionId, requestId)
            instance.requests.finish(sessionId, requestId)
            if (wasCancelled) {
                instance.requests.clearCancelled(sessionId, requestId)
                return true
            }
            val replyTo = pending.callback
            if (response.optBoolean("ok", false)) {
                val result = response.opt("result")
                reply(
                    replyTo,
                    ServiceCallResult.Ok(if (result == null) "null" else result.toString()),
                )
            } else {
                val error = response.optJSONObject("error")
                reply(
                    replyTo,
                    ServiceCallResult.Failed(
                        error?.optString("code").orEmpty().ifEmpty { HostServiceErrors.RUNTIME_FAILED },
                        error?.optString("message").orEmpty().ifEmpty { "service method failed" },
                        error?.optBoolean("retryable", false) ?: false,
                        outcome = "unknown",
                    ),
                )
            }
            return true
        }

        /**
         * Host-side deadline. It always settles exactly once, cancels queued work, and uses
         * `not_sent` when the Binder dispatch had not started and `unknown` afterwards. A
         * dispatched-but-hung worker is terminated so one stuck RPC cannot pin the instance.
         */
        private fun timeoutInvoke(requestId: String) {
            val pending = pendingInvokes.remove(requestId) ?: return
            pending.timeout = null
            val outcome = synchronized(pending) {
                pending.cancelled.set(true)
                if (pending.dispatched.get()) "unknown" else "not_sent"
            }
            instance.requests.abandon(sessionId, requestId)
            pending.future?.cancel(false)
            instance.requests.clearCancelled(sessionId, requestId)
            reply(
                pending.callback,
                ServiceCallResult.Failed(
                    HostServiceErrors.TIMEOUT,
                    "service RPC timed out",
                    retryable = true,
                    outcome = outcome,
                ),
            )
            if (outcome == "unknown") {
                // Unblock a hung Binder call instead of pinning the single worker queue.
                runCatching { instance.worker?.kill() }
                terminateInstance(instance, HostServiceErrors.TIMEOUT, "service RPC timed out")
            }
        }

        override fun subscribe(
            request: ServiceSubscribeRequest,
            events: ServiceEventSink?,
            callback: (ServiceCallResult) -> Unit,
        ) {
            try {
                requireOpen()
                if (request.sessionId != sessionId) {
                    throw HostServiceException(HostServiceErrors.PERMISSION_DENIED, "session id mismatch")
                }
                recheckInstallation()
                val dependency = context.dependencyFor(instance.descriptor.serviceId)
                    ?: throw HostServiceException(HostServiceErrors.SERVICE_NOT_DECLARED, "dependency missing")
                if (request.event !in dependency.events ||
                    grant?.events?.contains(request.event) == false ||
                    request.event !in instance.installation.api.events
                ) {
                    throw HostServiceException(
                        HostServiceErrors.PERMISSION_DENIED,
                        "event is not declared by the build and service",
                    )
                }
                val policyDecision = decision()
                if (!policyDecision.allowsInvoke) {
                    throw HostServiceException(
                        policyDecision.reasonCode ?: HostServiceErrors.POLICY_EXPIRED,
                        "event subscription denied",
                    )
                }
                val sink = ServiceEventSink { envelope ->
                    if (isClosed || !decision().allowsInvoke ||
                        grant?.events?.contains(envelope.name) == false
                    ) return@ServiceEventSink
                    events?.deliver(envelope)
                    emit(HostServiceWire.event(envelope))
                }
                when (val outcome = instance.eventBus.subscribe(
                    sessionId,
                    request.subscriptionId,
                    request.event,
                    request.replayLatest,
                    sink,
                )) {
                    is ServiceSubscribeOutcome.Rejected -> throw HostServiceException(
                        outcome.code,
                        outcome.message,
                    )

                    is ServiceSubscribeOutcome.Subscribed -> Unit
                }
                reply(
                    callback,
                    ServiceCallResult.Ok(
                        JSONObject().put("subscriptionId", request.subscriptionId).toString(),
                    ),
                )
                main.post { instance.eventBus.drain(sessionId) }
            } catch (error: HostServiceException) {
                reply(callback, ServiceCallResult.Failed(error.code, error.message ?: "subscribe failed"))
            }
        }

        override fun unsubscribe(
            sessionId: String,
            subscriptionId: String,
            callback: (ServiceCallResult) -> Unit,
        ) {
            try {
                requireOpen()
                if (sessionId != this.sessionId) {
                    throw HostServiceException(HostServiceErrors.PERMISSION_DENIED, "session id mismatch")
                }
                instance.eventBus.unsubscribe(this.sessionId, subscriptionId)
                reply(callback, ServiceCallResult.Ok("{}"))
            } catch (error: HostServiceException) {
                reply(callback, ServiceCallResult.Failed(error.code, error.message ?: "unsubscribe failed"))
            }
        }

        override fun cancel(
            sessionId: String,
            requestId: String,
            callback: (ServiceCallResult) -> Unit,
        ) {
            try {
                requireOpen()
                if (sessionId != this.sessionId) {
                    throw HostServiceException(HostServiceErrors.PERMISSION_DENIED, "session id mismatch")
                }
                val pending = pendingInvokes.remove(requestId)
                if (pending != null) {
                    val outcome = synchronized(pending) {
                        pending.cancelled.set(true)
                        if (pending.dispatched.get()) "unknown" else "not_sent"
                    }
                    pending.timeout?.let { main.removeCallbacks(it) }
                    if (outcome == "not_sent") pending.future?.cancel(false)
                    instance.requests.abandon(this.sessionId, requestId)
                    instance.requests.clearCancelled(this.sessionId, requestId)
                    reply(
                        pending.callback,
                        ServiceCallResult.Failed(
                            HostServiceErrors.CANCELLED,
                            "request cancelled",
                            retryable = false,
                            outcome = outcome,
                        ),
                    )
                }
                reply(callback, ServiceCallResult.Ok("{}"))
            } catch (error: HostServiceException) {
                reply(callback, ServiceCallResult.Failed(error.code, error.message ?: "cancel failed"))
            }
        }

        override fun acquireControl(callback: (ServiceCallResult) -> Unit) {
            try {
                requireOpen()
                if (grant?.methods?.none { instance.installation.api.methods[it]?.access == "control" } == true) {
                    throw HostServiceException(HostServiceErrors.CONTROL_REQUIRED, "no control methods are authorized")
                }
                val visibilityGeneration = synchronized(lock) {
                    requireVisiblePage(context.pageScope)
                }
                recheckInstallation()
                val now = clock()
                val address = instance.descriptor.address
                val existing = leases.peek(address)
                if (existing != null && now > existing.expiresAtMs) {
                    // Do not let a fresh acquire silently resurrect control while the
                    // expired lease's output is still supposed to be stopped.
                    handleLeaseLost(existing, "lease_expired")
                    throw HostServiceException(
                        HostServiceErrors.CONTROL_REQUIRED,
                        "control lease expired; the device is being stopped",
                    )
                }
                if (existing != null &&
                    existing.appId == context.appId &&
                    existing.sessionId == sessionId
                ) {
                    HostServiceAccess.requireControl(
                        context,
                        facts(),
                        decision(),
                        existing.appId,
                        userConfirmed = true,
                    )
                    synchronized(lock) {
                        if (requireVisiblePage(context.pageScope) != visibilityGeneration ||
                            !leases.isCurrent(address, existing.leaseId) || instance.closing ||
                            instance.currentStop() != null
                        ) {
                            throw HostServiceException(
                                HostServiceErrors.CONTROL_REQUIRED,
                                "control lease is no longer active",
                            )
                        }
                        bindLease(existing)
                    }
                    scheduleLeaseWatch(existing)
                    reply(callback, ServiceCallResult.Ok(leaseJson(existing)))
                    return
                }
                val policyDecision = decision()
                HostServiceAccess.requireControl(
                    context,
                    facts(),
                    policyDecision,
                    existing?.appId,
                    userConfirmed = true,
                )
                val request = ControlConfirmationRequest(
                    accountId = context.accountId,
                    appId = context.appId,
                    serviceId = instance.descriptor.serviceId,
                    deviceId = instance.deviceId,
                    address = address,
                    existingControllerAppId = existing?.appId,
                    appName = context.appName,
                )
                confirmation.requestConfirmation(request) { confirmed ->
                    try {
                        if (closedFlag.get()) {
                            reply(
                                callback,
                                ServiceCallResult.Failed(
                                    HostServiceErrors.SESSION_CLOSED,
                                    "session closed while waiting for confirmation",
                                ),
                            )
                            return@requestConfirmation
                        }
                        val raced = leases.peek(address)
                        if (raced != null && clock() > raced.expiresAtMs) {
                            handleLeaseLost(raced, "lease_expired")
                            throw HostServiceException(
                                HostServiceErrors.CONTROL_REQUIRED,
                                "control lease expired while waiting for confirmation",
                            )
                        }
                        HostServiceAccess.requireControl(
                            context,
                            facts(),
                            decision(),
                            leases.holderAppId(address, clock()),
                            confirmed,
                        )
                        val outcome = synchronized(lock) {
                            val currentGeneration = requireVisiblePage(context.pageScope)
                            if (currentGeneration != visibilityGeneration || closedFlag.get() ||
                                instance.closing || instance.currentStop() != null
                            ) {
                                throw HostServiceException(
                                    HostServiceErrors.CONTROL_REQUIRED,
                                    "control request expired while waiting for confirmation",
                                )
                            }
                            leases.acquire(
                                address = address,
                                accountId = context.accountId,
                                appId = context.appId,
                                sessionId = sessionId,
                                pageScope = context.pageScope,
                                userConfirmed = confirmed,
                                nowMs = clock(),
                            ).also { if (it is ControlLeaseOutcome.Granted) bindLease(it.lease) }
                        }
                        when (outcome) {
                            is ControlLeaseOutcome.Granted -> {
                                scheduleLeaseWatch(outcome.lease)
                                reply(callback, ServiceCallResult.Ok(leaseJson(outcome.lease)))
                            }

                            is ControlLeaseOutcome.Busy -> reply(
                                callback,
                                ServiceCallResult.Failed(
                                    HostServiceErrors.CONTROL_BUSY,
                                    "another app is controlling this device",
                                ),
                            )

                            is ControlLeaseOutcome.Denied -> reply(
                                callback,
                                ServiceCallResult.Failed(outcome.code, outcome.message),
                            )
                        }
                    } catch (error: HostServiceException) {
                        reply(callback, ServiceCallResult.Failed(error.code, error.message ?: "control failed"))
                    }
                }
            } catch (error: HostServiceException) {
                reply(callback, ServiceCallResult.Failed(error.code, error.message ?: "control failed"))
            }
        }

        override fun releaseControl(callback: (ServiceCallResult) -> Unit) {
            try {
                requireOpen()
                val held = holdsControl()
                // Idempotent and read-only safe: only the actual holder may trigger the stop
                // policy. A non-holder release can never touch another app's lease/device.
                if (!HostServiceReleasePolicy.shouldStop(held, context.readOnly)) {
                    clearLocalControl(revokeConnection = false)
                    reply(callback, ServiceCallResult.Ok("{}"))
                    return
                }
                leases.release(instance.descriptor.address, sessionId)
                clearLocalControl(revokeConnection = true)
                runStop(instance, "release_control") { result ->
                    if (result.confirmed) {
                        reply(callback, ServiceCallResult.Ok("{}"))
                    } else {
                        reply(
                            callback,
                            ServiceCallResult.Failed(
                                HostServiceErrors.STOP_UNCONFIRMED,
                                result.uiMessage,
                                retryable = true,
                                outcome = "unknown",
                            ),
                        )
                    }
                }
            } catch (error: HostServiceException) {
                reply(callback, ServiceCallResult.Failed(error.code, error.message ?: "release failed"))
            }
        }

        override fun close(callback: (ServiceCallResult) -> Unit) {
            if (isClosed) {
                reply(callback, ServiceCallResult.Ok("{}"))
                return
            }
            closeSession(this, HostCleanupTrigger.CONTROL_SESSION_CLOSED) { result ->
                if (result == null || result.confirmed) {
                    reply(callback, ServiceCallResult.Ok("{}"))
                } else {
                    reply(
                        callback,
                        ServiceCallResult.Failed(
                            HostServiceErrors.STOP_UNCONFIRMED,
                            result.uiMessage,
                            retryable = true,
                            outcome = "unknown",
                        ),
                    )
                }
            }
        }

        private fun leaseJson(lease: ControlLease): String = JSONObject()
            .put("leaseId", lease.leaseId)
            .put("expiresInMs", (lease.expiresAtMs - clock()).coerceAtLeast(0L))
            .toString()
    }

    // -----------------------------------------------------------------------
    // Instance and worker lifecycle
    // -----------------------------------------------------------------------

    private class BleSubscription(val id: String, val uuid: String, val sessionId: String)

    private class HostOutput(val json: String, val event: Boolean)

    private class PendingHostRequest(
        val requestId: String,
        val timer: Runnable,
    )

    private class PendingInvoke(
        val callback: (ServiceCallResult) -> Unit,
        val control: Boolean,
    ) {
        val dispatched = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)

        @Volatile
        var future: Future<*>? = null

        @Volatile
        var timeout: Runnable? = null
    }

    private inner class Instance(
        val key: String,
        val instanceId: String,
        val descriptor: ServiceInstanceDescriptor,
        val deviceId: String,
        val installation: VerifiedServiceInstallation,
        val gate: HostXor8FrameGate,
        val heartbeat: HostHeartbeatLayout?,
    ) {
        val executor: ExecutorService = Executors.newSingleThreadExecutor()
        val eventBus = HostServiceEventBus(instanceId)
        val requests = HostServiceRequestRegistry()
        private val sessionGate = HostSessionGate<ServiceSessionImpl>()
        val bleSubscriptions = ConcurrentHashMap<String, BleSubscription>()
        val bleSubscriptionIndex = ConcurrentHashMap<String, String>()
        val pendingHostRequests = ConcurrentHashMap<String, PendingHostRequest>()
        val storage = HostServiceStorage(context, descriptor, deviceId)
        val logLimiter = HostServiceLogLimiter()
        val readyLatch = CountDownLatch(1)

        @Volatile
        var worker: ServiceWorkerHandle? = null

        private val pendingHostOutput = ArrayDeque<HostOutput>()

        @Synchronized
        fun attachWorker(handle: ServiceWorkerHandle) {
            worker = handle
            while (pendingHostOutput.isNotEmpty()) {
                val output = pendingHostOutput.removeFirst()
                if (output.event) handle.hostEvent(output.json) else handle.hostResolve(output.json)
            }
        }

        @Synchronized
        fun sendHostResolve(json: String) {
            val current = worker
            if (current == null) pendingHostOutput.addLast(HostOutput(json, event = false))
            else current.hostResolve(json)
        }

        @Synchronized
        fun sendHostEvent(json: String) {
            val current = worker
            if (current == null) pendingHostOutput.addLast(HostOutput(json, event = true))
            else current.hostEvent(json)
        }

        @Volatile
        var connection: GattSession? = null

        val closing: Boolean get() = sessionGate.isClosing

        fun beginClosing(): Boolean = sessionGate.beginClosing()

        @Volatile
        var activated = false

        @Volatile
        var activeStop: ActiveStop? = null

        private var idleShutdown: Runnable? = null

        val port = object : ServiceHostPort {
            override fun onEvent(eventJson: String) = onWorkerEvent(this@Instance, eventJson)

            override fun onFailure(code: String, message: String) =
                onWorkerLost(this@Instance, code, message)

            override fun onTerminated(code: String, message: String) =
                onWorkerLost(this@Instance, code, message)
        }

        val listener = object : GattSessionListener {
            override val identitySpec = gate.identity
            override val responses = gate.responses
            override fun onReady(address: String) {
                readyLatch.countDown()
            }

            override fun onFrame(address: String, frame: Xor8Response) {
                val stop = activeStop ?: return
                val layout = heartbeat ?: return
                val sample = HostDeviceSafety.parseHeartbeat(installation.profile, layout, frame.bytes)
                    ?: return
                stop.onHeartbeat(sample)
            }

            override fun onNotification(address: String, characteristic: String, value: ByteArray) {
                deliverBleNotification(this@Instance, characteristic, value)
            }

            override fun onProtocolFailure(address: String, code: String) {
                if (activated && !closing) {
                    terminateInstance(this@Instance, code, "device protocol failure")
                }
            }

            override fun onStateChanged(address: String, state: HostBleState, reason: String?) {
                if (state == HostBleState.DISCONNECTED || state == HostBleState.FAILED) {
                    readyLatch.countDown()
                    if (activated && !closing) {
                        terminateInstance(
                            this@Instance,
                            HostServiceErrors.SERVICE_UNAVAILABLE,
                            "Bluetooth link is gone (${reason ?: "disconnected"})",
                        )
                    }
                }
            }
        }

        fun cancelIdleShutdown() {
            main.removeCallbacks(idleShutdown ?: return)
            idleShutdown = null
        }

        fun addSession(session: ServiceSessionImpl): Boolean =
            sessionGate.add(session.sessionId, session)

        fun removeSession(sessionId: String): ServiceSessionImpl? = sessionGate.remove(sessionId)

        fun sessionsSnapshot(): List<ServiceSessionImpl> = sessionGate.snapshot()

        fun sessionCount(): Int = sessionGate.count()

        fun isEmpty(): Boolean = sessionGate.isEmpty()

        fun clearSessions(): List<ServiceSessionImpl> = sessionGate.clear()

        fun scheduleIdleShutdown() {
            if (closing) return
            cancelIdleShutdown()
            val runnable = Runnable {
                if (isEmpty() && !closing) {
                    terminateInstance(this, HostServiceErrors.SERVICE_UNAVAILABLE, "idle shutdown")
                }
            }
            idleShutdown = runnable
            main.postDelayed(runnable, HostServiceLimits.INSTANCE_IDLE_MS)
        }

        fun createStop(): ActiveStop? {
            val frames = try {
                HostDeviceSafety.buildStopFrames(installation.profile, installation.profileJson)
            } catch (_: HostServiceException) {
                return null
            }
            return ActiveStop(
                this,
                HostStopSession(
                    frames,
                    clock(),
                    installation.profile.stop.expected,
                    installation.profile.stop.maxDurationMs.toLong(),
                    verifyRequired = installation.profile.stop.requiresValidHeartbeat,
                ),
            )
        }

        /** Atomically checks no stop is in flight and registers this one. */
        fun beginStop(): ActiveStop? = synchronized(this) {
            if (activeStop != null) return null
            val run = createStop() ?: return null
            activeStop = run
            run
        }

        fun currentStop(): ActiveStop? = synchronized(this) { activeStop }
    }

    private fun onWorkerEvent(instance: Instance, eventJson: String) {
        if (instance.closing) return
        try {
            val command = HostPortProtocol.parse(eventJson)
            when (command.port) {
                HostWorkerPort.EVENT -> handleServiceEvent(instance, command)
                HostWorkerPort.RESPONSE -> handleWorkerResponse(instance, eventJson)
                HostWorkerPort.BLE -> handleBleCommand(instance, command)
                HostWorkerPort.STORAGE -> handleStorageCommand(instance, command)
                HostWorkerPort.LOG -> handleLogCommand(instance, command)
                HostWorkerPort.TIMER -> Unit // bootstrap runs timers; pump wakes every 50 ms
                HostWorkerPort.OVERFLOW -> throw HostServiceException(
                    HostServiceErrors.RESOURCE_EXHAUSTED,
                    "worker outbound queue overflowed",
                )

                HostWorkerPort.UNKNOWN -> throw HostServiceException(
                    HostServiceErrors.RUNTIME_FAILED,
                    "unknown worker port",
                )
            }
        } catch (error: HostServiceException) {
            onWorkerLost(instance, error.code, error.message ?: "invalid worker command")
        } catch (error: Throwable) {
            onWorkerLost(instance, HostServiceErrors.RUNTIME_FAILED, "invalid worker command")
        }
    }

    private fun handleServiceEvent(instance: Instance, command: HostPortCommand) {
        if (!EVENT_NAME.matches(command.name)) {
            throw HostServiceException(HostServiceErrors.RUNTIME_FAILED, "event name is invalid")
        }
        if (command.name !in instance.installation.api.events) {
            throw HostServiceException(
                HostServiceErrors.RUNTIME_FAILED,
                "service emitted undeclared event \"${command.name}\"",
            )
        }
        val emittedAt = command.emittedAt.ifBlank { isoNow() }
        instance.eventBus.publish(command.name, command.dataJson, emittedAt)
        main.post { instance.eventBus.drainAll() }
    }

    private fun handleWorkerResponse(instance: Instance, eventJson: String) {
        val json = try {
            JSONObject(eventJson).optJSONObject("response")
        } catch (_: Exception) {
            null
        } ?: throw HostServiceException(HostServiceErrors.RUNTIME_FAILED, "worker response is invalid")
        val sessionId = json.optString("sessionId")
        val session = synchronized(lock) { sessionsById[sessionId]?.takeIf { it.instance === instance } }
        if (session == null) {
            Log.w(TAG, "dropping response for unknown session ${sessionId.take(36)}")
            return
        }
        if (!session.completeFromWorkerResponse(json)) {
            Log.w(TAG, "dropping unmatched worker response")
        }
    }

    private fun resolveHostCaller(instance: Instance, command: HostPortCommand): HostPortCaller {
        // Scope the known-session set to this instance; the process-wide map would let a
        // worker command name a session that belongs to another worker.
        val sessions = instance.sessionsSnapshot()
        val known = sessions.map { it.sessionId }.toSet()
        val caller = HostPortSessionPolicy.resolve(command.sessionId, instance.instanceId, known)
        if (caller != HostPortCaller.SESSION) return caller
        if (command.callRequestId.isEmpty()) return caller
        val session = sessions.firstOrNull { it.sessionId == command.sessionId }
            ?: return HostPortCaller.UNKNOWN
        // A stamped command must come from a request this session actually issued. The
        // worker bootstrap stamps the per-invoke identity; a stale/foreign stamp is dropped.
        return if (session.hasIssuedRequest(command.callRequestId)) caller else HostPortCaller.UNKNOWN
    }

    private fun handleBleCommand(instance: Instance, command: HostPortCommand) {
        val requestId = command.requestId
            ?: throw HostServiceException(HostServiceErrors.INVALID_PARAMS, "ble requestId is required")
        if (!beginHostRequest(instance, requestId)) return
        val connection = instance.connection
        if (connection == null) {
            replyHostError(instance, requestId, HostServiceErrors.SERVICE_UNAVAILABLE, "device is not connected")
            return
        }
        val payload = try {
            JSONObject(command.payloadJson)
        } catch (_: Exception) {
            replyHostError(instance, requestId, HostServiceErrors.INVALID_PARAMS, "ble payload is invalid")
            return
        }
        val callerResolution = resolveHostCaller(instance, command)
        if (callerResolution == HostPortCaller.MISSING ||
            callerResolution == HostPortCaller.UNKNOWN
        ) {
            replyHostError(
                instance,
                requestId,
                if (callerResolution == HostPortCaller.MISSING) {
                    HostServiceErrors.INVALID_PARAMS
                } else {
                    HostServiceErrors.SESSION_CLOSED
                },
                "worker host command has no trusted session",
            )
            return
        }
        val caller = if (callerResolution == HostPortCaller.SESSION) {
            synchronized(lock) { sessionsById[command.sessionId] }
        } else {
            null
        }
        val uuid = payload.optString("uuid").lowercase()
        val profile = instance.installation.profile
        when (command.op) {
            "read" -> {
                if (uuid != profile.readUuid?.lowercase()) {
                    replyHostError(instance, requestId, HostServiceErrors.PERMISSION_DENIED, "read uuid is not allowlisted")
                    return
                }
                connection.read(uuid) { value ->
                    when (value) {
                        is GattValue.Success -> replyHostOk(instance, requestId, bytesJson(value.bytes))
                        is GattValue.Failure -> replyHostError(instance, requestId, value.code, value.message)
                    }
                }
            }

            "write" -> {
                if (uuid != profile.writeUuid.lowercase()) {
                    replyHostError(instance, requestId, HostServiceErrors.PERMISSION_DENIED, "write uuid is not allowlisted")
                    return
                }
                val bytes = bytesFromJson(payload.opt("data"))
                if (bytes == null) {
                    replyHostError(instance, requestId, HostServiceErrors.INVALID_PARAMS, "data must be a byte array")
                    return
                }
                val holds = caller?.canWriteControl(command.callRequestId) == true
                if (!holds && caller?.context?.readOnly == true) {
                    replyHostError(instance, requestId, HostServiceErrors.CONTROL_REQUIRED, "read-only session cannot write")
                    return
                }
                val purpose = HostPortPolicy.bleWritePurpose(holds)
                val withoutResponse = payload.optJSONObject("options")
                    ?.optBoolean("withoutResponse", false)
                    ?: (profile.writeType == "without-response")
                connection.writeValidated(
                    uuid,
                    bytes,
                    withResponse = !withoutResponse,
                    purpose = purpose,
                    leaseValid = {
                        caller?.canWriteControl(command.callRequestId) == true
                    },
                ) { value ->
                    when (value) {
                        is GattValue.Success -> replyHostOk(instance, requestId, "{\"written\":true}")
                        is GattValue.Failure -> replyHostError(instance, requestId, value.code, value.message)
                    }
                }
            }

            "subscribe" -> {
                if (uuid != profile.notifyUuid.lowercase()) {
                    replyHostError(instance, requestId, HostServiceErrors.PERMISSION_DENIED, "notify uuid is not allowlisted")
                    return
                }
                val indexKey = command.sessionId + "\u0000" + uuid
                val existing = instance.bleSubscriptionIndex[indexKey]
                if (existing != null) {
                    // Duplicate subscribe from the same session is idempotent and never
                    // rewrites CCCD.
                    replyHostOk(instance, requestId, JSONObject().put("id", existing).toString())
                    return
                }
                val alreadySubscribed = instance.bleSubscriptions.values.any { it.uuid == uuid }
                if (alreadySubscribed) {
                    val id = UUID.randomUUID().toString()
                    instance.bleSubscriptions[id] = BleSubscription(id, uuid, command.sessionId)
                    instance.bleSubscriptionIndex[indexKey] = id
                    replyHostOk(instance, requestId, JSONObject().put("id", id).toString())
                    return
                }
                connection.subscribe(uuid, indicate = false) { value ->
                    when (value) {
                        is GattValue.Success -> {
                            val id = UUID.randomUUID().toString()
                            instance.bleSubscriptions[id] = BleSubscription(id, uuid, command.sessionId)
                            instance.bleSubscriptionIndex[indexKey] = id
                            replyHostOk(instance, requestId, JSONObject().put("id", id).toString())
                        }

                        is GattValue.Failure -> replyHostError(instance, requestId, value.code, value.message)
                    }
                }
            }

            "unsubscribe" -> {
                val id = payload.optString("id")
                val removed = instance.bleSubscriptions.remove(id)
                if (removed == null) {
                    replyHostOk(instance, requestId, "{}")
                    return
                }
                if (removed.sessionId != command.sessionId) {
                    instance.bleSubscriptions[id] = removed
                    replyHostError(instance, requestId, HostServiceErrors.PERMISSION_DENIED, "subscription belongs to another session")
                    return
                }
                instance.bleSubscriptionIndex.remove(command.sessionId + "\u0000" + removed.uuid)
                val stillUsed = instance.bleSubscriptions.values.any { it.uuid == removed.uuid }
                if (stillUsed) {
                    replyHostOk(instance, requestId, "{}")
                } else {
                    instance.bleSubscriptionIndex.remove(command.sessionId + "\u0000" + removed.uuid)
                    connection.unsubscribe(removed.uuid) { value ->
                        when (value) {
                            is GattValue.Success -> replyHostOk(instance, requestId, "{}")
                            is GattValue.Failure -> replyHostError(instance, requestId, value.code, value.message)
                        }
                    }
                }
            }

            else -> replyHostError(instance, requestId, HostServiceErrors.INVALID_PARAMS, "unknown ble op")
        }
    }

    private fun handleStorageCommand(instance: Instance, command: HostPortCommand) {
        val requestId = command.requestId
            ?: return
        if (!beginHostRequest(instance, requestId)) return
        val callerResolution = resolveHostCaller(instance, command)
        if (callerResolution == HostPortCaller.MISSING ||
            callerResolution == HostPortCaller.UNKNOWN
        ) {
            replyHostError(
                instance,
                requestId,
                HostServiceErrors.PERMISSION_DENIED,
                "worker storage command has no trusted session",
            )
            return
        }
        val payload = try {
            JSONObject(command.payloadJson)
        } catch (_: Exception) {
            replyHostError(instance, requestId, HostServiceErrors.INVALID_PARAMS, "storage payload is invalid")
            return
        }
        val key = payload.optString("key")
        if (key.isEmpty() || key.length > 256) {
            replyHostError(instance, requestId, HostServiceErrors.INVALID_PARAMS, "storage key is invalid")
            return
        }
        try {
            when (command.op) {
                "get" -> replyHostOk(instance, requestId, instance.storage.get(key))
                "set" -> {
                    val value = payload.opt("value")
                    val valueJson = if (value == null || value == JSONObject.NULL) "null" else value.toString()
                    instance.storage.set(key, valueJson)
                    replyHostOk(instance, requestId, "true")
                }

                "remove" -> {
                    instance.storage.remove(key)
                    replyHostOk(instance, requestId, "true")
                }

                else -> replyHostError(instance, requestId, HostServiceErrors.INVALID_PARAMS, "unknown storage op")
            }
        } catch (error: HostServiceException) {
            replyHostError(instance, requestId, error.code, error.message ?: "storage failed")
        }
    }

    private fun handleLogCommand(instance: Instance, command: HostPortCommand) {
        if (!instance.logLimiter.allow(clock())) return
        val level = command.level.lowercase()
        val line = HostServiceLogRedaction.redact(
            "[${instance.instanceId}] ${command.message}",
        )
        when (level) {
            "error" -> Log.e(TAG, line)
            "warn" -> Log.w(TAG, line)
            "debug" -> Log.d(TAG, line)
            else -> Log.i(TAG, line)
        }
    }

    private fun deliverBleNotification(instance: Instance, characteristic: String, value: ByteArray) {
        val uuid = characteristic.lowercase()
        val targets = synchronized(instance.bleSubscriptions) {
            instance.bleSubscriptions.values.filter { it.uuid == uuid }
        }
        if (targets.isEmpty()) return
        // __phubHostEvent resolves one subscriptionId; fan out with one payload per id.
        targets.forEach { sub ->
            runCatching { instance.sendHostEvent(HostPortProtocol.event(sub.id, value)) }
        }
    }

    private fun beginHostRequest(instance: Instance, requestId: String): Boolean {
        if (instance.pendingHostRequests.size >= HostServiceLimits.MAX_PENDING_HOST_REQUESTS_PER_INSTANCE) {
            onWorkerLost(
                instance,
                HostServiceErrors.RESOURCE_EXHAUSTED,
                "too many pending host requests",
            )
            return false
        }
        val timeout = HostServiceLimits.DEFAULT_RPC_TIMEOUT_MS
        val timer = Runnable {
            if (instance.pendingHostRequests.remove(requestId) != null) {
                instance.sendHostResolve(
                    HostPortProtocol.replyError(
                        requestId,
                        HostServiceErrors.TIMEOUT,
                        "host port request timed out",
                    ),
                )
            }
        }
        instance.pendingHostRequests[requestId] = PendingHostRequest(requestId, timer)
        main.postDelayed(timer, timeout)
        return true
    }

    private fun finishHostRequest(instance: Instance, requestId: String) {
        instance.pendingHostRequests.remove(requestId)?.let { main.removeCallbacks(it.timer) }
    }

    private fun replyHostOk(instance: Instance, requestId: String, resultJson: String) {
        finishHostRequest(instance, requestId)
        instance.sendHostResolve(HostPortProtocol.replyOk(requestId, resultJson))
    }

    private fun replyHostError(instance: Instance, requestId: String, code: String, message: String) {
        finishHostRequest(instance, requestId)
        instance.sendHostResolve(HostPortProtocol.replyError(requestId, code, message))
    }

    private fun bytesFromJson(value: Any?): ByteArray? {
        val array = value as? JSONArray ?: return null
        if (array.length() > HostServiceLimits.MAX_HOST_PORT_MESSAGE_BYTES) return null
        val bytes = ByteArray(array.length())
        for (index in 0 until array.length()) {
            val raw = array.optInt(index, -1)
            if (raw !in 0..255) return null
            bytes[index] = raw.toByte()
        }
        return bytes
    }

    private fun bytesJson(bytes: ByteArray?): String {
        val array = JSONArray()
        bytes?.forEach { array.put(it.toInt() and 0xFF) }
        return array.toString()
    }

    private fun onWorkerLost(instance: Instance, code: String, message: String) {
        if (instance.closing) return
        terminateInstance(instance, code, message)
    }

    /**
     * Stops output with the declarative profile and then closes the instance. The worker
     * may already be dead: the native stop path does not call into JS.
     *
     * A missing/invalid stop plan is not a reason to skip the attempt: the lease is always
     * revoked, `stop_unconfirmed` is reported/logged, and the instance still closes.
     */
    private fun terminateInstance(instance: Instance, code: String, message: String) {
        if (!instance.beginClosing()) return
        instance.cancelIdleShutdown()
        val finish: (HostStopResult?) -> Unit = { stopResult ->
            if (stopResult != null) {
                Log.w(
                    TAG,
                    "instance ${instance.instanceId} stop=${stopResult.outcome} " +
                        "framesSent=${stopResult.framesSent} framesAcked=${stopResult.framesAcked} " +
                        "readbackFields=${stopResult.readback.size} " +
                        "code=${stopResult.code ?: "none"} reason=$message",
                )
            } else {
                Log.w(TAG, "instance ${instance.instanceId} closed without a stop result: $message")
            }
            runCatching { instance.worker?.kill() }
            instance.connection?.let { session ->
                runCatching { session.revokeControl(null) }
                runCatching { ble.release(session.address, session.owner) }
            }
            instance.connection = null
            instance.executor.shutdownNow()
            val snapshot = synchronized(lock) {
                val drained = instance.clearSessions()
                drained.forEach { session ->
                    sessionsById.remove(session.sessionId)
                    sessionOwners.remove(session.sessionId)
                    pages[session.context.pageScope]?.sessions?.remove(session.sessionId)
                }
                instanceByAddress.remove(instance.descriptor.address.lowercase())
                instances.remove(instance.key)
                drained
            }
            if (stopResult != null) deliverStopFailure(instance, stopResult, message, snapshot)
            val stopCode = stopResult?.code
            val terminationMessage = if (stopCode != null) "$message ($stopCode)" else message
            snapshot.forEach { it.terminate(code, terminationMessage) }
        }
        val active = instance.currentStop()
        if (active != null) {
            active.onFinish(finish)
            return
        }
        // Always revoke the lease/control link before the platform stop attempt.
        revokeControlForStop(instance)
        val run = instance.beginStop()
        if (run == null) {
            val raced = instance.currentStop()
            if (raced != null) {
                raced.onFinish(finish)
                return
            }
            val result = HostStopResult.notSent(
                clock(),
                clock(),
                "no trustworthy stop plan for this installation",
            )
            Log.w(TAG, "instance ${instance.instanceId} has no stop plan; reporting stop_unconfirmed")
            finish(result)
            return
        }
        run.start(finish)
    }

    /** Revokes the lease and clears queued output on the connection before a stop. */
    private fun revokeControlForStop(instance: Instance) {
        val revoked = leases.revoke(instance.descriptor.address)
        revoked?.let { lease -> sessionForLease(lease)?.notifyControlRevoked("stop") }
        instance.sessionsSnapshot().forEach { it.clearLocalControl(revokeConnection = false) }
        instance.connection?.let { session ->
            runCatching { session.revokeControl(null) }
            runCatching { session.clearPendingControl() }
        }
    }

    private fun closeSession(
        session: ServiceSessionImpl,
        trigger: HostCleanupTrigger,
        code: String = HostServiceErrors.SESSION_CLOSED,
        callback: ((HostStopResult?) -> Unit)? = null,
    ) {
        val instance = session.instance
        if (session.isClosed) {
            callback?.invoke(null)
            return
        }
        val held = leases.isSessionHolder(instance.descriptor.address, session.sessionId)
        val otherSessions = instance.sessionCount() - 1
        val decision = HostLifecyclePolicy.decide(trigger, held, otherSessions)
        synchronized(lock) {
            instance.removeSession(session.sessionId)
            sessionsById.remove(session.sessionId)
            sessionOwners.remove(session.sessionId)
            pages[session.context.pageScope]?.sessions?.remove(session.sessionId)
            session.terminate(code, if (code == HostServiceErrors.POLICY_EXPIRED) {
                "service authorization expired or was withdrawn"
            } else {
                "session closed by the app"
            })
        }
        if (decision.revokeControl) {
            leases.release(instance.descriptor.address, session.sessionId)
            session.dropLease()
        }
        if (!decision.terminateWorker && instance.isEmpty()) {
            instance.scheduleIdleShutdown()
        }
        if (decision.stopOutput) {
            runStop(
                instance,
                "session_close:${trigger.name.lowercase()}",
                affected = listOf(session),
            ) { result ->
                callback?.invoke(result)
            }
        } else {
            callback?.invoke(null)
        }
    }

    // -----------------------------------------------------------------------
    // Stop execution
    // -----------------------------------------------------------------------

    private fun runStop(
        instance: Instance,
        reason: String,
        affected: List<ServiceSessionImpl>? = null,
        callback: (HostStopResult) -> Unit,
    ) {
        val active = instance.currentStop()
        if (active != null) {
            active.onFinish { result ->
                deliverStopFailure(instance, result, reason, affected)
                callback(result)
            }
            return
        }
        val run = instance.beginStop()
        if (run == null) {
            val raced = instance.currentStop()
            if (raced != null) {
                raced.onFinish { result ->
                    deliverStopFailure(instance, result, reason, affected)
                    callback(result)
                }
                return
            }
            val result = HostStopResult.notSent(clock(), clock(), "stop plan is unavailable ($reason)")
            deliverStopFailure(instance, result, reason, affected)
            callback(result)
            return
        }
        // Stop must revoke the lease and drop queued output even when the link is already
        // gone; only the write/readback can be skipped.
        val revoked = leases.revoke(instance.descriptor.address)
        revoked?.let { lease -> sessionForLease(lease)?.notifyControlRevoked("stop") }
        instance.sessionsSnapshot().forEach { it.clearLocalControl(revokeConnection = false) }
        if (instance.connection == null) {
            val result = HostStopResult.notSent(clock(), clock(), "device is not connected ($reason)")
            run.deliver(result)
            deliverStopFailure(instance, result, reason, affected)
            callback(result)
            return
        }
        instance.connection?.let { session ->
            runCatching { session.revokeControl(null) }
            runCatching { session.clearPendingControl() }
        }
        run.start { result ->
            deliverStopFailure(instance, result, reason, affected)
            callback(result)
        }
    }

    /**
     * Surfaces an unconfirmed stop on the dedicated control lane of every affected session
     * and keeps the latest result for the host device page. The exact UI text is used so a
     * caller can never render this as "stopped".
     */
    private fun deliverStopFailure(
        instance: Instance,
        result: HostStopResult,
        reason: String,
        affected: List<ServiceSessionImpl>? = null,
    ) {
        stopResults[instance.descriptor.address.lowercase()] = result
        val alert = HostStopNotifications.alert(result) ?: return
        val json = JSONObject()
            .put("kind", "control")
            .put("event", "stopUnconfirmed")
            .put("sessionId", JSONObject.NULL)
            .put("code", alert.code)
            .put("message", alert.message)
            .put("retryable", alert.retryable)
            .put("outcome", alert.outcome)
            .put("reason", reason)
            .toString()
        (affected ?: instance.sessionsSnapshot()).forEach { it.notifyStopFailure(json) }
    }

    /** Last stop result for the native device page (confirmed or unconfirmed). */
    fun lastStopResult(address: String): HostStopResult? =
        stopResults[address.lowercase()]

    /**
     * One stop attempt. Guarded against duplicate callbacks from a late GATT result and a
     * heartbeat arriving at the same moment.
     */
    private inner class ActiveStop(
        private val instance: Instance,
        private val session: HostStopSession,
    ) {
        private val finished = AtomicBoolean(false)
        private val scheduled = AtomicBoolean(false)
        private val completionLock = Any()
        private val completionListeners = ArrayList<(HostStopResult) -> Unit>()

        fun start(callback: (HostStopResult) -> Unit) {
            onFinish(callback)
            step()
        }

        /** Additional caller (e.g. instance termination) waiting for the same stop result. */
        fun onFinish(callback: (HostStopResult) -> Unit) {
            var immediate: HostStopResult? = null
            synchronized(completionLock) {
                immediate = session.result()
                if (immediate == null) completionListeners += callback
            }
            immediate?.let { runCatching { callback(it) } }
        }

        fun onHeartbeat(values: Map<String, Int>) {
            if (finished.get()) return
            handle(session.onHeartbeat(values, clock()))
        }

        private fun step() {
            handle(session.next(clock()))
        }

        private fun handle(action: HostStopAction) {
            if (finished.get()) return
            when (action) {
                is HostStopAction.Write -> {
                    val gatt = instance.connection
                    if (gatt == null) {
                        deliver(
                            HostStopResult.notSent(clock(), clock(), "device disconnected before stop"),
                        )
                        return
                    }
                    gatt.sendStop(
                        action.frame,
                        action.timeoutMs,
                    ) { value ->
                        main.post {
                            val next = if (value is GattValue.Success) {
                                session.onWriteAcknowledged(clock())
                            } else {
                                session.onWriteFailed(
                                    (value as? GattValue.Failure)?.code ?: HostServiceErrors.DEVICE_TIMEOUT,
                                    clock(),
                                )
                            }
                            handle(next)
                        }
                    }
                }

                is HostStopAction.AwaitVerification -> scheduleTick(action.timeoutMs)
                is HostStopAction.Idle -> Unit
                is HostStopAction.Finished -> deliver(action.result)
            }
        }

        private fun scheduleTick(timeoutMs: Long) {
            if (!scheduled.compareAndSet(false, true)) return
            val delay = minOf(500L, timeoutMs.coerceAtLeast(1L))
            main.postDelayed({
                scheduled.set(false)
                if (!finished.get()) handle(session.onTick(clock()))
            }, delay)
        }

        fun deliver(result: HostStopResult) {
            if (!finished.compareAndSet(false, true)) return
            synchronized(instance) {
                if (instance.activeStop === this) instance.activeStop = null
            }
            instance.connection?.let { runCatching { it.revokeControl(null) } }
            val listeners = synchronized(completionLock) {
                completionListeners.toList().also { completionListeners.clear() }
            }
            listeners.forEach { listener -> runCatching { listener(result) } }
        }
    }

    // -----------------------------------------------------------------------
    // Bridge dispatch
    // -----------------------------------------------------------------------

    override fun dispatch(
        scope: String,
        method: String,
        request: org.json.JSONObject,
        complete: (ServiceBridgeReply) -> Unit,
    ) {
        val settled = AtomicBoolean(false)
        val receive: (String) -> Unit = receive@{ replyJson ->
            if (!settled.compareAndSet(false, true)) return@receive
            val parsed = runCatching { org.json.JSONObject(replyJson) }.getOrNull()
            if (parsed == null) {
                complete(ServiceBridgeReply.Failure("runtime_failed", "invalid bridge reply"))
                return@receive
            }
            if (parsed.optBoolean("ok", false)) {
                complete(ServiceBridgeReply.Success(parsed.opt("result")))
            } else {
                val error = parsed.optJSONObject("error") ?: org.json.JSONObject()
                complete(
                    ServiceBridgeReply.Failure(
                        error.optString("code", "runtime_failed"),
                        error.optString("message", "bridge call failed"),
                        error.optBoolean("retryable", false),
                        error.optString("outcome").ifEmpty { null },
                    ),
                )
            }
        }
        if (method == "openSession") {
            // Native callers may omit correlation. The JS bridge always supplies its own UUID.
            val payload = JSONObject(request.toString())
            val id = payload.remove("requestId") as? String ?: UUID.randomUUID().toString()
            val pending = synchronized(lock) {
                pages[scope]?.takeIf { it.visible && id !in it.opens }?.let { page ->
                    PendingOpen(page, id, payload.toString(), receive).also {
                        page.opens[id] = it
                        main.postDelayed(it.timeout, 30_000L)
                    }
                }
            } ?: return receive(HostServiceWire.replyError("permission_denied", "inactive or duplicate open"))
            try {
                sessionOpens.execute(pending)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                pending.fail("resource_exhausted")
            }
        } else if (method == "cancel" && request.optString("sessionId").isEmpty()) {
            val pending = synchronized(lock) {
                val page = pages[scope]
                page?.opens?.get(request.optString("requestId"))?.takeIf { it.generation == page.visibilityGeneration }
            } ?: return receive(HostServiceWire.replyError("permission_denied", "unknown pending open"))
            pending.fail("cancelled")
            receive(HostServiceWire.replyOk(null, "{}"))
        } else {
            dispatchWire(scope, method, request.toString(), receive)
        }
    }

    private fun dispatchWire(
        scope: String, method: String, requestJson: String, callback: (String) -> Unit, pending: PendingOpen? = null,
    ) {
        try {
            // A session open must not touch a co-resident device or prolong its lease.
            if (method in setOf("invoke", "subscribe", "unsubscribe", "cancel", "close", "acquireControl", "releaseControl")) {
                val json = JSONObject(requestJson)
                val sid = json.optString("sessionId")
                val owner = synchronized(lock) { if (sid in sessionsById) null else pages[scope]?.context }
                if (owner != null) {
                    val rid = json.opt("requestId") as? String
                    try {
                        val handle = sessionRouter.resolve(owner, sid)
                        handle.engine.dispatch(handle, method, requestJson) { result -> callback(replyJson(rid, result)) }
                    } catch (error: HostServiceException) {
                        callback(HostServiceWire.replyError(error.code, error.message ?: "request rejected",
                            rid, outcome = "not_sent"))
                    }
                    return
                }
                requireSession(scope, sid)
                leaseRenew(scope)
            } else if (method != "openSession") leaseRenew(scope)
            when (method) {
                "open", "openSession" -> routeServiceOpen(method, device = {
                    val page = synchronized(lock) { pages[scope] }
                        ?: throw HostServiceException(
                            HostServiceErrors.PERMISSION_DENIED,
                            "page scope is not registered",
                        )
                    val request = OpenServiceRequest.parse(requestJson)
                    val session = open(page.context, request)
                    session.onTerminated { code, message ->
                        emitEvent(
                            scope,
                            HostServiceWire.terminated(session.sessionId, session.instanceId, code, message),
                        )
                    }
                    session.onStopFailure { json -> emitEvent(scope, json) }
                    callback(
                        HostServiceWire.replyOk(
                            null,
                            JSONObject()
                                .put("sessionId", session.sessionId)
                                .put("instanceId", session.instanceId)
                                .put("serviceId", session.serviceId)
                                .put("deviceId", session.deviceId)
                                .put("version", session.version)
                                .put("apiVersion", session.apiVersion)
                                .toString(),
                        ),
                    )
                }, session = {
                    val page = synchronized(lock) { pages[scope] }
                        ?: throw HostServiceException("permission_denied", "unknown page")
                    HostServiceWire.rejectUnknown(
                        JSONObject(requestJson), setOf("serviceId", "apiVersion", "versionRange"), "openSession",
                    )
                    val request = OpenServiceRequest.parse(requestJson)
                    val opening = checkNotNull(pending)
                    val handle = openSession(page.context, request, opening)
                    opening.finish(HostServiceWire.replyOk(null, JSONObject()
                        .put("sessionId", handle.sessionId)
                        .put("instanceId", handle.instanceId)
                        .put("serviceId", request.serviceId)
                        .put("version", handle.version)
                        .put("apiVersion", request.apiVersion)
                        .toString()), handle)
                })

                "getInstallation" -> {
                    val page = synchronized(lock) { pages[scope] }
                        ?: throw HostServiceException(
                            HostServiceErrors.PERMISSION_DENIED,
                            "page scope is not registered",
                        )
                    val dependency = declaredDependency(page.context, requestJson)
                    val status = installer.getInstallation(page.context.accountId, dependency)
                    callback(HostServiceWire.replyOk(null, installationStatusJson(status)))
                }

                "requestInstall" -> {
                    val page = synchronized(lock) { pages[scope] }
                        ?: throw HostServiceException(
                            HostServiceErrors.PERMISSION_DENIED,
                            "page scope is not registered",
                        )
                    val dependency = declaredDependency(page.context, requestJson)
                    val installRequest = HostServiceInstallRequest(
                        accountId = page.context.accountId,
                        appId = page.context.appId,
                        appName = page.context.appName,
                        serviceId = dependency.serviceId,
                        dependency = dependency,
                    )
                    installCoordinator.requestInstall(installRequest) { result ->
                        result.fold(
                            onSuccess = { installation ->
                                callback(HostServiceWire.replyOk(null, installationJson(installation)))
                            },
                            onFailure = { error ->
                                callback(
                                    if (error is HostServiceException) {
                                        HostServiceWire.replyError(error.code, error.message ?: "install failed")
                                    } else {
                                        HostServiceWire.replyError(
                                            HostServiceErrors.RUNTIME_FAILED,
                                            error.message ?: "install failed",
                                        )
                                    },
                                )
                            },
                        )
                    }
                }

                "invoke" -> {
                    val request = ServiceInvokeRequest.parse(requestJson)
                    val session = requireSession(scope, request.sessionId)
                    session.invoke(request) { result -> callback(replyJson(request.requestId, result)) }
                }

                "subscribe" -> {
                    val request = ServiceSubscribeRequest.parse(requestJson)
                    val session = requireSession(scope, request.sessionId)
                    session.subscribe(request, null) { result ->
                        callback(replyJson(null, result))
                    }
                }

                "unsubscribe" -> {
                    val request = ServiceSubscriptionRef.parse(requestJson, "unsubscribe")
                    val session = requireSession(scope, request.sessionId)
                    session.unsubscribe(request.sessionId, request.subscriptionId) { result ->
                        callback(replyJson(null, result))
                    }
                }

                "cancel" -> {
                    val request = ServiceRequestRef.parse(requestJson)
                    val session = requireSession(scope, request.sessionId)
                    session.cancel(request.sessionId, request.requestId) { result ->
                        callback(replyJson(request.requestId, result))
                    }
                }

                "acquireControl" -> {
                    val request = ServiceSessionRef.parse(requestJson, "acquireControl")
                    val session = requireSession(scope, request.sessionId)
                    leaseRenew(scope)
                    session.acquireControl { result -> callback(replyJson(null, result)) }
                }

                "releaseControl" -> {
                    val request = ServiceSessionRef.parse(requestJson, "releaseControl")
                    val session = requireSession(scope, request.sessionId)
                    session.releaseControl { result -> callback(replyJson(null, result)) }
                }

                "close" -> {
                    val request = ServiceSessionRef.parse(requestJson, "close")
                    val session = requireSession(scope, request.sessionId)
                    session.close { result -> callback(replyJson(null, result)) }
                }

                else -> throw HostServiceException(
                    HostServiceErrors.METHOD_NOT_FOUND,
                    "unknown bridge method \"$method\"",
                )
            }
        } catch (error: HostServiceException) {
            callback(HostServiceWire.replyError(error.code, error.message ?: "bridge call failed"))
        } catch (error: Throwable) {
            callback(
                HostServiceWire.replyError(
                    HostServiceErrors.RUNTIME_FAILED,
                    error.message ?: "bridge call failed",
                ),
            )
        }
    }

    private fun replyJson(requestId: String?, result: ServiceCallResult): String = when (result) {
        is ServiceCallResult.Ok -> HostServiceWire.replyOk(requestId, result.resultJson)
        is ServiceCallResult.Event -> result.json
        is ServiceCallResult.Terminated -> result.json
        is ServiceCallResult.Failed -> HostServiceWire.replyError(
            result.code,
            result.message,
            requestId,
            result.retryable,
            result.outcome,
        )
    }

    /** Binds an install/status request to the page's verified dependency declaration. */
    private fun declaredDependency(
        context: VerifiedAppContext,
        requestJson: String,
    ): ServiceDependency {
        val json = HostServiceWire.parseObject(requestJson, "installation")
        val serviceId = json.optString("serviceId")
        val dependency = HostAppServiceDependencies.requireDeclared(context.dependencies, serviceId)
        if (json.optString("versionRange") != dependency.versionRange ||
            json.optInt("apiVersion", -1) != dependency.apiVersion
        ) {
            throw HostServiceException(
                HostServiceErrors.VERSION_MISMATCH,
                "install request does not match the verified build dependency",
            )
        }
        return dependency
    }

    private fun installationStatusJson(status: ServiceInstallationStatus): String =
        JSONObject()
            .put("serviceId", status.serviceId)
            .put("status", status.status)
            .put("installedVersions", org.json.JSONArray(status.installedVersions))
            .put("compatibleVersion", status.compatibleVersion ?: JSONObject.NULL)
            .apply { status.reason?.let { put("reason", it) } }
            .toString()

    private fun installationJson(installation: ServiceInstallation): String =
        JSONObject()
            .put("installationId", installation.installationId)
            .put("serviceId", installation.serviceId)
            .put("releaseId", installation.releaseId)
            .put("version", installation.version)
            .put("apiVersion", installation.apiVersion)
            .toString()

    private fun requireSession(scope: String, sessionId: String): ServiceSessionImpl {
        val session = synchronized(lock) { sessionsById[sessionId] }
            ?: throw HostServiceException(HostServiceErrors.SESSION_CLOSED, "session is not open")
        if (sessionOwners[sessionId] != scope) {
            throw HostServiceException(
                HostServiceErrors.PERMISSION_DENIED,
                "session does not belong to this page",
            )
        }
        if (session.isClosed) {
            throw HostServiceException(HostServiceErrors.SESSION_CLOSED, "session is closed")
        }
        session.holdsControl() // prunes an expired lease; control methods re-check
        return session
    }

    override fun closeScope(scope: String) {
        eventSinks.remove(scope)
        val page = synchronized(lock) { pages.remove(scope) } ?: return
        sessionRouter.endScope(scope, page.visibilityGeneration)
        val sessions = synchronized(lock) {
            page.sessions.mapNotNull { sessionsById[it] }
        }
        sessions.forEach { session ->
            val held = session.holdsControl()
            closeSession(
                session,
                if (held) HostCleanupTrigger.CONTROL_SESSION_CLOSED else HostCleanupTrigger.READ_SESSION_CLOSED,
            )
        }
        val revoked = leases.onPageHidden(scope, clock())
        revoked.forEach { lease ->
            val affectedSession = sessionForLease(lease)
            affectedSession?.let {
                it.notifyControlRevoked("page_close")
                it.dropLease()
            }
            instanceByAddress[lease.address]?.let { instance ->
                instance.connection?.revokeControl(lease.sessionId)
                runStop(
                    instance,
                    "page_close",
                    affected = listOfNotNull(affectedSession),
                ) { }
            }
        }
    }

    private fun sessionForLease(lease: ControlLease): ServiceSessionImpl? =
        synchronized(lock) { sessionsById[lease.sessionId] }

    private fun leaseRenew(scope: String) {
        val now = clock()
        synchronized(lock) {
            if (pages[scope]?.visible != true) return
            sessionsById.values.filter { it.context.pageScope == scope && it.holdsControl() }.forEach { session ->
                leases.renew(
                    session.instance.descriptor.address,
                    session.context.appId,
                    session.sessionId,
                    scope,
                    pageVisible = true,
                    nowMs = now,
                )
            }
        }
    }

    private fun scheduleLeaseWatch(lease: ControlLease) {
        val delay = (lease.expiresAtMs - clock()).coerceAtLeast(0L) + 50L
        main.postDelayed({
            if (!leases.isCurrent(lease.address, lease.leaseId)) return@postDelayed
            if (leases.hasExpired(lease.address, lease.leaseId, clock())) {
                handleLeaseLost(lease, "lease_expired")
            } else {
                leases.active(lease.address, clock())?.let { scheduleLeaseWatch(it) }
            }
        }, delay)
    }

    private fun handleLeaseLost(lease: ControlLease, reason: String) {
        if (!leases.isCurrent(lease.address, lease.leaseId)) return
        leases.revoke(lease.address)
        val session = sessionForLease(lease)
        session?.notifyControlRevoked(reason)
        session?.clearLocalControl(revokeConnection = false)
        val instance = synchronized(lock) { instanceByAddress[lease.address.lowercase()] } ?: return
        instance.connection?.revokeControl(lease.sessionId)
        runStop(
            instance,
            reason,
            affected = listOfNotNull(session),
        ) { }
    }

    // -----------------------------------------------------------------------
    // Page visibility / host lifecycle
    // -----------------------------------------------------------------------

    private fun requireVisiblePage(scope: String): Long {
        val page = pages[scope]
        if (page?.visible != true) {
            throw HostServiceException(HostServiceErrors.CONTROL_REQUIRED, "page is not visible")
        }
        return page.visibilityGeneration
    }

    fun onPageVisibility(scope: String, visible: Boolean) {
        var ended: Long? = null
        val revoked = synchronized(lock) {
            val page = pages[scope] ?: return
            if (page.visible != visible) {
                if (!visible) ended = page.visibilityGeneration
                page.visible = visible
                page.visibilityGeneration++
            }
            if (visible) emptyList() else leases.onPageHidden(scope, clock())
        }
        ended?.let { sessionRouter.endScope(scope, it) }
        if (visible) {
            leaseRenew(scope)
            return
        }
        revoked.forEach { lease ->
            val affectedSession = sessionForLease(lease)
            affectedSession?.let {
                it.notifyControlRevoked("page_hidden")
                it.dropLease()
            }
            val instance = synchronized(lock) { instanceByAddress[lease.address.lowercase()] }
            instance?.connection?.revokeControl(lease.sessionId)
            if (instance != null) {
                runStop(
                    instance,
                    "page_hidden",
                    affected = listOfNotNull(affectedSession),
                ) { }
            }
        }
    }

    /** Whole phub app went to the background: no device session survives (spec §10). */
    fun onHostBackground() {
        synchronized(lock) { pages.values.forEach { it.visibilityGeneration++ } }
        sessionRouter.endAll()
        terminateAll("host went to the background")
    }

    /**
     * Application-level foreground count. Registered by [get] on the real `Application`;
     * when the last host activity stops, every active device instance is stopped and closed
     * immediately (no background device session in v1).
     */
    private fun registerForegroundCallbacks() {
        val app = context.applicationContext as? Application ?: return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                startedActivities.incrementAndGet()
                currentActivity = activity
                main.removeCallbacks(backgroundCheck)
            }

            override fun onActivityStopped(activity: android.app.Activity) {
                if (startedActivities.decrementAndGet() <= 0) {
                    startedActivities.set(0)
                    // A configuration change stops the old activity just before starting
                    // the new one; debounce before declaring the host backgrounded.
                    main.removeCallbacks(backgroundCheck)
                    main.postDelayed(backgroundCheck, 500L)
                }
            }

            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {
                currentActivity = activity
            }
            override fun onActivityPaused(activity: android.app.Activity) {
                if (currentActivity === activity) currentActivity = null
            }
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {
                if (currentActivity === activity) currentActivity = null
            }
        })
    }

    /** Future online policy refresh entry; applies the snapshot then runs the revoke path. */
    fun applyServicePolicy(
        accountId: String,
        serviceId: String,
        snapshot: HostServicePolicySnapshot,
    ) {
        policy.apply(accountId, serviceId, snapshot, wallClock())
        onPolicyChanged(accountId, serviceId)
    }

    /**
     * Native stop entry for the host device page. It does not need a live service session
     * or worker, so it also covers the worker-dead case with the declarative profile.
     */
    fun stopDevice(address: String, callback: (HostStopResult) -> Unit) {
        val instance = synchronized(lock) { instanceByAddress[address.lowercase()] }
        if (instance == null) {
            callback(HostStopResult.notSent(clock(), clock(), "device has no active instance"))
            return
        }
        runStop(instance, "native_panel") { result ->
            if (!result.confirmed) {
                Log.w(TAG, "native stop unconfirmed for ${instance.instanceId}: ${result.message}")
            }
            callback(result)
        }
    }

    /** Read-only host settings snapshot. Never expose a raw radio address or a lease to Flutter. */
    internal fun runningForHost(accountId: String, serviceId: String): Boolean = synchronized(lock) {
        instances.values.any { it.descriptor.accountId == accountId && it.descriptor.serviceId == serviceId }
    }

    internal fun controllerForHost(accountId: String, deviceId: String, serviceId: String): ControlLease? {
        val address = readAddresses(accountId)[deviceId] ?: return null
        val instance = synchronized(lock) { instanceByAddress[address.lowercase()] } ?: return null
        if (instance.deviceId != deviceId || instance.descriptor.accountId != accountId ||
            instance.descriptor.serviceId != serviceId) return null
        return leases.peek(address)?.takeIf {
            it.expiresAtMs >= clock() && it.accountId == accountId && sessionForLease(it)?.instance === instance
        }
    }

    /** User-initiated host stop only. Revocation follows the same stop and verification path.
     * Reject a stale confirmation if the displayed controller changed while the dialog was open. */
    internal fun stopForHost(accountId: String, deviceId: String, serviceId: String?,
                             expectedLease: String?, callback: (HostStopResult) -> Unit) {
        val address = readAddresses(accountId)[deviceId]
        val instance = synchronized(lock) { address?.let { instanceByAddress[it.lowercase()] } }
        if (instance == null || instance.deviceId != deviceId || instance.descriptor.accountId != accountId ||
            (serviceId != null && instance.descriptor.serviceId != serviceId) ||
            (expectedLease != null && controllerForHost(accountId, deviceId, instance.descriptor.serviceId)?.leaseId != expectedLease)) {
            callback(HostStopResult.notSent(clock(), clock(), "device session changed"))
            return
        }
        runStop(instance, "native_panel", callback = callback)
    }

    fun currentController(address: String): String? {
        val lease = leases.peek(address) ?: return null
        if (clock() > lease.expiresAtMs) {
            main.post { handleLeaseLost(lease, "lease_expired") }
            return null
        }
        return lease.appId
    }

    fun onBluetoothOff() {
        terminateAll("Bluetooth was turned off")
        runCatching { ble.onBluetoothOff() }
    }

    fun onAccountChanged(accountId: String?) {
        val stale = synchronized(lock) {
            instances.values.filter { accountId == null || it.descriptor.accountId != accountId }
        }
        stale.forEach { terminateInstance(it, HostServiceErrors.SESSION_CLOSED, "account changed") }
        val scopes = synchronized(lock) {
            pages.filterValues { accountId == null || it.context.accountId != accountId }.keys.toList()
        }
        scopes.forEach { scope ->
            synchronized(lock) { pages.remove(scope) }?.let { sessionRouter.endScope(scope, it.visibilityGeneration) }
            eventSinks.remove(scope)
        }
    }

    fun onDeviceUnbound(accountId: String, deviceId: String) {
        val address = readAddresses(accountId)[deviceId] ?: return
        val instance = synchronized(lock) { instanceByAddress[address.lowercase()] } ?: return
        terminateInstance(instance, HostServiceErrors.SESSION_CLOSED, "device was unbound")
    }

    fun onServiceUninstalled(accountId: String, serviceId: String) =
        closeService(accountId, serviceId, "service was uninstalled")

    fun closeService(accountId: String, serviceId: String, reason: String) {
        sessionRouter.endService(accountId, serviceId)
        val matching = synchronized(lock) {
            instances.values.filter {
                it.descriptor.accountId == accountId && it.descriptor.serviceId == serviceId
            }
        }
        matching.forEach {
            terminateInstance(it, HostServiceErrors.SERVICE_UNAVAILABLE, reason)
        }
    }

    /**
     * Called after the host refreshes the online policy. Revocation stops at once; expiry
     * (`60 s` without a valid lease) is handled by the same decision on every dispatch.
     */
    fun onPolicyChanged(accountId: String, serviceId: String) {
        val now = wallClock()
        val decision = policy.decision(accountId, serviceId, now)
        val snapshot = policy.snapshot(accountId, serviceId)
        if (snapshot != null) {
            if (!sessionPolicyLive(accountId, serviceId)) sessionRouter.endExpiredService(accountId, serviceId)
            sessionPolicy.applySessionSnapshot(accountId, serviceId, snapshot, now,
                observedDeadline = decision.leaseEndsAtEpochMs)
            enforceSessionPolicy(accountId, serviceId)
        }
        if (decision.allowsInvoke) {
            schedulePolicyWatch(accountId, serviceId)
            return
        }
        val matching = synchronized(lock) {
            instances.values.filter {
                it.descriptor.accountId == accountId && it.descriptor.serviceId == serviceId
            }
        }
        matching.forEach {
            terminateInstance(
                it,
                decision.reasonCode ?: HostServiceErrors.POLICY_EXPIRED,
                "service policy no longer allows this session",
            )
        }
    }

    /**
     * Policy lease watchdog (spec §11). It never extends the online lease: if the host did
     * not refresh within 60 s, the next decision stops output and terminates the instance.
     */
    private fun schedulePolicyWatch(accountId: String, serviceId: String) {
        val key = "$accountId\u0000$serviceId"
        synchronized(lock) {
            if (!policyWatches.add(key)) return
        }
        val watch = object : Runnable {
            override fun run() {
                val decision = policy.decision(accountId, serviceId, wallClock())
                if (decision.allowsInvoke) {
                    val ends = decision.leaseEndsAtEpochMs
                    if (ends == null) {
                        synchronized(lock) { policyWatches.remove(key) }
                        return
                    }
                    val delay = (ends - wallClock()).coerceAtLeast(250L)
                    main.postDelayed(this, delay)
                    return
                }
                synchronized(lock) { policyWatches.remove(key) }
                val matching = synchronized(lock) {
                    instances.values.filter {
                        it.descriptor.accountId == accountId && it.descriptor.serviceId == serviceId
                    }
                }
                matching.forEach {
                    terminateInstance(
                        it,
                        decision.reasonCode ?: HostServiceErrors.POLICY_EXPIRED,
                        "service policy lease expired",
                    )
                }
            }
        }
        val decision = policy.decision(accountId, serviceId, wallClock())
        val end = decision.leaseEndsAtEpochMs
        val delay = if (end == null) 1_000L else (end - wallClock()).coerceAtLeast(250L)
        main.postDelayed(watch, delay)
    }

    private fun terminateAll(reason: String) {
        val snapshot = synchronized(lock) { instances.values.toList() }
        snapshot.forEach {
            terminateInstance(it, HostServiceErrors.SESSION_CLOSED, reason)
        }
    }

    private fun isoNow(): String = java.time.Instant.ofEpochMilli(wallClock()).toString()

    /**
     * Scoped service storage. One JSON object per `(accountId, serviceId, deviceId,
     * schemaVersion)`, capped at 256 KiB including JSON quoting.
     */
    private class HostServiceStorage(
        context: Context,
        descriptor: ServiceInstanceDescriptor,
        deviceId: String,
    ) {
        private val prefs = context.getSharedPreferences("workbench_service_storage", Context.MODE_PRIVATE)
        private val scopeKey = HostServiceStorageScopes.scopeKey(
            descriptor.accountId,
            descriptor.serviceId,
            deviceId,
        )

        @Synchronized
        fun get(key: String): String {
            val map = read()
            return if (map.has(key)) map.opt(key).toString() else "null"
        }

        @Synchronized
        fun set(key: String, valueJson: String) {
            val map = read()
            map.put(key, HostServiceWire.parseJson(valueJson))
            val encoded = map.toString()
            if (encoded.toByteArray(Charsets.UTF_8).size > HostServiceLimits.MAX_SERVICE_STORAGE_BYTES) {
                throw HostServiceException(
                    HostServiceErrors.RESOURCE_EXHAUSTED,
                    "service storage exceeds 256 KiB",
                )
            }
            prefs.edit().putString(scopeKey, encoded).apply()
        }

        @Synchronized
        fun remove(key: String) {
            val map = read()
            if (!map.has(key)) return
            map.remove(key)
            prefs.edit().putString(scopeKey, map.toString()).apply()
        }

        private fun read(): JSONObject {
            val raw = prefs.getString(scopeKey, null) ?: return JSONObject()
            return try {
                JSONObject(raw)
            } catch (_: Exception) {
                prefs.edit().remove(scopeKey).apply()
                JSONObject()
            }
        }
    }

    internal companion object {
        const val CONNECT_WAIT_MS = 15_000L
        val EVENT_NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
        const val TAG = "WorkBenchService"

        private val CLEANUP_CODES = setOf(
            HostServiceErrors.SERVICE_NOT_INSTALLED,
            HostServiceErrors.INSTALLATION_INVALID,
            HostServiceErrors.PERMISSION_DENIED,
            HostServiceErrors.SERVICE_REVOKED,
            HostServiceErrors.POLICY_EXPIRED,
            HostServiceErrors.SERVICE_UNAVAILABLE,
            HostServiceErrors.HOST_INCOMPATIBLE,
            HostServiceErrors.VERSION_CONFLICT,
            HostServiceErrors.VERSION_MISMATCH,
        )

        @Volatile
        private var singleton: HostServiceBroker? = null

        /**
         * Process-wide broker. Registering application activity callbacks here is what makes
         * the single "host went to background" hook real: it fires when the last host
         * activity stops, not when one page is merely covered by another host screen.
         */
        fun get(context: Context): HostServiceBroker =
            singleton ?: synchronized(this) {
                singleton ?: create(context.applicationContext).also { created ->
                    singleton = created
                    created.registerForegroundCallbacks()
                }
            }

        /**
         * Production factory. The installer and broker must share one policy machine, or
         * the 30 s refresh written by the host would be invisible to the broker's watchdog.
         *
         * Unlike [get], this factory does **not** register `Application` lifecycle callbacks;
         * callers using it must wire `onHostBackground` themselves.
         */
        fun create(
            context: Context,
            policy: HostServicePolicyMachine = HostServicePolicyMachine(),
            runtime: HostServiceRuntime = HostServiceRuntime(context),
            installer: HostServiceInstaller = HostServiceInstaller(
                context,
                HostServiceRegistry(context),
                policy = policy,
            ),
            confirmation: HostControlConfirmation = HostControlPanelStub(),
        ): HostServiceBroker = HostServiceBroker(
            context = context,
            installer = installer,
            policy = policy,
            runtime = runtime,
            confirmation = confirmation,
        )
    }
}
