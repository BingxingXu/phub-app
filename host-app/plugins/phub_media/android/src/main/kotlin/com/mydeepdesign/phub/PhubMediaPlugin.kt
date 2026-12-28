package com.mydeepdesign.phub

internal class PhubMediaPlugin(business: BusinessChannel) : HostFeaturePlugin("media", business) {
    override fun accepts(method: String, page: String?) =
        method == "hostSettings" && page in setOf("profile.voice", "profile.videos")
}
