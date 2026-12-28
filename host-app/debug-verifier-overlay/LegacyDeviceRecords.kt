package __PACKAGE__

// Historical storage identity only. It never grants access to a device or a service.
internal val LEGACY_DEVICE_SERVICE_ID = BuildConfig.RETIRED_DEVICE_ID

/**
 * Match the retired APK driver only to one byte-identical protocol. A service name is
 * not an identity. This is a display grouping only; grants and bindings stay separate.
 */
internal fun legacyDevicePair(records: List<ServiceInstalledRecord>, retiredId: String = LEGACY_DEVICE_SERVICE_ID): LegacyDevicePair? {
    if (retiredId.isEmpty()) return null
    val legacy = records.singleOrNull { it.serviceId == retiredId } ?: return null
    if (legacy.deviceProfileFile.isEmpty() || legacy.apiDigest.isEmpty() || legacy.profileDigest.isEmpty()) return null
    val market = records.singleOrNull {
        it.accountId == legacy.accountId && it.serviceId != legacy.serviceId &&
            it.apiVersion == legacy.apiVersion && it.apiDigest == legacy.apiDigest &&
            it.deviceProfileFile.isNotEmpty() && it.profileDigest == legacy.profileDigest
    } ?: return null
    return LegacyDevicePair(legacy, market)
}

internal data class LegacyDevicePair(
    val local: ServiceInstalledRecord,
    val market: ServiceInstalledRecord,
)

/** Match the original inventory before filtering, so a corrupt package cannot
 * resolve an ambiguous migration. Only verified matches can suppress another
 * option. Inventory status is a preference, never an authorization decision. */
internal fun <T> devicePairingOptions(
    account: String,
    inventory: List<Pair<ServiceInstalledRecord, Boolean>>,
    retiredId: String = LEGACY_DEVICE_SERVICE_ID,
    verify: (ServiceInstalledRecord) -> Pair<String, T>?,
): Map<String, T> {
    val devices = inventory.filter { (record, _) ->
        record.accountId == account && record.deviceProfileFile.isNotEmpty()
    }
    val pair = legacyDevicePair(devices.map { it.first }, retiredId)
    val matches = devices.mapNotNull { (record, _) ->
        verify(record)?.let { record to it }
    }.toMap()
    if (pair != null && pair.local in matches && pair.market in matches) {
        val enabled = devices.filter { it.second }.map { it.first }
        val hidden = if (pair.local in enabled && pair.market !in enabled) pair.market else pair.local
        return matches.filterKeys { it != hidden }.values.toMap()
    }
    return matches.values.toMap()
}
