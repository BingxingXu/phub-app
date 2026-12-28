package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AvatarActionsTest {
    private fun asset(name: String) = File("src/main/assets/aqi/$name.json").readText()
    private val actions = asset("actions")
    private val triggers = asset("triggers")

    @Test fun defaultsAndGameIsolation() {
        assertNull(AvatarActions.empty.rule("chat.enter"))
        val plain = AvatarActions.parse(actions,null)
        assertEquals("greeting",plain.rule("chat.enter")?.action)
        assertNull(plain.rule("game.enter"))
        assertEquals(1200,plain.rule("chat.wait")?.delay)
        assertEquals("touch",plain.rule("avatar.tap")?.action)
    }

    @Test fun orderedRepliesAndClips() {
        val pack = AvatarActions.parse(actions,triggers)
        assertEquals("laugh",pack.rule("chat.reply","哈哈哈，你赢了？")?.action)
        assertEquals("cheer",pack.rule("companion.reply","好耶")?.action)
        assertEquals("greeting",pack.rule("game.enter")?.action)
        assertNull(pack.rule("chat.reply","晚安"))
        for (clip in pack.clips) {
            val curve = JSONObject(String(clip.motion))
            assertEquals(clip.duration/1000.0,curve.getJSONObject("Meta").getDouble("Duration"),0.001)
            assertTrue(curve.getJSONArray("Curves").length() >= 4)
            assertEquals(1f,clip.sample("scale",clip.duration,1f))
            assertEquals(0f,clip.sample("y",0,0f))
        }
    }

    @Test fun onlyExplicitForegroundGameSignalsReachThePlayer() {
        val events = mutableListOf<String>()
        val page = HostAgentContext(AgentConfig(description = "test"),"guest",{ "guest" },{ 0L })
        page.bind({}, {})
        page.onGameEvent = { events.add(it) }
        page.setRole("buddy")
        page.emit("game.start",silent=true)
        page.setForeground(true)
        page.emit("game.start",silent=true)
        page.emit("maybe game.victory",silent=true)
        page.emit("game.defeat",silent=true)
        page.setForeground(false)
        page.emit("game.victory",silent=true)
        assertEquals(listOf("game.start","game.defeat"),events)
        val pack = AvatarActions.parse(actions,triggers)
        assertEquals("cheer",pack.rule("game.victory")?.action)
        assertEquals("sigh",pack.rule("game.defeat")?.action)
    }

    @Test fun strengthScalesMovementAroundRestButPreservesWinks() {
        val full = AvatarActions.parse(actions,triggers).clips.first()
        val small = AvatarActions.parse(actions,triggers,.25f).clips.first()
        val t = full.times[2]
        assertEquals(1f+(full.sample("scale",t,1f)-1f)*.25f,small.sample("scale",t,1f),.0001f)
        assertEquals(full.sample("y",t,0f)*.25f,small.sample("y",t,0f),.0001f)
        fun values(clip: AvatarAction, name: String): List<Double> {
            val tracks = JSONObject(String(clip.motion)).getJSONArray("Curves")
            val points = (0 until tracks.length()).map { tracks.getJSONObject(it) }
                .single { it.getString("Id") == name }.getJSONArray("Segments")
            return (1 until points.length() step 3).map { points.getDouble(it) }
        }
        assertEquals(values(full,"ParamAngleZ").map { it*.25 },values(small,"ParamAngleZ"))
        assertEquals(values(full,"ParamEyeLOpen"),values(small,"ParamEyeLOpen"))
    }

    @Test fun invalidResourcesAreRejected() {
        fun rejects(input: String, rules: String? = null) {
            assertTrue(runCatching { AvatarActions.parse(input,rules) }.isFailure)
        }
        rejects(actions.replaceFirst("ParamAngleZ","ParamMouthOpenY"))
        rejects(actions.replaceFirst("ParamAngleZ","arbitrary"))
        rejects(actions,triggers.replaceFirst("greeting","missing"))
        rejects(actions,triggers.replaceFirst("game.enter","unknown"))
        val doc = JSONObject(actions)
        val first = doc.getJSONArray("actions").getJSONObject(0)
        first.getJSONArray("ms").put(1,0)
        rejects(doc.toString())
    }
}
