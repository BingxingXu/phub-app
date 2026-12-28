package com.mydeepdesign.phub

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun nativeFixture() = PhaserNativeGateTest::class.java.getResource("/phaser-native.json")!!.readText()

class PhaserNativeGateTest {
    @get:Rule val folder = TemporaryFolder()
    private val app = UUID.randomUUID().toString()
    private val build = UUID.randomUUID().toString()
    private val spec = parseGameSpec(JSONObject(nativeFixture()))
    private val contents = mapOf(
        "game.js" to "run()",
        "assets/sub/a.json" to "{}",
        "game.json" to """{"deviceOrientation":"landscape"}""",
        "phub-game.json" to nativeFixture(),
    )
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private val game = MiniGamePackage(app, build, build, spec, contents.map { (key, value) ->
        MiniGameFile(key, value.toByteArray().size.toLong(), digest(value))
    })
    private val trusted = digest(listOf("assets/sub/a.json", "game.js", "game.json", "phub-game.json")
        .joinToString(",", "[", "]") { path ->
            val data = contents.getValue(path)
            "[\"$path\",${data.toByteArray().size},\"${digest(data)}\"]"
        })

    @Test fun hostBuildControlsAdmissionRegardlessOfFileOrder() {
        val gate = PhaserNativeGate(true, true, 1, trusted)
        assertTrue(gate.available)
        assertTrue(gate.verify(game.copy(files = game.files.reversed())))
        for (disabled in listOf(PhaserNativeGate(false, true, 1, trusted), PhaserNativeGate(true, false, 1, trusted),
            PhaserNativeGate(true, true, 0, trusted), PhaserNativeGate(true, true, 2, trusted),
            PhaserNativeGate(true, true, 1, ""))) {
            assertFalse(disabled.available)
            assertFalse(disabled.verify(game))
        }
        assertFalse(gate.verify(game.copy(releaseId = app)))
        assertFalse(gate.verify(game.copy(spec = spec.copy(engineVersion = "3.90.1"))))
        assertFalse(gate.verify(game.copy(spec = spec.copy(requires = spec.requires + "bluetooth"))))
        assertFalse(gate.verify(game.copy(files = game.files + MiniGameFile("b.js", 0, digest("")))))
        assertFalse(gate.verify(game.copy(files = game.files.map {
            if (it.path.startsWith("assets")) it.copy(sha256 = digest("[]")) else it
        })))
        assertTrue(runCatching { game.copy(files = game.files + game.files.first()) }.isFailure)
    }

    @Test fun webGLRequiresMatchingRendererCapabilityAndSeparateDigest() {
        val json = JSONObject(nativeFixture())
        val metadata = json.getJSONObject("miniGame").put("renderer", "webgl")
        assertTrue(runCatching { parseGameSpec(json) }.isFailure)
        metadata.getJSONArray("requires").put("phaser-webgl-v1")
        val gl = game.copy(spec = parseGameSpec(json))
        val gate = PhaserNativeGate(true, true, 1, "0".repeat(64), trusted)
        assertTrue(gate.verify(gl))
        assertFalse(gate.verify(game))
        assertFalse(PhaserNativeGate(true, true, 1, trusted).verify(gl))
        val published = gl.copy(releaseId = app)
        assertFalse(gate.verify(published))
        gate.requireTrusted(published, privateRelease = true)
        assertTrue(runCatching { gate.requireTrusted(gl, privateRelease = true) }.isFailure)
        assertTrue(runCatching { PhaserNativeGate(true, true, 1, trusted)
            .requireTrusted(game.copy(releaseId = app), privateRelease = true) }.isFailure)
        metadata.put("renderer", "canvas2d")
        assertTrue(runCatching { parseGameSpec(json) }.isFailure)
    }

    @Test fun signedCanvasIndexIsBoundToTheReleaseAndSurvivesProcessTransfer() {
        val keys = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val version = UUID.randomUUID().toString()
        val now = System.currentTimeMillis() / 1000
        fun hex(data: ByteArray) = data.joinToString("") { "%02x".format(it) }
        fun receipt(from: Long = now - 5, until: Long = now + 600): String {
            val message = "phub-canvas-v1|$app|$version|$build|$trusted|$from|$until"
            return message + "|" + hex(java.security.Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.private)
                update(message.toByteArray())
                sign()
            })
        }
        val key = hex(keys.public.encoded)
        val gate = PhaserNativeGate(true, true, 1, "", reviewedPackages = emptyMap(), canvasKey = key)
        val proof = receipt()
        val published = game.copy(releaseId = version, canvasApproval = proof)
        assertTrue(gate.available)
        gate.requireTrusted(MiniGamePackage.decode(published.encode()), reviewedRelease = true)
        assertFalse(gate.verify(published))
        val origin = "https://release.example/".toHttpUrl()
        val url = origin.resolve("/distribution/v1/apps/$app/manifest")!!
        assertTrue(CanvasApproval.discovers(url, origin, proof, key))
        assertTrue(CanvasApproval.sameRelease(proof, receipt(now - 1, now + 800)))
        assertFalse(CanvasApproval.sameRelease(proof, proof.replace(version,app)))
        assertFalse(CanvasApproval.sameRelease(proof, proof.replace(trusted,"a".repeat(64))))
        assertFalse(CanvasApproval.discovers(url, origin, proof, key, now + 600))
        assertFalse(CanvasApproval.discovers(url.newBuilder().query("x=1").build(), origin, proof, key))
        assertFalse(CanvasApproval.discovers(url.newBuilder().host("other.example").build(), origin, proof, key))
        assertFalse(CanvasApproval.discovers(url, origin, proof.replace(app,build), key))
        for (bad in listOf(published.copy(appId = build), published.copy(buildId = app),
            published.copy(releaseId = app), published.copy(canvasApproval = null),
            published.copy(spec = spec.copy(deviceOrientation = "portrait")),
            published.copy(files = game.files + MiniGameFile("extra.js", 0, digest(""))),
            published.copy(canvasApproval = proof.dropLast(2) + "ff00"),
            published.copy(canvasApproval = receipt(now-600, now-1)),
            published.copy(canvasApproval = receipt(now+300, now+600)),
            published.copy(canvasApproval = receipt(now-10, now+90*86400)))) {
            assertTrue(runCatching { gate.requireTrusted(bad, reviewedRelease = true) }.isFailure)
        }
        assertTrue(runCatching { gate.requireTrusted(published, privateRelease = true, reviewedRelease = true) }.isFailure)
        assertTrue(runCatching { PhaserNativeGate(true,true,1,"",reviewedPackages = emptyMap())
            .requireTrusted(published, reviewedRelease = true) }.isFailure)
    }

    @Test fun reviewedHostBindsAppToDigestAndRejectsDebugAndPrivatePackages() {
        val gate = PhaserNativeGate(true, true, 1, "", reviewedPackages = mapOf(app to setOf(trusted)))
        val published = game.copy(releaseId = UUID.randomUUID().toString())
        assertTrue(gate.available)
        gate.requireTrusted(published, reviewedRelease = true)
        assertFalse(gate.verify(game))
        assertTrue(runCatching { gate.requireTrusted(published, privateRelease = true) }.isFailure)
        val gl = spec.copy(renderer = "webgl", requires = spec.requires + PHASER_WEBGL)
        for (bad in listOf(game, published.copy(appId = build), published.copy(spec = gl),
            published.copy(spec = spec.copy(deviceOrientation = "portrait")),
            published.copy(files = game.files + MiniGameFile("extra.js", 0, digest(""))))) {
            assertTrue(runCatching { gate.requireTrusted(bad, reviewedRelease = true) }.isFailure)
        }
        val debug = PhaserNativeGate(true, true, 1, trusted)
        assertTrue(runCatching { debug.requireTrusted(published, reviewedRelease = true) }.isFailure)
    }

    @Test fun reviewedManifestsRequireCanonicalHttpsAuthenticationAndStrictPublicFlag() {
        val origin = "https://release.example/".toHttpUrl()
        val id = "11111111-2222-4333-8444-555555555555"
        val url = origin.resolve("/distribution/v1/apps/$id/manifest")!!
        val json = JSONObject().put("appId", id).put("public", true)
        assertTrue(PhaserNativeGate.reviewedManifest(url, origin, json, true))
        assertFalse(PhaserNativeGate.reviewedManifest(url, origin, json, false))
        assertFalse(PhaserNativeGate.reviewedManifest(url, null, json, true))
        for (other in listOf(url.newBuilder().host("other.example").build(), url.newBuilder().query("v=1").build(),
            url.newBuilder().port(9443).build(), url.newBuilder().scheme("http").build(),
            url.toString().replace(id, app).toHttpUrl(), url.toString().replace("/v1/", "/v2/").toHttpUrl())) {
            assertFalse(PhaserNativeGate.reviewedManifest(other, origin, json, true))
        }
        for (value in listOf(false, true, JSONObject.NULL)) {
            assertFalse(PhaserNativeGate.reviewedManifest(url, origin, json.put("phaserPrivate", value), true))
        }
        json.remove("phaserPrivate")
        for (value in listOf(false, "true", 1, JSONObject.NULL)) {
            assertFalse(PhaserNativeGate.reviewedManifest(url, origin, json.put("public", value), true))
        }
    }

    @Test fun canvasDimensionsBelongToTheVerifiedPackageOnEveryLaunch() {
        val root = folder.newFolder()
        val release = UUID.randomUUID().toString()
        val directory = File(root, "$app/$release/$build")
        contents.forEach { (name, value) ->
            File(directory, name).apply { parentFile!!.mkdirs(); writeText(value) }
        }
        val file = File(directory, "phub-viewport.json")
        fun sized(data: String): MiniGamePackage = game.copy(releaseId = release,
            files = game.files + MiniGameFile(file.name, data.toByteArray().size.toLong(), digest(data)))
        val a = """{"width":960,"height":640}"""
        val b = """{"height":720,"width":960}"""
        val indexes = listOf(a,b).map { PhaserNativeGate.indexDigest(sized(it).files) }.toSet()
        val gate = PhaserNativeGate(true,true,1,"", reviewedPackages = mapOf(app to indexes))
        for ((text,height) in listOf(a to 640, b to 720)) {
            val selected = sized(text)
            file.writeText(text)
            MiniGameSession(root,"guest",app,release,build,selected,false).use { session ->
                val size = gate.verifyCache(root,selected,session,reviewedRelease=true)
                assertEquals(960, size.width)
                assertEquals(height, size.height)
                file.writeText(text.replace("960","961"))
                assertTrue(runCatching { gate.verifyCache(root,selected,session,reviewedRelease=true) }.isFailure)
                val other = sized(text.replace("960","961"))
                assertTrue(runCatching { gate.requireTrusted(other, reviewedRelease=true) }.isFailure)
                MiniGameSession(root,"guest",app,release,build,other,false).use { wrong ->
                    assertTrue(runCatching { gate.verifyCache(root,selected,wrong,reviewedRelease=true) }.isFailure)
                }
            }
        }
    }

    @Test fun rejectBadCanvasBeforeReplacingTheInstalledPackage() {
        val dir = folder.newFolder()
        contents.forEach { (name, value) -> File(dir,name).apply { parentFile!!.mkdirs(); writeText(value) } }
        assertTrue(game.matchesMetadata(dir))
        val config = File(dir, PhaserCanvas.PATH)
        val good = """{"width":320,"height":180}"""
        for (raw in listOf(good, "{}", " ".repeat(257) + good)) {
            config.writeText(raw)
            val candidate = game.copy(files = game.files + MiniGameFile(config.name, config.length(), digest(raw)))
            assertEquals(raw == good, candidate.matchesMetadata(dir))
        }
    }

    @Test fun malformedOrExcessiveCanvasNeverFallsBackToLegacyDimensions() {
        val good = PhaserCanvas.parse("""{ "height": 768, "width": 1024 }""")
        assertEquals(1024, good.width)
        assertEquals(768, good.height)
        for (raw in listOf("", "null", "{}", """{"width":800}""",
            """{"width":800,"height":600,"extra":1}""", """{"width":1,"width":2,"height":3}""",
            """{"width":10,"width":10}""", """{"width":800,"height":600}[]""")) {
            assertTrue(raw, runCatching { PhaserCanvas.parse(raw) }.isFailure)
        }
        for (bad in listOf("0","-1","4097","9999999999999","1.5","2e1","01","true","null","\"2\"")) {
            assertTrue(bad, runCatching { PhaserCanvas.parse("""{"width":$bad,"height":300}""") }.isFailure)
        }
    }

    @Test fun retryRechecksEveryFileAndRejectsUnlistedCacheEntries() {
        val root = folder.newFolder()
        val directory = File(root, "$app/$build/$build")
        contents.forEach { (name, value) ->
            File(directory, name).apply { parentFile!!.mkdirs(); writeText(value) }
        }
        File(directory, ".complete").writeText("verified")
        val gate = PhaserNativeGate(true, true, 1, trusted)
        MiniGameSession(root, "guest", app, build, build, game, false).use { session ->
            fun verify() = runCatching { gate.verifyCache(root, game, session) }
            val legacy = verify().getOrThrow()
            assertEquals(1080, legacy.width)
            assertEquals(540, legacy.height)
            val asset = File(directory, "assets/sub/a.json")
            asset.writeText("[]")
            assertTrue(verify().isFailure)
            asset.writeText("{}")
            verify().getOrThrow()
            File(directory, "assets/extra.js").writeText("unlisted")
            assertTrue(verify().isFailure)
        }
    }

    @Test fun metadataRequiresSameMarkerAndNoRemoteMedia() {
        val metadata = JSONObject(nativeFixture())
        val config = JSONObject(contents.getValue("game.json"))
        assertTrue(spec.matchesMetadata(metadata, config))
        val changed = JSONObject(nativeFixture())
        changed.getJSONObject("miniGame").put("webOnly", true)
            .put("requires", org.json.JSONArray(phaserCapabilities - PHASER_NATIVE))
        assertFalse(spec.matchesMetadata(changed, config))
        assertFalse(spec.matchesMetadata(metadata, config.put("mediaHosts", "invalid")))
        assertFalse(spec.matchesMetadata(metadata, config.put("mediaHosts", org.json.JSONArray().put("example.org"))))
    }
    @Test fun overlappingReviewsOnlyTrustExplicitIndexesAndRespectRetirement() {
        val previous = game.copy(releaseId = UUID.randomUUID().toString())
        val next = previous.copy(files = game.files + MiniGameFile("new.png", 2, digest("ok")))
        val current = PhaserNativeGate.indexDigest(next.files)
        fun gate(value: Any): PhaserNativeGate {
            val catalog = JSONObject().put(app, value)
            return PhaserNativeGate(true, true, 1, "", reviewedPackages = PhaserNativeGate.reviews(catalog))
        }
        val overlap = gate(org.json.JSONArray().put(trusted).put(current))
        overlap.requireTrusted(previous, reviewedRelease = true)
        overlap.requireTrusted(next, reviewedRelease = true)
        assertTrue(runCatching { overlap.requireTrusted(next.copy(appId=build), reviewedRelease = true) }.isFailure)
        assertTrue(runCatching { gate(current).requireTrusted(previous, reviewedRelease = true) }.isFailure)
        for (bad in listOf("[]", """["$trusted",null]""", """["$trusted","$trusted"]""")) {
            assertTrue(runCatching { gate(org.json.JSONArray(bad)) }.isFailure)
        }
    }
}
