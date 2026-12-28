package com.mydeepdesign.phub

internal class PhubAgentPlugin(business: BusinessChannel) : HostFeaturePlugin("agent", business) {
    override fun accepts(method: String, page: String?) =
        method == "hostRoles" || (method == "hostSettings" && page in setOf("profile.model", "profile.lexicon", "profile.api"))
}
