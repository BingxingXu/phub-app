package __PACKAGE__

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import com.lynx.tasm.image.model.AnimationListener
import com.lynx.tasm.image.model.ImageLoadListener
import com.lynx.tasm.image.model.ImageRequestInfo
import com.lynx.tasm.LynxView
import com.lynx.tasm.LynxViewBuilder
import com.lynx.tasm.LynxViewClient
import com.lynx.tasm.behavior.Behavior
import com.lynx.tasm.behavior.LynxContext
import com.lynx.xelement.input.LynxUIInput
import com.lynx.xelement.input.LynxUIInputShadowNode
import com.lynx.tasm.behavior.ImageInterceptor
import com.lynx.tasm.provider.AbsTemplateProvider
import com.lynx.tasm.resourceprovider.LynxResourceCallback
import com.lynx.tasm.resourceprovider.LynxResourceRequest
import com.lynx.tasm.resourceprovider.LynxResourceResponse
import com.lynx.tasm.resourceprovider.generic.LynxGenericResourceFetcher
import com.lynx.tasm.resourceprovider.media.LynxMediaResourceFetcher
import com.lynx.tasm.resourceprovider.template.LynxTemplateResourceFetcher
import com.lynx.tasm.resourceprovider.template.TemplateProviderResult
import com.lynx.react.bridge.JavaOnlyArray
import com.lynx.tasm.service.ILynxHttpService
import com.lynx.tasm.service.ILynxImageService
import com.lynx.tasm.service.LynxServiceCenter
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.WeakHashMap
import javax.xml.transform.Transformer

/** Opens native chrome immediately; Lynx only receives a verified, authorized release. */
open class HostMiniappActivity : ComponentActivity() {
    internal val studio = ImageStudioLauncher(this)
    internal fun openStudio(raw: String, name: String, done: (Boolean) -> Unit) = studio.open(raw, name, done)

    // Request permission before creating a ledger. Android pauses the activity for the
    // system prompt, so starting the match first would immediately suspend it.
    private var micReady: ((Boolean)->Unit)? = null
    private val micPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        val callback = micReady
        micReady = null
        main.post { callback?.invoke(granted && !isFinishing && !isDestroyed) }
    }

    internal fun prepareCoach(done: (Boolean)->Unit) {
        val permission = android.Manifest.permission.RECORD_AUDIO
        if (checkSelfPermission(permission)==android.content.pm.PackageManager.PERMISSION_GRANTED) return done(true)
        if (micReady!=null) return done(false)
        micReady=done
        runCatching { micPermission.launch(permission) }.onFailure { micReady=null; done(false) }
    }

    private lateinit var chromeHost: LinearLayout
    private lateinit var body: FrameLayout
    private lateinit var status: FrameLayout
    private var verifier: Messenger? = null
    private var openingId: String? = null
    private var verifying = false
    private var verificationSequence = 0
    private var loading = HostLoadingState(SystemClock.elapsedRealtime())
    private var loadingTitle: TextView? = null
    private var loadingDetails: TextView? = null
    private var loadingBar: ProgressBar? = null
    private val loadingTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || pageReady || status.visibility != View.VISIBLE) return
            updateLoading()
            main.postDelayed(this, 500L)
        }
    }
    private val startupTimeout = Runnable {
        if (!pageReady && lynxView != null && !isFinishing && !isDestroyed) {
            MiniDiagnostics.record(this,intent.data?.lastPathSegment.orEmpty(),"timeout")
            destroyPage()
            showFailure(tr(R.string.host_mini_timeout), tr(R.string.host_retry_alt), ::retry)
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private val verifierDeath = IBinder.DeathRecipient {
        main.post {
            if (!isFinishing && !isDestroyed) {
                if (SlotProcess.index != null) {
                    setResult(RESULT_CANCELED)
                    finish()
                }
                else if (verifying) verifierUnavailable()
            }
        }
    }
    internal lateinit var gameViewport: GameViewport
        private set
    private var lynxView: LynxView? = null
    // Retain the renderer choice for diagnostics after destroyPage() drops the view.
    internal var createdLynxView = false
        private set
    private var capabilities: HostCapabilitySession? = null
    private var unwatchAccount: (() -> Unit)? = null
    private var visit: GameVisit? = null
    internal var agentContext: HostAgentContext? = null
        private set
    private var originalHttpService: ILynxHttpService? = null
    private var localImages: ILynxImageService? = null
    private var resumeRequested = false
    private var avatar: AvatarMount? = null
    private var pageReady = false
    private var pendingVisibility: String? = null
    // Let the page run its hidden handler before Lynx freezes timers; a duplicate
    // event covers engines that dispatch the first one several frames later.
    private val resendHidden = Runnable { if (pageReady) sendVisibility(VISIBILITY_HIDDEN) }
    private val suspendRender = Runnable { lynxView?.onEnterBackground() }
    private lateinit var theme: HostTheme
    private var customNavigation = false
    private var showMenu = true
    private var immersiveGame = false
    private var navigationTitle: String? = null
    private var barBackground:Int?=null
    private var barInk:Int?=null
    private fun setBarColors(background:String?,front:String?) {
        barBackground=background?.takeIf { it.matches(Regex("#[0-9a-fA-F]{6}")) }?.let(android.graphics.Color::parseColor)
        val color=barBackground ?: theme.surface
        val dark=androidx.core.graphics.ColorUtils.calculateLuminance(color)<0.179
        val requested=when(front) {
            "black","#000000" -> android.graphics.Color.BLACK
            "white","#ffffff" -> android.graphics.Color.WHITE
            else -> null
        }
        barInk=when {
            requested!=null && androidx.core.graphics.ColorUtils.calculateContrast(requested,color)>=4.5 -> requested
            barBackground==null && requested==null -> null
            dark -> android.graphics.Color.WHITE
            else -> android.graphics.Color.BLACK
        }
    }
    private var chromeName = tr(R.string.host_mini_app)
    private var chromeKind = HostAppKind.APP
    private var chromeMore: (() -> Unit)? = null
    private var lastTheme: String? = null
    private var lastReducedMotion: Boolean? = null
    private var presented = false
    private var backPending = false
    private val backFallback = Runnable {
        backPending=false
        if (!isFinishing && !isDestroyed && capabilities?.navigationDepth==1) finish()
    }
    private var renderStatus: (() -> Unit)? = null
    private val splashPaper get() = getColor(R.color.host_splash_surface)
    private val splashInk get() = getColor(R.color.host_splash_ink)
    private val splashMuted get() = getColor(R.color.host_splash_muted)
    private val splashAccent get() = getColor(R.color.host_splash_accent)

    override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
        if (SlotProcess.index != null && sharedNamespace(name)) applicationContext.getSharedPreferences(name,mode)
        else super.getSharedPreferences(name,mode)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(HostEnvironment.themedContext(newBase))
    }

    private var safeAreaBottom = 0f
    private val playerStarted = android.os.SystemClock.elapsedRealtime()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        theme = HostTheme(this)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val endpoint = intent.extras?.getBinder("verifier")
        openingId = openingTickets.remove(intent.getStringExtra("ticket"))
        if (endpoint == null || !consumeLaunch()) {
            finish()
            return
        }
        val name = intent.getStringExtra("name").orEmpty().ifBlank { tr(R.string.host_mini_app) }
        val kind = hostAppKind(intent.getStringExtra("kind"))
        verifier = Messenger(endpoint)
        if (SlotProcess.index != null) {
            SlotProcess.connect(this, endpoint)
            setResult(RESULT_OK)
            applyMiniTaskLabel(name)
        }
        chromeHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        status = FrameLayout(this).apply {
            setBackgroundColor(splashPaper)
            setPadding(dp(22), dp(16), dp(22), dp(16))
        }
        body = FrameLayout(this).apply { addView(status, FrameLayout.LayoutParams(-1, -1)) }
        val page = FrameLayout(this).apply {
            setBackgroundColor(theme.surface)
            addView(body, FrameLayout.LayoutParams(-1, -1))
            addView(chromeHost, FrameLayout.LayoutParams(-1, -2))
        }
        // Keep centered miniapp titles and close controls outside the physical camera cutout.
        gameViewport = installGameViewport(page) { pixels ->
            val bottom = pixels / resources.displayMetrics.density
            if (bottom != safeAreaBottom) {
                safeAreaBottom = bottom
                publishMotion()
            }
        }
        presented=true
        @Suppress("DEPRECATION")
        overridePendingTransition(if(ValueAnimator.areAnimatorsEnabled()) R.anim.host_miniapp_enter else 0,
            if(ValueAnimator.areAnimatorsEnabled()) R.anim.host_miniapp_hold else 0)
        onBackPressedDispatcher.addCallback(this,object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (capabilities?.navigationDepth==1 && pageReady) {
                    if (backPending) return
                    backPending=true
                    lynxView?.sendGlobalEvent("hostBack",JavaOnlyArray.of())
                    main.postDelayed(backFallback,800)
                } else finish()
            }
        })
        updateChrome(name, kind)
        showLoading()
        try {
            endpoint.linkToDeath(verifierDeath, 0)
            gameViewport.doOnPreDraw { if (!isFinishing && !isDestroyed) requestVerification() }
        } catch (_: RemoteException) {
            verifierUnavailable()
        }
    }

    private fun requestVerification() {
        val endpoint = verifier ?: return
        verifying = true
        val sequence = ++verificationSequence
        if (SlotProcess.index != null) main.postDelayed({
            if (verifying && sequence == verificationSequence && !isFinishing && !isDestroyed) {
                verifying = false
                MiniDiagnostics.record(this, "renderer", "delivery-timeout")
                pageLoadFailed()
            }
        }, 15000)
        // Each attempt has its own reply channel, including retries after a render failure.
        val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (!verifying || sequence != verificationSequence || isFinishing || isDestroyed || message.sendingUid != Process.myUid()) {
                return@Handler true
            }
            if (message.what == PROGRESS) {
                val data = message.data
                loading.update(data.getString("message").orEmpty(), data.getLong("loaded"), data.getLong("total"), SystemClock.elapsedRealtime())
                updateLoading()
                return@Handler true
            }
            verifying = false
            when (message.what) {
                LOCAL -> {
                    try {
                        check(SlotProcess.index == null && openingId == null)
                        renderLocal(message.data)
                    } catch (_: Exception) {
                        destroyPage()
                        showFailure(tr(R.string.host_page_failed))
                    }
                }
                VERIFIED -> {
                    try {
                        val release = if (SlotProcess.index == null) message.data else message.data.unpack()
                        openingId?.let { id ->
                            val user = requireNotNull(release.getString("user"))
                            val signed = HostSessionStore(this).load()?.userId
                            val app = requireNotNull(release.getString("app"))
                            val preview = release.getBoolean("development")
                            if (HostRuntimeRegistry.shared.pendingId(user, signed, app, preview,
                                    intent.getStringExtra("recentGame") ?: intent.getStringExtra("freshGame")) != id) {
                                finish()
                                return@Handler true
                            }
                        }
                        val delegated = intent.getBooleanExtra("dispatchSlots", false) &&
                            release.getString("playerDigest") == null &&
                            release.getString("miniGame")?.let { MiniGamePackage.decode(it).spec.mode != "godot" } != false
                        if (delegated) {
                            stopLoading()
                            MiniTasks.open(this, release,
                                intent.getStringExtra("recentGame"), intent.getBooleanExtra("update",false))
                        } else renderRelease(release)
                        // MiniTasks or the Godot root now owns cancellation and completion.
                        openingId = null
                    } catch (error: Exception) {
                        Log.w(TAG, "could not render verified release", error)
                        pageLoadFailed()
                    }
                }
                FAILED -> {
                    val data = message.data
                    val signIn = data.getBoolean("signIn")
                    showFailure(
                        data.getString("message").orEmpty(),
                        when {
                            signIn -> tr(R.string.host_login_again)
                            data.getBoolean("retry") -> tr(R.string.host_retry_alt)
                            else -> null
                        },
                    ) {
                        if (signIn) {
                            setResult(RESULT_SIGN_IN)
                            finish()
                        } else {
                            retry()
                        }
                    }
                }
            }
            true
        })
        try {
            endpoint.send(Message.obtain().apply {
                what = VERIFY
                replyTo = replies
            })
        } catch (_: RemoteException) {
            verifierUnavailable()
        }
    }

    private fun retry() {
        if (verifying) return
        openingId?.let { id ->
            openingId = HostRuntimeRegistry.shared.retry(id) ?: return finish()
        }
        SlotProcess.retry(this)
        loading = HostLoadingState(SystemClock.elapsedRealtime())
        showLoading()
        requestVerification()
    }

    private fun verifierUnavailable() {
        verifying = false
        showFailure(tr(R.string.host_host_unavailable))
    }

    // A local bundle never passes through the market verifier or gains a capability
    // session. Only the host-issued ticket can deliver this separate message.
    private fun renderLocal(data: Bundle) {
        val store = HostSessionStore(this)
        val signedIn = store.load()?.userId
        val user = store.activeLocalAccountId(signedIn)
        require(user == data.getString("user"))
        val digest = requireNotNull(data.getString("digest"))
        require(Regex("[0-9a-f]{64}").matches(digest))
        val root = localAppRoot(filesDir, HostMediaFiles.digest(user), digest)
        val paths = requireNotNull(data.getStringArrayList("paths")).toSet()
        require("main.lynx.bundle" in paths)
        unwatchAccount = store.watchAccount(signedIn) { finish() }
        if (isFinishing) return
        val bundle = BundleResources(root, paths, null)
        val services = LynxServiceCenter.inst()
        originalHttpService = services.getService(ILynxHttpService::class.java)
        services.unregisterService(ILynxHttpService::class.java)
        localImages = services.getService(ILynxImageService::class.java)
        installScopedImages(bundle)
        val view = LynxViewBuilder().apply {
            addBehaviors(listOf(object : Behavior("input", false) {
                override fun createUI(context: LynxContext) = LynxUIInput(context)
                override fun createShadowNode() = LynxUIInputShadowNode()
            }))
            registerModuleAuthValidator { module, _, _ -> module in permittedModules && module != "MiniAppHost" }
            setTemplateProvider(bundle.legacyTemplates)
            setTemplateResourceFetcher(bundle.templates)
            setGenericResourceFetcher(bundle.generic)
            setMediaResourceFetcher(bundle.media)
        }.build(this)
        createdLynxView = true
        lynxView = view
        view.setImageInterceptor(bundle.images)
        view.setAsyncImageInterceptor(bundle.images)
        view.addLynxViewClient(object : LynxViewClient() {
            override fun onFirstScreen() {
                view.post {
                    if (lynxView !== view || isFinishing || isDestroyed) return@post
                    pageReady = true
                    stopLoading()
                    status.visibility = View.GONE
                    status.removeAllViews()
                    publishTheme()
                    publishMotion()
                }
            }

            override fun onLoadFailed(message: String?) = failed()
            override fun onReceivedError(error: com.lynx.tasm.LynxError) {
                if (error.isFatal) failed()
            }

            private fun failed() {
                view.post {
                    if (lynxView === view && !isFinishing && !isDestroyed) pageLoadFailed()
                }
            }
        })
        body.addView(view, 0, FrameLayout.LayoutParams(-1, -1))
        main.postDelayed(startupTimeout, 30_000L)
        view.renderTemplateUrl(BundleResources.entrypoint, emptyMap<String, Any>())
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onEnterForeground()
        else view.onEnterBackground()
    }

    private fun renderRelease(release: Bundle) {
        loading.update(tr(R.string.host_launching), 0L, 0L, SystemClock.elapsedRealtime())
        updateLoading()
        val appId = release.getString("app")
        val releaseId = release.getString("release")
        val buildId = release.getString("build")
        val userId = release.getString("user")
        val paths = release.getStringArrayList("paths")
        require(appId != null && releaseId != null && buildId != null && userId != null && paths != null &&
            listOf(appId, releaseId, buildId).all(UUID::matches) &&
            (UUID.matches(userId) || userId == HOST_GUEST)) { "Invalid verified release" }
        val name = release.getString("name").orEmpty().ifBlank { tr(R.string.host_mini_app) }
        // Only the verified manifest determines runtime chrome and capability scope.
        val kind = hostAppKind(release.getString("kind"))
        customNavigation = release.getBoolean("customNavigation")
        immersiveGame = release.getBoolean("immersiveGame")
        showMenu = immersiveGame || release.getBoolean("showMenu", true)
        navigationTitle = release.getString("navigationTitle")
        if(kind==HostAppKind.APP && !customNavigation)
            setBarColors(release.getString("navigationBackground"),release.getString("navigationTextStyle"))
        val agentAccessToken = release.getString("agentToken")?.takeIf { it.length in 1..MAX_AGENT_TOKEN_CHARS }
        val development = release.getBoolean("development")
        val agentConfig = release.getString("agentConfig")?.let { AgentConfig.parse(JSONObject(it)) } ?: AgentConfig()
        val playerDigest = release.getString("playerDigest")
        val info = HostGameInfo(name, requireNotNull(appId), requireNotNull(releaseId), requireNotNull(buildId),
            release.getString("versionName"), release.getString("builtAt"), release.getString("publishedAt"), development)
        if (release.containsKey("miniGame")) {
            val game = MiniGamePackage.decode(requireNotNull(release.getString("miniGame")))
            require(playerDigest == null && appId == game.appId && releaseId == game.releaseId && buildId == game.buildId)
            MiniGameActivity.launch(this, game, userId, info, release.getBoolean("storage"), agentConfig)
            presented = false
            if (game.spec.mode != "godot") finish()
            return
        }
        require("main.lynx.bundle" in paths)
        if (playerDigest != null) {
            require(release.getBoolean("mediaSession"))
            // Guests can cache the public player, but a story session is account-bound.
            if (userId == HOST_GUEST) {
                setResult(RESULT_SIGN_IN)
                finish()
                return
            }
            startActivity(Intent(this, HostMediaSessionActivity::class.java)
                .putExtra("release", releaseId).putExtra("development", development)
                .putExtra("playerStarted", playerStarted)
                .putExtra("mediaSession",release.getBoolean("mediaSession"))
                .putExtra("name", info.name).putExtra("version", info.version)
                .putExtra("builtAt", info.builtAt).putExtra("publishedAt", info.publishedAt)
                .putExtra("playerDigest", playerDigest).putExtra("app", appId)
                .putExtra("build", buildId).putExtra("user", userId))
            presented = false
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
            return
        }
        val dependencies = if (release.getInt("manifestVersion", 1) == 2) {
            HostServiceDependenciesJson.parse(
                JSONArray(release.getString("serviceDependencies").orEmpty()),
                release.getString("serviceDependenciesDigest").orEmpty(),
            )
        } else {
            emptyList()
        }
        val root = File(cacheDir, "${DebugBundleVerifier.cacheDirectory(development)}/$appId/$releaseId/$buildId")
        val store = HostSessionStore(this)
        val pageLogin = store.load()
        val signedIn = pageLogin?.userId
        val route = CompanionRoute(CompanionRuntime.LYNX, userId, signedIn,
            { DirectGameInference(::dialogueLocalModel) }, selection = gameSelection(signedIn))
        val page = route.page(agentConfig, { store.load()?.userId }, SystemClock::elapsedRealtime)
        agentContext = page
        if (!development && intent.getStringExtra("recentGame") == null) {
            val recorder = GameVisit()
            visit = recorder
            page.onProgress = recorder::context
            page.onRecentProgress = recorder::report
        }
        page.installPull { id -> agentEvent("agentContextPullV1", id.toString()) }
        page.setForeground(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        unwatchAccount = store.watchLogin(signedIn, pageLogin?.loginId) {
            if (agentContext === page) {
                capabilities?.appAuth?.accountChanged()
                capabilities?.close()
                page.destroy()
                avatar?.activate(false)
            }
        }
        val manifest = HostDirectPolicy.read(root, paths)
        require(HostDirectPolicy.features(manifest, "required").all { it in HostDirectPolicy.capabilities }) {
            "宿主暂不支持此应用所需的能力"
        }
        val scope = HostCapabilitySession(this, userId, appId, releaseId, buildId,
            release.getStringArrayList("network").orEmpty(),
            release.getBoolean("storage"), release.getBoolean("bluetooth"),
            agentPlayback = if (development) null else HostChatAgentPlayback(agentAccessToken, route),
            unrestrictedNetwork = release.getBoolean("unrestrictedNetwork"),
            serviceDependencies = dependencies,
            serviceDependenciesDigest = release.getString("serviceDependenciesDigest")
                ?: HostServiceDependencies.EMPTY_DIGEST,
            appName = name, preview = development, appManifest = manifest)
        if (scope.unrestrictedNetwork) {
            android.widget.Toast.makeText(this, tr(R.string.host_unrestricted), android.widget.Toast.LENGTH_LONG).show()
        }
        val bundle = BundleResources(root, paths.toSet(), scope)
        capabilities = scope
        if (kind == HostAppKind.APP && !development && route.admitted(agentAccessToken)) {
            appCompanion = { configureAppCompanion(scope) }
            restoreAppCompanion = {
                if (capabilities === scope && pageReady && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    if (scope.watch?.registered == true) scope.watch?.resume()
                    else if (getSharedPreferences("game_companion", 0).getBoolean("${route.account}/$appId/enabled", false)) {
                        scope.companionRequest("restore", "") {}
                    }
                }
            }
            scope.onCompanionChanged = { if (capabilities === scope) refreshBuddy() }
        }
        if(kind==HostAppKind.APP && !customNavigation) scope.onBarColors={ background,front ->
            setBarColors(background,front)
            if(pageReady) updateChrome(chromeName,chromeKind,chromeMore)
        }
        scope.onNavigationRoot = {
            main.post { main.removeCallbacks(backFallback); backPending=false }
        }
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) scope.pauseMedia()

        // Sparkling's raw Lynx HTTP service is disabled while the verified page runs, so the
        // page must use MiniAppHost's network policy. The original service is restored
        // when the page is destroyed (the activity now shares the host process).
        val services = LynxServiceCenter.inst()
        originalHttpService = originalHttpService ?: services.getService(ILynxHttpService::class.java)
        services.unregisterService(ILynxHttpService::class.java)
        installScopedImages(bundle)
        val builder = LynxViewBuilder().apply {
            addBehaviors(listOf(
                object : Behavior("input", false) {
                    override fun createUI(context: LynxContext) = LynxUIInput(context)
                    override fun createShadowNode() = LynxUIInputShadowNode()
                },
                object : Behavior("game-canvas", false) {
                    override fun createUI(context: LynxContext) = GameCanvasUI(context, scope)
                    override fun createUIWithParams(context: LynxContext, params: Any?) = GameCanvasUI(context, scope)
                },

                object : Behavior("webview", false) {
                    override fun createUI(context: LynxContext) = HostWebUI(context, scope)
                    override fun createUIWithParams(context: LynxContext, params: Any?) = HostWebUI(context, scope)
                },
                object : Behavior("video", false) {
                    override fun createUI(context: LynxContext) = HostVideoUI(context, scope)
                    override fun createUIWithParams(context: LynxContext, params: Any?) = HostVideoUI(context, scope)
                },
            ))
            registerModule("MiniAppHost", HostCapabilityModule::class.java, scope)
            registerModuleAuthValidator { module, _, _ -> module in permittedModules }
            setTemplateProvider(bundle.legacyTemplates)
            setTemplateResourceFetcher(bundle.templates)
            setGenericResourceFetcher(bundle.generic)
            setMediaResourceFetcher(bundle.media)
        }
        val view = builder.build(this)
        createdLynxView = true
        lynxView = view
        scope.lynxView = view
        publishTheme()
        view.setImageInterceptor(bundle.images)
        view.setAsyncImageInterceptor(bundle.images)
        view.addLynxViewClient(object : LynxViewClient() {
            override fun onFirstScreen() {
                view.post {
                    if (isFinishing || isDestroyed || lynxView !== view || pageReady) return@post
                    pageReady = true
                    SlotProcess.ready(this@HostMiniappActivity, appId)
                    restoreAppCompanion?.invoke()
                    if (!development && intent.getStringExtra("recentGame") == null) {
                        visit?.start(HostAgentStore(applicationContext, userId, appId, releaseId))
                    } else if (!development && !resumeRequested) {
                        resumeRequested = true
                        agentEvent("hostAgentControl","resume")
                    }
                    stopLoading()
                    publishTheme()
                    // Cover a hide/show that happened while the page was still loading.
                    pendingVisibility?.let(::sendVisibility)
                    pendingVisibility = null
                    updateChrome(name, kind) {
                        HostGameMenu(this@HostMiniappActivity, info, avatar, scope.unrestrictedNetwork,
                            permissions = { scope.showPermissions() },
                            companionSettings = appCompanion).show()
                    }
                    status.visibility = View.GONE
                    status.removeAllViews()
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        view.alpha=0f
                        view.animate().alpha(1f).setDuration(120).start()
                    }
                }
            }

            override fun onReceivedError(error: com.lynx.tasm.LynxError) {
                val code = error.errorCode
                val fatal = error.isFatal
                view.post {
                    if (lynxView !== view || isFinishing || isDestroyed) return@post
                    MiniDiagnostics.record(this@HostMiniappActivity, appId, "lynx", code, fatal)
                    if (fatal) pageLoadFailed()
                }
            }

            override fun onLoadFailed(message: String?) {
                view.post {
                    if (!isFinishing && !isDestroyed && lynxView === view && !pageReady) {
                        MiniDiagnostics.record(this@HostMiniappActivity, appId, "load")
                        pageLoadFailed()
                    }
                }
            }
        })
        body.addView(view, 0, FrameLayout.LayoutParams(-1, -1))
        avatar = route.avatarOwner(page)?.let { owner ->
            mountGameAvatar(body, "lynx:$owner:$appId", owner, index = 1)
        }
        scope.avatar = avatar
        main.postDelayed(startupTimeout, 30_000L)
        view.renderTemplateUrl(BundleResources.entrypoint, emptyMap<String, Any>())
        if (lynxView === view) {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onEnterForeground()
            else view.onEnterBackground()
        }
    }

    @Suppress("DEPRECATION")
    private fun updateChrome(name: String, kind: HostAppKind, more: (() -> Unit)? = null) {
        chromeName = name
        chromeKind = kind
        chromeMore = more
        val isGame = kind == HostAppKind.GAME
        buddy = null
        chromeHost.removeAllViews()
        val overlay = more != null && customNavigation
        val height = dp(GAME_BAR_DP)
        val divider = !overlay && more != null && !isGame && barBackground==null
        body.layoutParams = (body.layoutParams as FrameLayout.LayoutParams).apply {
            topMargin = if (overlay) 0 else height + if (divider) dp(1) else 0
        }
        if (!overlay || showMenu || agentLabel != null || companionReply.isNotEmpty()) {
            chromeHost.addView(chrome(name, kind, more), LinearLayout.LayoutParams(-1, height))
        }
        if (more == null) {
            window.statusBarColor = splashPaper
            window.navigationBarColor = splashPaper
            WindowCompat.getInsetsController(window, chromeHost).apply {
                isAppearanceLightStatusBars = !theme.night
                isAppearanceLightNavigationBars = !theme.night
            }
        } else {
            if (divider) chromeHost.addView(theme.divider(), LinearLayout.LayoutParams(-1, dp(1)))
            theme.applySystemBars(chromeHost,background=barBackground ?: theme.surface)
            barInk?.let { ink ->
                WindowCompat.getInsetsController(window,chromeHost).apply {
                    isAppearanceLightStatusBars=ink==android.graphics.Color.BLACK
                    isAppearanceLightNavigationBars=ink==android.graphics.Color.BLACK
                }
            }
            if (isGame || immersiveGame) applyGameStatusBar(chromeHost)
            enterImmersiveGame()
        }
    }

    private fun enterImmersiveGame() {
        if (!immersiveGame || chromeMore == null) return
        gameSystemBars(chromeHost)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveGame()
    }

    private fun showLoading() {
        renderStatus = ::showLoading
        val splash = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ImageView(this@HostMiniappActivity).apply {
                setImageResource(R.mipmap.ic_launcher)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(52), dp(52)))
            addView(loadingRing(), LinearLayout.LayoutParams(dp(22), dp(22)).apply { topMargin = dp(14) })
            addView(theme.text(14f, splashMuted).apply {
                loadingTitle = this
                text = loading.message
                gravity = Gravity.CENTER
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) })
            addView(ProgressBar(this@HostMiniappActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                loadingBar = this
                max = 100
                progressTintList = ColorStateList.valueOf(splashAccent)
                progressBackgroundTintList = ColorStateList.valueOf(theme.withAlpha(splashInk, .18f))
                contentDescription = tr(R.string.host_download_progress)
            }, LinearLayout.LayoutParams(dp(240), dp(6)).apply { topMargin = dp(16) })
            addView(theme.text(14f, splashMuted).apply {
                loadingDetails = this
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        }
        showStatus(splash)
        updateLoading()
        main.removeCallbacks(loadingTick)
        main.postDelayed(loadingTick, 500L)
    }

    private fun updateLoading() {
        if (loadingTitle?.text?.toString() != loading.message) loadingTitle?.text = loading.message
        loadingDetails?.text = loading.details(SystemClock.elapsedRealtime())
        loadingBar?.apply {
            visibility = if (loading.total > 0L) View.VISIBLE else View.GONE
            if (loading.total > 0L) progress = (loading.loaded * 100 / loading.total).coerceIn(0, 100).toInt()
        }
    }

    private fun stopLoading() {
        main.removeCallbacks(loadingTick)
        main.removeCallbacks(startupTimeout)
        loadingTitle = null
        loadingDetails = null
        loadingBar = null
    }

    private fun showFailure(message: String, actionLabel: String? = null, action: (() -> Unit)? = null) {
        openingId?.let { HostRuntimeRegistry.shared.fail(it, "verification_failed") }
        SlotProcess.failed(this)
        stopLoading()
        renderStatus = { showFailure(message, actionLabel, action) }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            decorateStatusCard(this)
            addView(theme.body(message).apply {
                gravity = Gravity.CENTER
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, LinearLayout.LayoutParams(-2, -2))
            if (actionLabel != null) {
                addView(theme.button(actionLabel, primary = true).apply {
                    setOnClickListener { action?.invoke() }
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
            }
        }
        showStatus(card)
    }

    private fun decorateStatusCard(card: LinearLayout) {
        card.background = theme.rounded(theme.surfaceContainer, 13f, theme.outline)
        card.setPadding(dp(17), dp(14), dp(17), dp(14))
    }

    private fun showStatus(card: View) {
        status.removeAllViews()
        status.addView(card, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        status.visibility = View.VISIBLE
    }

    private fun loadingRing(): View = object : View(this) {
        private val stroke = dp(2).toFloat()
        private val track get() = theme.withAlpha(splashInk, .18f)
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
        }
        private val spin = ObjectAnimator.ofFloat(this, View.ROTATION, 0f, 360f).apply {
            duration = 800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
        }

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        override fun onDraw(canvas: Canvas) {
            val inset = stroke / 2f
            pen.color = track
            canvas.drawCircle(width / 2f, height / 2f, width / 2f - inset, pen)
            pen.color = splashAccent
            canvas.drawArc(inset, inset, width - inset, height - inset, 225f, 90f, false, pen)
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility == VISIBLE && !spin.isStarted) spin.start()
            if (visibility != VISIBLE) spin.cancel()
        }

        override fun onDetachedFromWindow() {
            spin.cancel()
            super.onDetachedFromWindow()
        }
    }

    private fun consumeLaunch(): Boolean {
        val ticket = intent.getStringExtra("ticket") ?: return false
        if (!ticket.startsWith("host-launch-") || !TICKET.matches(ticket)) return false
        val file = File(cacheDir, ticket)
        return System.currentTimeMillis() - file.lastModified() in 0L..90_000L && file.delete()
    }

    override fun onResume() {
        super.onResume()
        notifyServiceVisibility(true)
        refreshTheme()
        publishMotion()
        backPending=false
        main.removeCallbacks(backFallback)
        lynxView?.let {
            it.removeCallbacks(resendHidden)
            it.removeCallbacks(suspendRender)
        }
        enterImmersiveGame()
        agentContext?.setForeground(true)
        capabilities?.resumeMedia()
        restoreAppCompanion?.let { main.post(it) }
        lynxView?.onEnterForeground()
        publishVisibility(VISIBILITY_VISIBLE)
    }

    override fun onPause() {
        visit?.flush()
        agentContext?.setForeground(false)
        capabilities?.pauseAgent()
        capabilities?.stopCompanion()
        notifyServiceVisibility(false)
        capabilities?.pauseMedia()
        // Tell the page before Lynx freezes timers so a game loop can stop deterministically.
        publishVisibility(VISIBILITY_HIDDEN)
        lynxView?.let {
            it.removeCallbacks(resendHidden)
            it.postDelayed(resendHidden, 90L)
            it.removeCallbacks(suspendRender)
            it.postDelayed(suspendRender, 220L)
        }
        super.onPause()
    }

    /**
     * Sends [HOST_VISIBILITY_EVENT] once the page can listen. Until the first screen the
     * state is queued so a launch that backgrounds early still starts paused.
     */
    private fun publishVisibility(state: String) {
        if (!pageReady) {
            pendingVisibility = state
            return
        }
        sendVisibility(state)
    }

    internal fun agentEvent(event: String, payload: String) {
        lynxView?.sendGlobalEvent(event, JavaOnlyArray.of(payload))
    }

    private var restoreAppCompanion: (() -> Unit)? = null
    private var appCompanion: (() -> Unit)? = null
    private var buddy: TextView? = null
    private var configuringBuddy = false
    private fun refreshBuddy() {
        buddy?.showCompanionState(capabilities?.watch?.enabled == true || agentContext?.boundCharacter != null, configuringBuddy)
    }
    private fun configureAppCompanion(scope: HostCapabilitySession) {
        if (scope !== capabilities || configuringBuddy || !pageReady || isFinishing || isDestroyed) return
        scope.watch?.takeIf { it.registered }?.let { it.configure(); return }
        configuringBuddy = true
        refreshBuddy()
        scope.companionRequest("start","") { args ->
            if (scope !== capabilities) return@companionRequest
            configuringBuddy = false
            refreshBuddy()
            val result = runCatching { JSONObject(args.firstOrNull() as String) }.getOrNull()
            if (result?.optBoolean("ok") != true && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                val code = result?.optJSONObject("error")?.optString("code")
                if (code in listOf("busy","character_unavailable","unavailable","inactive"))
                    android.widget.Toast.makeText(this,"陪玩暂不可用，请稍后重试",android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private var companionReply = ""
    internal fun showCompanionReply(text: String) {
        if (companionReply == text) return
        companionReply = text
        if (!isDestroyed && ::chromeHost.isInitialized) updateChrome(chromeName, chromeKind, chromeMore)
    }

    private var agentLabel: String? = null
    private var agentMenu: (() -> Unit)? = null
    internal fun agentStatus(label: String?, menu: (() -> Unit)?) {
        agentLabel = label
        agentMenu = menu
        if (!isDestroyed && ::chromeHost.isInitialized) updateChrome(chromeName,chromeKind,chromeMore)
    }

    private fun sendVisibility(state: String) {
        lynxView?.sendGlobalEvent(HOST_VISIBILITY_EVENT, JavaOnlyArray.of(state))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshTheme()
    }

    @Suppress("DEPRECATION")
    private fun refreshTheme() {
        if (!::body.isInitialized) return
        val mode = HostEnvironment.theme(this)
        if (lastTheme == mode) return
        val configuration = Configuration(resources.configuration)
        configuration.uiMode = (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (mode == "dark") Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        resources.updateConfiguration(configuration, resources.displayMetrics)
        theme = HostTheme(this)
        body.setBackgroundColor(theme.surface)
        status.setBackgroundColor(splashPaper)
        updateChrome(chromeName, chromeKind, chromeMore)
        if (status.visibility == View.VISIBLE) renderStatus?.invoke()
        publishTheme()
    }

    private fun publishTheme() {
        val mode = HostEnvironment.theme(this)
        lastTheme = mode
        publishMotion()
        if (pageReady) lynxView?.sendGlobalEvent("hostThemeChanged", JavaOnlyArray.of(mode))
    }

    private fun publishMotion() {
        val reduced=!ValueAnimator.areAnimatorsEnabled()
        lynxView?.updateGlobalProps(mapOf<String, Any>(
            "theme" to HostEnvironment.theme(this), "reducedMotion" to reduced,
            "agentContextPullV1" to (capabilities != null && BuildConfig.DEBUG),
            "authV1" to (capabilities != null),
            "taskRestore" to intent.getBooleanExtra("taskRestore",false),
            "safeAreaBottom" to safeAreaBottom,
        ))
        if (pageReady && lastReducedMotion!=reduced) lynxView?.sendGlobalEvent("hostMotionChanged",JavaOnlyArray.of(reduced))
        lastReducedMotion=reduced
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if(presented) overridePendingTransition(if(ValueAnimator.areAnimatorsEnabled()) R.anim.host_miniapp_hold else 0,
            if(ValueAnimator.areAnimatorsEnabled()) R.anim.host_miniapp_exit else 0)
    }

    private fun pageLoadFailed() {
        destroyPage()
        showFailure(tr(R.string.host_page_failed), tr(R.string.host_retry_alt), ::retry)
    }

    private fun notifyServiceVisibility(visible: Boolean) {
        val scope = capabilities?.serviceScope ?: return
        runCatching {
            HostServiceBroker.get(this).onPageVisibility(scope.id, visible)
        }
    }

    override fun onDestroy() {
        openingId?.let { HostRuntimeRegistry.shared.fail(it, "cancelled") }
        verifying = false
        verificationSequence++
        stopLoading()
        main.removeCallbacks(backFallback)
        verifier?.binder?.unlinkToDeath(verifierDeath, 0)
        destroyPage()
        super.onDestroy()
    }

    private fun destroyPage() {
        val view = lynxView
        lynxView = null
        restoreAppCompanion = null
        appCompanion = null
        buddy = null
        configuringBuddy = false
        capabilities?.onCompanionChanged = null
        capabilities?.avatar = null
        avatar?.let { body.removeView(it) }
        avatar = null
        pageReady = false
        unwatchAccount?.invoke()
        unwatchAccount = null
        visit?.flush()
        visit = null
        agentContext?.destroy()
        agentContext = null
        capabilities?.close()
        capabilities = null
        if (view != null) {
            view.removeCallbacks(resendHidden)
            view.removeCallbacks(suspendRender)
            body.removeView(view)
            view.destroy()
        }
        originalHttpService?.let { service ->
            runCatching { LynxServiceCenter.inst().registerService(service) }
        }
        originalHttpService = null
        localImages?.let { service ->
            runCatching { LynxServiceCenter.inst().registerService(service) }
        }
        localImages = null
    }

    private fun agentButton(label: String, ink: Int) = theme.textButton(label).apply {
        textSize = 12f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        setTextColor(ink)
        setOnClickListener { agentMenu?.invoke() }
    }

    private fun chrome(name: String, kind: HostAppKind, more: (() -> Unit)?): View {
        val isGame = kind == HostAppKind.GAME
        val launching = more == null
        val overlay = !launching && customNavigation
        val ink = if (launching) splashInk else barInk ?: if (theme.night || immersiveGame) 0xfffafafa.toInt() else 0xff171717.toInt()
        val menuVisible = launching || showMenu
        fun FrameLayout.addReply() {
            if (agentLabel != null) {
                addView(agentButton("✦", ink).apply { contentDescription = agentLabel },
                    FrameLayout.LayoutParams(dp(GAME_BAR_DP), -1).apply { marginStart = dp(8) })
            }
            addView(CompanionReplySlot(this@HostMiniappActivity).apply { showReply(companionReply) },
                companionSlot(theme).apply {
                    if (agentLabel != null) marginStart = dp(GAME_BAR_DP + 12)
                })
        }
        if (isGame && more != null && menuVisible) {
            return gameBar(theme, more, ::finish, theme.night || immersiveGame,
                if (overlay) android.graphics.Color.TRANSPARENT else GAME_CHROME_SURFACE) {
                if (companionReply.isNotEmpty()) addReply()
                else agentLabel?.let { addView(agentButton(it, ink), FrameLayout.LayoutParams(-1, -1).apply { marginEnd = dp(110) }) }
            }
        }
        return FrameLayout(this).apply {
            setBackgroundColor(when {
                launching -> splashPaper
                overlay -> android.graphics.Color.TRANSPARENT
                isGame -> GAME_CHROME_SURFACE
                else -> barBackground ?: theme.surface
            })
            if (!launching && companionReply.isNotEmpty()) {
                addReply()
            } else if (!launching && agentLabel != null) {
                addView(agentButton(agentLabel.orEmpty(), ink), FrameLayout.LayoutParams(-1,-1).apply { marginEnd = dp(if (menuVisible) 110 else 0) })
            } else if (launching || (!overlay && !isGame)) {
                val combined = !launching && menuVisible && appCompanion != null && BuildConfig.RUNTIME_OVERLAY
                val inset = dp(if (launching) 60 else if (combined) 12 else if (menuVisible) 112 else 12)
                addView(theme.text(17f, if (launching) splashInk else barInk ?: theme.onSurface, bold = true).apply {
                    text = if (launching) name else navigationTitle ?: name
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    ViewCompat.setAccessibilityHeading(this, true)
                }, FrameLayout.LayoutParams(-1, -1).apply { setMargins(inset, 0, if (combined) dp(160) else inset, 0) })
            }
            if (!launching && menuVisible && agentLabel == null) {
                appCompanion?.let { open ->
                    val button = companionButton(open)
                    buddy = button
                    refreshBuddy()
                    addView(button,FrameLayout.LayoutParams(dp(COMPANION_WIDTH_DP),-1,Gravity.START).apply {
                        marginStart = dp(8)
                    })
                }
            }
            if (menuVisible) {
                val actions = hostActionCapsule(theme, kind, if(barInk!=null && !launching) ink==android.graphics.Color.WHITE else theme.night || immersiveGame, ink, more, ::finish)
                addView(actions, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL).apply {
                    marginEnd = dp(8)
                })
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun applyGameStatusBar(root: View) {
        window.statusBarColor = GAME_CHROME_SURFACE
        WindowCompat.getInsetsController(window, root).isAppearanceLightStatusBars = false
    }

    private fun dp(value: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        internal const val RESULT_SIGN_IN = Activity.RESULT_FIRST_USER
        private const val TAG = "WorkBenchMiniapp"
        internal const val VERIFY = 1
        internal const val VERIFIED = 2
        private const val FAILED = 3
        private const val PROGRESS = 4
        private const val LOCAL = 5
        private val progressReports = WeakHashMap<Activity, (DebugBundleVerifier.LoadingProgress) -> Unit>()
        // The existing native ticket is one-shot. Never put session identity in an Intent.
        private val openingTickets = mutableMapOf<String, String>()

        internal fun progressReporter(activity: Activity): (DebugBundleVerifier.LoadingProgress) -> Unit =
            progressReports[activity] ?: {}
        private val UUID = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val TICKET = Regex("[A-Za-z0-9.-]{1,120}")
        private const val MAX_AGENT_TOKEN_CHARS = 8192
        private const val HOST_VISIBILITY_EVENT = "hostVisibility"
        private const val VISIBILITY_VISIBLE = "visible"
        private const val VISIBILITY_HIDDEN = "hidden"
        private val GAME_CHROME_SURFACE = 0xff101418.toInt()
        private val permittedModules = setOf("MiniAppHost", "LynxUIMethodModule", "LynxTextInfoModule",
            "LynxAccessibilityModule", "LynxResourceModule", "LynxExposureModule", "IntersectionObserverModule", "LynxSetModule")
        private var originalImageService: ILynxImageService? = null

        private fun installScopedImages(bundle: BundleResources) {
            val services = LynxServiceCenter.inst()
            val original = originalImageService ?: services.getService(ILynxImageService::class.java)
                ?.also { originalImageService = it }
                ?: return
            services.registerService(ScopedImages(original, bundle))
        }

        internal fun verifiedBundle(result: LaunchResult.Ready) = Bundle().apply {
            val release = result.release
            putString("app", release.appId)
            putString("release", release.releaseId)
            putString("build", release.buildId)
            putString("playerDigest", release.playerDigest)
            putBoolean("mediaSession", release.mediaSession)
            putString("agentConfig", release.agentConfig.toJson().toString())
            release.miniGame?.let { putString("miniGame", it.encode()) }
            putString("builtAt", release.builtAt)
            putString("versionName", release.versionName)
            putString("publishedAt", release.publishedAt)
            putString("user", result.userId)
            putString("name", release.name)
            putString("kind", release.kind.wire)
            putBoolean("customNavigation", release.navigation.custom)
            putBoolean("showMenu", release.navigation.showMenu)
            putBoolean("immersiveGame", release.navigation.immersiveGame)
            putString("navigationTitle", release.navigation.title)
            putString("navigationBackground",release.navigation.background)
            putString("navigationTextStyle",release.navigation.textStyle)
            // Only the native container receives this access token; it never rotates it.
            if (!release.development && release.miniGame == null) putString("agentToken", result.accessToken)
            putBoolean("development", release.development)
            putBoolean("unrestrictedNetwork", release.unrestrictedNetwork)
            putStringArrayList("paths", ArrayList(release.paths))
            putStringArrayList("network", ArrayList(release.networkHosts))
            putBoolean("storage", release.storage)
            putBoolean("bluetooth", release.bluetooth)
            putInt("manifestVersion", release.manifestVersion)
            putString("serviceDependencies", release.serviceDependenciesJson)
            putString("serviceDependenciesDigest", release.serviceDependenciesDigest)
            putInt("minHostServiceProtocol", release.minHostServiceProtocol)
        }

        internal fun launchIntent(
            activity: Activity, name: String, kind: HostAppKind,
            recentGame: String? = null,
            update: Boolean = false,
            isolated: Boolean = true,
            verify: ((LaunchResult) -> Unit) -> Unit,
        ): Intent {
            val ticket = File.createTempFile("host-launch-", ".ticket", activity.cacheDir)
            HostRuntimeRegistry.shared.launchingId?.let { id ->
                openingTickets[ticket.name] = id
                Handler(Looper.getMainLooper()).postDelayed({ openingTickets.remove(ticket.name) }, 90_000L)
            }
            val endpoint = Messenger(Handler(Looper.getMainLooper()) { request ->
                if (request.what == VERIFY && request.sendingUid == Process.myUid()) {
                    val reply = request.replyTo
                    if (reply != null) {
                        // The resolver captures this attempt's reporter. This also works
                        // when the existing account/voice UI is preserved from an older APK.
                        val report: (DebugBundleVerifier.LoadingProgress) -> Unit = { progress ->
                            try {
                                reply.send(Message.obtain().apply {
                                    what = PROGRESS
                                    data = Bundle().apply {
                                        putString("message", progress.message)
                                        putLong("loaded", progress.loaded)
                                        putLong("total", progress.total)
                                    }
                                })
                            } catch (_: RemoteException) {
                                // The loading page has already been closed.
                            }
                        }
                        progressReports[activity] = report
                        verify { result ->
                            if (progressReports[activity] === report) {
                                progressReports.remove(activity)
                            }
                            val response = Message.obtain()
                            response.data = when (result) {
                                is LaunchResult.Local -> Bundle().apply {
                                    response.what = LOCAL
                                    putString("user", result.user)
                                    putString("digest", result.digest)
                                    putStringArrayList("paths", result.paths)
                                }
                                is LaunchResult.Ready -> {
                                    response.what = VERIFIED
                                    verifiedBundle(result)
                                }
                                is LaunchResult.Failed -> Bundle().apply {
                                    response.what = FAILED
                                    putString("message", result.message)
                                    putBoolean("retry", result.retry)
                                    putBoolean("signIn", result.signIn)
                                }
                            }
                            try {
                                reply.send(response)
                            } catch (_: RemoteException) {
                                // The miniapp process is gone.
                            }
                        }
                    }
                }
                true
            })
            return Intent(activity, HostMiniappActivity::class.java).apply {
                putExtra("dispatchSlots", isolated || !BuildConfig.DEBUG)
                putExtra("update", update)
                putExtra("ticket", ticket.name)
                putExtra("recentGame",recentGame)
                putExtra("name", name)
                putExtra("kind", kind.wire)
                putExtras(Bundle().apply { putBinder("verifier", endpoint.binder) })
            }
        }
    }

    internal sealed interface LaunchResult {
        data class Local(val user: String, val digest: String, val paths: ArrayList<String>) : LaunchResult

        data class Ready(
            val release: DebugBundleVerifier.VerifiedRelease, val userId: String, val accessToken: String,
        ) : LaunchResult

        data class Failed(val message: String, val retry: Boolean = true, val signIn: Boolean = false) : LaunchResult
    }
}

/** All relative resources remain inside the verified release directory; its synthetic origin is never fetched. */
private class BundleResources(private val root: File, private val verified: Set<String>,
    private val scope: HostCapabilitySession?) {
    private val rootPrefix = root.absolutePath + "/"
    private fun file(raw: String): File {
        val resolved = base.resolve(raw) ?: throw IOException("Invalid resource URL")
        if (resolved.scheme != base.scheme || resolved.host != base.host || resolved.port != base.port ||
            resolved.encodedQuery != null || resolved.encodedFragment != null || resolved.username.isNotEmpty() ||
            resolved.password.isNotEmpty()) throw IOException("Resource is outside the release")
        val path = resolved.pathSegments.joinToString("/")
        if (path !in verified) throw IOException("Resource was not verified")
        return File(root, path).also { if (!it.isFile) throw IOException("Verified resource is missing") }
    }

    fun allowsImage(raw: String): Boolean {
        if (runCatching { scope?.ownsImageFile(raw) == true }.getOrDefault(false)) return true
        if (raw.startsWith("data:image/")) {
            return raw.length <= 524_288 &&
                imageDataPrefixes.any { raw.startsWith(it) }
        }
        val uri = Uri.parse(raw)
        if (uri.scheme != "file" || !uri.authority.isNullOrEmpty() || uri.query != null || uri.fragment != null) return false
        val path = uri.path ?: return false
        return path.startsWith(rootPrefix) && path.substring(rootPrefix.length) in verified
    }

    private fun image(raw: String): String {
        if (raw.startsWith("phub-image:")) {
            return runCatching { scope?.resolveImage(raw)?.let { Uri.fromFile(it).toString() } }
                .getOrNull() ?: "about:blank"
        }
        if (allowsImage(raw)) return raw
        return try { Uri.fromFile(file(raw)).toString() }
            catch (_: IOException) { "about:blank" }
    }

    val images = object : ImageInterceptor {
        override fun shouldRedirectImageUrl(url: String) = image(url)
        override fun loadImage(context: Context, cacheKey: String?, src: String?, width: Float, height: Float,
            transformer: Transformer?, handler: ImageInterceptor.CompletionHandler) = handler.imageLoadCompletion(null, null)
    }

    val legacyTemplates = object : AbsTemplateProvider() {
        override fun loadTemplate(url: String, callback: Callback) {
            try { callback.onSuccess(file(url).readBytes()) }
            catch (_: IOException) { callback.onFailed("无法读取已校验资源") }
        }
    }

    val templates = object : LynxTemplateResourceFetcher() {
        override fun fetchTemplate(request: LynxResourceRequest, callback: LynxResourceCallback<TemplateProviderResult>) =
            respond(callback) { TemplateProviderResult.fromBinary(file(request.url).readBytes()) }
        override fun fetchSSRData(request: LynxResourceRequest, callback: LynxResourceCallback<ByteArray>) =
            respond(callback) { file(request.url).readBytes() }
    }

    val generic = object : LynxGenericResourceFetcher() {
        override fun fetchResource(request: LynxResourceRequest, callback: LynxResourceCallback<ByteArray>) =
            respond(callback) { file(request.url).readBytes() }
        override fun fetchResourcePath(request: LynxResourceRequest, callback: LynxResourceCallback<String>) =
            respond(callback) { file(request.url).absolutePath }
    }

    val media = object : LynxMediaResourceFetcher() {
        override fun shouldRedirectUrl(request: LynxResourceRequest) = image(request.url)
    }

    private inline fun <T> respond(callback: LynxResourceCallback<T>, load: () -> T) {
        val data = try {
            load()
        } catch (error: IOException) {
            // Lynx 3.9 exposes a raw Java failure factory; failed responses carry no payload.
            @Suppress("UNCHECKED_CAST")
            callback.onResponse(LynxResourceResponse.onFailed(error) as LynxResourceResponse<T>)
            return
        }
        callback.onResponse(LynxResourceResponse.onSuccess(data))
    }

    companion object {
        const val entrypoint = "https://release.workbench.invalid/main.lynx.bundle"
        private val base = entrypoint.toHttpUrl()
        private val imageDataPrefixes = arrayOf("data:image/png;base64,", "data:image/jpeg;base64,",
            "data:image/gif;base64,", "data:image/webp;base64,")
    }
}

/** Intercept the final image service too: a miniapp can opt out of URL redirection. */
private class ScopedImages(
    private val original: ILynxImageService,
    private val bundle: BundleResources,
) : ILynxImageService by original {
    override fun fetchImage(imageRequestInfo: ImageRequestInfo, loadListener: ImageLoadListener,
        animationListener: AnimationListener?, context: Context) {
        if (bundle.allowsImage(imageRequestInfo.url)) original.fetchImage(imageRequestInfo, loadListener, animationListener, context)
        else denied(loadListener)
    }

    override fun decodeImage(imageRequestInfo: ImageRequestInfo, listener: ImageLoadListener) {
        if (bundle.allowsImage(imageRequestInfo.url)) original.decodeImage(imageRequestInfo, listener)
        else denied(listener)
    }

    override fun prefetchImage(uri: String, callerContext: Any?, params: Map<String, Any>?) {
        if (bundle.allowsImage(uri)) original.prefetchImage(uri, callerContext, params)
    }

    override fun prefetchImage(uri: String, callerContext: Any?, params: Map<String, Any>?, loadListener: ImageLoadListener?) {
        if (bundle.allowsImage(uri)) original.prefetchImage(uri, callerContext, params, loadListener)
        else if (loadListener != null) denied(loadListener)
    }

    override fun canParseUrl(url: String): Boolean = bundle.allowsImage(url) && original.canParseUrl(url)

    private fun denied(listener: ImageLoadListener) = listener.onFailure(-1, IOException("资源不在已校验发布中"))
}


internal fun Activity.hostActionCapsule(
    theme: HostTheme, kind: HostAppKind, dark: Boolean, ink: Int,
    more: (() -> Unit)?, onClose: () -> Unit,
): LinearLayout {
    val ripple = theme.withAlpha(ink, 0.10f)
    return LinearLayout(this@hostActionCapsule).apply {
        gravity = Gravity.CENTER_VERTICAL
        if (more != null) {
            post { if (isAttachedToWindow) RuntimeOverlay.find(this@hostActionCapsule)?.buttons(this, more, onClose) }
            background = InsetDrawable(GradientDrawable().apply {
                cornerRadius = theme.dp(18).toFloat()
                setColor(if (dark) 0xb3222222.toInt() else 0xbfffffff.toInt())
                setStroke(theme.dp(1), theme.withAlpha(ink, 0.12f))
            }, theme.dp(2), theme.dp(8), theme.dp(2), theme.dp(8))
            addView(this@hostActionCapsule.capsuleAction(theme, getString(R.string.host_more_info), false, ink, ripple, more), LinearLayout.LayoutParams(theme.dp(48), theme.dp(48)))
            addView(View(this@hostActionCapsule).apply {
                setBackgroundColor(theme.withAlpha(ink, 0.15f))
            }, LinearLayout.LayoutParams(theme.dp(1), theme.dp(16)))
        }
        addView(this@hostActionCapsule.capsuleAction(theme, getString(R.string.host_close_app, kind.label), true, ink, ripple, onClose),
            LinearLayout.LayoutParams(theme.dp(48), theme.dp(48)))
    }
}

private fun Activity.capsuleAction(theme: HostTheme, label: String, close: Boolean, ink: Int, ripple: Int, click: () -> Unit) = ImageButton(this).apply {
    contentDescription = label
    setPadding(theme.dp(14), theme.dp(14), theme.dp(14), theme.dp(14))
    setImageDrawable(object : Drawable() {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink }
        override fun draw(canvas: Canvas) {
            val x = bounds.exactCenterX()
            val y = bounds.exactCenterY()
            if (close) {
                pen.style = Paint.Style.STROKE
                pen.strokeWidth = bounds.width() * .10f
                canvas.drawCircle(x, y, bounds.width() * .39f, pen)
                pen.style = Paint.Style.FILL
                canvas.drawCircle(x, y, bounds.width() * .15f, pen)
            } else {
                val spacing = bounds.width() * .30f
                val radius = bounds.width() * .085f
                canvas.drawCircle(x - spacing, y, radius, pen)
                canvas.drawCircle(x, y, radius, pen)
                canvas.drawCircle(x + spacing, y, radius, pen)
            }
        }
        override fun setAlpha(alpha: Int) { pen.alpha = alpha }
        override fun setColorFilter(filter: android.graphics.ColorFilter?) { pen.colorFilter = filter }
        @Suppress("DEPRECATION") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    })
    scaleType = android.widget.ImageView.ScaleType.FIT_XY
    background = RippleDrawable(ColorStateList.valueOf(ripple), null,
        android.graphics.drawable.ColorDrawable(0xffffffff.toInt()))
    setOnClickListener { click() }
}
