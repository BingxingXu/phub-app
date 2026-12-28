package com.mydeepdesign.phub

internal class PhubNetworkPlugin(business: BusinessChannel) : HostFeaturePlugin("network", business) {
    override fun accepts(method: String, page: String?) =
        method == "hostSettings" && page == "profile.network"
}
