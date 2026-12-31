// Copyright (c) 2026 TikTok Pte. Ltd.
// Licensed under the Apache License Version 2.0 that can be found in the
// LICENSE file in the root directory of this source tree.
package __PACKAGE__

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.os.SystemClock
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback as LynxCallback
import com.lynx.react.bridge.JavaOnlyArray
import com.lynx.tasm.LynxView
import com.lynx.tasm.LynxViewBuilder
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Authenticator
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Cookie
import okhttp3.Response
import okhttp3.Callback as OkHttpCallback
import org.json.JSONObject
import java.io.InterruptedIOException
import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One capability scope for a signed-in host page. The scope is bound to the account, the
 * miniapp and the exact published release. Verified declarations enable capabilities by
 * default; explicit local revocations remain scoped to that release.
 *
 * The parent creates this after resolving capabilities for the listed release and registers
 * [HostCapabilityModule] with `registerModule("MiniAppHost", ..., session)`. The miniapp page
 * and JS bridge never receive a WorkBench access token, a Bluetooth MAC address or any other
 * host credential; the agent token stays inside the trusted native playback.
 */
@SuppressLint("MissingPermission", "NewApi")
internal class HostCapabilitySession(
    private val activity: ComponentActivity,
    private val userId: String,
    private val appId: String,
    private val releaseId: String,
    private val buildId: String,
    networkHosts: List<String>,
    private val storageDeclared: Boolean,
    private val bluetoothDeclared: Boolean,
    private val agentPlayback: HostAgentPlayback? = null,
    internal val unrestrictedNetwork: Boolean = false,
    internal val serviceDependencies: List<ServiceDependency> = emptyList(),
    internal val serviceDependenciesDigest: String = HostServiceDependencies.EMPTY_DIGEST,
    private val appName: String? = null,
    private val preview: Boolean = false,
    private val appManifest: JSONObject? = null,
) : HostServiceScopeOwner {
    override val serviceScope = HostServicePageScope()

    private val appContext = activity.applicationContext
    private val theme get() = HostTheme(activity)

    /**
     * Returns the verified build dependency for [serviceId], or fails with
     * `service_not_declared`. Installation state is checked separately by the installer
     * (`service_not_installed`), so neither case surfaces as a verifier failure.
     */
    internal fun declaredServiceDependency(serviceId: String): ServiceDependency =
        HostAppServiceDependencies.requireDeclared(serviceDependencies, serviceId)
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)

    /** Set once the verified page view exists; used only for the `hostServiceEvent` lane. */
    @Volatile
    internal var lynxView: LynxView? = null
    internal val appAuth = HostAppAuth(activity, userId, appId, releaseId, preview,
        active = { !closed.get() && lynxView != null }) { change ->
        runCatching { lynxView?.sendGlobalEvent("hostAuthStateChange", JavaOnlyArray.of(change)) }
    }

    internal fun auth(raw: String, callback: LynxCallback) = runOnMain {
        appAuth.request(raw) { runCatching { callback.invoke(it) } }
    }

    /**
     * Trusted MiniService context for this page run. Registered with the broker when the
     * session is created and closed when the page is destroyed, so `services.open` can find
     * the page by its native scope id.
     */
    internal val verifiedServiceContext: VerifiedAppContext? = try {
        VerifiedAppContext(
            accountId = userId,
            appId = appId,
            releaseId = releaseId,
            buildId = buildId,
            pageScope = serviceScope.id,
            dependencies = serviceDependencies,
            appName = appName,
        ).also { it.requireTrusted() }
    } catch (_: Throwable) {
        null
    }

    private val networkDeclared = unrestrictedNetwork || networkHosts.isNotEmpty()
    private val networkAllowlist: Set<String> = LinkedHashSet<String>().apply {
        for (host in networkHosts) normalizeAllowedHost(host)?.let { add(it) }
    }
    private val origins=HostServiceOrigins(activity,userId,appId,appName ?: appId,networkAllowlist,unrestrictedNetwork) {
        !closed.get() && mediaForeground && networkDeclared && networkAvailable() && hasConsent(CAPABILITY_NETWORK)
    }
    private val vpnDns = AndroidVpnPublicDns(appContext)
    private val warnedNonPublic = AtomicBoolean(false)
    private val networkDns = AllowlistDns(networkAllowlist, unrestrictedNetwork, fakeIpResolver = vpnDns) { host ->
        if (warnedNonPublic.compareAndSet(false, true)) main.post {
            if (!closed.get()) android.widget.Toast.makeText(appContext,
                tr(R.string.host_nonpublic_host, host), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private val consentPrefs = appContext.getSharedPreferences(
        CONSENT_PREFERENCES,
        Context.MODE_PRIVATE,
    )
    private val consentScope = sha256Hex("$userId\u0000$appId\u0000$releaseId")

    private val storagePrefs by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        appContext.getSharedPreferences(
            "workbench_host_kv_" + sha256Hex("$userId\u0000$appId").take(32),
            Context.MODE_PRIVATE,
        )
    }

    private val pendingAgentLock = Any()

    @Volatile
    private var pendingAgent: PendingAgentTurn? = null

    @Volatile
    private var networkClient: OkHttpClient? = null
    private val mediaPlaybacks = ConcurrentHashMap.newKeySet<HostMediaPlayback>()
    @Volatile private var mediaForeground = true
    internal var onBarColors: ((String,String)->Unit)?=null
    internal fun updateBarColors(bg:String,front:String,cb:LynxCallback)=runOnMain {
        val apply=onBarColors
        if(closed.get() || apply==null) HostCapabilityJson.error(cb,"unavailable","当前页面没有标准导航栏")
        else if(!bg.matches(Regex("#[0-9a-fA-F]{6}")) || front !in listOf("#000000","#ffffff"))
            HostCapabilityJson.error(cb,"invalid_value","导航栏颜色无效")
        else { apply(bg,front); HostCapabilityJson.success(cb,JSONObject()) }
    }
    internal var onNavigationRoot: (() -> Unit)? = null
    @Volatile internal var navigationDepth = 0
        private set
    internal fun updateNavigationDepth(depth: Int) {
        if (closed.get()) throw java.io.IOException("closed: 能力会话已关闭")
        navigationDepth=depth
        if(depth==0) onNavigationRoot?.invoke()
    }
    @Volatile private var mediaClient: OkHttpClient? = null
    @Volatile private var imageClient: OkHttpClient? = null
    @Volatile private var nativeImages: HostNativeImages? = null
    private val cookies by lazy { NetworkSessions(appContext.getSharedPreferences(ServiceOrigin.scope(userId,appId),0)) }
    private fun sessionAllowed() = storageDeclared && hasConsent(CAPABILITY_STORAGE)
    private val groupDelegate = lazy {
        HostNetworkGroups(activity, userId, appId, appName ?: appId, preview, appManifest,
            { url -> url.host in networkAllowlist && url.isHttps && url.port == 443 },
            { !closed.get() && networkDeclared && hasConsent(CAPABILITY_NETWORK) && sessionAllowed() }
        ).apply {
            onRevoked = { ids ->
                pendingNetwork.forEach { (call, callback) ->
                    if (call.request().tag(HostNetworkOptions::class.java)?.session in ids && finishNetworkCall(call)) {
                        call.cancel()
                        HostCapabilityJson.error(callback, "session_revoked", "网络会话已撤销")
                    }
                }
                synchronized(resources) { resources.entries.removeAll { it.value.group in ids } }
                if (ids.isNotEmpty()) revokeMedia()
            }
        }
    }
    private val groups by groupDelegate

    internal fun createGroup(raw: String, options: String, cb: LynxCallback) = runOnMain {
        try {
            require(options.length <= 4096)
            groups.create(validateMediaUrl(raw), JSONObject(options)) { id, error ->
                if (id == null || closed.get()) HostCapabilityJson.error(cb, error ?: "closed", "无法创建授权会话")
                else HostCapabilityJson.success(cb, JSONObject().put("sessionId", id))
            }
        } catch (_: Exception) {
            HostCapabilityJson.error(cb, "permission_denied", "请求的授权域组不可用")
        }
    }

    internal fun cancelRequest(id: String) {
        pendingNetwork.keys.filter { it.request().tag(HostNetworkOptions::class.java)?.requestId == id }.forEach { it.cancel() }
    }
    internal fun clearSession(raw: String, cb: LynxCallback) {
        try {
            check(sessionAllowed())
            if (raw.startsWith("ng:")) groups.clear(raw) else cookies.clear(validateMediaUrl(raw))
            HostCapabilityJson.success(cb,JSONObject())
        } catch (_:Exception) { HostCapabilityJson.error(cb,"permission_denied","无法清除网络会话") }
    }
    // One-use references belong to this miniapp instance and the issuing login grant.
    private class Resource(val group: String, val source: okhttp3.HttpUrl, val url: okhttp3.HttpUrl,
                           val expires: Long = android.os.SystemClock.elapsedRealtime() + 60000)
    private val resources = LinkedHashMap<String, Resource>()
    private fun bindResource(group: String, source: okhttp3.HttpUrl, url: okhttp3.HttpUrl): String? {
        if (url.host !in networkAllowlist) return null
        val ref = java.util.UUID.randomUUID().toString()
        synchronized(resources) {
            if (resources.size >= 256) resources.remove(resources.keys.first())
            resources[ref] = Resource(group, source, url)
        }
        return ref
    }
    private val pendingNetwork = ConcurrentHashMap<Call, LynxCallback>()
    private val activeNetworkCount = AtomicInteger(0)

    private val bleAdapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @Volatile
    private var bleState = BleState.DISCONNECTED

    private val bleBroker = HostBleBroker.get(appContext)
    private val bleOwner = "miniapp:$userId:$appId:$releaseId"

    @Volatile
    private var selectedDevice: SelectedDevice? = null

    @Volatile
    private var pendingConnect: LynxCallback? = null

    @Volatile
    private var pendingDisconnect: LynxCallback? = null

    @Volatile
    private var permissionDialog: HostSheet? = null

    @Volatile
    private var consentCallback: ((String) -> Unit)? = null

    @Volatile
    private var pickerLauncher: ActivityResultLauncher<IntentSenderRequest>? = null

    @Volatile
    private var enableLauncher: ActivityResultLauncher<Intent>? = null

    @Volatile
    private var pickerCallback: LynxCallback? = null
    private val pickerInFlight = AtomicBoolean(false)
    private val pickerLaunched = AtomicBoolean(false)
    private var lastBlePermissionRequestAt = 0L

    init {
        require(userId.isNotBlank()) { "userId must not be blank" }
        require(appId.isNotBlank()) { "appId must not be blank" }
        require(releaseId.isNotBlank()) { "releaseId must not be blank" }
        require(buildId.isNotBlank()) { "buildId must not be blank" }
        serviceScope.retain()
        HostServiceBridge.attachEventSink(serviceScope) { json -> sendServiceEvent(json) }
        verifiedServiceContext?.let { context ->
            runCatching {
                HostServiceBroker.get(appContext).registerPage(
                    context,
                    visible = activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED),
                )
            }
                .onFailure { android.util.Log.w("WorkBenchService", "could not register service page", it) }
        }
    }

    override fun sendServiceEvent(json: String) {
        val view = lynxView ?: return
        runCatching { view.sendGlobalEvent(HOST_SERVICE_EVENT, JavaOnlyArray.of(json)) }
    }

    /**
     * Opens optional native controls for the verified release's declared capabilities.
     */
    fun showPermissions(callback: ((String) -> Unit)? = null) {
        if (closed.get()) {
            callback?.invoke(errorJson("closed", tr(R.string.device_capability_session_closed)))
            return
        }
        runOnMain { showPermissionsOnMain(callback) }
    }

    /** Cancels all network work and the GATT scope. Idempotent. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return

        if (agentPlayback != null) companionPrefs.unregisterOnSharedPreferenceChangeListener(companionChanges)
        runOnMain { rigBridge?.close(); rigBridge=null; appAuth.close() }
        synchronized(resources) { resources.clear() }
        if (groupDelegate.isInitialized()) runOnMain { groups.close() }
        main.post { pageTools.cancel(); origins.close(); watch?.close(); miniSpeech.close(); controller?.close(); oneAction?.cancel(); main.removeCallbacks(disposeIntro); disposeIntro.run(); gameAudio.command("off"); gameCompanion?.stop(); audioCapture?.close() }
        abortBle("closed", tr(R.string.device_capability_session_closed))
        abortNetwork("closed", tr(R.string.device_capability_session_closed))
        nativeImages?.close()
        revokeMedia()
        abortAgent("closed", tr(R.string.device_capability_session_closed))
        // Closing pooled TLS sockets may write close_notify. Never do it on the UI thread.
        val clients = listOfNotNull(vpnDns.detachClient(), networkClient, mediaClient, imageClient)
        Thread({
            runCatching { directPool.evictAll() }
            for (client in clients) {
                runCatching { client.dispatcher.cancelAll() }
                runCatching { client.dispatcher.executorService.shutdown() }
                runCatching { client.connectionPool.evictAll() }
            }
        }, "phub-network-close").start()
        main.removeCallbacks(pickerTimeout)
        main.removeCallbacks(connectTimeout)
        main.removeCallbacks(disconnectTimeout)
        val dialog = permissionDialog
        permissionDialog = null
        val consent = consentCallback
        consentCallback = null
        consent?.let { callback -> runCatching { callback(errorJson("closed", tr(R.string.device_capability_session_closed))) } }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { dialog?.dismiss() }
        } else {
            main.post {
                runCatching { dialog?.dismiss() }
                Unit
            }
        }
        val picker = pickerLauncher
        val enable = enableLauncher
        pickerLauncher = null
        enableLauncher = null
        runOnMain {
            runCatching { picker?.unregister() }
            runCatching { enable?.unregister() }
            Unit
        }
        lynxView = null
        HostServiceBridge.attachEventSink(serviceScope, null)
        if (serviceScope.release()) {
            HostServiceBridge.closeScope(serviceScope)
        }
        runCatching { HostServiceBroker.get(appContext).closeScope(serviceScope.id) }
    }

    // --- Permissions ---------------------------------------------------------------------

    private fun showPermissionsOnMain(callback: ((String) -> Unit)?) {
        if (closed.get()) {
            callback?.invoke(errorJson("closed", tr(R.string.device_capability_session_closed)))
            return
        }
        if (permissionDialog != null) {
            callback?.invoke(consentStateJson(alreadyOpen = true))
            return
        }
        if (activity.isFinishing || activity.isDestroyed) {
            callback?.invoke(errorJson("unavailable", tr(R.string.device_page_closed_cannot_show_permissions)))
            return
        }
        consentCallback = callback
        try {
            val canNetwork = networkAvailable()
            val hasAny = canNetwork || storageDeclared || bluetoothDeclared
            val sheet = HostSheet(activity, theme, tr(R.string.host_permissions),
                if (hasAny) tr(R.string.device_workbench_permissions_can_be_turned_off_on) else tr(R.string.device_this_mini_app_has_no_native_capabilities))
            var network = canNetwork && hasConsent(CAPABILITY_NETWORK)
            var storage = storageDeclared && hasConsent(CAPABILITY_STORAGE)
            var bluetooth = bluetoothDeclared && hasConsent(CAPABILITY_BLUETOOTH)
            if (unrestrictedNetwork) sheet.note(tr(R.string.device_unrestricted_network_access_may_send_data_to), error = true)
            if (networkDeclared) sheet.toggle(tr(R.string.device_network_access), if (unrestrictedNetwork) {
                tr(R.string.device_allow_any_https_address_turn_this_off)
            } else if (canNetwork) {
                tr(R.string.device_allowed_hosts, networkAllowlist.joinToString("\n"))
            } else tr(R.string.device_no_valid_hosts_allowed), network, canNetwork) { network = it }
            val grants=origins.origins()
            var forget=false
            if(grants.isNotEmpty()) sheet.toggle("清除服务授权",grants.joinToString("\n"),false,true) { forget=it }
            if (storageDeclared) sheet.toggle(tr(R.string.device_local_storage), tr(R.string.device_only_this_account_and_mini_app_can), storage) { storage = it }
            if (bluetoothDeclared) sheet.toggle(tr(R.string.device_bluetooth_device), tr(R.string.device_only_devices_selected_in_the_system_picker), bluetooth) { bluetooth = it }
            if (hasAny) {
                theme.addRow(sheet.body, theme.caption(tr(R.string.device_turning_off_a_permission_takes_effect_immediately)), 12)
                sheet.action(tr(R.string.host_cancel)) { sheet.dismiss() }
                sheet.action(tr(R.string.host_save), primary = true) {
                    saveConsent(CAPABILITY_NETWORK, network)
                    saveConsent(CAPABILITY_STORAGE, storage)
                    saveConsent(CAPABILITY_BLUETOOTH, bluetooth)
                    if (!network || forget) revokeServiceAccess()
                    else if (!storage) {
                        HostNetworkGroups.revokeApp(appContext, userId, appId, preview)
                        revokeMedia()
                    }
                    if (!bluetooth) abortBle("consent_required", tr(R.string.device_bluetooth_permission_revoked))
                    sheet.dismiss()
                    requestBleSetupIfNeeded()
                }
            } else sheet.action(tr(R.string.host_done), primary = true) { sheet.dismiss() }
            sheet.onClosed = { if (permissionDialog === sheet) completeConsent(consentStateJson(alreadyOpen = false)) }
            permissionDialog = sheet
            sheet.show()
        } catch (_: Exception) {
            permissionDialog = null
            consentCallback = null
            callback?.invoke(errorJson("unavailable", tr(R.string.device_cannot_display_permissions)))
        }
    }

    private fun completeConsent(payload: String) {
        permissionDialog = null
        val callback = consentCallback
        consentCallback = null
        callback?.let { runCatching { it(payload) } }
    }

    private fun consentStateJson(alreadyOpen: Boolean): String {
        val granted = JSONObject()
            .put(CAPABILITY_NETWORK, hasConsent(CAPABILITY_NETWORK) && networkAvailable())
            .put(CAPABILITY_STORAGE, hasConsent(CAPABILITY_STORAGE) && storageDeclared)
            .put(CAPABILITY_BLUETOOTH, hasConsent(CAPABILITY_BLUETOOTH) && bluetoothDeclared)
        val declared = JSONObject()
            .put(CAPABILITY_NETWORK, networkAvailable())
            .put(CAPABILITY_STORAGE, storageDeclared)
            .put(CAPABILITY_BLUETOOTH, bluetoothDeclared)
        val payload = JSONObject().put("granted", granted).put("declared", declared)
        if (alreadyOpen) payload.put("alreadyOpen", true)
        return HostCapabilityJson.successString(payload)
    }

    private fun hasConsent(capability: String): Boolean = try {
        consentPrefs.getBoolean("$consentScope.$capability", true)
    } catch (_: Exception) {
        false
    }

    private fun saveConsent(capability: String, granted: Boolean) {
        try {
            val key = "$consentScope.$capability"
            val editor = consentPrefs.edit()
            editor.putBoolean(key, granted)
            editor.commit()
        } catch (_: Exception) {
            // The next read remains the source of truth.
        }
    }

    private fun networkAvailable(): Boolean = unrestrictedNetwork || networkAllowlist.isNotEmpty()

    private fun requestBleSetupIfNeeded() {
        if (!bluetoothDeclared || !hasConsent(CAPABILITY_BLUETOOTH)) return
        requestBlePermissions()
        if (!hasBlePermissions()) return
        runOnMain {
            if (closed.get()) return@runOnMain
            val adapter = bleAdapter ?: return@runOnMain
            val enabled = try {
                adapter.isEnabled
            } catch (_: SecurityException) {
                false
            }
            if (!enabled) requestEnableBluetooth()
        }
    }

    private fun abortBle(code: String, message: String) {
        failPicker(code, message)
        pendingConnect?.let { HostCapabilityJson.error(it, code, message) }
        pendingConnect = null
        pendingDisconnect?.let { HostCapabilityJson.error(it, code, message) }
        pendingDisconnect = null
        releaseBle()
        bleState = BleState.DISCONNECTED
        selectedDevice = null
    }

    private fun abortNetwork(code: String, message: String) {
        for ((call, callback) in pendingNetwork) {
            if (!finishNetworkCall(call)) continue
            call.cancel()
            HostCapabilityJson.error(callback, code, message)
        }
    }

    // --- Network -------------------------------------------------------------------------

    internal fun request(rawUrl: String?, callback: LynxCallback) =
        requestWithOptions(rawUrl, null, callback)

    internal fun requestWithOptions(rawUrl: String?, optionsJson: String?, callback: LynxCallback) {
        if (closed.get()) return HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
        if (!networkDeclared || !networkAvailable()) {
            return HostCapabilityJson.error(callback, "not_declared", "小程序未声明可用的网络主机")
        }
        if (!hasConsent(CAPABILITY_NETWORK)) {
            return HostCapabilityJson.error(callback, "consent_required", tr(R.string.host_enable_network))
        }
        val raw = rawUrl?.trim().orEmpty()
        if (raw.isEmpty() || raw.length > MAX_URL_LENGTH) {
            return HostCapabilityJson.error(callback, "invalid_url", "请求地址无效")
        }
        val url = try { origins.validate(raw) } catch(e:java.io.IOException) {
            return HostCapabilityJson.error(callback,e.message.orEmpty().substringBefore(':'),e.message.orEmpty())
        }
        val options = try {
            HostNetworkOptions.parse(optionsJson) { referer -> validateMediaUrl(referer) }
        } catch (_: Exception) {
            return HostCapabilityJson.error(callback, "invalid_options", "请求选项或请求头不被允许")
        }
        val grouped = options.session?.startsWith("ng:") == true
        if (options.session != null && (!sessionAllowed() || (!grouped && options.session != ServiceOrigin.key(url)))) {
            return HostCapabilityJson.error(callback,"permission_denied","网络会话需要存储授权，且仅限同源请求")
        }
        if (!beginNetworkCall()) {
            return HostCapabilityJson.error(callback, "busy", "并发网络请求过多，请稍后重试")
        }
        val request = try {
            Request.Builder().url(url).tag(HostNetworkOptions::class.java,options).apply {
                val body = options.body ?: if (options.method in setOf("POST","PUT","PATCH")) "" else null
                method(options.method,body?.toRequestBody())
                if (options.session != null && !grouped) cookies.header(url)?.let { header("Cookie",it) }
                options.headers.forEach { (name, value) -> header(name, value) }
            }.build()
        } catch (error: Throwable) {
            activeNetworkCount.decrementAndGet()
            return HostCapabilityJson.error(callback, "invalid_url", "请求地址无效")
        }
        val call = try {
            val target = if (options.resourceRef != null) {
                val resource = requireNotNull(synchronized(resources) { resources.remove(options.resourceRef) })
                require(url.toString() == "https://${resource.url.host}/")
                strictBuilder().addInterceptor { chain ->
                    try {
                        check(android.os.SystemClock.elapsedRealtime() < resource.expires)
                        groups.check(resource.group, resource.source)
                        validateMediaUrl(resource.url.toString())
                    } catch (_: Exception) { throw java.io.IOException("session_revoked: 资源引用已失效") }
                    chain.proceed(chain.request().newBuilder().url(resource.url).removeHeader("Cookie").build())
                }.build().hostCall(request.newBuilder().tag(Resource::class.java,resource).build())
            } else if (grouped) {
                val id = requireNotNull(options.session)
                val sessions = groups
                strictBuilder().addInterceptor { chain ->
                    val current = chain.request()
                    val checked = current.newBuilder().removeHeader("Cookie")
                    try {
                        sessions.header(id, current.url)?.let { checked.header("Cookie", it) }
                    } catch (_: Exception) {
                        throw java.io.IOException("session_revoked: 网络会话已失效")
                    }
                    chain.proceed(checked.build())
                }.build().hostCall(request)
            } else origins.call(httpClient(), request)
            target.also { it.timeout().timeout(options.timeout, TimeUnit.MILLISECONDS) }
        } catch (error: Throwable) {
            activeNetworkCount.decrementAndGet()
            return HostCapabilityJson.error(callback, "network_error", "无法发起网络请求")
        }
        pendingNetwork[call] = callback
        if (closed.get() || !hasConsent(CAPABILITY_NETWORK)) {
            if (finishNetworkCall(call)) {
                if (closed.get()) HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
                else HostCapabilityJson.error(callback, "consent_required", tr(R.string.device_network_permission_revoked))
            }
            return
        }
        try {
            call.enqueue(NetworkResponseHandler(callback, options.base64))
        } catch (_: Exception) {
            if (finishNetworkCall(call)) HostCapabilityJson.error(callback, "network_error", "无法发起网络请求")
        }
    }

    private fun beginNetworkCall(): Boolean {
        while (true) {
            val current = activeNetworkCount.get()
            if (current >= MAX_CONCURRENT_REQUESTS) return false
            if (activeNetworkCount.compareAndSet(current, current + 1)) return true
        }
    }

    private fun finishNetworkCall(call: Call): Boolean {
        if (pendingNetwork.remove(call) == null) return false
        activeNetworkCount.decrementAndGet()
        return true
    }

    private fun httpClient(): OkHttpClient {
        networkClient?.let { return it }
        return synchronized(this) {
            networkClient ?: OkHttpClient.Builder().dns(networkDns)
                .authenticator(Authenticator.NONE)
                .proxyAuthenticator(Authenticator.NONE)
                .cookieJar(CookieJar.NO_COOKIES)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
                .also { networkClient = it }
        }
    }

    internal fun validateMediaUrl(raw: String): okhttp3.HttpUrl {
        if (closed.get()) throw java.io.IOException("closed: 能力会话已关闭")
        if (!networkDeclared || !networkAvailable()) throw java.io.IOException("not_declared: 小程序未声明网络主机")
        if (!hasConsent(CAPABILITY_NETWORK)) throw java.io.IOException(tr(R.string.host_consent_network))
        return origins.validate(raw)
    }

    internal fun revokeServiceAccess() {
        HostNetworkGroups.revokeApp(appContext, userId, appId, preview)
        origins.clear()
        networkClient?.dispatcher?.cancelAll()
        imageClient?.dispatcher?.cancelAll()
        abortNetwork("consent_required", tr(R.string.device_network_permission_revoked))
        revokeMedia()
    }

    internal fun authorizeService(raw:String, cb:LynxCallback)=runOnMain {
        origins.authorize(raw) { origin,error ->
            if(origin==null) HostCapabilityJson.error(cb,"permission_denied",error.orEmpty())
            else HostCapabilityJson.success(cb,JSONObject().put("origin",origin))
        }
    }

    internal fun requireMediaPlayback() {
        if (closed.get()) throw java.io.IOException("closed: 能力会话已关闭")
        if (!mediaForeground) throw java.io.IOException("background: 页面已进入后台")
        if (!hasConsent(CAPABILITY_NETWORK)) throw java.io.IOException(tr(R.string.host_consent_network))
    }

    private val mediaScope = "miniapp:$userId:$appId:$releaseId:$buildId"

    internal fun videoKey(src: String) = HostMediaFiles.digest("$mediaScope\u0000$src")
    internal fun downloadOrigin(src: String): String? {
        val url = validateMediaUrl(src)
        return if (ServiceOrigin.scoped(url) && !origins.remembered(url)) ServiceOrigin.key(url) else null
    }

    internal fun authorizeDownload(src: String, remember: Boolean): Boolean = runCatching {
        requireMediaPlayback()
        val url = validateMediaUrl(src)
        !ServiceOrigin.scoped(url) || origins.remembered(url) || (remember && origins.rememberForDownload(url))
    }.getOrDefault(false)

    @Volatile private var mediaSession: String? = null
    @Volatile private var mediaType: String? = null
    internal fun mediaTypeFor(src: String) = mediaType?.takeIf { mediaSource == src }
    @Volatile private var mediaSource: String? = null

    internal fun videoRequest(src: String, title: String): JSONObject {
        requireMediaPlayback()
        validateMediaUrl(src)
        return JSONObject().put("id", videoKey(src)).put("owner", userId).put("url", src)
            .put("appId", appId)
            .put("storageConsent", if (sessionAllowed() && mediaSession == ServiceOrigin.key(validateMediaUrl(src)))
                "$consentScope.$CAPABILITY_STORAGE" else null)
            .put("title", title.take(120).ifBlank { appId.toString() })
            .put("hosts", org.json.JSONArray(networkAllowlist.toList())).put("anyHost", unrestrictedNetwork)
            .put("consent", "$consentScope.$CAPABILITY_NETWORK")
    }

    internal fun checkCachedMedia(raw: String) {
        val url = validateMediaUrl(raw)
        requireMediaPlayback()
        if (!ServiceOrigin.local(url.host) && !HostNetworkSettings.host().enabled) networkDns.lookup(url.host)
    }

    internal fun playbackFactory() = HostMediaCache.get(appContext).playback(this, mediaScope)

    // Keep a separate pool and strict DNS for direct requests. hostCall snapshots
    // the Host proxy for every request, including subsequent player range reads.
    private val directPool = okhttp3.ConnectionPool()
    private fun strictBuilder(): OkHttpClient.Builder = httpClient().newBuilder()
        .proxy(java.net.Proxy.NO_PROXY)
        .connectionPool(directPool)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = networkDns.lookup(hostname).also { ips ->
                if (ips.isEmpty() || !ips.all(::isGlobalAddress)) throw BlockedAddressException("blocked_address")
            }
        })

    // Keep signed URLs, host names, request headers and exception messages out of logs.
    private fun validatePlaybackOrigin(raw: String, stage: String): okhttp3.HttpUrl = try {
        validateMediaUrl(raw)
    } catch (error: java.io.IOException) {
        if (error.message?.startsWith("host_not_allowed:") == true) {
            android.util.Log.w("PHubVideo", "host_not_allowed stage=$stage policy=network")
        }
        throw error
    }

    private fun checkStreamUrl(raw: String, stage: String = "source"): okhttp3.HttpUrl {
        val url = validatePlaybackOrigin(raw, stage)
        if (!HostDirectPolicy.mediaAllowed(appManifest, url)) {
            android.util.Log.w("PHubVideo", "host_not_allowed stage=$stage policy=media")
            throw java.io.IOException("host_not_allowed: 视频来源未获授权")
        }
        return url
    }

    internal fun checkMediaSource(source: HostMediaSource) {
        checkStreamUrl(source.src)
        source.headers["Referer"]?.let {
            val ref = validatePlaybackOrigin(it, "referer")
            if (!ref.isHttps || ref.port != 443 || ref.query != null || ServiceOrigin.local(ref.host))
                throw java.io.IOException("invalid_url: 视频来源页无效")
        }
        if (source.sessionId != null && !sessionAllowed()) throw java.io.IOException("consent_required: 需要会话授权")
    }

    internal fun mediaSourceClient(source: HostMediaSource, peer: HostMediaSource? = null): Call.Factory {
        val original = checkStreamUrl(source.src)
        val sessions = if (source.sessionId != null || peer?.sessionId != null) groups else null
        val client = strictBuilder()
            .dispatcher(mediaHttpClient().dispatcher)
            .callTimeout(0, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val input = chain.request()
                if (input.url != original || input.method !in setOf("GET", "HEAD"))
                    throw java.io.IOException("invalid_url: 媒体源已变更")
                fun checkLeg(leg: HostMediaSource) {
                    checkMediaSource(leg)
                    if (leg.sessionId != null) {
                        try { sessions!!.check(leg.sessionId, checkStreamUrl(leg.src)) } catch (_: Exception) {
                            throw java.io.IOException("session_revoked: 视频授权已失效")
                        }
                    }
                }
                fun authorize(url: okhttp3.HttpUrl, hops: Int) {
                    requireMediaPlayback()
                    // Both grants must remain active, including during seeks and
                    // redirects. Only this leg ever contributes request headers.
                    checkLeg(source)
                    peer?.let(::checkLeg)
                    checkStreamUrl(url.toString(), if (hops == 0) "source" else "redirect-$hops")
                }
                fun fetch(url: okhttp3.HttpUrl, hops: Int): Response {
                    authorize(url, hops)
                    val headers = okhttp3.Headers.Builder()
                    for (name in listOf("Range", "If-Range", "Accept", "Accept-Encoding")) {
                        input.header(name)?.let { headers.add(name, it) }
                    }
                    if (input.method == "GET" && input.header("Range") == null) headers.add("Range", "bytes=0-")
                    source.headers.forEach { (name, value) -> headers.set(name, value) }
                    // An explicit session is only for this exact media origin, never for another CDN.
                    if (source.sessionId != null && url.host == original.host) {
                        try {
                            sessions!!.header(source.sessionId, url)?.let { headers.add("Cookie", it) }
                        } catch (_: Exception) {
                            throw java.io.IOException("session_revoked: 视频授权已失效")
                        }
                    }
                    val out = input.newBuilder().url(url).headers(headers.build()).build()
                    val response = chain.proceed(out)
                    try {
                        authorize(url, hops)
                        if (!response.isRedirect) return response
                        val location = response.header("Location")
                        response.close()
                        return fetch(HostDirectPolicy.redirect(url, location, hops), hops + 1)
                    } catch (e: Exception) {
                        response.close()
                        throw e
                    }
                }
                fetch(original, 0)
            }.build()
        return Call.Factory { client.hostCall(it) }
    }

    internal fun mediaCallFactory() = Call.Factory { origins.call(mediaHttpClient(),it) }

    private fun mediaHttpClient(): OkHttpClient {
        mediaClient?.let { return it }
        return synchronized(this) {
            mediaClient ?: httpClient().newBuilder()
                .dispatcher(okhttp3.Dispatcher())
                .connectionPool(okhttp3.ConnectionPool())
                .callTimeout(0, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val request = chain.request()
                    val url = validateMediaUrl(request.url.toString())
                    requireMediaPlayback()
                    if (request.method != "GET" && request.method != "HEAD") throw java.io.IOException("invalid_method")
                    // CONNECT delegates origin DNS to the proxy, even for playlists, segments and keys.
                    if (!ServiceOrigin.local(url.host) && request.tag(HostNetworkProxy::class.java)?.enabled != true) networkDns.lookup(url.host)
                    val clean = request.newBuilder().headers(okhttp3.Headers.Builder().apply {
                        if (sessionAllowed() && mediaSession == ServiceOrigin.key(url)) cookies.header(url)?.let { add("Cookie",it) }
                        for ((name, value) in request.headers) {
                            if (name.lowercase(Locale.ROOT) in setOf("range", "user-agent", "accept", "accept-encoding", "if-range")) {
                                add(name, value)
                            }
                        }
                    }.build()).build()
                    val response = chain.proceed(clean)
                    try {
                        requireMediaPlayback()
                        response
                    } catch (error: Exception) {
                        response.close()
                        throw error
                    }
                }.build().also { mediaClient = it }
        }
    }

    internal fun registerMedia(playback: HostMediaPlayback) {
        mediaPlaybacks.add(playback)
        if (closed.get()) playback.onNetworkRevoked()
        else if (!mediaForeground) playback.onHostBackground()
    }

    internal fun unregisterMedia(playback: HostMediaPlayback) { mediaPlaybacks.remove(playback) }

    internal fun publishVideo(source: String, endpoint: android.os.Messenger?) {
        SlotProcess.video(activity, userId, source, endpoint)
    }

    internal fun checkControlSource(source: HostMediaSource) {
        checkMediaSource(source)
        source.sessionId?.let { groups.check(it, checkStreamUrl(source.src)) }
    }

    private var audioCapture: HostAudioCapture? = null
    internal fun capture(action:String, raw:String, callback:LynxCallback) {
        main.post {
            if (closed.get()) return@post HostCapabilityJson.error(callback,"closed","页面已关闭")
            if (Build.VERSION.SDK_INT < 29) return@post HostCapabilityJson.error(callback,"unsupported","需要 Android 10 或更高版本")
            if (!mediaForeground && action !in listOf("stop","status")) {
                return@post HostCapabilityJson.error(callback,"background","请从前台操作")
            }
            val controller = audioCapture ?: HostAudioCapture(activity,appName ?: appId).also { audioCapture=it }
            controller.command(action,raw,callback)
        }
    }

    private val haptics = HostHaptics(appContext)
    internal fun haptic(action:String, duration:Int, amplitude:Int):JSONObject {
        check(!closed.get() && mediaForeground)
        return haptics.perform(action,duration,amplitude)
    }
    private var rigBridge: RigAgentBridge? = null
    internal fun rig(raw: String, cb: LynxCallback) = runOnMain {
        if(!closed.get() && (raw=="authorizeAgent" || raw.startsWith("v3:"))){
            val page=activity as? HostMiniappActivity ?: return@runOnMain HostCapabilityJson.error(cb,"closed","Rig")
            val engine=rigBridge ?: RigAgentBridge(page,appId).also { rigBridge=it }
            engine.request(raw){ value -> if(!closed.get())runCatching { cb.invoke(value) } }
            return@runOnMain
        }
        val page = activity as? HostMiniappActivity
        if (closed.get() || page == null || !page.studio.rig(this, raw, appName.orEmpty()) { done ->
            if (!closed.get()) HostCapabilityJson.success(cb, JSONObject().put(if (raw == "authorize") "granted" else "completed", done))
        }) HostCapabilityJson.error(cb, "unavailable", "Rig 暂不可用")
    }

    internal fun openImageStudio(raw: String, cb: LynxCallback) = runOnMain {
        val page = activity as? HostMiniappActivity
        if (closed.get() || page == null || !page.openStudio(raw, appName.orEmpty()) { done ->
            if (!closed.get()) HostCapabilityJson.success(cb, JSONObject().put("completed", done))
        }) HostCapabilityJson.error(cb, "unavailable", "图片工作室暂不可用")
    }

    private val miniSpeech = HostMiniSpeech(activity) { gameCompanion?.stopVoice() }
    internal fun tts(action: String, raw: String, cb: LynxCallback) = runOnMain {
        fun fail(code: String) = HostCapabilityJson.error(cb, code, "TTS: $code")
        if (closed.get()) return@runOnMain fail("closed")
        if (action == "stop") {
            miniSpeech.stop()
            return@runOnMain HostCapabilityJson.success(cb, JSONObject())
        }
        if (!mediaForeground) return@runOnMain fail("background")
        if (raw.length > 2048) return@runOnMain fail("invalid_argument")
        val args = runCatching { JSONObject(raw) }.getOrNull() ?: return@runOnMain fail("invalid_argument")
        val id = args.optString("id")
        when (action) {
            "position" -> HostCapabilityJson.success(cb, JSONObject().put("position", miniSpeech.position(id)))
            "speak" -> {
                val text = args.opt("text") as? String ?: return@runOnMain fail("invalid_argument")
                miniSpeech.speak(id, text, args.optBoolean("interrupt"), args.optBoolean("fast")) { status ->
                    when (status) {
                        "finished", "interrupted", "stopped" -> HostCapabilityJson.success(cb, JSONObject().put("status", status))
                        else -> fail(status)
                    }
                }
            }
            else -> fail("invalid_argument")
        }
    }

    // Opening narration is offline and independent of companion authorization.
    private var introVoice: HostOfflinePlayer? = null
    internal fun introPosition(callback: LynxCallback) = runOnMain {
        runCatching { callback.invoke(introVoice?.positionPermille() ?: -1) }
    }
    private val disposeIntro = Runnable {
        introVoice?.shutdown()
        introVoice = null
    }
    internal fun gameIntro(text: String, callback: LynxCallback) = runOnMain {
        fun done(value: String) { runCatching { callback.invoke(value) } }
        main.removeCallbacks(disposeIntro)
        if (closed.get() || !mediaForeground || text.isBlank() || text.length > 80) {
            // Effect cleanup precedes the next page. Silence now, keep the warm engine briefly.
            introVoice?.stop()
            if (introVoice != null) main.postDelayed(disposeIntro, 1500L)
            done("off")
        } else {
            val choice = VoiceChoice.saved(activity)
            if (!choice.pack.installed(activity)) done("off")
            else {
                if (introVoice?.choice != choice) disposeIntro.run()
                val player = introVoice ?: HostOfflinePlayer(activity, choice).also { introVoice = it }
                player.stop()
                // Synthesize one bounded page so the playback head spans the complete text.
                player.enqueue(text, {}) { ok -> done(if (ok) "finished" else "off") }
            }
        }
    }

    private val gameAudio = GameAudio(appManifest?.optJSONObject("gameAudio"))
    internal fun gameSound(command: String) = runOnMain {
        if (!closed.get() && mediaForeground) gameAudio.command(command)
    }

    internal fun pauseMedia() {
        origins.dismiss()
        watch?.suspendPage()
        miniSpeech.stop()
        introVoice?.stop()
        gameAudio.pause()
        mediaForeground = false
        haptics.stop()
        nativeImages?.pause()
        mediaClient?.dispatcher?.cancelAll()
        mediaPlaybacks.forEach { it.onHostBackground() }
    }

    internal fun resumeMedia() {
        if (!closed.get()) {
            mediaForeground = true
            gameAudio.resume()
            mediaPlaybacks.forEach { it.onHostForeground() }
        }
    }

    private fun revokeMedia() {
        runOnMain { watch?.revokeMedia() }
        haptics.stop()
        nativeImages?.revoke()
        mediaClient?.dispatcher?.cancelAll()
        mediaPlaybacks.forEach { it.onNetworkRevoked() }
    }

    private fun imageResources(): HostNativeImages = synchronized(this) {
        requireMediaPlayback()
        nativeImages ?: HostNativeImages(appContext, imageCallFactory(), ::validateMediaUrl, ::requireMediaPlayback,
            HostMediaCache.get(appContext).files(mediaScope), ::checkCachedMedia)
            .also { nativeImages = it }
    }

    private fun imageCallFactory() = Call.Factory { origins.call(imageHttpClient(),it) }

    @Synchronized
    private fun imageHttpClient(): OkHttpClient {
        imageClient?.let { return it }
        return httpClient().newBuilder()
            .dispatcher(okhttp3.Dispatcher()).connectionPool(okhttp3.ConnectionPool())
            .callTimeout(180, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                val url = validateMediaUrl(request.url.toString())
                requireMediaPlayback()
                if (request.method != "GET") throw java.io.IOException("invalid_method")
                if (!ServiceOrigin.local(url.host) && request.tag(HostNetworkProxy::class.java)?.enabled != true) networkDns.lookup(url.host)
                val origin = request.tag(HostNativeImageOptions::class.java)?.session
                val authenticated = if (origin != null && origin == ServiceOrigin.key(url) && sessionAllowed()) {
                    request.newBuilder().apply { cookies.header(url)?.let { header("Cookie",it) } }.build()
                } else request
                val response = chain.proceed(authenticated)
                try { requireMediaPlayback(); response }
                catch (error: Exception) { response.close(); throw error }
            }.build().also { imageClient = it }
    }

    internal fun prepareImage(rawUrl: String?, optionsJson: String?, callback: LynxCallback) {
        if (rawUrl == null || rawUrl.length > MAX_URL_LENGTH) {
            return HostCapabilityJson.error(callback, "invalid_url", "图片地址无效")
        }
        try {
            validateMediaUrl(rawUrl)
            imageResources().prepare(rawUrl, optionsJson, { resource ->
                try {
                    requireMediaPlayback()
                    HostCapabilityJson.success(callback, JSONObject().put("src", resource.src)
                        .put("width", resource.width).put("height", resource.height).put("byteLength", resource.byteLength))
                } catch (error: Exception) { imageFailure(callback, error) }
            }, { error -> imageFailure(callback, error) })
        } catch (error: Exception) { imageFailure(callback, error) }
    }

    internal fun releaseImage(src: String?, callback: LynxCallback) {
        if (closed.get()) return HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
        nativeImages?.release(src.orEmpty())
        HostCapabilityJson.success(callback, JSONObject())
    }

    internal fun resolveImage(src: String): java.io.File? = nativeImages?.resolve(src)
    internal fun ownsImageFile(src: String): Boolean = nativeImages?.ownsFile(src) == true

    private fun imageFailure(callback: LynxCallback, error: Throwable) {
        val prefix = error.message.orEmpty().substringBefore(':')
        val code = when {
            error is HostNativeImageException -> error.code
            isBlockedAddress(error) -> "blocked_address"
            prefix in setOf("closed", "background", "not_declared", "consent_required", "invalid_url", "host_not_allowed") -> prefix
            error is IllegalArgumentException || error is org.json.JSONException -> "invalid_options"
            error is InterruptedIOException -> "timeout"
            else -> "network_error"
        }
        val message = when (code) {
            "blocked_address" -> "目标域名未获授权或没有可用地址"
            "invalid_options" -> "图片加载参数无效"
            "network_error" -> "图片加载失败，请稍后重试"
            "timeout" -> "图片加载超时"
            else -> error.message?.substringAfter(": ") ?: "图片加载失败"
        }
        HostCapabilityJson.error(callback, code, message)
    }

    private inner class NetworkResponseHandler(
        private val callback: LynxCallback,
        private val base64: Boolean,
    ) : OkHttpCallback {
        override fun onFailure(call: Call, error: java.io.IOException) {
            if (!finishNetworkCall(call)) return
            if (closed.get()) {
                return HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
            }
            val message = when {
                isBlockedAddress(error) -> "目标域名未获授权或没有可用地址"
                error is SocketTimeoutException || error is InterruptedIOException -> "网络请求超时"
                call.request().tag(HostNetworkProxy::class.java)?.enabled == true -> "代理请求失败，请检查「我的 → 应用代理」"
                error is UnknownHostException -> "域名解析失败"
                else -> "网络请求失败"
            }
            val code = when {
                error.message?.startsWith("session_revoked:") == true -> "session_revoked"
                isBlockedAddress(error) -> "blocked_address"
                error is SocketTimeoutException || error is InterruptedIOException -> "timeout"
                else -> "network_error"
            }
            HostCapabilityJson.error(callback, code, message)
        }

        override fun onResponse(call: Call, response: Response) {
            if (!pendingNetwork.containsKey(call)) {
                response.close()
                return
            }
            try {
                response.use { result ->
                    val bytes = HostNetworkResponseBody.read(result.body, base64)
                    if (!finishNetworkCall(call)) return
                    if (closed.get()) {
                        HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
                        return
                    }
                    if (!hasConsent(CAPABILITY_NETWORK)) {
                        HostCapabilityJson.error(callback, "consent_required", tr(R.string.device_network_permission_revoked))
                        return
                    }
                    if (bytes == null) {
                        HostCapabilityJson.error(callback, "response_too_large", "响应体超过限制")
                        return
                    }
                    val target = call.request().url
                    val options = call.request().tag(HostNetworkOptions::class.java)
                    val id = options?.session
                    val grouped = id?.startsWith("ng:") == true
                    val resource = call.request().tag(Resource::class.java)
                    if (resource != null) {
                        try {
                            groups.check(resource.group, resource.source)
                            val secrets = (0 until resource.url.querySize).mapNotNull { resource.url.queryParameterValue(it) }
                            val body = HostDirectPolicy.safeBody(bytes.toString(Charsets.UTF_8), false, secrets)
                            HostCapabilityJson.success(callback, JSONObject().put("status",result.code).put("body",body))
                        } catch (_: Exception) {
                            HostCapabilityJson.error(callback,"invalid_response","资源响应未通过安全检查")
                        }
                        return
                    }
                    val received = Cookie.parseAll(target, result.headers)
                    var safe: String? = null
                    if (grouped || options?.statusOnly == true) {
                        try {
                            val credentials = received.map { it.name to it.value } +
                                result.request.header("Cookie").orEmpty().split(";").map {
                                    it.substringBefore("=").trim() to it.substringAfter("=", "")
                                }
                            val body = bytes.toString(Charsets.UTF_8)
                            safe = if (options != null && options.responseFields.isNotEmpty())
                                HostDirectPolicy.projectResponse(body, options.responseFields, credentials, options.resourceField) {
                                    bindResource(requireNotNull(id), target, it)
                                }
                            else HostDirectPolicy.checkedResponse(body, options?.statusOnly == true, credentials)
                        } catch (_: Exception) {
                            HostCapabilityJson.error(callback, "invalid_response", "响应包含受保护字段或无效的状态码")
                            return
                        }
                    }
                    if (id != null) {
                        try {
                            check(sessionAllowed())
                            if (grouped) {
                                groups.check(id, target)
                                groups.save(id, target, received)
                                groups.check(id, target)
                            } else cookies.save(target, received)
                        } catch (_: Exception) {
                            HostCapabilityJson.error(callback, "session_revoked", "网络会话已失效")
                            return
                        }
                    }
                    if (options?.statusOnly == true || !options?.responseFields.isNullOrEmpty()) {
                        HostCapabilityJson.success(callback, JSONObject().put("status", result.code).put("body", safe))
                        return
                    }
                    val exposed = JSONObject()
                    if (!grouped) for (name in listOf("content-type","content-length","etag","last-modified","cache-control","retry-after")) {
                        result.header(name)?.let { exposed.put(name,it.take(1024)) }
                    }
                    val payload = JSONObject().put("headers",exposed)
                        .put("status", result.code)
                        .put("body", if (base64) Base64.encodeToString(bytes, Base64.NO_WRAP) else String(bytes, Charsets.UTF_8))
                        .put("contentType", if (grouped) JSONObject.NULL else result.header("Content-Type")?.take(128) ?: JSONObject.NULL)
                    if (base64) payload.put("encoding", "base64")
                    HostCapabilityJson.success(callback, payload)
                }
            } catch (error: Throwable) {
                if (!finishNetworkCall(call)) return
                if (closed.get()) {
                    HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
                } else {
                    HostCapabilityJson.error(callback, "network_error", "读取网络响应失败")
                }
            }
        }
    }

    // --- Storage -------------------------------------------------------------------------

    private fun storageOperation(callback: LynxCallback, action: () -> JSONObject) {
        try {
            storageWorker.execute {
                try {
                    when {
                        closed.get() -> HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
                        !storageDeclared -> HostCapabilityJson.error(callback, "not_declared", tr(R.string.host_storage_undeclared))
                        !hasConsent(CAPABILITY_STORAGE) -> HostCapabilityJson.error(callback, "consent_required", tr(R.string.host_storage_consent))
                        else -> HostCapabilityJson.success(callback, action())
                    }
                } catch (error: StorageFailure) {
                    HostCapabilityJson.error(callback, error.code, error.message.orEmpty())
                } catch (error: Exception) {
                    HostCapabilityJson.error(callback, "storage_error", tr(R.string.host_storage_failed))
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            HostCapabilityJson.error(callback, "storage_error", tr(R.string.host_storage_busy))
        }
    }

    private class StorageFailure(val code: String, message: String) : Exception(message)

    private fun storageKey(key: String?) = STORAGE_PREFIX + (validateStorageKey(key)
        ?: throw StorageFailure("invalid_key", "存储键无效"))

    private fun storedEntries() = storagePrefs.all.filterKeys { it.startsWith(STORAGE_PREFIX) }

    private fun storageBytes(entries: Map<String, *>) = entries.entries.sumOf { (key, value) ->
        key.length.toLong() + (value as String).toByteArray(Charsets.UTF_8).size
    }

    internal fun storageGet(key: String?, callback: LynxCallback) = storageOperation(callback) {
        val value = storagePrefs.getString(storageKey(key), null)
        JSONObject().put("key", key).put("value", value ?: JSONObject.NULL)
    }

    internal fun storageSet(key: String?, value: String?, callback: LynxCallback) = storageOperation(callback) {
        val storedKey = storageKey(key)
        if (value == null) throw StorageFailure("invalid_value", "存储值无效")
        val valueBytes = value.toByteArray(Charsets.UTF_8).size
        if (valueBytes > MAX_STORAGE_VALUE_BYTES) throw StorageFailure("value_too_large", "存储值超过 64 KiB")
        val others = storedEntries() - storedKey
        if (others.size >= MAX_STORAGE_ENTRIES ||
            storageBytes(others) + storedKey.length + valueBytes > MAX_STORAGE_TOTAL_BYTES) {
            throw StorageFailure("storage_full", tr(R.string.host_storage_full))
        }
        check(storagePrefs.edit().putString(storedKey, value).commit())
        JSONObject().put("key", key)
    }

    internal fun storageRemove(key: String?, callback: LynxCallback) = storageOperation(callback) {
        val storedKey = storageKey(key)
        val removed = storagePrefs.contains(storedKey)
        if (removed) check(storagePrefs.edit().remove(storedKey).commit())
        JSONObject().put("key", key).put("removed", removed)
    }

    internal fun storageInfo(callback: LynxCallback) = storageOperation(callback) {
        val entries = storedEntries()
        val keys = entries.keys.map { it.removePrefix(STORAGE_PREFIX) }.sorted()
        JSONObject().put("keys", org.json.JSONArray(keys))
            .put("currentSize", (storageBytes(entries) + 1023L) / 1024L)
            .put("limitSize", MAX_STORAGE_TOTAL_BYTES / 1024L)
    }

    internal fun storageClear(callback: LynxCallback) = storageOperation(callback) {
        val editor = storagePrefs.edit()
        storedEntries().keys.forEach { editor.remove(it) }
        check(editor.commit())
        JSONObject()
    }

    private fun validateStorageKey(key: String?): String? {
        val value = key ?: return null
        if (value.isEmpty() || value.length > MAX_STORAGE_KEY_CHARS) return null
        if (value.any { it < ' ' || it == '\u007F' }) return null
        return value
    }

    // --- Agent ---------------------------------------------------------------------------

    /**
     * Opens one native-mediated character turn. The scenario is shown in the native chooser;
     * the user picks a character and confirms every turn. Only the current reply is returned;
     * account, AppID, character and transcript state stay inside the host.
     */
    internal var onCompanionChanged: (() -> Unit)? = null
    private var gameCompanion: HostGameCompanion? = null

    @Volatile private var oneAction: HostAgentAction? = null
    private val companionAccess = CompanionAccess((agentPlayback as? HostChatAgentPlayback)?.account ?: userId)
    private val companionPrefs = activity.getSharedPreferences(COMPANION_PREFS, 0)
    private var oneActionRevision = 0L
    private fun stillAllowed(revision: Long) =
        companionAccess.current(revision, companionAccess.revision(companionPrefs))
    private val companionChanges = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, name ->
        if (name == null || name == companionAccess.policy) {
            if (oneAction != null && !stillAllowed(oneActionRevision)) oneAction?.cancel()
            pendingAgent?.takeUnless { stillAllowed(it.revision) }?.let {
                abortAgent("inactive", "游戏陪玩已关闭", it)
            }
        }
    }
    init {
        if (agentPlayback != null) companionPrefs.registerOnSharedPreferenceChangeListener(companionChanges)
    }

    @Volatile private var controller: HostAgentController? = null
    private val pageTools = PageMcp { payload ->
        (activity as? HostMiniappActivity)?.agentEvent("phubPageToolV1",payload.put("kind","tool").toString())
    }
    private val watchLazy = lazy {
        (activity as? HostMiniappActivity)?.let { owner ->
            // A cached public release may belong to a previously signed-in account.
            val account = HostSessionStore(owner).load()?.userId ?: HOST_GUEST
            WatchSession(owner,account,appId,{ hasConsent(CAPABILITY_STORAGE) && hasConsent(CAPABILITY_NETWORK) },{avatar},pageTools) { onCompanionChanged?.invoke() }
        }
    }
    internal val watch get() = if (watchLazy.isInitialized()) watchLazy.value else null
    internal fun pageCapability(op:String,raw:String,cb:LynxCallback) = runOnMain {
        if(closed.get() || !mediaForeground || raw.length>16384)
            return@runOnMain HostCapabilityJson.error(cb,"inactive","页面已关闭")
        try {
            val p=JSONObject(raw)
            if (op == "resolve") {
                pageTools.resolve(p.getString("id"),p.getJSONObject("result"))
                return@runOnMain HostCapabilityJson.success(cb,JSONObject())
            }
            if (op == "state" && watch?.registered != true) {
                return@runOnMain HostCapabilityJson.success(cb,JSONObject().put("active",
                    (activity as? HostMiniappActivity)?.agentContext?.boundCharacter != null))
            }
            if (op == "register") {
                pageTools.register(p.getJSONArray("tools"))
                if (p.optBoolean("watch") && watch?.registered != true) gameCompanion?.stop()
                if (!p.optBoolean("watch") && watch?.registered != true) {
                    return@runOnMain HostCapabilityJson.success(cb,JSONObject().put("active",(activity as? HostMiniappActivity)?.agentContext?.boundCharacter != null))
                }
            }
            if (op == "media") {
                val src = p.optString("src").ifEmpty { null }
                val origin = p.optString("sessionId").ifEmpty { null }
                if (origin != null) require(src != null && sessionAllowed() && origin == ServiceOrigin.key(validateMediaUrl(src)))
                mediaSession = origin
                mediaSource = src
                mediaType = p.optString("mimeType").takeIf { it in setOf("application/x-mpegURL","application/vnd.apple.mpegurl","video/mp4","application/dash+xml") }
            }
            requireNotNull(watchLazy.value).request(op,p,cb)
        } catch(_:Exception) { HostCapabilityJson.error(cb,"unavailable","页面能力不可用，请检查权限与参数") }
    }

    internal fun pauseAgent() = runOnMain { pageTools.cancel(); oneAction?.cancel(); controller?.pause() }

    internal fun agentSession(op: String, raw: String, cb: LynxCallback) = runOnMain {
        fun reject(code: String) = HostCapabilityJson.error(cb,code,"无法执行本次角色操作")
        if (closed.get() || activity.isDestroyed || activity.isFinishing) return@runOnMain reject("closed")
        val visible = activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        agentAdmission(agentPlayback is HostChatAgentPlayback, visible || op=="pause",false,false)?.let { return@runOnMain reject(it) }
        val input = runCatching { JSONObject(raw) }.getOrNull()
        if (input == null || input.opt("protocolVersion") != 1) return@runOnMain reject("version_mismatch")
        input.remove("protocolVersion")
        if (op == "support") return@runOnMain HostCapabilityJson.success(cb,JSONObject().put("protocolVersion",1))
        if (op != "act") {
            if (activity !is HostMiniappActivity) return@runOnMain reject("unavailable")
            synchronized(pendingAgentLock) {
                if (oneAction != null || pendingAgent != null) return@runOnMain reject("busy")
                if (op=="prepareLiveCoach") {
                    if (controller?.busy==true) return@runOnMain reject("busy")
                    activity.prepareCoach { granted ->
                        if (!closed.get()) HostCapabilityJson.success(cb,JSONObject().put("granted",granted))
                    }
                    return@runOnMain
                }
                val target = controller ?: HostAgentController(activity,userId,appId,releaseId,appName ?: appId,
                    closed::get).also { controller = it }
                target.execute(op,input) { result ->
                    if (!closed.get()) result.fold({ HostCapabilityJson.success(cb,it) },{ reject(agentErrorCode(it)) })
                }
            }
            return@runOnMain
        }
        if (input.optString("scene").isBlank()) return@runOnMain reject("invalid_value")
        val revision = companionAccess.revision(companionPrefs)
        if (!companionAccess.allowed(revision)) return@runOnMain reject("inactive")
        synchronized(pendingAgentLock) {
            if (oneAction != null || pendingAgent != null || controller?.busy == true) return@runOnMain reject("busy")
            oneActionRevision = revision
            oneAction = HostAgentAction(activity, userId, input, title = appName.orEmpty(),
                preferred = { ids ->
                    companionAccess.preferred(companionPrefs.getString(companionAccess.key(appId), null),
                        companionPrefs.getString(companionAccess.defaultRole, null), ids)
                }, allowed = { stillAllowed(revision) }) { result ->
                oneAction = null
                if (!closed.get()) {
                    if (!stillAllowed(revision)) reject("inactive")
                    else result.fold({ HostCapabilityJson.success(cb,it) }, { reject(agentErrorCode(it)) })
                }
            }
        }
        oneAction?.start()
    }

    // Capture the page at mount, never look up a replacement from an old JS callback.
    private val contextBridge = AgentContextBridge((activity as? HostMiniappActivity)?.agentContext)
    internal fun agentContext(raw: String, callback: LynxCallback) = runOnMain {
        if (closed.get()) HostCapabilityJson.error(callback, "closed", "页面已关闭")
        else callback.invoke(contextBridge.handle(raw).toString())
    }

    internal fun stopCompanion() = runOnMain { gameCompanion?.stop() }

    internal var avatar: AvatarMount? = null
    internal fun avatarRequest(method: String, name: String, callback: LynxCallback) = runOnMain {
        val result = if (closed.get()) null else avatar?.sdk(method,name)
        HostCapabilityJson.success(callback,result ?: avatarResult("unavailable"))
    }

    internal fun companionRequest(op: String, text: String, callback: LynxCallback) = runOnMain {
        if (closed.get()) return@runOnMain HostCapabilityJson.error(callback, "closed", "页面已关闭")
        if (watch?.registered == true) return@runOnMain HostCapabilityJson.error(callback, "busy", "请使用角色陪伴菜单")
        val controller = gameCompanion ?: (agentPlayback as? HostChatAgentPlayback)
            ?.companion(activity, appId, appName ?: appId, serviceScope.id)?.also {
                it.pageTools = {
                    val card=(activity as? HostMiniappActivity)?.agentContext?.boundCharacter
                    if(card==null) null else pageTools.snapshot { name,args,allow ->
                        if (mediaForeground && (activity as? HostMiniappActivity)?.agentContext?.boundCharacter===card) {
                            HostPrompt(activity).setTitle("允许${card.name} 调用页面工具？").setMessage("$name\n$args")
                                .setPositiveButton("允许一次") {
                                    if (mediaForeground && !closed.get() && (activity as? HostMiniappActivity)?.agentContext?.boundCharacter===card) allow()
                                }.setNegativeButton("取消",null).show()
                        }
                    }
                }
                it.avatar = { avatar }
                it.avatarRelease = releaseId
                it.localSpeechBusy = { miniSpeech.busy }
                it.onActiveChanged = { onCompanionChanged?.invoke() }
                gameCompanion = it
            }
        if (controller == null) HostCapabilityJson.error(callback, "unavailable", "请重新打开已发布的应用")
        else controller.request(op, text, callback)
    }

    internal fun agentPlay(rawScenario: String?, callback: LynxCallback) {
        if (closed.get()) return HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
        val playback = agentPlayback
            ?: return HostCapabilityJson.error(callback, "unavailable", "宿主未提供角色扮演能力")
        if (rawScenario == null) {
            return HostCapabilityJson.error(callback, "invalid_scenario", "角色扮演场景无效")
        }
        if (rawScenario.codePointCount(0, rawScenario.length) > MAX_AGENT_SCENARIO_CHARACTERS) {
            return HostCapabilityJson.error(callback, "invalid_scenario", "角色扮演场景超过 2000 个字符")
        }
        val revision = companionAccess.revision(companionPrefs)
        if (!companionAccess.allowed(revision)) return HostCapabilityJson.error(callback, "inactive", "游戏陪玩已关闭")
        val pending = PendingAgentTurn(callback, revision)
        synchronized(pendingAgentLock) {
            if (pendingAgent != null || oneAction != null || controller?.busy == true) {
                return HostCapabilityJson.error(callback, "busy", "已有角色扮演回合正在进行")
            }
            pendingAgent = pending
        }
        runOnMain {
            if (closed.get()) {
                return@runOnMain finishAgentError(pending, "closed", tr(R.string.device_capability_session_closed))
            }
            if (activity.isFinishing || activity.isDestroyed) {
                return@runOnMain finishAgentError(pending, "unavailable", "页面已关闭")
            }
            if (pending.settled || !stillAllowed(revision)) {
                return@runOnMain finishAgentError(pending, "inactive", "游戏陪玩已关闭")
            }
            val turn = try {
                playback.play(
                    activity = activity,
                    userId = userId,
                    appId = appId,
                    releaseId = releaseId,
                    scenario = rawScenario,
                    onFinished = { result -> finishAgent(pending, result) },
                )
            } catch (error: Throwable) {
                val failure = error as? HostAgentTurnException
                finishAgentError(
                    pending,
                    failure?.code ?: "internal",
                    failure?.message ?: "无法开始角色扮演回合",
                )
                return@runOnMain
            }
            pending.turn = turn
            val cancelNow = synchronized(pendingAgentLock) { pending.settled }
            if (cancelNow) runCatching { turn.cancel() }
        }
    }

    private fun finishAgent(pending: PendingAgentTurn, result: Result<String>) {
        synchronized(pendingAgentLock) {
            if (pending.settled) return
            pending.settled = true
            if (pendingAgent === pending) pendingAgent = null
        }
        result.fold(
            onSuccess = { reply ->
                if (!stillAllowed(pending.revision)) HostCapabilityJson.error(pending.callback, "inactive", "游戏陪玩已关闭")
                else HostCapabilityJson.success(pending.callback, JSONObject().put("reply", reply))
            },
            onFailure = { error ->
                val failure = error as? HostAgentTurnException
                val code = failure?.code
                    ?: if (error is CancellationException) "cancelled" else "inference_failed"
                val message = failure?.message
                    ?: if (error is CancellationException) "用户已取消角色扮演回合" else "角色回复失败"
                HostCapabilityJson.error(pending.callback, code, message)
            },
        )
    }

    private fun finishAgentError(pending: PendingAgentTurn, code: String, message: String) {
        synchronized(pendingAgentLock) {
            if (pending.settled) return
            pending.settled = true
            if (pendingAgent === pending) pendingAgent = null
        }
        HostCapabilityJson.error(pending.callback, code, message)
    }

    private fun abortAgent(code: String, message: String, expected: PendingAgentTurn? = null) {
        val pending = synchronized(pendingAgentLock) {
            val current = pendingAgent
            if (expected != null && current !== expected) return
            pendingAgent = null
            current?.settled = true
            current
        } ?: return
        pending.turn?.let { turn -> runCatching { turn.cancel() } }
        HostCapabilityJson.error(pending.callback, code, message)
    }

    // --- Bluetooth -----------------------------------------------------------------------

    internal fun blePickDevice(callback: LynxCallback) {
        if (closed.get()) return HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
        if (!bluetoothDeclared) {
            return HostCapabilityJson.error(callback, "not_declared", tr(R.string.device_this_mini_app_did_not_declare_bluetooth))
        }
        if (!hasConsent(CAPABILITY_BLUETOOTH)) {
            return HostCapabilityJson.error(callback, "consent_required", tr(R.string.device_allow_bluetooth_in_app_permissions_first))
        }
        runOnMain {
            if (closed.get()) return@runOnMain HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                return@runOnMain HostCapabilityJson.error(
                    callback,
                    "ble_picker_unavailable",
                    tr(R.string.device_this_android_version_lacks_a_bluetooth_picker),
                )
            }
            if (!ensureBleReadyForAction(callback)) return@runOnMain
            if (!pickerInFlight.compareAndSet(false, true)) {
                return@runOnMain HostCapabilityJson.error(callback, "busy", tr(R.string.device_bluetooth_picker_already_open))
            }
            val manager = try {
                activity.getSystemService(Context.COMPANION_DEVICE_SERVICE) as? CompanionDeviceManager
            } catch (_: Throwable) {
                null
            }
            if (manager == null) {
                pickerInFlight.set(false)
                return@runOnMain HostCapabilityJson.error(
                    callback,
                    "ble_picker_unavailable",
                    tr(R.string.device_bluetooth_picker_unavailable),
                )
            }
            if (ensurePickerLauncher() == null) {
                pickerInFlight.set(false)
                return@runOnMain HostCapabilityJson.error(
                    callback,
                    "ble_picker_unavailable",
                    tr(R.string.device_cannot_open_system_device_picker),
                )
            }
            pickerCallback = callback
            pickerLaunched.set(false)
            val filter = BluetoothLeDeviceFilter.Builder()
                .setScanFilter(ScanFilter.Builder().build())
                .build()
            val request = AssociationRequest.Builder()
                .addDeviceFilter(filter)
                .setSingleDevice(false)
                .build()
            val companionCallback = object : CompanionDeviceManager.Callback() {
                override fun onDeviceFound(intentSender: IntentSender) {
                    launchPickerIntent(intentSender)
                }

                override fun onAssociationPending(intentSender: IntentSender) {
                    launchPickerIntent(intentSender)
                }

                override fun onFailure(errorMessage: CharSequence?) {
                    runOnMain {
                        failPicker(
                            "picker_failed",
                            errorMessage?.toString()?.take(200) ?: tr(R.string.device_device_selection_failed),
                        )
                    }
                }
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    manager.associate(
                        request,
                        Executor { command ->
                            main.post(command)
                            Unit
                        },
                        companionCallback,
                    )
                } else {
                    manager.associate(request, companionCallback, main)
                }
                main.postDelayed(pickerTimeout, PICKER_TIMEOUT_MS)
                Unit
            } catch (error: Throwable) {
                failPicker("picker_failed", tr(R.string.device_cannot_start_device_selection))
            }
        }
    }

    internal fun bleConnect(callback: LynxCallback) {
        if (closed.get()) return HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
        if (!bluetoothDeclared) {
            return HostCapabilityJson.error(callback, "not_declared", tr(R.string.device_this_mini_app_did_not_declare_bluetooth))
        }
        if (!hasConsent(CAPABILITY_BLUETOOTH)) {
            return HostCapabilityJson.error(callback, "consent_required", tr(R.string.device_allow_bluetooth_in_app_permissions_first))
        }
        runOnMain {
            if (closed.get()) return@runOnMain HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
            if (!ensureBleReadyForAction(callback)) return@runOnMain
            val selection = selectedDevice
                ?: return@runOnMain HostCapabilityJson.error(
                    callback,
                    "device_required",
                    tr(R.string.device_choose_a_bluetooth_device_in_the_system),
                )
            when (bleState) {
                BleState.CONNECTED -> return@runOnMain HostCapabilityJson.success(
                    callback,
                    statusPayload(),
                )
                BleState.CONNECTING, BleState.DISCONNECTING -> return@runOnMain HostCapabilityJson.error(
                    callback,
                    "busy",
                    tr(R.string.device_bluetooth_connection_state_is_changing),
                )
                else -> Unit
            }
            if (pendingConnect != null) {
                return@runOnMain HostCapabilityJson.error(callback, "busy", tr(R.string.device_already_connecting_via_bluetooth))
            }
            pendingConnect = callback
            bleState = BleState.CONNECTING
            when (val result = bleBroker.connect(selection.address, bleOwner, bleListener)) {
                is BrokerConnectResult.Busy -> {
                    pendingConnect = null
                    bleState = BleState.DISCONNECTED
                    HostCapabilityJson.error(callback, result.code, result.message)
                }

                is BrokerConnectResult.Unavailable -> {
                    pendingConnect = null
                    bleState = BleState.DISCONNECTED
                    HostCapabilityJson.error(callback, result.code, result.message)
                }

                is BrokerConnectResult.Connected -> {
                    if (pendingConnect != null) {
                        main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
                    }
                }
            }
            Unit
        }
    }

    internal fun bleDisconnect(callback: LynxCallback) {
        if (closed.get()) return HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
        if (!bluetoothDeclared) {
            return HostCapabilityJson.error(callback, "not_declared", tr(R.string.device_this_mini_app_did_not_declare_bluetooth))
        }
        runOnMain {
            if (closed.get()) return@runOnMain HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
            val address = selectedDevice?.address
            if (address == null || bleState == BleState.DISCONNECTED) {
                bleState = BleState.DISCONNECTED
                return@runOnMain HostCapabilityJson.success(callback, statusPayload())
            }
            if (pendingDisconnect != null) {
                return@runOnMain HostCapabilityJson.error(callback, "busy", tr(R.string.device_already_disconnecting_bluetooth))
            }
            pendingConnect?.let {
                pendingConnect = null
                HostCapabilityJson.error(it, "cancelled", tr(R.string.device_disconnect_canceled_the_connection_attempt))
            }
            pendingDisconnect = callback
            bleState = BleState.DISCONNECTING
            if (!bleBroker.release(address, bleOwner)) {
                bleState = BleState.DISCONNECTED
                pendingDisconnect = null
                return@runOnMain HostCapabilityJson.success(callback, statusPayload())
            }
            main.postDelayed(disconnectTimeout, DISCONNECT_TIMEOUT_MS)
            Unit
        }
    }

    internal fun bleStatus(callback: LynxCallback) {
        if (closed.get()) return HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
        if (!bluetoothDeclared) {
            return HostCapabilityJson.error(callback, "not_declared", tr(R.string.device_this_mini_app_did_not_declare_bluetooth))
        }
        if (!hasConsent(CAPABILITY_BLUETOOTH)) {
            return HostCapabilityJson.error(callback, "consent_required", tr(R.string.device_allow_bluetooth_in_app_permissions_first))
        }
        HostCapabilityJson.success(callback, statusPayload())
    }

    private fun statusPayload(): JSONObject {
        val payload = JSONObject().put("state", bleState.wire)
        val selection = selectedDevice
        payload.put(
            "device",
            if (selection == null) JSONObject.NULL else JSONObject()
                .put("id", selection.id)
                .put("name", selection.name),
        )
        payload.put(
            "bluetoothEnabled",
            try {
                bleAdapter?.isEnabled == true
            } catch (_: SecurityException) {
                false
            },
        )
        return payload
    }

    private fun ensureBleReadyForAction(callback: LynxCallback): Boolean {
        if (closed.get()) {
            HostCapabilityJson.error(callback, "closed", tr(R.string.device_capability_session_closed))
            return false
        }
        val adapter = bleAdapter ?: run {
            HostCapabilityJson.error(callback, "bluetooth_unsupported", tr(R.string.device_bluetooth_is_not_supported))
            return false
        }
        if (!hasBlePermissions()) {
            requestBlePermissions()
            HostCapabilityJson.error(
                callback,
                "permission_required",
                tr(R.string.device_allow_nearby_devices_when_prompted_and_retry),
            )
            return false
        }
        val enabled = try {
            adapter.isEnabled
        } catch (_: SecurityException) {
            false
        }
        if (!enabled) {
            requestEnableBluetooth()
            HostCapabilityJson.error(callback, "bluetooth_off", tr(R.string.device_turn_on_bluetooth_and_retry))
            return false
        }
        return true
    }

    private fun hasBlePermissions(): Boolean = requiredBlePermissions().all {
        ContextCompat.checkSelfPermission(appContext, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requiredBlePermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        }

    private fun runtimeBlePermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun requestBlePermissions() {
        if (closed.get()) return
        val missing = runtimeBlePermissions().filter {
            ContextCompat.checkSelfPermission(appContext, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastBlePermissionRequestAt < 1_500L) return
        lastBlePermissionRequestAt = now
        main.post {
            if (!closed.get() && !activity.isFinishing && !activity.isDestroyed) {
                try {
                    ActivityCompat.requestPermissions(
                        activity,
                        missing.toTypedArray(),
                        REQUEST_BLE_PERMISSIONS,
                    )
                } catch (_: Throwable) {
                    // The next capability call reports the still-missing permission.
                }
            }
        }
        Unit
    }

    private fun ensurePickerLauncher(): ActivityResultLauncher<IntentSenderRequest>? {
        pickerLauncher?.let { return it }
        if (activity.isFinishing || activity.isDestroyed) return null
        return try {
            activity.activityResultRegistry.register(
                "workbench-host-ble-picker-${System.identityHashCode(this)}",
                ActivityResultContracts.StartIntentSenderForResult(),
            ) { result -> onPickerResult(result) }
                .also { pickerLauncher = it }
        } catch (_: Throwable) {
            null
        }
    }

    private fun ensureEnableLauncher(): ActivityResultLauncher<Intent>? {
        enableLauncher?.let { return it }
        if (activity.isFinishing || activity.isDestroyed) return null
        return try {
            activity.activityResultRegistry.register(
                "workbench-host-ble-enable-${System.identityHashCode(this)}",
                ActivityResultContracts.StartActivityForResult(),
            ) { _ -> }
                .also { enableLauncher = it }
        } catch (_: Throwable) {
            null
        }
    }

    private fun requestEnableBluetooth() {
        main.post {
            if (!closed.get()) {
                try {
                    ensureEnableLauncher()?.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                } catch (_: Throwable) {
                    // The next BLE call reports that Bluetooth is still off.
                }
            }
        }
        Unit
    }

    private fun launchPickerIntent(intentSender: IntentSender) {
        if (!pickerInFlight.get()) return
        if (!pickerLaunched.compareAndSet(false, true)) return
        runOnMain {
            if (closed.get()) {
                failPicker("closed", tr(R.string.device_capability_session_closed))
                return@runOnMain
            }
            try {
                pickerLauncher?.launch(IntentSenderRequest.Builder(intentSender).build())
            } catch (error: Throwable) {
                failPicker("picker_failed", tr(R.string.device_cannot_open_system_device_picker))
            }
        }
    }

    private fun onPickerResult(result: ActivityResult) {
        if (!pickerInFlight.get()) return
        if (closed.get()) {
            failPicker("closed", tr(R.string.device_capability_session_closed))
            return
        }
        when (result.resultCode) {
            Activity.RESULT_OK -> {
                val address = extractPickedAddress(result.data)
                if (address == null) {
                    failPicker("picker_failed", tr(R.string.device_no_usable_bluetooth_device_returned))
                } else {
                    completePickedAddress(address)
                }
            }

            Activity.RESULT_CANCELED -> failPicker("picker_cancelled", tr(R.string.device_no_bluetooth_device_selected))
            else -> failPicker("picker_failed", tr(R.string.device_device_selection_failed_detail, result.resultCode))
        }
    }

    private fun extractPickedAddress(intent: Intent?): String? {
        if (intent == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val association = try {
                intent.getParcelableExtra(
                    CompanionDeviceManager.EXTRA_ASSOCIATION,
                    AssociationInfo::class.java,
                )
            } catch (_: Throwable) {
                null
            }
            val address = association?.deviceMacAddress?.toString()
            if (!address.isNullOrBlank()) return address
        }
        @Suppress("DEPRECATION")
        val extra = try {
            intent.getParcelableExtra<Parcelable>(CompanionDeviceManager.EXTRA_DEVICE)
        } catch (_: Throwable) {
            null
        }
        return when (extra) {
            is BluetoothDevice -> extra.address
            is ScanResult -> extra.device.address
            else -> null
        }
    }

    private fun completePickedAddress(address: String) {
        if (!isValidBluetoothAddress(address)) {
            return failPicker("picker_failed", tr(R.string.device_invalid_bluetooth_device_returned))
        }
        val adapter = bleAdapter
        if (adapter == null) {
            return failPicker("bluetooth_unsupported", tr(R.string.device_bluetooth_is_not_supported))
        }
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (_: Throwable) {
            null
        }
        if (device == null) {
            return failPicker("picker_failed", tr(R.string.device_cannot_access_the_selected_device))
        }
        val name = try {
            device.name?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: SecurityException) {
            null
        }
        val previous = selectedDevice
        val deviceId = if (previous != null && previous.address == address) {
            previous.id
        } else {
            UUID.randomUUID().toString()
        }
        if (previous != null && previous.address != address) {
            pendingConnect?.let {
                pendingConnect = null
                HostCapabilityJson.error(it, "cancelled", tr(R.string.device_bluetooth_device_changed))
            }
            pendingDisconnect?.let {
                pendingDisconnect = null
                HostCapabilityJson.error(it, "cancelled", tr(R.string.device_bluetooth_device_changed))
            }
            releaseBle()
            bleState = BleState.DISCONNECTED
        }
        selectedDevice = SelectedDevice(
            id = deviceId,
            address = address,
            name = name ?: tr(R.string.device_bluetooth_device),
        )
        succeedPicker()
    }

    private fun succeedPicker() {
        val wasInFlight = pickerInFlight.getAndSet(false)
        pickerLaunched.set(false)
        main.removeCallbacks(pickerTimeout)
        val callback = pickerCallback
        pickerCallback = null
        if (!wasInFlight || callback == null) return
        val selection = selectedDevice
        val payload = JSONObject()
        if (selection != null) {
            payload.put("device", JSONObject().put("id", selection.id).put("name", selection.name))
        } else {
            payload.put("device", JSONObject.NULL)
        }
        HostCapabilityJson.success(callback, payload)
    }

    private fun failPicker(code: String, message: String) {
        val wasInFlight = pickerInFlight.getAndSet(false)
        pickerLaunched.set(false)
        main.removeCallbacks(pickerTimeout)
        val callback = pickerCallback
        pickerCallback = null
        if (wasInFlight && callback != null) {
            HostCapabilityJson.error(callback, code, message)
        }
    }

    private val pickerTimeout = Runnable {
        failPicker("picker_timeout", tr(R.string.device_device_selection_timed_out))
    }

    private val connectTimeout = Runnable {
        if (!closed.get() && bleState == BleState.CONNECTING) {
            releaseBle()
            bleState = BleState.FAILED
            val callback = pendingConnect
            pendingConnect = null
            callback?.let { HostCapabilityJson.error(it, "connect_timeout", tr(R.string.device_bluetooth_connection_timed_out)) }
        }
    }

    private val disconnectTimeout = Runnable {
        if (!closed.get() && pendingDisconnect != null) {
            val callback = pendingDisconnect
            pendingDisconnect = null
            releaseBle()
            bleState = BleState.DISCONNECTED
            callback?.let { HostCapabilityJson.success(it, statusPayload()) }
        }
    }

    /**
     * Legacy `bluetooth.*` events are derived from the shared broker session. The session is
     * owned by this app build; a conflicting owner is rejected with `device_busy` before we
     * get here, so no other caller's connection is ever closed by this listener.
     */
    private val bleListener = object : GattSessionListener {
        override fun onStateChanged(address: String, state: HostBleState, reason: String?) {
            main.post {
                if (closed.get()) return@post
                when (state) {
                    HostBleState.CONNECTING -> bleState = BleState.CONNECTING
                    HostBleState.CONNECTED -> {
                        main.removeCallbacks(connectTimeout)
                        bleState = BleState.CONNECTED
                        val callback = pendingConnect
                        pendingConnect = null
                        callback?.let { HostCapabilityJson.success(it, statusPayload()) }
                    }

                    HostBleState.DISCONNECTING -> bleState = BleState.DISCONNECTING
                    HostBleState.DISCONNECTED -> {
                        main.removeCallbacks(connectTimeout)
                        main.removeCallbacks(disconnectTimeout)
                        bleState = BleState.DISCONNECTED
                        pendingConnect?.let {
                            pendingConnect = null
                            HostCapabilityJson.error(it, "connect_failed", tr(R.string.device_bluetooth_disconnected))
                        }
                        pendingDisconnect?.let {
                            pendingDisconnect = null
                            HostCapabilityJson.success(it, statusPayload())
                        }
                    }

                    HostBleState.FAILED -> {
                        main.removeCallbacks(connectTimeout)
                        main.removeCallbacks(disconnectTimeout)
                        bleState = BleState.FAILED
                        val code = if (reason == "gatt_timeout" || reason == "connect_timeout") {
                            "connect_timeout"
                        } else {
                            "connect_failed"
                        }
                        pendingConnect?.let {
                            pendingConnect = null
                            HostCapabilityJson.error(it, code, tr(R.string.device_bluetooth_connection_failed))
                        }
                        pendingDisconnect?.let {
                            pendingDisconnect = null
                            HostCapabilityJson.success(it, statusPayload())
                        }
                    }
                }
            }
        }
    }

    private fun releaseBle() {
        main.removeCallbacks(connectTimeout)
        main.removeCallbacks(disconnectTimeout)
        val address = selectedDevice?.address ?: return
        if (bleBroker.release(address, bleOwner)) return
        bleBroker.sessionFor(address, bleOwner)?.disconnect()
    }

    // --- Helpers -------------------------------------------------------------------------

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun errorJson(code: String, message: String): String =
        HostCapabilityJson.errorString(code, message)

    private data class SelectedDevice(
        val id: String,
        val address: String,
        val name: String,
    )

    private class PendingAgentTurn(val callback: LynxCallback, val revision: Long) {
        @Volatile
        var turn: HostAgentTurn? = null

        @Volatile
        var settled = false
    }

    private enum class BleState(val wire: String) {
        DISCONNECTED("disconnected"),
        CONNECTING("connecting"),
        CONNECTED("connected"),
        DISCONNECTING("disconnecting"),
        FAILED("failed"),
    }

    private companion object {
        const val HOST_SERVICE_EVENT = "hostServiceEvent"
        const val CONSENT_PREFERENCES = "workbench_host_capability_consent"
        const val CAPABILITY_NETWORK = "network"
        const val CAPABILITY_STORAGE = "storage"
        const val CAPABILITY_BLUETOOTH = "bluetooth"
        // Serialize even overlapping sessions for the same account/app. Bound pending writes.
        val storageWorker = java.util.concurrent.ThreadPoolExecutor(
            1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue<Runnable>(128),
        ).apply { allowCoreThreadTimeOut(true) }
        const val STORAGE_PREFIX = "kv:"
        const val MAX_URL_LENGTH = 4096
        const val MAX_CONCURRENT_REQUESTS = 4
        const val MAX_STORAGE_KEY_CHARS = 128
        const val MAX_STORAGE_VALUE_BYTES = 64 * 1024
        const val MAX_STORAGE_ENTRIES = 256
        const val MAX_STORAGE_TOTAL_BYTES = 256L * 1024L
        const val MAX_AGENT_SCENARIO_CHARACTERS = 2000
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val DISCONNECT_TIMEOUT_MS = 3_000L
        const val PICKER_TIMEOUT_MS = 120_000L
        const val REQUEST_BLE_PERMISSIONS = 0x4C42
    }
}

/**
 * Lynx module exposed as `NativeModules.MiniAppHost`. The module only forwards calls to the
 * session supplied at registration; there is no ambient/global capability access.
 *
 * Every method reports through its trailing callback as a JSON string:
 * success `{"ok":true,...}` or failure `{"ok":false,"error":{"code","message"}}`.
 * Methods: request, showPermissions, storageGet/Set/Remove/Info/Clear, blePickDevice/Connect/Disconnect/Status,
 * agentPlay.
 */
class HostCapabilityModule(context: Context, param: Any?) : LynxModule(context, param) {
    private val session: HostCapabilitySession? = param as? HostCapabilitySession
    private val hostContext = context
    private val serviceScope: HostServicePageScope = session?.serviceScope ?: HostServicePageScope()

    init {
        serviceScope.retain()
        HostServiceBridge.register(serviceScope, hostContext)
        session?.let { active ->
            HostServiceBridge.attachEventSink(serviceScope) { json -> active.sendServiceEvent(json) }
        }
    }

    @LynxMethod
    fun auth(request: String?, callback: LynxCallback) {
        val active = session ?: return HostCapabilityJson.error(callback, "closed", tr(R.string.auth_unavailable))
        active.auth(request.orEmpty(), callback)
    }

    @LynxMethod
    fun getTheme(callback: LynxCallback) {
        callback.invoke(HostCapabilityJson.successString(JSONObject().put("theme", HostEnvironment.theme(hostContext))))
    }

    @LynxMethod
    fun audioCapture(action:String, raw:String, callback:LynxCallback) {
        val active=session ?: return HostCapabilityJson.error(callback,"closed","页面已关闭")
        active.capture(action,raw,callback)
    }

    @LynxMethod
    fun haptic(action:String, duration:Int, amplitude:Int, callback:LynxCallback) {
        val active=session ?: return HostCapabilityJson.error(callback,"closed","页面已关闭")
        try { HostCapabilityJson.success(callback,active.haptic(action,duration,amplitude)) }
        catch (_:IllegalArgumentException) { HostCapabilityJson.error(callback,"invalid_value",tr(R.string.device_invalid_vibration_settings)) }
        catch (_:Exception) { HostCapabilityJson.error(callback,"unavailable",tr(R.string.device_vibration_unsupported_or_page_in_background)) }
    }

    @LynxMethod
    fun getNetworkSupport(callback: LynxCallback) {
        HostCapabilityJson.success(callback, JSONObject().put("capabilities", JSONObject(HostDirectPolicy.capabilities)))
    }

    @LynxMethod
    fun createNetworkSession(url: String?, options: String?, callback: LynxCallback) {
        val active = session ?: return HostCapabilityJson.error(callback, "closed", "页面已关闭")
        active.createGroup(url.orEmpty(), options.orEmpty(), callback)
    }

    @LynxMethod
    fun getVideoSupport(callback: LynxCallback) {
        callback.invoke(HostCapabilityJson.successString(JSONObject().put("controlsVersion",1).put("qualityVersion",1).put("audioAnalysisVersion",1).put("webMediaVersion",1).put("capabilities", JSONObject(HostDirectPolicy.capabilities))))
    }

    @LynxMethod
    fun getMotionSettings(callback: LynxCallback) {
        callback.invoke(HostCapabilityJson.successString(JSONObject().put("reduced",!android.animation.ValueAnimator.areAnimatorsEnabled())))
    }

    @LynxMethod
    fun setNavigationBarColor(background:String?,front:String?,callback:LynxCallback) {
        val active=session
        if(active==null) HostCapabilityJson.error(callback,"unavailable","宿主能力未初始化")
        else active.updateBarColors(background.orEmpty(),front.orEmpty().lowercase(),callback)
    }

    @LynxMethod
    fun setNavigationDepth(depth: Int, callback: LynxCallback) {
        val active=session
        if (active==null) HostCapabilityJson.error(callback,"unavailable","宿主能力未初始化")
        else if(depth !in 0..1) HostCapabilityJson.error(callback,"invalid_value","页面层级无效")
        else try { active.updateNavigationDepth(depth); HostCapabilityJson.success(callback,JSONObject()) }
        catch (_: java.io.IOException) { HostCapabilityJson.error(callback,"closed",tr(R.string.device_capability_session_closed)) }
    }

    @LynxMethod
    fun request(url: String?, callback: LynxCallback) {
        try {
            val active = session
            if (active == null) {
                HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
            } else {
                active.request(url, callback)
            }
        } catch (error: Throwable) {
            HostCapabilityJson.error(callback, "internal", "宿主能力调用失败")
        }
    }

    @LynxMethod
    fun requestWithOptions(url: String?, optionsJson: String?, callback: LynxCallback) {
        try {
            val active = session
            if (active == null) HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
            else active.requestWithOptions(url, optionsJson, callback)
        } catch (_: Throwable) {
            HostCapabilityJson.error(callback, "internal", "宿主能力调用失败")
        }
    }

    @LynxMethod
    fun prepareImage(url: String?, optionsJson: String?, callback: LynxCallback) {
        try {
            val active = session
            if (active == null) HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
            else active.prepareImage(url, optionsJson, callback)
        } catch (_: Throwable) { HostCapabilityJson.error(callback, "internal", "图片能力调用失败") }
    }

    @LynxMethod
    fun releaseImage(src: String?, callback: LynxCallback) {
        try {
            val active = session
            if (active == null) HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
            else active.releaseImage(src, callback)
        } catch (_: Throwable) { HostCapabilityJson.error(callback, "internal", "图片能力调用失败") }
    }

    @LynxMethod
    fun showPermissions(callback: LynxCallback) {
        try {
            val active = session
            if (active == null) {
                HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
            } else {
                active.showPermissions { json -> callback.invoke(json) }
            }
        } catch (error: Throwable) {
            HostCapabilityJson.error(callback, "internal", "宿主能力调用失败")
        }
    }

    private fun withStorage(callback: LynxCallback, run: (HostCapabilitySession) -> Unit) {
        val active = session ?: return HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
        run(active)
    }

    @LynxMethod
    fun storageGet(key: String?, callback: LynxCallback) = withStorage(callback) { it.storageGet(key, callback) }

    @LynxMethod
    fun storageSet(key: String?, value: String?, callback: LynxCallback) =
        withStorage(callback) { it.storageSet(key, value, callback) }

    @LynxMethod
    fun storageRemove(key: String?, callback: LynxCallback) = withStorage(callback) { it.storageRemove(key, callback) }

    @LynxMethod
    fun storageInfo(callback: LynxCallback) = withStorage(callback) { it.storageInfo(callback) }

    @LynxMethod
    fun storageClear(callback: LynxCallback) = withStorage(callback) { it.storageClear(callback) }

    @LynxMethod
    fun blePickDevice(callback: LynxCallback) {
        try {
            val active = session
            if (active == null) {
                HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
            } else {
                active.blePickDevice(callback)
            }
        } catch (error: Throwable) {
            HostCapabilityJson.error(callback, "internal", "宿主能力调用失败")
        }
    }

    @LynxMethod
    fun bleConnect(callback: LynxCallback) {
        try {
            val active = session
            if (active == null) {
                HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
            } else {
                active.bleConnect(callback)
            }
        } catch (error: Throwable) {
            HostCapabilityJson.error(callback, "internal", "宿主能力调用失败")
        }
    }

    @LynxMethod
    fun bleDisconnect(callback: LynxCallback) {
        try {
            val active = session
            if (active == null) {
                HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
            } else {
                active.bleDisconnect(callback)
            }
        } catch (error: Throwable) {
            HostCapabilityJson.error(callback, "internal", "宿主能力调用失败")
        }
    }

    @LynxMethod
    fun bleStatus(callback: LynxCallback) {
        try {
            val active = session
            if (active == null) {
                HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
            } else {
                active.bleStatus(callback)
            }
        } catch (error: Throwable) {
            HostCapabilityJson.error(callback, "internal", "宿主能力调用失败")
        }
    }

    @LynxMethod
    fun rig(raw: String?, callback: LynxCallback) {
        val active = session ?: return HostCapabilityJson.error(callback, "closed", "Rig 已关闭")
        active.rig(raw.orEmpty(), callback)
    }

    @LynxMethod
    fun openImageStudio(request: String?, callback: LynxCallback) {
        val active = session ?: return HostCapabilityJson.error(callback, "closed", "图片工作室不可用")
        active.openImageStudio(request.orEmpty(), callback)
    }

    @LynxMethod
    fun tts(action: String?, raw: String?, callback: LynxCallback) {
        val active = session ?: return HostCapabilityJson.error(callback, "closed", "TTS: closed")
        active.tts(action.orEmpty(), raw.orEmpty(), callback)
    }

    @LynxMethod
    fun gameIntroPosition(callback: LynxCallback) {
        val active = session
        if (active == null) callback.invoke(-1) else active.introPosition(callback)
    }

    @LynxMethod
    fun gameIntro(text: String?, callback: LynxCallback) {
        val active = session
        if (active == null) callback.invoke("off")
        else active.gameIntro(text.orEmpty(), callback)
    }

    @LynxMethod
    fun gameSound(command: String?) {
        session?.gameSound(command.orEmpty())
    }

    @LynxMethod
    fun agentContext(raw: String?, callback: LynxCallback) {
        val active = session
        if (active == null) HostCapabilityJson.error(callback, "unsupported", "宿主能力未初始化")
        else active.agentContext(raw.orEmpty(), callback)
    }

    @LynxMethod
    fun agentSession(op: String?, text: String?, callback: LynxCallback) {
        val active = session
        if (active == null) HostCapabilityJson.error(callback,"unavailable","宿主能力未初始化")
        else active.agentSession(op.orEmpty(),text.orEmpty(),callback)
    }

    @LynxMethod
    fun avatar(method: String?, name: String?, callback: LynxCallback) {
        val active = session
        if (active == null) HostCapabilityJson.success(callback,avatarResult("unavailable"))
        else active.avatarRequest(method.orEmpty(),name.orEmpty(),callback)
    }

    @LynxMethod
    fun authorizeService(url:String?,callback:LynxCallback) {
        val active=session
        if(active==null) HostCapabilityJson.error(callback,"unavailable","宿主能力未初始化")
        else active.authorizeService(url.orEmpty(),callback)
    }

    @LynxMethod
    fun cancelRequest(id:String?,callback:LynxCallback) {
        if (!id.isNullOrEmpty()) session?.cancelRequest(id)
        HostCapabilityJson.success(callback,JSONObject())
    }

    @LynxMethod
    fun clearNetworkSession(origin:String?,callback:LynxCallback) {
        val active=session ?: return HostCapabilityJson.error(callback,"unavailable","宿主能力未初始化")
        active.clearSession(origin.orEmpty(),callback)
    }

    @LynxMethod
    fun pageCapability(op:String?,raw:String?,callback:LynxCallback) {
        val active=session
        if(active==null) HostCapabilityJson.error(callback,"unavailable","宿主能力未初始化")
        else active.pageCapability(op.orEmpty(),raw.orEmpty(),callback)
    }

    @LynxMethod
    fun agentCompanion(op: String?, text: String?, callback: LynxCallback) {
        val active = session
        if (active == null) HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
        else active.companionRequest(op.orEmpty(), text.orEmpty(), callback)
    }

    @LynxMethod
    fun agentPlay(scenario: String?, callback: LynxCallback) {
        try {
            val active = session
            if (active == null) {
                HostCapabilityJson.error(callback, "unavailable", "宿主能力未初始化")
            } else {
                active.agentPlay(scenario, callback)
            }
        } catch (error: Throwable) {
            HostCapabilityJson.error(callback, "internal", "宿主能力调用失败")
        }
    }

    // --- MiniService bridge registration ------------------------------------------------

    @LynxMethod
    fun servicesGetInstallation(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "getInstallation", requestJson, callback)
    }

    @LynxMethod
    fun servicesRequestInstall(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "requestInstall", requestJson, callback)
    }

    @LynxMethod
    fun servicesOpen(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "open", requestJson, callback)
    }

    @LynxMethod
    fun servicesOpenSession(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "openSession", requestJson, callback)
    }

    @LynxMethod
    fun servicesInvoke(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "invoke", requestJson, callback)
    }

    @LynxMethod
    fun servicesSubscribe(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "subscribe", requestJson, callback)
    }

    @LynxMethod
    fun servicesUnsubscribe(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "unsubscribe", requestJson, callback)
    }

    @LynxMethod
    fun servicesCancel(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "cancel", requestJson, callback)
    }

    @LynxMethod
    fun servicesAcquireControl(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "acquireControl", requestJson, callback)
    }

    @LynxMethod
    fun servicesReleaseControl(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "releaseControl", requestJson, callback)
    }

    @LynxMethod
    fun servicesClose(requestJson: String?, callback: LynxCallback) {
        HostServiceBridge.dispatch(serviceScope, "close", requestJson, callback)
    }

    /**
     * The module owns the page-level scope once the Lynx runtime is destroyed. Parent code may
     * call session.close() earlier; both paths are idempotent.
     */
    override fun destroy() {
        session?.close()
        HostServiceBridge.attachEventSink(serviceScope, null)
        if (serviceScope.release()) HostServiceBridge.closeScope(serviceScope)
        super.destroy()
    }

    companion object {
        const val NAME = "MiniAppHost"

        /**
         * Optional registration of the dedicated `MiniAppService` module. Hosts that keep
         * only `MiniAppHost` registered still expose the same methods through the wrappers
         * above; both paths share [HostServiceBridge].
         */
        fun registerServiceModule(builder: LynxViewBuilder, param: Any?) {
            builder.registerModule(HostServiceModule.NAME, HostServiceModule::class.java, param)
        }
    }
}

internal object HostCapabilityJson {
    fun successString(payload: JSONObject): String {
        payload.put("ok", true)
        return payload.toString()
    }

    fun errorString(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put(
            "error",
            JSONObject().put("code", code).put("message", message),
        )
        .toString()

    fun success(callback: LynxCallback, payload: JSONObject) {
        runCatching { callback.invoke(successString(payload)) }
    }

    fun error(callback: LynxCallback, code: String, message: String) {
        runCatching { callback.invoke(errorString(code, message)) }
    }
}

/** Replace VPN Fake-IP answers with public DNS records. The encrypted lookup and
 * application sockets keep normal system/VPN routing and standard TLS verification. */
internal class AndroidVpnPublicDns(context: Context) : Dns {
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private data class Cached(val network: android.net.Network, val expires: Long, val addresses: List<InetAddress>)
    private val cache = ConcurrentHashMap<String, Cached>()
    private val closed = AtomicBoolean(false)
    private val client = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname != "cloudflare-dns.com") throw UnknownHostException("Unexpected DNS service")
                // Bootstrap only this fixed HTTPS resolver; never resolve it via Fake-IP.
                return listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)),
                    InetAddress.getByAddress(byteArrayOf(1, 0, 0, 1)))
            }
        })
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS).build()

    @SuppressLint("MissingPermission")
    override fun lookup(hostname: String): List<InetAddress> {
        if (closed.get()) throw UnknownHostException("DNS session closed")
        val manager = connectivity ?: throw UnknownHostException("Network state unavailable")
        val active = manager.activeNetwork
        if (active == null || manager.getNetworkCapabilities(active)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) {
            throw UnknownHostException("No active VPN for synthetic DNS answer")
        }
        cache[hostname]?.takeIf { it.network == active && it.expires > SystemClock.elapsedRealtime() }
            ?.let { return it.addresses }
        val url = "https://cloudflare-dns.com/dns-query".toHttpUrlOrNull()!!.newBuilder()
            .addQueryParameter("name", hostname).addQueryParameter("type", "A").build()
        val answer = try {
            client.newCall(Request.Builder().url(url).header("Accept", "application/dns-json").build())
                .execute().use { response ->
                    if (response.code != 200) throw UnknownHostException("Encrypted DNS failed")
                    val body = response.body ?: throw UnknownHostException("Empty DNS response")
                    val source = body.source()
                    source.request(16_385L)
                    if (source.buffer.size > 16_384L) throw UnknownHostException("DNS response too large")
                    parsePublicDnsAnswer(hostname, source.readUtf8())
                }
        } catch (_: Exception) {
            throw UnknownHostException("No verified public DNS answer for VPN hostname")
        }
        if (closed.get()) throw UnknownHostException("DNS session closed")
        if (answer.ttlSeconds > 0) {
            if (cache.size >= 64) cache.clear()
            cache[hostname] = Cached(active, SystemClock.elapsedRealtime() + answer.ttlSeconds * 1000L, answer.addresses)
        }
        return answer.addresses
    }

    fun detachClient(): OkHttpClient {
        closed.set(true)
        cache.clear()
        return client
    }
}

private class BlockedAddressException(message: String) : UnknownHostException(message)

internal class AllowlistDns(private val allowed: Set<String>, private val skipDomainCheck: Boolean = false,
    private val resolver: Dns = Dns.SYSTEM, private val fakeIpResolver: Dns? = null,
    private val warnNonPublic: (String) -> Unit = {}) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.trimEnd('.').lowercase(Locale.ROOT)
        if (!skipDomainCheck && host !in allowed) {
            throw BlockedAddressException("workbench-blocked: host is not allowlisted")
        }
        var resolved = resolver.lookup(host)
        // Dual-stack CDNs can return more than 16 addresses. Only truncate after
        // checking the entire answer so an unsafe tail cannot evade strictBuilder.
        if (resolved.isEmpty() || (resolved.size > MAX_ADDRESSES && !resolved.all(::isGlobalAddress))) {
            throw BlockedAddressException("workbench-blocked: host has no usable address")
        }
        // Prefer verified VPN answers, but a failed lookup must not block the system route.
        if (fakeIpResolver != null && resolved.any(::isFakeIpAddress) &&
            resolved.all { isGlobalAddress(it) || isFakeIpAddress(it) } &&
            !host.contains(':') && !host.all { it.isDigit() || it == '.' }) {
            try {
                val fallback = fakeIpResolver.lookup(host)
                if (fallback.size in 1..MAX_ADDRESSES && fallback.all(::isGlobalAddress)) resolved = fallback
            } catch (_: UnknownHostException) {
                // Keep the original DNS result.
            }
        }
        if (resolved.any { !isGlobalAddress(it) }) warnNonPublic(host)
        return resolved.take(MAX_ADDRESSES)
    }

    private companion object {
        const val MAX_ADDRESSES = 16
    }
}

private fun isFakeIpAddress(address: InetAddress): Boolean {
    if (address !is Inet4Address) return false
    val bytes = address.address
    return (bytes[0].toInt() and 0xFF) == 198 && (bytes[1].toInt() and 0xFF) in 18..19
}

private data class PublicDnsAnswer(val addresses: List<InetAddress>, val ttlSeconds: Long)

/** Parse only literal A records; malformed DNS data must never trigger another lookup. */
private fun parsePublicDnsAnswer(hostname: String, raw: String): PublicDnsAnswer {
    try {
        val json = JSONObject(raw)
        require(json.getInt("Status") == 0 && !json.optBoolean("TC", false))
        val questions = json.getJSONArray("Question")
        require(questions.length() == 1)
        val question = questions.getJSONObject(0)
        require(question.getInt("type") == 1 &&
            question.getString("name").trimEnd('.').lowercase(Locale.ROOT) == hostname)
        val records = json.getJSONArray("Answer")
        require(records.length() in 1..64)
        val addresses = ArrayList<InetAddress>()
        var ttl = 60L
        for (i in 0 until records.length()) {
            val record = records.getJSONObject(i)
            ttl = minOf(ttl, record.optLong("TTL", 0L).coerceIn(0L, 60L))
            if (record.getInt("type") != 1) continue
            val parts = record.getString("data").split('.')
            require(parts.size == 4)
            val bytes = parts.map { part ->
                val value = part.toIntOrNull()
                require(value != null && value in 0..255 && value.toString() == part)
                value.toByte()
            }.toByteArray()
            addresses.add(InetAddress.getByAddress(hostname, bytes))
        }
        require(addresses.size in 1..16 && addresses.all(::isGlobalAddress))
        return PublicDnsAnswer(addresses.distinct(), ttl)
    } catch (_: Exception) {
        throw UnknownHostException("Invalid public DNS answer")
    }
}

private fun isBlockedAddress(error: Throwable): Boolean {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 6) {
        if (current is BlockedAddressException) return true
        current = current.cause
        depth += 1
    }
    return false
}

internal fun isGlobalAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress ||
        address.isLoopbackAddress ||
        address.isLinkLocalAddress ||
        address.isSiteLocalAddress ||
        address.isMulticastAddress
    ) {
        return false
    }
    return when (address) {
        is Inet4Address -> isGlobalIpv4(address.address)
        is Inet6Address -> isGlobalIpv6(address.address)
        else -> false
    }
}

private fun isGlobalIpv4(bytes: ByteArray): Boolean {
    if (bytes.size != 4) return false
    val a = bytes[0].toInt() and 0xFF
    val b = bytes[1].toInt() and 0xFF
    val c = bytes[2].toInt() and 0xFF
    return when {
        a == 0 -> false
        a == 10 -> false
        a == 100 && b in 64..127 -> false
        a == 127 -> false
        a == 169 && b == 254 -> false
        a == 172 && b in 16..31 -> false
        a == 192 && b == 168 -> false
        a == 192 && b == 0 && c == 0 -> false
        a == 192 && b == 0 && c == 2 -> false
        a == 192 && b == 88 && c == 99 -> false
        a == 198 && (b == 18 || b == 19) -> false
        a == 198 && b == 51 && c == 100 -> false
        a == 203 && b == 0 && c == 113 -> false
        a >= 224 -> false
        else -> true
    }
}

private fun isGlobalIpv6(bytes: ByteArray): Boolean {
    if (bytes.size != 16) return false
    val zero = { index: Int -> bytes[index].toInt() == 0 }
    if ((0 until 16).all(zero)) return false
    if ((0 until 15).all(zero) && bytes[15].toInt() == 1) return false

    val first = bytes[0].toInt() and 0xFF
    val second = bytes[1].toInt() and 0xFF
    val third = bytes[2].toInt() and 0xFF
    val fourth = bytes[3].toInt() and 0xFF

    // IPv4-mapped (::ffff:0:0/96) and IPv4-compatible (::/96) forms.
    if ((0 until 10).all(zero) && (bytes[10].toInt() and 0xFF) == 0xFF &&
        (bytes[11].toInt() and 0xFF) == 0xFF
    ) {
        return isGlobalIpv4(bytes.copyOfRange(12, 16))
    }
    if ((0 until 12).all(zero)) {
        return isGlobalIpv4(bytes.copyOfRange(12, 16))
    }

    if (first == 0xFC || first == 0xFD) return false // fc00::/7
    if (first == 0xFE && (second and 0xC0) == 0x80) return false // fe80::/10
    if (first == 0xFE && (second and 0xC0) == 0xC0) return false // fec0::/10
    if (first == 0xFF) return false // multicast
    if (first == 0x01 && second == 0x00 && (2 until 8).all(zero)) return false // 100::/64
    if (first == 0x00 && second == 0x64 && third == 0xFF && fourth == 0x9B) {
        return false // 64:ff9b::/96 and 64:ff9b:1::/48
    }
    if (first == 0x20 && second == 0x01) {
        if (third == 0x00 && fourth == 0x00) return false // 2001::/32 Teredo
        if (third == 0x00 && fourth == 0x02 && bytes[4].toInt() == 0 &&
            bytes[5].toInt() == 0
        ) {
            return false // 2001:2::/48 benchmarking
        }
        if (third == 0x00 && fourth in 0x10..0x1F) return false // 2001:10::/28
        if (third == 0x00 && fourth in 0x20..0x2F) return false // 2001:20::/28
        if (third == 0x0D && fourth == 0xB8) return false // 2001:db8::/32
    }
    if (first == 0x20 && second == 0x02) return false // 2002::/16 6to4
    if (first == 0x3F && second == 0xFF && (third and 0xF0) == 0) return false // 3fff::/20
    // Only global unicast space is usable; reject reserved IPv6 ranges too.
    return (first and 0xE0) == 0x20 // 2000::/3
}

private fun normalizeAllowedHost(raw: String): String? {
    val trimmed = raw.trim().trimEnd('.')
    if (trimmed.isEmpty() || trimmed.length > 253) return null
    if (trimmed.contains(':')) return null
    if (IPV4_LITERAL.matches(trimmed)) return null
    val ascii = try {
        IDN.toASCII(trimmed, IDN.ALLOW_UNASSIGNED)
    } catch (_: Exception) {
        return null
    }
    val normalized = ascii.lowercase(Locale.ROOT)
    if (normalized.isEmpty() || normalized.length > 253) return null
    if (!HOSTNAME.matches(normalized)) return null
    return normalized
}

private fun isValidBluetoothAddress(value: String): Boolean =
    BLUETOOTH_ADDRESS.matches(value)

private fun sha256Hex(value: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    val hex = CharArray(bytes.size * 2)
    val digits = "0123456789abcdef"
    for (index in bytes.indices) {
        val byte = bytes[index].toInt() and 0xFF
        hex[index * 2] = digits[byte ushr 4]
        hex[index * 2 + 1] = digits[byte and 0x0F]
    }
    return String(hex)
}

private val IPV4_LITERAL = Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$")
private val HOSTNAME = Regex(
    "^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)*" +
        "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$",
)
private val BLUETOOTH_ADDRESS = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
