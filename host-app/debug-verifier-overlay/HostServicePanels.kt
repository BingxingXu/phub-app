package __PACKAGE__

import android.app.Activity
import android.os.Build
import okhttp3.HttpUrl
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native host sheets for MiniService control and install. Both adapters are wired at the
 * composition root; the broker itself only knows the Android-free hook interfaces.
 *
 * A JS call can request control or an install, but the user must act in these sheets first.
 */

/** Shows app name, device and the current controller before granting an exclusive lease. */
internal class HostControlSheetConfirmation(
    private val activityProvider: () -> Activity?,
) : HostControlConfirmation {
    override fun requestConfirmation(
        request: ControlConfirmationRequest,
        callback: (Boolean) -> Unit,
    ) {
        val activity = activityProvider()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            callback(false)
            return
        }
        activity.runOnUiThread {
            val settled = AtomicBoolean(false)
            fun finish(granted: Boolean) {
                if (settled.compareAndSet(false, true)) callback(granted)
            }
            val theme = HostTheme(activity)
            val sheet = HostSheet(
                activity,
                theme,
                tr(R.string.host_servicepanels_allow_device_control),
                tr(R.string.host_servicepanels_this_app_requests_exclusive_control),
            )
            sheet.section(tr(R.string.host_mini_app), topMarginDp = 0)
            theme.addRow(sheet.body, theme.body(request.appName?.takeIf { it.isNotBlank() } ?: request.appId))
            theme.addRow(sheet.body, theme.caption(tr(R.string.host_servicepanels_app_id, request.appId)), 4)
            sheet.section(tr(R.string.host_devices))
            theme.addRow(sheet.body, theme.body(deviceLabel(request.deviceId, request.address)))
            sheet.section(tr(R.string.host_servicepanels_current_controller))
            theme.addRow(
                sheet.body,
                theme.body(
                    request.existingControllerAppId?.takeIf { it.isNotBlank() }?.let { tr(R.string.host_servicepanels_app, it) }
                        ?: tr(R.string.host_servicepanels_no_other_app_in_control),
                ),
            )
            sheet.note(tr(R.string.host_servicepanels_only_this_mini_app_can))
            sheet.action(tr(R.string.host_servicepanels_deny)) {
                finish(false)
                sheet.dismiss()
            }
            sheet.action(tr(R.string.host_servicepanels_allow_control), primary = true) {
                finish(true)
                sheet.dismiss()
            }
            sheet.onClosed = { finish(false) }
            try {
                sheet.show()
            } catch (_: Throwable) {
                finish(false)
            }
        }
    }

    private fun deviceLabel(deviceId: String, address: String): String {
        val tail = address.takeLast(5)
        return tr(R.string.host_servicepanels_device, deviceId.take(8), tail)
    }
}

/**
 * Resolves one release, shows the native install sheet and only then calls the installer.
 * The resolve/manifest fetch and the install run on a worker thread; the sheet stays on the
 * activity thread.
 */
internal class HostServiceInstallPanel(
    private val activityProvider: () -> Activity?,
    private val api: HostApiClient?,
    private val token: (String) -> String?,
    private val installer: HostServiceInstaller,
) : HostServiceInstallCoordinator {
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "phub-service-install-panel").apply { isDaemon = true }
    }

    private class Resolved(
        val resolve: HostServiceResolve,
        val manifest: ServiceManifest,
        val accessToken: String,
    )

    override fun requestInstall(
        request: HostServiceInstallRequest,
        callback: (Result<ServiceInstallation>) -> Unit,
    ) {
        val activity = activityProvider()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            callback(Result.failure(HostServiceException("unavailable", tr(R.string.host_servicepanels_page_closed_cannot_show_installer))))
            return
        }
        val settled = AtomicBoolean(false)
        fun finish(result: Result<ServiceInstallation>) {
            if (settled.compareAndSet(false, true)) callback(result)
        }
        activity.runOnUiThread {
            val theme = HostTheme(activity)
            val sheet = HostSheet(
                activity,
                theme,
                tr(R.string.host_servicepanels_install_service),
                tr(R.string.host_servicepanels_installs_locally_without_opening_any),
            )
            val stateNote = theme.caption(tr(R.string.host_servicepanels_looking_up_available_versions)).apply {
                setTextColor(theme.onSurfaceVariant)
            }
            var installButton: android.widget.Button? = null
            var resolved: Resolved? = null
            var installing = false
            sheet.section(tr(R.string.host_services), topMarginDp = 0)
            theme.addRow(
                sheet.body,
                theme.text(17f, bold = true).apply {
                    text = request.appName?.takeIf { it.isNotBlank() } ?: tr(R.string.host_mini_app)
                },
            )
            theme.addRow(sheet.body, theme.caption(tr(R.string.host_servicepanels_service_id, request.serviceId)), 4)
            theme.addRow(sheet.body, theme.caption(tr(R.string.host_servicepanels_versions, request.dependency.versionRange)), 4)
            theme.addRow(sheet.body, stateNote, 12)
            sheet.note(tr(R.string.host_servicepanels_downloaded_files_are_verified_with))
            sheet.action(tr(R.string.host_cancel)) {
                if (!installing) {
                    finish(Result.failure(HostServiceException("cancelled", tr(R.string.host_servicepanels_installation_canceled))))
                }
                sheet.dismiss()
            }
            installButton = sheet.action(tr(R.string.host_servicepanels_install), primary = true) {
                val ready = resolved ?: return@action
                if (installing) return@action
                installing = true
                installButton?.isEnabled = false
                installButton?.alpha = .45f
                stateNote.text = tr(R.string.host_servicepanels_downloading_and_verifying)
                worker.execute {
                    val result = runCatching {
                        if (token(request.accountId) != ready.accessToken) {
                            throw HostServiceException("permission_denied", tr(R.string.host_servicepanels_session_expired_sign_in_again))
                        }
                        installer.install(
                            accountId = request.accountId,
                            manifest = ready.manifest,
                            expectation = ready.resolve.expectation(request.dependency.versionRange),
                            accessToken = ready.accessToken,
                        )
                    }
                    activity.runOnUiThread {
                        if (result.isSuccess) {
                            stateNote.text = tr(R.string.host_servicepanels_installed_v, ready.resolve.version)
                            stateNote.setTextColor(theme.accent)
                            finish(result)
                            sheet.dismiss()
                        } else {
                            installing = false
                            installButton?.isEnabled = true
                            installButton?.alpha = 1f
                            val error = result.exceptionOrNull()
                            stateNote.text = describe(error)
                            stateNote.setTextColor(theme.error)
                        }
                    }
                }
            }
            installButton?.isEnabled = false
            installButton?.alpha = .45f
            sheet.onClosed = {
                if (!settled.get()) {
                    finish(Result.failure(HostServiceException("cancelled", tr(R.string.host_servicepanels_installation_canceled))))
                }
            }
            try {
                sheet.show()
            } catch (error: Throwable) {
                finish(Result.failure(error))
                return@runOnUiThread
            }

            worker.execute {
                val resolvedResult = runCatching {
                    val accessToken = token(request.accountId)?.takeIf { it.isNotBlank() }
                        ?: throw HostServiceException("permission_denied", tr(R.string.host_servicepanels_session_expired_sign_in_again))
                    val client = api ?: throw HostServiceException("unavailable", tr(R.string.host_servicepanels_workbench_unavailable))
                    val resolve = client.resolveService(
                        accessToken = accessToken,
                        serviceId = request.serviceId,
                        versionRange = request.dependency.versionRange,
                        apiVersion = request.dependency.apiVersion,
                    )
                    // Preserve legacy BLE distribution URLs. A missing profile only triggers
                    // negotiation, never direct admission of the unnegotiated manifest.
                    val initial = client.serviceManifest(accessToken, resolve.manifestUrl)
                    val raw = if (org.json.JSONObject(String(initial, Charsets.UTF_8))
                            .optString("deviceProfileFile").isNullOrEmpty()
                    ) client.serviceManifest(accessToken, resolve.manifestUrl, sessionServiceV1 = true) else initial
                    val manifest = HostServiceManifestParser.parse(
                        raw = raw,
                        manifestOrigin = originOf(resolve.manifestUrl),
                        androidApi = Build.VERSION.SDK_INT,
                    )
                    if (manifest.serviceId != request.serviceId || manifest.releaseId != resolve.releaseId) {
                        throw HostServiceException("installation_invalid", tr(R.string.host_servicepanels_service_manifest_mismatch))
                    }
                    Resolved(resolve, manifest, accessToken)
                }
                activity.runOnUiThread {
                    resolvedResult.fold(
                        onSuccess = { ready ->
                            if (settled.get() || !sheet.isShowing) return@fold
                            resolved = ready
                            stateNote.text = tr(R.string.host_servicepanels_available_v_api, ready.resolve.version, ready.resolve.apiVersion)
                            if (ready.manifest.deviceProfileFile.isEmpty()) {
                                stateNote.append("\n" + tr(
                                    R.string.host_session_permissions,
                                    request.dependency.methods.joinToString().ifEmpty { "—" },
                                    request.dependency.events.joinToString().ifEmpty { "—" },
                                ))
                            }
                            stateNote.setTextColor(theme.onSurfaceVariant)
                            installButton?.isEnabled = true
                            installButton?.alpha = 1f
                        },
                        onFailure = { error ->
                            if (settled.get() || !sheet.isShowing) return@fold
                            stateNote.text = describe(error)
                            stateNote.setTextColor(theme.error)
                            finish(Result.failure(error))
                        },
                    )
                }
            }
        }
    }

    private fun describe(error: Throwable?): String = when (error) {
        is HostServiceException -> error.message ?: error.code
        null -> tr(R.string.host_servicepanels_install_failed)
        else -> error.message ?: tr(R.string.host_servicepanels_install_failed)
    }

    private fun originOf(url: HttpUrl): String =
        url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().removeSuffix("/")
}

/** Called on first use of each granted write or business stop in a page generation. */
internal class HostSessionConfirmation(private val activityProvider: () -> Activity?) {
    fun request(
        app: VerifiedAppContext, binding: VerifiedSessionBinding, method: String,
        isCurrent: () -> Boolean, callback: (Boolean) -> Unit,
    ) {
        val activity = activityProvider()
        val service = binding.installation
        val access = service.api.accessFor(method)
        if (activity == null || method !in binding.grant.methods || access !in setOf("control", "stop")) {
            callback(false)
            return
        }
        activity.runOnUiThread {
            val settled = AtomicBoolean()
            fun valid() = !activity.isFinishing && !activity.isDestroyed && activityProvider() === activity &&
                app.accountId == service.accountId && android.os.SystemClock.elapsedRealtime() < binding.grant.expiresAtMs &&
                isCurrent()
            fun finish(allow: Boolean) {
                if (settled.compareAndSet(false, true)) callback(allow && runCatching { valid() }.getOrDefault(false))
            }
            try {
                if (!valid()) return@runOnUiThread finish(false)
                val title = if (access == "stop") R.string.host_session_stop else R.string.host_session_write
                val sheet = HostSheet(activity, HostTheme(activity), tr(title), tr(
                    R.string.host_session_action, app.appName ?: app.appId, app.appId,
                    service.serviceId, service.version, method,
                ))
                sheet.action(tr(R.string.host_servicepanels_deny)) { finish(false); sheet.dismiss() }
                sheet.action(tr(R.string.host_agentexperience_confirm_and_allow), primary = true) {
                    finish(true)
                    sheet.dismiss()
                }
                sheet.onClosed = { finish(false) }
                sheet.show()
            } catch (_: Exception) {
                finish(false)
            }
        }
    }
}
