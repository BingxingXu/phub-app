package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import dev.ai.elements.core.model.Role
import org.junit.Assert.*
import org.junit.Test


class ChatElementsTest {

    @Test fun mapsMessagesWithoutChangingStoredText() {
        val message = HostChatMessage("assistant", "**你好**", 23L, 7L)
        val partial = message.toElement(true)
        assertEquals(Role.ASSISTANT, partial.role)
        assertEquals(message.content, partial.text)
        assertTrue(partial.isStreaming)
        val saved = message.toElement(false)
        assertEquals(partial.id, saved.id)
        assertEquals(23L, saved.createdAt)
        assertFalse(saved.isStreaming)
        assertEquals(Role.USER, message.copy(role = "user").toElement(false).role)
    }

    @Test fun nativeMessagesAreRestrictedToTheOwningMiniapp() {
        val store = HostChatStore.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val role = HostCharacter("guide", "Guide", "", "", "", "natural", false)
        val account = java.util.UUID.randomUUID().toString()
        val scope = HostChatLimits.scopeForApp("test")
        try {
            store.appendTurn(account, scope, role, "hello", "ok", 1)
            assertEquals(listOf("hello", "ok"), store.history(account, scope, role.id).map { it.content })
            assertTrue(store.history(account, HostChatLimits.scopeForApp("other"), role.id).isEmpty())
            assertTrue(store.history("other-$account", scope, role.id).isEmpty())
            for (invalid in listOf("home", "home:session:test", "")) {
                assertThrows(IllegalArgumentException::class.java) { store.history(account, invalid, role.id) }
                assertThrows(IllegalArgumentException::class.java) { store.appendTurn(account, invalid, role, "q", "a", 3) }
                assertThrows(IllegalArgumentException::class.java) { store.clearThread(account, invalid, role.id) }
            }
        } finally {
            store.clearThread(account, scope, role.id)
        }
    }
}
