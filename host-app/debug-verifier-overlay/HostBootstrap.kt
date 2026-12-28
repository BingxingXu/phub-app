package __PACKAGE__

import android.app.Application
import android.content.Context

internal object HostBootstrap {
    @Volatile var serviceTools: HostServiceToolBridge? = null
        private set

    fun install(application: Application) {
        if (android.os.Process.myUid() != application.applicationInfo.uid) return
        // Composition root for the async MiniService bridge. The real broker is installed
        // here; the provider always resolves it from the caller's context. Native sheets for
        // control and install replace the fail-closed defaults.
        val broker = HostServiceBroker.get(application)
        HostServiceBridge.installProvider { context -> HostServiceBroker.get(context) }
        HostServiceBridge.installDefaultBridge(broker)
        broker.confirmation = HostControlSheetConfirmation { broker.foregroundActivity() }
        val installApi = hostClientConfig.releaseOrigin?.let(::HostApiClient)
        val sessionStore = HostSessionStore(application)
        serviceTools = installApi?.let { api ->
            HostServiceToolBridge(broker.sessionRouter, android.os.SystemClock::elapsedRealtime,
                { sessionStore.load()?.userId }, broker::sessionCurrent) { app, service ->
                val session = sessionStore.load()?.takeIf { it.userId == app.accountId }
                    ?: throw HostServiceException("login_required", tr(R.string.host_device_login))
                api.authorizeServiceTools(session.accessToken, app, service)
            }
        }
        broker.authorizeSession = { app, service, deviceId ->
            val session = sessionStore.load()?.takeIf { it.userId == app.accountId }
                ?: throw HostServiceException("login_required", tr(R.string.host_device_login))
            val api = installApi
                ?: throw HostServiceException(HostServiceErrors.SERVICE_UNAVAILABLE, tr(R.string.host_device_not_configured))
            api.authorizeServiceSession(session.accessToken, app, service, deviceId)
        }
        broker.authorizeSessionService = { app, service ->
            val session = sessionStore.load()
                ?: throw HostServiceException("login_required", tr(R.string.host_device_login))
            HostSessionBinding.requireAccount(app, session.userId)
            val api = installApi ?: throw HostServiceException("unavailable", "service origin unavailable")
            val grant = try {
                api.authorizeSessionService(session.accessToken, app, service) { snapshot ->
                    broker.applyServicePolicy(app.accountId, service.serviceId, snapshot)
                }
            } catch (error: HostApiException) {
                val code = if (error.status == 401 || error.status == 403) "permission_denied" else "unavailable"
                throw HostServiceException(code, "session authorization failed")
            } catch (_: HostNetworkException) {
                throw HostServiceException("unavailable", "session authorization offline")
            }
            HostSessionBinding.requireAccount(app, sessionStore.load()?.userId)
            grant
        }
        broker.installCoordinator = HostServiceInstallPanel(
            activityProvider = { broker.foregroundActivity() },
            api = installApi,
            token = { account -> sessionStore.load()?.takeIf { it.userId == account }?.accessToken },
            installer = broker.installer,
        )
        registerBluetoothReceiver(application, broker)
    }

    /**
     * Bluetooth being turned off must stop every active device instance. The receiver is
     * process-scoped and only reacts to the adapter state broadcast.
     */
    private fun registerBluetoothReceiver(application: Application, broker: HostServiceBroker) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: android.content.Intent?) {
                if (intent?.action != android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED) return
                when (intent.getIntExtra(
                    android.bluetooth.BluetoothAdapter.EXTRA_STATE,
                    android.bluetooth.BluetoothAdapter.ERROR,
                )) {
                    android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF,
                    android.bluetooth.BluetoothAdapter.STATE_OFF,
                    -> broker.onBluetoothOff()
                }
            }
        }
        val filter = android.content.IntentFilter(
            android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED,
        )
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            application.registerReceiver(
                receiver,
                filter,
                android.content.Context.RECEIVER_NOT_EXPORTED,
            )
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            application.registerReceiver(receiver, filter)
        }
    }
}
