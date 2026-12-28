package com.mydeepdesign.phub

import org.junit.Assert.assertEquals
import org.junit.Test

class FlutterRoutesTest {
    @Test fun flutterProfilesRequireBothSessionAndClientForAccountChanges() {
        val guest = setOf(
            "profile.account", "profile.api", "profile.appearance", "profile.language", "profile.lexicon",
            "profile.model", "profile.network", "profile.storage", "profile.videos", "profile.voice",
        )
        val restricted = setOf("profile.profile", "profile.redeem", "profile.auth")
        for (signed in listOf(false, true)) for (configured in listOf(false, true)) {
            assertEquals(if (signed && configured) guest + restricted else guest, profileRoutes(signed, configured))
        }
    }
}
