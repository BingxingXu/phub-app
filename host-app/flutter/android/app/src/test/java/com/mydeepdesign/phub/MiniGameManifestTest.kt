package com.mydeepdesign.phub

import java.io.File
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun gameFixture(name: String) =
    JSONObject(MiniGameManifestTest::class.java.getResource("/minigame/$name.json")!!.readText())

class MiniGameManifestTest {
    @get:Rule val folder = TemporaryFolder()
    private val release = gameFixture("release")
    private val development = gameFixture("development")
    private val app = release.getString("appId")
    private val build = release.getString("buildId")
    private val id = release.getString("releaseId")
    private fun url(json: JSONObject) = (json.getJSONArray("files").getJSONObject(0)
        .getString("url").substringBefore("/assets/") + "/manifest").toHttpUrl()
    private fun parse(json: JSONObject, request: JSONObject = release) =
        DebugBundleVerifier.parseManifest(json.toString().toByteArray(), url(request), platform = url(request))
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    @Test fun nativePhaserParsesDevelopmentEnvelopeMetadataAndIpcOnlyWithExplicitMarker() {
        val fixture = JSONObject(nativeFixture())
        development.put("entrypoint", "game.js").put("miniGame", fixture.getJSONObject("miniGame"))
        val entry = development.getJSONArray("files").getJSONObject(2)
        entry.put("path", "game.js").put("url", entry.getString("url").replace("index.html", "game.js"))
        val game = parse(development, development).miniGame!!
        assertTrue(game.spec.isNativePhaser)
        assertEquals(game.spec, parseGameSpec(fixture))
        assertEquals(game, MiniGamePackage.decode(game.encode()))
        val config = JSONObject().put("deviceOrientation", "landscape")
        assertTrue(game.spec.matchesMetadata(fixture, config))
        assertFalse(game.spec.matchesMetadata(fixture, config.put("mediaHosts", JSONArray().put("cdn.example.org"))))
        release.put("miniGame", fixture.getJSONObject("miniGame"))
        assertTrue(runCatching { parse(release) }.isFailure)

        val mutations = listOf<(JSONObject) -> Unit>(
            { it.put("engine", "none").remove("engineVersion") },
            { it.put("engineVersion", "3.90.1") },
            { it.put("renderer", "webgl") },
            { it.put("webOnly", true) },
            { it.put("requires", JSONArray(phaserCapabilities - PHASER_NATIVE)) },
            { it.put("requires", JSONArray(phaserCapabilities - "audio")) },
            { it.getJSONArray("requires").put(PHASER_NATIVE) },
        )
        for (mutate in mutations) {
            val invalid = JSONObject(nativeFixture()).getJSONObject("miniGame").apply(mutate)
            development.put("miniGame", invalid)
            assertTrue(runCatching { parse(development, development) }.isFailure)
            assertTrue(runCatching { parseGameSpec(JSONObject(nativeFixture()).put("miniGame", invalid)) }.isFailure)
            val ipc = JSONObject(game.encode()).put("miniGame", invalid).toString()
            assertTrue(runCatching { MiniGamePackage.decode(ipc) }.isFailure)
        }
    }

    @Test fun developmentHtml() {
        assertEquals("index.html", parse(development, development).miniGame!!.spec.entrypoint)
        assertTrue(runCatching { parse(development.put("buildId", build), development) }.isFailure)
    }

    @Test fun releaseGame() {
        assertEquals("game.js", parse(release).miniGame!!.spec.entrypoint)
        release.put("schemaVersion", 2).put("minHostServiceProtocol", 1)
            .put("serviceDependencies", JSONArray()).put("serviceDependenciesDigest", HostServiceDependencies.EMPTY_DIGEST)
        assertEquals("game", parse(release).miniGame!!.spec.mode)
    }

    @Test fun capabilityLimitCountsSerializedUtf16Units() {
        val name = "😀".repeat(32766) // 65,532 UTF-16 units plus [""].
        val game = release.getJSONObject("miniGame")
        game.put("requires", JSONArray().put(name))
        assertEquals(setOf(name), parseMiniGame(release)!!.requires)
        game.put("requires", JSONArray().put(name + "a"))
        assertTrue(runCatching { parseMiniGame(release) }.isFailure)
    }

    @Test fun oldGameCannotRequestRetiredPlayerBridge() {
        val legacy = release.put("entrypoint", "main.lynx.bundle")
        legacy.remove("artifactType")
        legacy.remove("miniGame")
        val entry = legacy.getJSONArray("files").getJSONObject(1).put("path", "main.lynx.bundle")
        legacy.put("files", JSONArray().put(entry))
        assertNull(parse(legacy).miniGame)
        assertTrue(runCatching { parse(legacy.put("vfProtocol", 1)) }.isFailure)
        assertNull(parseMiniGame(legacy.put("artifactType", "miniapp")))
        assertTrue(runCatching { parseMiniGame(legacy.put("entrypoint", "game.js")) }.isFailure)
    }

    @Test fun mediaSessionRequiresPlatformAttestationOfTheExactPlayer() {
        release.remove("artifactType")
        release.remove("miniGame")
        val entry = release.getJSONArray("files").getJSONObject(1).put("path","main.lynx.bundle")
        entry.put("url",entry.getString("url").replace("game.js","main.lynx.bundle"))
        val session = JSONObject().put("protocol",1).put("playerSha256",entry.getString("sha256"))
        release.put("mediaSession",session).put("files",JSONArray().put(entry)).put("entrypoint","main.lynx.bundle")
        val accepted = parse(release)
        assertTrue(accepted.mediaSession)
        assertEquals(entry.getString("sha256"),accepted.playerDigest)
        assertTrue(runCatching { DebugBundleVerifier.parseManifest(release.toString().toByteArray(),
            url(release), platform = "https://other.example.org".toHttpUrl()) }.isFailure)
        for (mutate in listOf<(JSONObject) -> Unit>(
            { it.put("vfProtocol",1) }, { it.getJSONObject("mediaSession").put("protocol","1") },
            { it.getJSONObject("mediaSession").put("playerSha256","a".repeat(64)) },
            { it.getJSONObject("mediaSession").put("url","https://other.example.org") },
            { it.getJSONObject("capabilities").put("storage",true) },
            { it.getJSONArray("files").getJSONObject(0).put("url",entry.getString("url")+"?x=1") }
        )) assertTrue(runCatching { parse(JSONObject(release.toString()).apply(mutate)) }.isFailure)
    }

    @Test fun rejectsMixedProtocolsWrongIdentityAndInvalidIndexes() {
        val mutations = listOf<(JSONObject) -> Unit>(
            { it.remove("artifactType") }, { it.remove("miniGame") }, { it.put("kind", "app") },
            { it.put("artifactType", "miniservice") }, { it.put("vfProtocol", 1) },
            { it.put("schemaVersion", 3) }, { it.put("entrypoint", "index.html") },
            { it.put("serviceDependencies", JSONArray().put(JSONObject())) },
            { it.put("servicePreviews", JSONArray().put(JSONObject())) },
            { it.getJSONObject("miniGame").put("protocol", 2) },
            { it.getJSONObject("miniGame").put("protocol", "1") },
            { it.getJSONObject("miniGame").put("renderer", "web") },
            { it.getJSONObject("miniGame").put("engine", "phaser").put("engineVersion", "3.90.0") },
            { it.getJSONObject("miniGame").put("deviceOrientation", "auto") },
            { it.getJSONObject("miniGame").put("requires", JSONArray().put("audio").put("audio")) },
            { it.getJSONObject("miniGame").remove("webOnly") },
            { it.getJSONObject("capabilities").put("bluetooth", true) },
            { it.getJSONObject("capabilities").put("bluetooth", "true") },
            { it.getJSONObject("capabilities").put("networkHosts", JSONArray().put("example.org")) },
            { it.getJSONObject("capabilities").put("networkUnrestricted", true) },
            { it.put("appId", build) }, { it.put("releaseId", build) }, { it.put("buildId", "..") },
            { it.getJSONArray("files").remove(1) }, { it.getJSONArray("files").remove(3) },
            { it.getJSONArray("files").getJSONObject(0).put("path", "../game.js") },
            { it.getJSONArray("files").getJSONObject(0).put("bytes", 2.5) },
            { it.getJSONArray("files").getJSONObject(0).put("sha256", "bad") },
            { val file = it.getJSONArray("files").getJSONObject(0)
                file.put("url", file.getString("url").replace(app, build)) },
        )
        mutations.forEachIndexed { index, mutate ->
            assertTrue("mutation $index", runCatching { parse(gameFixture("release").apply(mutate)) }.isFailure)
        }
    }

    private fun snapshot(root: File, json: JSONObject = release, data: String = "{}"): HostDownloadRecord {
        val id = json.getString("releaseId")
        val build = json.getString("buildId")
        val directory = File(root, "$app/$id/$build").apply { mkdirs() }
        val raw = json.toString()
        File(directory, DebugBundleVerifier.OFFLINE_MANIFEST).writeText(raw)
        val files = mapOf(
            "game.js" to "tt.createCanvas()",
            "assets/data.json" to data,
            "game.json" to """{"deviceOrientation":"portrait","showStatusBar":false}""",
            "phub-game.json" to """{"entrypoint":"game.js","miniGame":{"protocol":1,"mode":"game","engine":"none","renderer":"canvas2d","deviceOrientation":"portrait","requires":["canvas2d","image","touch","audio"],"webOnly":false}}""",
        )
        files.forEach { (path, text) -> File(directory, path).apply { parentFile!!.mkdirs(); writeText(text) } }
        return HostDownloadRecord(app, "Test", HostAppKind.GAME, null, id, build, digest(raw),
            files.values.sumOf { it.length.toLong() }, 0L, "$app/$id/$build",
            files.map { HostCachedFile(it.key, it.value.length.toLong()) }, entrypoint = "game.js")
    }

    @Test fun offlineRequiresMatchingPublicReleaseAndAllBytes() {
        val root = folder.newFolder()
        val record = snapshot(root)
        val dir = File(root, record.directory)
        fun read(index: HostDownloadRecord = record) = DebugBundleVerifier.verifyOfflineSnapshot(dir, url(release), index)
        assertEquals("game.js", read()!!.miniGame!!.spec.entrypoint)
        assertNull(read(record.copy(buildId = app)))
        assertNull(read(record.copy(entrypoint = "main.lynx.bundle")))
        assertNull(DebugBundleVerifier.verifyOfflineSnapshot(dir, url(development), record))
        val asset = File(dir, "assets/data.json")
        asset.writeText("[]")
        assertNull(read())
        asset.delete()
        assertNull(read())
        assertNull(read(snapshot(root, release.put("public", false))))
        assertNull(read(snapshot(root, release.put("public", "true"))))
        assertNull(read(snapshot(root, release.put("public", true).apply {
            getJSONObject("miniGame").put("webOnly", true)
        })))
        val changed = snapshot(root, release.apply { getJSONObject("miniGame").put("webOnly", false) })
        File(dir, "game.js").writeText("tt.createCanvas(]")
        assertNull(read(changed))
    }

    @Test fun partialAndCorruptUpdateLeaveOldSnapshotReadableThenAllowUpgradeAndRollback() {
        val root = folder.newFolder()
        val old = snapshot(root)
        val updated = JSONObject(release.toString().replace(id, "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"))
            .put("buildId", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        updated.getJSONArray("files").getJSONObject(0).put("sha256", digest("[]"))
        val candidate = snapshot(root, updated, "[]")
        val asset = File(root, candidate.directory + "/assets/data.json")
        fun read(record: HostDownloadRecord) = DebugBundleVerifier.verifyOfflineSnapshot(
            File(root, record.directory), url(release), record)?.miniGame
        fun session(record: HostDownloadRecord) = MiniGameSession(root, "owner", app,
            record.releaseId, record.buildId, requireNotNull(read(record)), true)

        session(old).use { original ->
            for (broken in listOf("[", "{}")) {
                asset.writeText(broken)
                assertNull(read(candidate))
                assertNotNull(read(old))
                assertEquals("{}", original.read("assets/data.json").decodeToString())
            }
            asset.writeText("[]")
            session(candidate).use { current ->
                assertEquals("[]", current.read("assets/data.json").decodeToString())
                assertEquals(original.storageKey, current.storageKey)
                assertFalse(current.accepts(original.sessionId))
            }
            session(old).use { restored ->
                assertEquals("{}", restored.read("assets/data.json").decodeToString())
                assertEquals(original.storageKey, restored.storageKey)
            }
        }
    }

    @Test fun indexDefaultsToLynxAndNeverGuessesFromKindOrFilename() {
        val root = folder.newFolder()
        val cache = folder.newFolder()
        val store = HostDownloadStore(root, cache)
        val file = File(root, "accounts/${digest("owner").take(32)}/downloads.json")
        file.parentFile!!.mkdirs()
        val entry = JSONObject().put("path", "main.lynx.bundle").put("bytes", 1)
        val item = JSONObject().put("appId", app).put("releaseId", id).put("buildId", build)
            .put("directory", "$app/$id/$build").put("manifestSha256", digest("manifest"))
            .put("name", "old").put("kind", "game").put("files", JSONArray().put(entry))
        fun load(): HostDownloadRecord? {
            file.writeText(JSONObject().put("downloads", JSONArray().put(item)).toString())
            return store.load("owner").singleOrNull()
        }
        assertEquals("main.lynx.bundle", load()!!.entrypoint)
        entry.put("path", "game.js")
        assertNull(load())
        item.put("entrypoint", "game.js")
        val game = load()!!
        val dir = File(cache, game.directory).apply { mkdirs() }
        File(dir, ".complete").writeText(game.manifestSha256)
        File(dir, "game.js").writeText("x")
        assertTrue(store.isPresent(game))
        assertTrue(store.load("other").isEmpty())
        item.put("entrypoint", "index.html")
        assertNull(load())
    }

    @Test fun sessionsReadOnlyBoundFilesAndRejectStaleCallbacks() {
        val root = folder.newFolder()
        val record = snapshot(root)
        val dir = File(root, record.directory)
        val verified = DebugBundleVerifier.verifyOfflineSnapshot(dir, url(release), record)!!.miniGame!!
        val game = MiniGamePackage.decode(verified.encode())
        assertEquals(verified, game)
        fun session(user: String) = MiniGameSession(root, user, app, id, build, game, false)
        assertTrue(runCatching { MiniGameSession(root, "first", build, id, build, game, false) }.isFailure)
        val first = session("first")
        val next = session("second")
        assertTrue(first.accepts(first.sessionId))
        assertFalse(next.accepts(first.sessionId))
        val foreign = File(root, "$build/$id/$build/assets/data.json").apply { parentFile!!.mkdirs(); writeText("[]") }
        assertEquals("{}", first.read("assets/data.json").decodeToString())
        File(dir, "unlisted.js").writeText("bad")
        for (path in listOf("../../../$build/$id/$build/assets/data.json", foreign.path, "unlisted.js", "https://x/game.js")) {
            assertTrue(runCatching { first.read(path) }.isFailure)
        }
        first.close()
        assertFalse(first.accepts(first.sessionId))
        assertTrue(runCatching { first.read("game.js") }.isFailure)
        File(dir, "game.js").writeText("tt.createCanvas(]")
        assertTrue(runCatching { next.read("game.js") }.isFailure)
    }

    @Test fun godotRequiresExactNativeDescriptor() {
        val manifest = gameFixture("release").put("entrypoint", "game.pck")
        val spec = manifest.getJSONObject("miniGame").put("engine", "godot").put("engineVersion", "4.4.1")
            .put("mode", "godot").put("renderer", "native").put("webOnly", false).put("requires", org.json.JSONArray())
        assertEquals("godot", parseMiniGame(manifest)!!.mode)
        for ((key, value) in mapOf("engineVersion" to "4.4.0", "renderer" to "web", "mode" to "game",
            "webOnly" to true, "engine" to "none", "requires" to org.json.JSONArray().put("audio"))) {
            val old = spec.get(key)
            spec.put(key, value)
            assertTrue(key, runCatching { parseMiniGame(manifest) }.isFailure)
            spec.put(key, old)
        }
    }
}
