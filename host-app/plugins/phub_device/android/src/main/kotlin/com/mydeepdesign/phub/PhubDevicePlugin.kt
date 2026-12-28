package com.mydeepdesign.phub

internal class PhubDevicePlugin(business: BusinessChannel) : HostFeaturePlugin("device", business) {
    override fun accepts(method: String, page: String?) =
        method == "hostManagement"
}
