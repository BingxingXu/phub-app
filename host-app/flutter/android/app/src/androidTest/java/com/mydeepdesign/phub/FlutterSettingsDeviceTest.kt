package com.mydeepdesign.phub

import android.content.Intent
import android.content.SharedPreferences
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Isolated guest package only. No BLE scan, radio writes, network calls or shared API credentials. */
class FlutterSettingsDeviceTest {
    @Test fun companionRevocationReachesSlotPreferences() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(BuildConfig.DEBUG && app.packageName.endsWith(".minigametest"))
        val access = CompanionAccess(UUID.randomUUID().toString())
        val other = CompanionAccess(UUID.randomUUID().toString())
        val main = app.getSharedPreferences(COMPANION_PREFS, 0)
        val slot = SlotPreferences(app, COMPANION_PREFS)
        val key = access.key("game")
        val otherKey = other.key("game")
        val changed = CountDownLatch(1)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            if (!access.allowed(access.revision(slot))) changed.countDown()
        }
        slot.registerOnSharedPreferenceChangeListener(listener)
        try {
            assertTrue(slot.edit().putString(access.defaultRole, "buddy").putBoolean("$key/enabled", true)
                .putString("$key/engine", "cloud").putLong("$key/grant", 0L)
                .putBoolean("$otherKey/enabled", true).commit())
            val original = access.revision(slot)
            assertTrue(access.allowed(original))
            access.setAllowed(main, false)
            assertTrue("missing policy notification", changed.await(5, TimeUnit.SECONDS))
            assertFalse(slot.contains("$key/enabled"))
            assertFalse(slot.contains("$key/engine"))
            assertFalse(slot.contains("$key/grant"))
            assertTrue(slot.getBoolean("$otherKey/enabled", false))
            assertEquals("buddy", slot.getString(access.defaultRole, null))
            access.setAllowed(main, true)
            assertFalse(access.current(original, access.revision(slot)))
            assertFalse(slot.contains("$key/enabled"))
        } finally {
            slot.unregisterOnSharedPreferenceChangeListener(listener)
            main.edit().remove(access.policy).remove(access.defaultRole).remove("$key/enabled")
                .remove("$key/engine").remove("$key/grant").remove("$otherKey/enabled").commit()
        }
    }

    @Test fun scopedSettingsAndUnissuedHandles() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext
        assumeTrue(BuildConfig.DEBUG && app.packageName == "com.mydeepdesign.phub.community.parity.minigametest")
        val sessions = HostSessionStore(app)
        check(sessions.load() == null && sessions.lastLocalAccountId() == null)
        val intent = Intent(app, HostFlutterActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val activity = inst.startActivitySync(intent) as HostFlutterActivity
        val id = UUID.randomUUID().toString()
        val owner = HostOwner(id, null)
        val legacy = HostSecureStore(app, "phub_model", "phub_model_v1")
        val selection = legacy.readScoped("selection")
        val settings = app.getSharedPreferences("chat-settings", 0)
        try {
            runBlocking {
                withContext(Dispatchers.Main) {
                    var current = true
                    val bridge = FlutterSettings(activity, owner, null) { current }
                    val manager = FlutterManagement(activity, HostOwner.read(activity),
                        BusinessInventory(app, HOST_GUEST, id), { current }, null)
                    suspend fun invoke(page: String, action: String, vararg args: Pair<String, Any>) =
                        bridge.call(mapOf("page" to "profile.$page", "action" to action, *args))
                    suspend fun reject(block: suspend () -> Unit) {
                        try { block(); fail("Unexpectedly accepted an invalid setting or handle") }
                        catch (_: BusinessFailure) {}
                        catch (_: IllegalArgumentException) {}
                    }
                    try {
                        reject { invoke("network", "save", "enabled" to true, "address" to "https://invalid.test/path") }
                        reject { invoke("appearance", "set", "value" to "invalid") }
                        reject { invoke("language", "set", "value" to "unknown") }
                        reject { invoke("videos", "delete", "id" to id) }
                        reject { manager.call(mapOf("page" to "devices", "action" to "detail", "id" to id)) }
                        reject { manager.call(mapOf("page" to "serviceCatalog", "action" to "install", "id" to id)) }
                        reject { manager.call(mapOf("page" to "services", "action" to "uninstall", "id" to id)) }
                        val first = invoke("lexicon", "read")
                        assertEquals(true, first["companionAllowed"])
                        assertEquals(true, first["companionDefault"])
                        val builtin = BuiltinRole.card(app).id
                        assertTrue(builtin in first["companionRoleIds"] as List<*>)
                        assertEquals(builtin, first["companionRole"])
                        reject { invoke("lexicon", "selectCompanion", "id" to "missing") }
                        reject { invoke("lexicon", "selectCompanion", "id" to builtin, "entryId" to "forged") }
                        val selectionResult = invoke("lexicon", "selectCompanion", "id" to builtin)
                        assertEquals(builtin, selectionResult["companionRole"])
                        assertTrue(selectionResult["companionApps"] is List<*>)
                        assertTrue(selectionResult.containsKey("count"))
                        assertEquals(false, invoke("lexicon", "setCompanionAllowed", "allowed" to false)["companionAllowed"])
                        assertEquals(false, invoke("lexicon", "set", "enabled" to true)["companionAllowed"])
                        assertEquals(true, invoke("lexicon", "setCompanionAllowed", "allowed" to true)["enabled"])
                        assertFalse(HostLexiconStore(app, "$id:other").enabled())
                        assertEquals(false, invoke("lexicon", "set", "enabled" to false)["enabled"])
                        val saved = invoke("api", "save", "address" to "https://example.invalid/v1",
                            "model" to "local-fixture", "secret" to id)
                        assertNull(saved["error"])
                        assertEquals(true, saved["enabled"])
                        assertFalse(saved.values.any { it == id })
                        assertEquals("local-fixture", invoke("api", "read")["model"])
                        assertNull(HostCustomModel(activity, "$id:other").saved)
                        assertNull(invoke("api", "clear")["address"])
                        current = false
                        reject { invoke("lexicon", "read") }
                    } finally {
                        manager.dispose()
                        bridge.dispose()
                    }
                }
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
            HostLexiconStore(app, id).setEnabled(false)
            val access = CompanionAccess(id)
            app.getSharedPreferences(COMPANION_PREFS, 0).edit().remove(access.policy).remove(access.defaultRole).commit()
            legacy.clearScoped("home:$id")
            if (selection == null) legacy.clearScoped("selection")
            else check(legacy.writeScoped("selection", selection))
            settings.edit().remove("rig-engine-$id").commit()
        }
    }
}
