package __PACKAGE__

import android.content.Context

internal fun rememberServiceName(context: Context, account: String, serviceId: String, name: String,
                                 description: String?, publisher: String?) {
    context.getSharedPreferences("installed-service-info:$account", Context.MODE_PRIVATE)
        .edit().putString("$serviceId.description", description?.take(1024))
        .putString("$serviceId.publisher", publisher?.take(120)).apply()
    context.getSharedPreferences("installed-service-names:$account", Context.MODE_PRIVATE)
        .edit().putString(serviceId, name).apply()
}

/** A null name still represents a binding. Keep device IDs inside the native inventory. */
internal fun linkedServiceNames(context: Context, account: String): Map<String, String?> =
    BindingStore(context.applicationContext).load(account).associate { it.deviceId to it.serviceName }

internal fun installedServiceNames(context: Context, account: String): Map<String, String> {
    val names = BindingStore(context.applicationContext).load(account).mapNotNull { binding ->
        binding.serviceName?.let { binding.serviceId to it }
    }.toMap()
    val installed = context.getSharedPreferences("installed-service-names:$account", Context.MODE_PRIVATE)
    val retired = if (LEGACY_DEVICE_SERVICE_ID.isEmpty()) emptyMap() else
        mapOf(LEGACY_DEVICE_SERVICE_ID to tr(R.string.device_legacy_service_name))
    return retired + names + installed.all.mapNotNull { (id, name) -> (name as? String)?.let { id to it } }
}

/**
 * Account-scoped JSON store for the local device → service binding. No MAC address and no
 * token is stored; the account id is the storage partition, the device/service ids are the
 * only identity values.
 */
internal class BindingStore(context: Context) {
    private val prefs = context.getSharedPreferences("workbench_device_services", Context.MODE_PRIVATE)
    private var loadedAccount: String? = null
    private var cache: List<DeviceServiceBinding> = emptyList()

    @Synchronized
    fun load(accountId: String): List<DeviceServiceBinding> {
        if (loadedAccount != accountId) {
            loadedAccount = accountId
            cache = DeviceServiceBindingCodec.decode(prefs.getString(key(accountId), null))
        }
        return cache
    }

    @Synchronized
    fun put(accountId: String, binding: DeviceServiceBinding) {
        val next = DeviceServiceBindingCodec.upsert(load(accountId), binding)
        cache = next
        prefs.edit().putString(key(accountId), DeviceServiceBindingCodec.encode(next)).apply()
    }

    @Synchronized
    fun remove(accountId: String, deviceId: String) {
        val next = DeviceServiceBindingCodec.remove(load(accountId), deviceId)
        cache = next
        prefs.edit().putString(key(accountId), DeviceServiceBindingCodec.encode(next)).apply()
    }

    @Synchronized
    fun setInstalledVersion(accountId: String, serviceId: String, version: String?) {
        val next = DeviceServiceBindingCodec.setInstalledVersion(load(accountId), serviceId, version)
        cache = next
        prefs.edit().putString(key(accountId), DeviceServiceBindingCodec.encode(next)).apply()
    }

    @Synchronized
    fun clearInstalledVersion(accountId: String, serviceId: String) {
        setInstalledVersion(accountId, serviceId, null)
    }

    private fun key(accountId: String): String = "bindings:$accountId"
}
