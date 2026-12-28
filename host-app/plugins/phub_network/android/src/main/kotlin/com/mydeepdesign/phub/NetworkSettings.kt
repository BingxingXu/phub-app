package com.mydeepdesign.phub

internal fun networkSettings(activity: HostFlutterActivity, action: String, args: Map<*, *>): Map<String, Any?> {
    val system = HostNetworkSettings.systemAddress(activity)
    var tested: Boolean? = null
    if (action == "save" || action == "test") {
        val address = (args["address"] as? String ?: throw BusinessFailure("invalid")).trim()
        val config = HostNetworkProxy(true, address.ifBlank { system })
        if (action == "test") {
            require(config.available)
            tested = HostNetworkSettings.test(config)
        } else {
            val enabled = args["enabled"] as? Boolean ?: throw BusinessFailure("invalid")
            require(config.available || (!enabled && address.isBlank()))
            HostNetworkSettings.save(activity, enabled, address)
        }
    } else require(action == "read")
    val value = HostNetworkSettings.current(activity)
    return mapOf("enabled" to value.enabled, "address" to HostNetworkSettings.manual(activity),
        "available" to value.available, "system" to system, "canTest" to (hostClientConfig.releaseOrigin != null),
        "tested" to tested)
}
