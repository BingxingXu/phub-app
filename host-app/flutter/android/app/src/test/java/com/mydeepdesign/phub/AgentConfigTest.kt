package com.mydeepdesign.phub

import java.io.File
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentConfigTest {
    @get:Rule val folder = TemporaryFolder()
    private val config = """{"version":1,"description":"迷宫🙂","rules":"公开规则"}"""

    @Test fun readsOnlyRootVerifiedPathAndDoesNotInheritBetweenVersions() {
        val old = folder.newFolder("old")
        val next = folder.newFolder("next")
        File(old, "agent.json").writeText(config)
        assertEquals("迷宫🙂", AgentConfig.read(old, listOf("agent.json")).description)
        assertEquals(AgentConfig(), AgentConfig.read(old, emptyList()))
        assertEquals(AgentConfig(), AgentConfig.read(old, listOf("Agent.json")))
        assertEquals(AgentConfig(), AgentConfig.read(old, listOf("agent.json", "Agent.json")))
        assertEquals(AgentConfig(), AgentConfig.read(next, listOf("game.js")))
        File(next, "agent.json").writeText(config)
        assertEquals(AgentConfig(), AgentConfig.read(next, listOf("game.js")))
    }

    @Test fun invalidLegacyConfigurationNeverBlocksLaunch() {
        val root = folder.newFolder("legacy")
        val file = File(root, "agent.json")
        for (raw in listOf("{", "{'version':1}", "{version:1}", """{"version":1} garbage""", """{"version":2}""", """{"version":"1"}""", """{"version":1,"systemPrompt":"unsafe"}""", """{"version":1,"description":null}""")) {
            file.writeText(raw)
            assertEquals(raw, AgentConfig(), AgentConfig.read(root, listOf("agent.json")))
        }
        file.delete()
        file.mkdir()
        assertEquals(AgentConfig(), AgentConfig.read(root, listOf("agent.json")))
    }

    @Test fun sharedUnicodeBoundary() {
        val fixture = JSONObject(javaClass.getResource("/context-v1.json")!!.readText())
        val boundary = fixture.getJSONObject("unicodeBoundary").getJSONObject("config")
        val root = folder.newFolder("unicode")
        val file = File(root, "agent.json")
        file.writeText(boundary.toString())
        val result = AgentConfig.read(root, listOf("agent.json"))
        assertEquals(boundary.getString("description"), result.description)
        assertEquals(boundary.getString("rules"), result.rules)
        boundary.put("instructions", boundary.getString("instructions") + "🙂")
        file.writeText(boundary.toString())
        assertEquals(AgentConfig(), AgentConfig.read(root,listOf("agent.json")))
    }

    @Test fun offlineReleaseUsesIndexedBytesAndAllowsConfigRemovalAndRollback() {
        val root = folder.newFolder("downloads")
        val original = gameFixture("release")
        val app = original.getString("appId")
        val firstRelease = original.getString("releaseId")
        val build = original.getString("buildId")
        val manifestUrl = "https://workbench.example.test/distribution/v1/apps/$app/manifest".toHttpUrl()
        fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        fun save(release: String, buildId: String, configText: String?): HostDownloadRecord {
            val json = JSONObject(original.toString().replace(firstRelease, release)).put("buildId", buildId)
            val files = linkedMapOf(
                "game.js" to "tt.createCanvas()",
                "assets/data.json" to "{}",
                "game.json" to """{"deviceOrientation":"portrait","showStatusBar":false}""",
                "phub-game.json" to """{"entrypoint":"game.js","miniGame":{"protocol":1,"mode":"game","engine":"none","renderer":"canvas2d","deviceOrientation":"portrait","requires":["canvas2d","image","touch","audio"],"webOnly":false}}""",
            )
            if (configText != null) {
                files["agent.json"] = configText
                json.getJSONArray("files").put(JSONObject().put("path", "agent.json")
                    .put("bytes", configText.toByteArray().size).put("sha256", digest(configText))
                    .put("url", "https://workbench.example.test/distribution/v1/apps/$app/assets/$release/agent.json"))
            }
            val dir = File(root, "$app/$release/$buildId").apply { mkdirs() }
            val raw = json.toString()
            File(dir, DebugBundleVerifier.OFFLINE_MANIFEST).writeText(raw)
            files.forEach { (path, text) -> File(dir, path).apply { parentFile!!.mkdirs(); writeText(text) } }
            return HostDownloadRecord(app, "Test", HostAppKind.GAME, null, release, buildId, digest(raw),
                files.values.sumOf { it.toByteArray().size.toLong() }, 0L, "$app/$release/$buildId",
                files.map { HostCachedFile(it.key, it.value.toByteArray().size.toLong()) }, entrypoint = "game.js")
        }
        fun read(record: HostDownloadRecord) = DebugBundleVerifier.verifyOfflineSnapshot(File(root, record.directory), manifestUrl, record)
        val old = save(firstRelease, build, config)
        val next = save("eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", null)
        val invalid = save("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", "dddddddd-dddd-4ddd-8ddd-dddddddddddd", """{"version":2}""")
        assertEquals("迷宫🙂", read(old)!!.agentConfig.description)
        assertEquals(AgentConfig(), read(next)!!.agentConfig)
        assertEquals(AgentConfig(), read(invalid)!!.agentConfig)
        File(root, "${next.directory}/agent.json").writeText(config)
        assertEquals(AgentConfig(), read(next)!!.agentConfig)
        assertEquals("迷宫🙂", read(old)!!.agentConfig.description)
        File(root, "${old.directory}/agent.json").writeText("{}")
        assertNull(read(old))
    }

}
