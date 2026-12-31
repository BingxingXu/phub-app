package com.mydeepdesign.phub

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalModelDeviceTest {
    @get:Rule val folder = TemporaryFolder()
    private val card = HostCharacter("guest-role", "游客角色", "", "一起玩", "", "natural", false)
    private val prompt = gameRequest(PromptRole.from(card, null), "破纪录了")

    @Test fun preferredVerifiedFileThenOtherDownloadAndNoCorruptOrRemovedFile() {
        fun candidate(name: String): Pair<LocalFiles, File> {
            val file = folder.newFile(name).also { it.writeText(name) }
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            return LocalFiles(name, file.length(), digest) to file
        }
        val first = candidate("first")
        val selected = candidate("preferred")
        val files = mapOf(first, selected)
        fun choose() = selectGameModel(selected.first, files.keys.toList()) { files.getValue(it) }
        assertEquals(selected, choose())
        selected.second.writeText("corrupted")
        selected.second.setLastModified(selected.second.lastModified() + 5000)
        assertEquals(first, choose())
        var calls = 0
        val direct = DirectGameInference(::choose) { request, _ ->
            calls++
            assertEquals(first.second.absolutePath, request.getString("path"))
            assertEquals("qwen", request.getString("profile"))
            assertEquals("local", request.getString("engine"))
            assertEquals(prompt.getString("event"), request.getString("event"))
            assertEquals(if (calls == 1) "companion" else "decision", request.getString("task"))
            "ok"
        }
        assertEquals(first.first.name, direct.prepare())
        assertEquals("ok", direct.generate(prompt, HostChatCall()))
        assertFalse(prompt.has("path"))
        val ballot = gameRequest(PromptRole.from(card, null), "破纪录了",
            actions = org.json.JSONArray("""[{"id":"wait","label":"等候"}]"""))
        assertEquals("ok", direct.generate(ballot, HostChatCall()))
        assertTrue(first.second.delete())
        assertNull(choose())
        assertTrue(runCatching { direct.generate(prompt, HostChatCall()) }.isFailure)
        assertEquals(2, calls)
    }
}
