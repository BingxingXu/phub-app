package com.mydeepdesign.phub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostMediaSourcesTest {
    private val primary = "https://one.example.com/video.mp4?signature=private"
    private val backup = "https://two.example.org/video.mp4"
    private fun source(src: String) = JSONObject().put("src", src)
    private fun parse(vararg sources: JSONObject): HostMediaSources =
        HostMediaSources.parse(JSONArray(sources.toList()).toString(), primary)

    @Test fun offlineOnlyUsesCurrentPublicMp4() {
        val plan = parse(source(primary).put("headers", JSONObject().put("Referer", "https://player.example.com/")),
            source(backup).put("sessionId", "ng:session1"))
        assertEquals("https://player.example.com/", plan.downloadable?.headers?.get("Referer"))
        assertTrue(plan.advance {})
        assertNull(plan.downloadable)
        val local = "https://192.168.1.2/test.mp4"
        assertNull(HostMediaSources.parse(JSONArray().put(source(local)).toString(), local).downloadable)
        val pair = JSONObject().put("videoSrc",source(primary)).put("audioSrc",source(backup))
        assertNull(HostMediaSources.parseTracks(pair.toString(), primary).downloadable)
        assertThrows(IllegalArgumentException::class.java) {
            HostMediaSources.parseHeaders(JSONObject().put("Cookie", "forbidden"))
        }
    }

    @Test fun sharedWireFormatAcceptsSourceSpecificHeaders() {
        val fixture = JSONObject(javaClass.getResource("/network-media.json")!!.readText())
        val entries = fixture.getJSONArray("sources")
        val first = entries.getJSONObject(0)
        val plan = HostMediaSources.parse(entries.toString(), first.getString("src"))
        assertEquals(first.getJSONObject("headers").getString("Referer"), plan.current.headers["Referer"])
        assertTrue(plan.advance {})
        assertEquals(entries.getJSONObject(1).getString("src"), plan.current.src)
        assertTrue(plan.current.headers.isEmpty())
    }

    @Test fun playersAndBackupsNeverInheritCredentialsOrHeaders() {
        val headers = JSONObject().put("Referer", "https://player.example.com/")
            .put("User-Agent", "ExamplePlayer/1.0")
        val a = parse(source(primary).put("sessionId", "ng:session1").put("headers", headers), source(backup))
        val b = parse(source(primary).put("sessionId", "ng:session2"))
        assertEquals("ng:session1", a.current.sessionId)
        assertEquals("ExamplePlayer/1.0", a.current.headers["User-Agent"])
        assertFalse(a.current.toString().contains("private"))
        assertFalse(a.current.toString().contains("ng:"))
        val checks = mutableListOf<String>()
        assertTrue(a.advance { checks.add(it.src) })
        assertEquals(listOf(primary, backup), checks)
        assertEquals(backup, a.current.src)
        assertTrue(a.current.headers.isEmpty())
        assertNull(a.current.sessionId)
        assertFalse(a.advance { fail("no more entries") })
        assertEquals("ng:session2", b.current.sessionId)
        assertEquals(0, b.index)
    }

    @Test fun preflightAndRevocationFailClosedWithoutConsumingAnAlternative() {
        val plan = parse(source(primary), source(backup))
        fun denied(): Nothing = throw java.io.IOException("session_revoked")
        assertThrows(java.io.IOException::class.java) { plan.checkAll { if (it.src == backup) denied() } }
        assertThrows(java.io.IOException::class.java) { plan.advance { if (it.src == primary) denied() } }
        assertThrows(java.io.IOException::class.java) { plan.advance { if (it.src == backup) denied() } }
        assertEquals(0, plan.index)
    }

    @Test fun rejectsInvalidOriginCredentialsAndNonProgressiveSources() {
        for (value in listOf("http://one.example.com/", "https://example.com:8443/",
            "https://user:pass@example.com/", "https://@example.com/", "https://one.example.com/#x",
            "https://example.com/playlist.M3U8?token=x", "https://example.com/a.mpd",
            "https://example.com./", "https://example.com/\n", "file:///private/data")) {
            assertThrows(Exception::class.java) { parse(source(primary), source(value)) }
        }
    }

    @Test fun rejectsHeaderInjectionUnknownFieldsAndTaskHandles() {
        for ((name, value) in listOf("Authorization" to "secret", "Cookie" to "x=y",
            "Range" to "bytes=15-", "User-Agent" to "hello\r\nCookie: ok", "User-Agent" to "x".repeat(1025),
            "Referer" to "http://example.com", "Referer" to "https://example.com/?token=private")) {
            assertThrows(Exception::class.java) { parse(source(primary).put("headers", JSONObject().put(name, value))) }
        }
        assertThrows(Exception::class.java) { parse(source(primary).put("sessionId", "task-42")) }
        assertThrows(Exception::class.java) { parse(source(primary).put("sessionId", "ng:other/invalid")) }
        assertThrows(Exception::class.java) { parse(source(primary).put("sessionId", JSONObject.NULL)) }
        assertThrows(Exception::class.java) { parse(source(primary).put("extra", true)) }
    }

    @Test fun rejectsEmptyDuplicateMismatchedAndOversizedLists() {
        assertThrows(Exception::class.java) { parse() }
        assertThrows(Exception::class.java) { parse(source(backup)) }
        assertThrows(Exception::class.java) { parse(source(primary), source(primary)) }
        assertThrows(Exception::class.java) { parse(source(primary), *Array(4) { source("$backup?$it") }) }
        assertThrows(Exception::class.java) { HostMediaSources.parse("[]".padEnd(32769), primary) }
        assertThrows(Exception::class.java) {
            HostMediaSources.parse(JSONArray().put(source(primary)).toString() + "[]", primary)
        }
    }

    @Test fun qualityChangesNeedAnExplicitWellFormedIdentity() {
        assertEquals("title-01", HostMediaSources.playbackIdentity("title-01"))
        assertEquals("a".repeat(128), HostMediaSources.playbackIdentity("a".repeat(128)))
        for (id in listOf(null, "", "    ", "a".repeat(129), "a\nb", "a\u0000b", "a\u007fb")) {
            assertNull(HostMediaSources.playbackIdentity(id))
        }
    }

    @Test fun sharedSplitPairUsesTwoIndependentPoliciesAndNeverAsBackup() {
        val raw = JSONObject(javaClass.getResource("/network-media.json")!!.readText()).getJSONObject("splitTracks")
        val video = raw.getJSONObject("videoSrc").put("sessionId", "ng:video")
        val audio = raw.getJSONObject("audioSrc").put("sessionId", "ng:audio")
        val plan = HostMediaSources.forPlayer(null, raw.toString(), video.getString("src"))
        val checked = mutableListOf<HostMediaSource>()
        plan.checkAll { checked.add(it) }
        assertEquals(listOf(plan.current, plan.audio), checked)
        assertEquals(listOf("ng:video", "ng:audio"), checked.map { it.sessionId })
        assertEquals(mapOf("Referer" to "https://app.example.com/"), checked[0].headers)
        assertEquals(mapOf("User-Agent" to "Audio/1"), checked[1].headers)
        assertEquals(audio.getString("src"), checked[1].src)
        assertFalse(plan.advance { fail("a split pair has no backup") })
        for (denied in checked) {
            assertThrows(java.io.IOException::class.java) {
                plan.checkAll { if (it == denied) throw java.io.IOException("session_revoked") }
            }
        }
    }

    @Test fun splitPairRequiresExactlyTwoDistinctValidLegsAndMatchingPrimary() {
        fun pair(audio: Any) = JSONObject().put("videoSrc", source(primary)).put("audioSrc", audio)
        val valid = pair(source(backup))
        val list = JSONArray().put(source(primary)).toString()
        assertThrows(Exception::class.java) { HostMediaSources.forPlayer(list, valid.toString(), primary) }
        assertThrows(Exception::class.java) { HostMediaSources.forPlayer(null, valid.toString(), backup) }
        for (bad in listOf("", "null", list, "{}", JSONObject().put("videoSrc", source(primary)),
                JSONObject().put("audioSrc", source(backup)), pair(backup), pair(JSONObject.NULL),
                pair(source(backup)).put("sources", list), pair(source(primary.replace(".com/", ".com:443/"))),
                pair(source("https://user@example.org/audio.m4a")), pair(source("https://two.example.org/index.mpd")),
                pair(source("https://two.example.org/audio.m3u8")), pair(source("https://two.example.org:8443/")),
                pair(source(backup).put("sessionId", "task-invalid")),
                pair(source(backup).put("headers", JSONObject().put("Cookie", "a=b"))))) {
            assertThrows(Exception::class.java) { HostMediaSources.forPlayer(null, bad.toString(), primary) }
        }
    }
}
