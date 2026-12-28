package __PACKAGE__

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import dev.irisui.inputs.IrisSwitch
import dev.irisui.inputs.IrisTextField
import dev.irisui.buttons.IrisPrimaryButton
import dev.irisui.buttons.IrisTextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request

internal object HostNetworkSettings {
    private lateinit var app: Context
    fun initialize(context: Context) {
        HostLanguage.initialize(context)
        app = context.applicationContext
        val previous = app.getSharedPreferences("miniapp_proxy", Context.MODE_PRIVATE)
        if (!prefs(app).contains("enabled") && previous.contains("enabled")) {
            val address = previous.getString("address", "").orEmpty()
            val available = HostNetworkProxy(true, address.ifBlank { systemAddress(app) }).available
            save(app, previous.getBoolean("enabled", false) && available, address)
        }
        if (previous.contains("enabled")) previous.edit().clear().apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences("app_proxy", Context.MODE_PRIVATE)
    fun manual(context: Context) = prefs(context).getString("address", "").orEmpty()
    fun systemAddress(context: Context): String? {
        val proxy = (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).defaultProxy
            ?: return null
        val host = proxy.host?.takeIf { it.isNotBlank() } ?: return null
        return if (':' in host && !host.startsWith("[")) "[$host]:${proxy.port}" else "$host:${proxy.port}"
    }

    fun current(context: Context): HostNetworkProxy {
        val prefs = prefs(context)
        val enabled = prefs.getBoolean("enabled", false)
        val manual = manual(context)
        return HostNetworkProxy(enabled, if (enabled) manual.ifBlank { systemAddress(context) } else manual)
    }

    fun host() = current(app)

    fun save(context: Context, enabled: Boolean, address: String) {
        prefs(context).edit().putBoolean("enabled", enabled).putString("address", address)
            .apply()
    }

    fun test(config: HostNetworkProxy): Boolean = runCatching {
        val request = hostClientConfig.proxyTestRequest() ?: return false
        val client = config.configure(OkHttpClient.Builder(), Dns.SYSTEM)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(8, TimeUnit.SECONDS).build()
        client.newCall(request)
            .execute().use { it.isSuccessful }
    }.getOrDefault(false)
}

// Resolve on each call. Long-lived clients retain their timeout, TLS and redirect policies.
internal fun OkHttpClient.hostCall(request: Request): okhttp3.Call {
    return HostNetworkSettings.host().newCall(this, request)
}

internal fun URL.hostConnection() = openConnection(HostNetworkSettings.host().requireProxy())
