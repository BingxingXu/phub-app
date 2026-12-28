package com.mydeepdesign.phub

import android.content.Intent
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
                        assertEquals(true, invoke("lexicon", "set", "enabled" to true)["enabled"])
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
            legacy.clearScoped("home:$id")
            if (selection == null) legacy.clearScoped("selection")
            else check(legacy.writeScoped("selection", selection))
            settings.edit().remove("rig-engine-$id").commit()
        }
    }
}
