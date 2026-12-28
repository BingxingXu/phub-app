package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AgentStoreTest {
    @Test fun transactionalRecoveryAndHandleRotation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val account = UUID.randomUUID().toString()
        val store = HostAgentStore(context,account,"app","r1")
        val id = store.create(JSONObject(),JSONObject()).getString("handle")
        try {
            assertTrue(runCatching { store.create(JSONObject(),JSONObject()) }.isFailure)
            assertTrue(runCatching {
                store.edit(id) { it.data.put("used",2); throw android.database.sqlite.SQLiteFullException() }
            }.exceptionOrNull() is HostAgentTurnException)
            val reopened = HostAgentStore(context,account,"app","r1")
            assertEquals(0,reopened.edit(id) { it.data.optInt("used") })
            assertTrue(runCatching { HostAgentStore(context,account,"app","r2").resume() }.isFailure)
            assertTrue(runCatching { HostAgentStore(context,account,"another","r1").resume() }.isFailure)
            val rotated = reopened.resume().getString("handle")
            assertNotEquals(id,rotated)
            assertTrue(runCatching { store.edit(id) { it.data.put("late",true) } }.isFailure)
            reopened.abort(rotated)
            assertTrue(runCatching { store.resume() }.isFailure)
        } finally { store.discard() }
    }
}
