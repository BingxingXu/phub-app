package com.mydeepdesign.phub

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MiniGameAssetsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun session(text: String): MiniGameSession {
        val app = UUID.randomUUID().toString()
        val manifest = gameFixture("release")
        val release = manifest.getString("releaseId")
        val build = manifest.getString("buildId")
        val directory = File(folder.root, "$app/$release/$build")
        val files = listOf("game.js", "assets/test.png", "assets/test.wav", "game.json", "phub-game.json").map {
            File(directory, it).apply { parentFile!!.mkdirs(); writeText(text) }
            MiniGameFile(it, text.length.toLong(), MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray()).joinToString("") { b -> "%02x".format(b) })
        }
        return MiniGameSession(folder.root, "owner", app, release, build,
            MiniGamePackage(app, release, build, parseMiniGame(manifest)!!, files), true)
    }

    @Test fun samePathDifferentPackagesAndNoFallback() {
        val one = MiniGameAssets(session("first"))
        val two = MiniGameAssets(session("second"))
        assertEquals("first", one.open("game.js")!!.bytes.decodeToString())
        assertEquals("second", two.open("game.js")!!.bytes.decodeToString())
        assertEquals("text/javascript", one.open("game.js")!!.mime)
        assertEquals("image/png", one.open("assets/test.png")!!.mime)
        assertEquals("audio/wav", one.open("assets/test.wav")!!.mime)
        assertNotEquals(one.origin, two.origin)
        for (path in listOf("../game.js", "%2e%2e/game.js", two.base + "game.js", "unknown")) {
            assertNull(one.open(path))
        }
        assertNull(one.response(two.base + "game.js", false))
        assertNull(one.response("https://other.invalid/", true))
        assertNull(one.response(one.base + "game.js", true))
        assertNotNull(one.response(one.base, true))
        assertNull(one.response(one.base, true)) // even reload needs a fresh session
    }

    @Test fun cacheBustersOnLocalSubresourcesDoNotChangePackageLookup() {
        val assets = MiniGameAssets(session("local"))
        assertEquals("local", assets.response(assets.base + "game.js?v=1", false)?.bytes?.decodeToString())
        for (url in listOf(
            assets.base + "../game.js?v=1", assets.base + "%2e%2e/game.js?v=1",
            assets.base + "other.js?path=game.js", "https://other.invalid/game.js?" + assets.base,
        )) assertNull(assets.response(url, false))
        assertNull(assets.response(assets.base + "?v=1", true))
    }

    @Test fun lanPacketsRequireCurrentTopFrameSessionAndSequence() {
        val session = session("game")
        val origin = MiniGameAssets(session).origin
        val channel = MiniGameChannel(session, origin)
        val packet = JSONObject().put("v", 1).put("sessionId", session.sessionId).put("seq", 1)
            .put("type", "lan").put("payload", JSONObject("""{"op":"scan","value":""}"""))
        assertNull(channel.accept(origin, false, packet.toString()))
        assertNull(channel.accept("https://other.invalid", true, packet.toString()))
        assertNotNull(channel.accept(origin, true, packet.toString()))
        assertNull(channel.accept(origin, true, packet.toString()))
        session.close()
        assertNull(channel.accept(origin, true, packet.put("seq", 2).toString()))
    }

    @Test fun onlyCurrentMainFrameMaySendIncreasingSequence() {
        val session = session("game")
        val origin = MiniGameAssets(session).origin
        val channel = MiniGameChannel(session, origin)
        val packet = JSONObject().put("v", 1).put("sessionId", session.sessionId)
            .put("seq", 1).put("type", "ready").put("payload", JSONObject())
        assertNull(channel.accept(origin, false, packet.toString()))
        assertNull(channel.accept("https://x.invalid", true, packet.toString()))
        assertNotNull(channel.accept(origin, true, packet.toString()))
        assertNull(channel.accept(origin, true, packet.toString()))
        assertNull(channel.accept(origin, true, packet.put("seq", 2).put("appId", "other").toString()))
        packet.remove("appId")
        assertNull(channel.accept(origin, true, packet.put("type", "exec").toString()))
        packet.put("type", "auth")
        assertNull(channel.accept(origin, false, packet.toString()))
        assertNull(channel.accept("https://x.invalid", true, packet.toString()))
        assertNotNull(channel.accept(origin, true, packet.toString()))
        assertNull(channel.accept(origin, true, packet.toString()))
        session.close()
        assertNull(channel.accept(origin, true, packet.put("seq", 3).toString()))
        assertNull(channel.accept(origin, true, packet.put("type", "ready").toString()))
    }
}
