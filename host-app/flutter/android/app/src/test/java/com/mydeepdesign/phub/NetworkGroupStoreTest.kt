package com.mydeepdesign.phub

import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NetworkGroupStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private fun open(account: String = "a") = NetworkGroupStore(temp.root, account)
    private fun metadata(app: String, page: String = "", persist: Boolean = true) = JSONObject()
        .put("app", app).put("scope", app).put("persist", persist).put("page", page)
    private fun create(app: String) = open().locked(write = true) { it.issue(it.revision, metadata(app)) }

    @Test fun cannotReuseRevokedHandleOrPendingConfirmationAcrossProcesses() {
        val first = create("app")
        val keep = create("another")
        val pending = open().locked { it.revision }
        assertTrue(open("b").locked { it.ids() }.isEmpty())
        open().locked(write = true) { it.revoke { _, grant -> grant.getString("app") == "app" } }
        val second = create("app")
        assertNotEquals(first, second)
        assertThrows(SecurityException::class.java) {
            open().locked(write = true) { it.requireGrant(first).put("jar", "late") }
        }
        assertThrows(SecurityException::class.java) {
            open().locked(write = true) { it.issue(pending, JSONObject()) }
        }
        open().locked {
            assertEquals(setOf(keep, second), it.ids().toSet())
            assertFalse(it.requireGrant(second).has("jar"))
        }
    }

    @Test fun logoutInvalidatesFirstPromptEvenIfNoGrantWasIssuedYet() {
        val pending = open().locked { it.revision }
        open().locked(write = true) { it.revoke { _, _ -> true } }
        assertThrows(SecurityException::class.java) {
            open().locked(write = true) { it.issue(pending, JSONObject()) }
        }
    }

    @Test fun simultaneousApprovalsShareOnlyDurableGrantsAndCloseCannotRevokeAnotherWindow() {
        val first = open()
        val second = open()
        val revision = first.locked { it.revision }
        val a = first.locked(true) { it.issue(revision, metadata("app", "a")) }
        val b = second.locked(true) { it.issue(revision, metadata("app", "b")) }
        assertEquals(a, b)
        val temporary = first.locked(true) { it.issue(revision, metadata("app", "a", false)) }
        val other = second.locked(true) { it.issue(revision, metadata("app", "b", false)) }
        assertNotEquals(temporary, other)
        first.locked(true) { it.revoke(false) { id, _ -> id == temporary } }
        second.locked {
            assertEquals(revision, it.revision)
            assertEquals(setOf(a, other), it.ids().toSet())
        }
        first.locked(true) { it.revoke { id, _ -> id == a } }
        assertThrows(SecurityException::class.java) { second.locked { it.requireGrant(b) } }
    }

    @Test fun simultaneousWritersDoNotLoseCommittedGrants() {
        val pool = Executors.newFixedThreadPool(3)
        try {
            val ids = (1..12).map { pool.submit<String> { create("app-$it") } }.map { it.get() }
            assertEquals(ids.toSet(), open().locked { it.ids() }.toSet())
            assertEquals(12, ids.distinct().size)
        } finally {
            pool.shutdownNow()
        }
    }
}
