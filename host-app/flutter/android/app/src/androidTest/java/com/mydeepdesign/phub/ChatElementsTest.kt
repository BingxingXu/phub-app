package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import dev.ai.elements.core.model.Role
import org.junit.Assert.*
import org.junit.Test


class ChatElementsTest {

    @Test fun recentChatShowsReadableSingleLineWithoutChangingMessage() {
        val message = HostChatMessage("assistant", "这只猫是**白猫**。\n2 * 3", 1)
        assertEquals("这只猫是白猫。 2 * 3", chatPreviewText(message.content))
        assertEquals("这只猫是**白猫**。\n2 * 3", message.toElement(false).text)
    }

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

    @Test fun imageBelongsOnlyToItsUserMessageAndThread() {
        val store = HostChatStore.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val role = HostCharacter("test-role", "Test", "", "", "", "natural", false)
        val key = ThreadKey("test", HostChatLimits.newSession(), role.id)
        val jpeg = chatImage(android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)).jpeg
        val url = try {
            store.appendTurn(key.account, key.scope, role, "hello", "ok", 1)
            store.appendTurn(key.account, key.scope, role, "photo", "reply", 3, jpeg)
            val rows = store.history(key.account, key.scope, key.character)
            assertEquals(listOf("hello", "ok", "photo", "reply"), rows.map { it.content })
            val url = requireNotNull(rows[2].imageUrl)
            assertEquals(listOf(url), rows.mapNotNull { it.imageUrl })
            assertArrayEquals(jpeg, store.image(key, url))
            assertNull(store.image(key.copy(scope = HostChatLimits.newSession()), url))
            assertNull(store.image(key.copy(account = "other"), url))
            url
        } finally {
            store.clearThread(key.account, key.scope, key.character)
        }
        assertNull(store.image(key, url))
    }

    @Test fun recordingPlaysOnlyWithinItsThreadAndClearsWithHistory() {
        val store = HostChatStore.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val role = HostCharacter("voice-role", "Test", "", "", "", "natural", false)
        val key = ThreadKey("test", HostChatLimits.newSession(), role.id)
        val clip = ChatRecording(key, ByteArray(44 + 60 * 32000))
        try {
            store.appendTurn(key.account, key.scope, role, "语音", "好", 1, recording = clip)
            val lines = store.history(key.account, key.scope, role.id)
            assertEquals(60000, lines.first().durationMs)
            assertEquals(clip.id, lines.first().recording)
            assertNull(lines.last().recording)
            assertArrayEquals(clip.wav, store.recording(key, clip.id))
            assertNull(store.recording(key.copy(account = "other"), clip.id))
            assertNull(store.recording(key.copy(scope = HostChatLimits.newSession()), clip.id))
        } finally {
            store.clearThread(key.account, key.scope, key.character)
        }
        assertNull(store.recording(key, clip.id))
    }

    @Test fun changingRoleKeepsPhotosAndSeparatesLegacyChats() {
        val store = HostChatStore.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val role = HostCharacter("old", "Old", "", "", "", "natural", false)
        val replacement = role.copy(id = "new", name = "New")
        val key = ThreadKey("role-test-" + java.util.UUID.randomUUID(), HostChatLimits.SCOPE_HOME, role.id)
        val jpeg = byteArrayOf(1, 2, 3)
        try {
            store.appendTurn(key.account, key.scope, role, "photo", "reply", 1, jpeg)
            store.appendTurn(key.account, key.scope, replacement, "other", "history", 3)
            val target = store.reassignThread(key, replacement)
            assertNotEquals(key.scope, target.scope)
            assertTrue(store.history(key.account, key.scope, role.id).isEmpty())
            val moved = store.history(key.account, target.scope, replacement.id)
            assertEquals(listOf("photo", "reply"), moved.map { it.content })
            assertArrayEquals(jpeg, store.image(target, requireNotNull(moved.first().imageUrl)))
            assertEquals(listOf("other", "history"), store.history(key.account, key.scope, replacement.id).map { it.content })
            assertEquals(2, store.conversations(key.account).count { it.characterId == replacement.id })
        } finally {
            store.conversations(key.account).forEach { store.clearThread(key.account, it.scope, it.characterId) }
        }
    }
}
