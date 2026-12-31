package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class BusinessConversationTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun roleAccessRequiresAnInstalledCardForTheCurrentOwner() {
        val account = UUID.randomUUID().toString()
        val owner = HostOwner(account, account)
        val other = HostOwner(UUID.randomUUID().toString(), null)
        val prefs = app.getSharedPreferences("chat-settings", 0)
        val library = RoleLibrary(app, account)
        val builtin = BuiltinRole.card(app)
        val local = builtin.copy(id = "local:$account")
        fun visible(user: HostOwner) = businessRoles(app, user).map { it.id }
        try {
            library.keepIfMissing(local)
            assertEquals(listOf(builtin.id), visible(owner))
            prefs.edit().putStringSet("roles-$account", setOf(local.id, "unknown")).apply()
            assertEquals(listOf(builtin.id, local.id), visible(owner))
            assertEquals(listOf(builtin.id), visible(other))
            prefs.edit().putStringSet("removed-$account", setOf(local.id)).apply()
            assertEquals(listOf(builtin.id), visible(owner))
        } finally {
            val edit = app.getSharedPreferences("home_role_profiles", 0).edit()
            library.remove(edit, local.id)
            edit.apply()
            prefs.edit().remove("roles-$account").remove("removed-$account").apply()
        }
    }
}
