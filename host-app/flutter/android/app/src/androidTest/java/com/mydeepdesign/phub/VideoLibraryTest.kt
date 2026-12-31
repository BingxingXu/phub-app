package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import okhttp3.Request
import okhttp3.Response
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.json.JSONArray

class VideoLibraryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val code get() = context.assets.open("video-hooks/brightness.js").bufferedReader().use { it.readText() }

    @Test fun journalCodecRejectsCloudStage() {
        val frame = VideoHook(code)
        val audio = VideoHook(code.replace("video.frames.read","video.audio.read")
            .replace("frames.analyze","audio.ready").replace("example.brightness","demo.voice"))
        val plan = VideoPlan(true,setOf(frame.digest,audio.digest))
        val pending = AnalysisResume("a".repeat(64),plan)
        assertNull(AnalysisResume.parse(pending.encode().replace(frame.digest,VideoTimeline.AI),pending.stamp))
    }

    @Test fun journalCodecRejectsChangedMediaAndTruncatedState() {
        val hook = VideoHook(code)
        val plan = VideoPlan(false,setOf(hook.digest))
        val stamp = "a".repeat(64)
        val resume = AnalysisResume(stamp,plan)
        assertEquals(resume,AnalysisResume.parse(resume.encode(),stamp))
        assertNull(AnalysisResume.parse(resume.encode(),"b".repeat(64)))
        assertNull(AnalysisResume.parse(resume.encode().dropLast(1),stamp))
        assertNull(AnalysisResume.parse(resume.encode().replace(hook.digest,"../file"),stamp))
    }

    @Test fun v2DoesNotSilentlyChangeScriptIntervalOrAcceptOldCheckpoints() {
        val script = """// {"apiVersion":2,"id":"demo","name":"Note","version":"1","hook":"tracks.analyze","intervalMs":1000,"permissions":["video.tracks.read"],"inputs":["dialogue"],"output":{"id":"marker","kind":"event","name":"Note"}}"""
        assertThrows(IllegalArgumentException::class.java) { VideoHook(script).sampleCount(10000001) }
        assertEquals(10000,VideoHook(script).sampleCount(10000000))
        val folder = File(context.cacheDir,"sample-"+java.util.UUID.randomUUID()).apply { check(mkdirs()) }
        try {
            val file = folder.resolve("video.mp4").apply { writeText("stream") }
            val stamp = folder.resolve("media.sha256").apply { writeText("a".repeat(64)) }
            val hook = VideoHook(code)
            val partial = folder.resolve("progress.partial")
            val rows = VideoTrack("light",FloatArray(16))
            val key = hook.checkpointKey(file,240000)!!
            partial.writeText(rows.encode())
            assertNull(hook.resume(partial,key,24))
            partial.writeText(hook.progressTrack(key,rows.values,emptyMap()).encode())
            assertEquals(16,hook.resume(partial,key,24)!!.values.size)
            assertNull(hook.resume(partial,hook.checkpointKey(file,230000),23))
            val prep = folder.resolve("prep.json").apply { writeText("A") }
            val imported = VideoHook(script)
            val before = imported.checkpointKey(file,240000)
            prep.writeText("B")
            assertNotEquals(before,imported.checkpointKey(file,240000))
            assertEquals(key,hook.checkpointKey(file,240000))
            stamp.writeText("b".repeat(64))
            assertNull(hook.resume(partial,hook.checkpointKey(file,240000),24))
            partial.writeText("{")
            assertNull(hook.resume(partial,key,24))
        } finally { folder.deleteRecursively() }
    }

    @Test fun rustPublicationRestoresCancelledAndInterruptedAudio() {
        val root = File(context.cacheDir,"publish-"+java.util.UUID.randomUUID()).apply { check(mkdirs()) }
        val output = root.resolve("analysis").apply { check(mkdirs()) }
        try {
            val marker = output.resolve(".audio-rollback").apply { check(mkdirs()) }
            marker.resolve("restore").writeText("silent")
            marker.resolve("silent").writeText("1")
            output.resolve("voice.track").writeText("bad")
            val other = output.resolve("unrelated.track").apply { writeText("keep") }
            assertTrue(AudioOutputs.read(output) { output.resolve("silent").isFile })
            assertFalse(output.resolve("voice.track").exists())
            val files = listOf("voice.track","whisper.track","activity.track","events.jsonl",AudioOutputs.BINDING)
            fun fill(dir: File) = files.forEach { dir.resolve(it).writeText("new") }
            val stage = output.resolve(".audio-staging").apply { check(mkdirs()) }
            fill(stage)
            var calls = 0
            assertThrows(InterruptedException::class.java) {
                HostCore.output(output,"audio") {
                    if (++calls == 3) throw InterruptedException()
                    true
                }
            }
            assertTrue(output.resolve("silent").isFile)
            assertTrue(files.none { output.resolve(it).exists() })
            AudioOutputs.publish(output, HostChatCall(), {}, ::fill)
            assertTrue(files.all { output.resolve(it).readText() == "new" })
            AudioOutputs.publish(output, HostChatCall(), {}) { it.resolve("silent").writeText("1") }
            assertTrue(files.none { output.resolve(it).exists() })
            assertEquals("keep",other.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun pollLiveAnalysisWithoutRebuildingTheLibrary() {
        org.junit.Assume.assumeTrue(BuildConfig.DEBUG && context.packageName.endsWith(".quality.minigametest"))
        check(HostSessionStore(context).load() == null)
        val owner = "poll-"+java.util.UUID.randomUUID()
        val ids = List(120) { HostMediaFiles.digest("$owner-$it") }
        val id = ids.last()
        val prefs = context.getSharedPreferences("video-library-v1",0)
        val dir = VideoLibrary.dir(context,id).apply { check(mkdirs()) }
        val edit = prefs.edit()
        val intent = android.content.Intent(context,HostFlutterActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        var host: HostFlutterActivity? = null
        try {
            VideoDownload(context,request("fmp4.m3u8"),dir,{_,_,_->}) { req ->
                response(req,media(req)).build()
            }.run()
            for ((i,key) in ids.withIndex()) edit.putString(key,JSONObject()
                .put("owner",owner).put("id",key).put("created",i).put("title","视频 $i")
                .put("state",if (key == id) "已下载" else "已暂停").put("url","hidden-$i").toString())
            check(edit.commit())
            val activity = instrumentation.startActivitySync(intent) as HostFlutterActivity
            host = activity
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Main) {
                var current = true
                val bridge = FlutterSettings(activity,HostOwner(owner,null),null) { current }
                suspend fun invoke(action: String, vararg params: Pair<String,Any>) =
                    bridge.call(mapOf("page" to "profile.videos","action" to action,*params))
                val codec = io.flutter.plugin.common.StandardMessageCodec.INSTANCE
                fun bytes(row: Map<*,*>) = requireNotNull(codec.encodeMessage(row)).position()
                try {
                    val full = invoke("read")
                    check(full["supportsAnalysisProgress"] == true)
                    check((full["videos"] as List<*>).size == ids.size)
                    val old = LongArray(5)
                    for (i in old.indices) {
                        val t = System.nanoTime()
                        check(bytes(invoke("read")) >= 10000)
                        old[i] = (System.nanoTime()-t)/1000
                    }
                    val start = invoke("analyze","id" to id,"selected" to listOf(VideoTimeline.AUDIO),
                        "selectedDigests" to emptyMap<String,String>(),"restart" to true)
                    val job = start["jobId"] as String
                    val query = mapOf("id" to id,"jobId" to job,"preparing" to true)
                    var maxBytes = 0
                    val compact = LongArray(60)
                    for (i in compact.indices) {
                        val t = System.nanoTime()
                        val row = invoke("read","progressOnly" to query)
                        maxBytes = maxOf(maxBytes,bytes(row))
                        compact[i] = (System.nanoTime()-t)/1000
                        check(row.keys == setOf("progress"))
                        val delta = row["progress"] as Map<*,*>
                        check(delta.keys == setOf("id","jobId","stage") && delta["id"] == id &&
                            delta["jobId"] == job && (delta["stage"] as String).isNotEmpty())
                    }
                    check(maxBytes < 1024)
                    current = false
                    val stale = runCatching { invoke("read","progressOnly" to query) }
                    check(stale.exceptionOrNull() is BusinessFailure)
                    current = true
                    for (change in listOf("jobId" to "old","id" to ids.first(),"preparing" to false)) {
                        check(invoke("read","progressOnly" to (query+change))["videos"] is List<*>)
                    }
                    val deadline = android.os.SystemClock.elapsedRealtime()+30000
                    var final: Map<String,Any?>
                    do {
                        kotlinx.coroutines.delay(100)
                        final = invoke("read","progressOnly" to query)
                        check(android.os.SystemClock.elapsedRealtime() < deadline)
                    } while (final["progress"] != null)
                    val done = (final["videos"] as List<*>).map { it as Map<*,*> }.single { it["id"] == id }
                    check(done["active"] == false && done["audioReusable"] == true && done["tracks"] == 3)
                    val fullBytes = bytes(start)
                    check(fullBytes > 20*maxBytes)
                    instrumentation.sendStatus(0,android.os.Bundle().apply {
                        putString("stream","VideoLibrary poll rows=120 fullBytes=$fullBytes progressMaxBytes=$maxBytes full5P50Us=${old.sorted()[2]} progress60P50Us=${compact.sorted()[30]} progressP95Us=${compact.sorted()[56]} stale=blocked terminalTracks=3\n")
                    })
                } finally { bridge.dispose() }
            }
        } finally {
            host?.let { instrumentation.runOnMainSync { it.finish() } }
            val clear = prefs.edit()
            ids.forEach { clear.remove(it) }
            check(clear.commit())
            dir.deleteRecursively()
        }
    }

    @Test fun detailLookupChecksOwnershipWithoutParsingTheLibrary() {
        val prefs = context.getSharedPreferences("video-library-v1",0)
        val owner = "lookup-" + java.util.UUID.randomUUID()
        val ids = List(120) { HostMediaFiles.digest("$owner-$it") }
        val key = ids.last()
        val edit = prefs.edit()
        val payload = "v".repeat(1600)
        for ((i,id) in ids.withIndex()) edit.putString(id, JSONObject().put("id",id)
            .put("created",i).put("owner",owner).put("title","item-$i").put("url",payload).toString())
        try {
            check(edit.commit())
            fun load() = VideoLibrary.lookup(context,owner,key)?.getString("title")
            assertEquals("item-119",load())
            assertNull(VideoLibrary.lookup(context,owner+"-other",key))
            assertNull(VideoLibrary.lookup(context,owner,"counter"))
            assertNull(VideoLibrary.lookup(context,owner,"../$key"))
            fun elapsed(operation: () -> String?): Long {
                val start = System.nanoTime()
                check(operation() == "item-119")
                return (System.nanoTime()-start)/1000
            }
            val before = List(20) { elapsed { VideoLibrary.list(context,owner)
                .single { it.getString("id") == key }.getString("title") } }.sorted()
            val after = List(240) { elapsed { load() } }.sorted()
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putString("stream","VideoLibrary lookup 120 rows scan20P50Us=${before[10]} direct240P50Us=${after[120]} direct240P95Us=${after[227]}\n")
            })
            check(prefs.edit().putString(key,prefs.getString(ids.first(),null)).commit())
            assertNull(VideoLibrary.lookup(context,owner,key))
            check(prefs.edit().putString(key,"{").commit())
            assertNull(VideoLibrary.lookup(context,owner,key))
        } finally {
            val cleanup = prefs.edit()
            ids.forEach { cleanup.remove(it) }
            check(cleanup.commit())
        }
    }
    private fun request(path: String) = JSONObject().put("url","https://8.8.8.8/$path")
        .put("hosts",JSONArray(listOf("8.8.8.8"))).put("anyHost",false).put("consent","test.network")
    private fun response(req: Request, data: ByteArray) = Response.Builder().request(req)
        .protocol(Protocol.HTTP_1_1).message("OK").code(200).body(data.toResponseBody())
    private fun media(req: Request) = instrumentation.context.assets.open("video-test/"+req.url.pathSegments.last())
        .use { it.readBytes() }

    @Test fun authorizedAesHlsSurvivesPageClose() {
        lateinit var task: JSONObject
        launchRuntimeFixture().use { scenario ->
            lateinit var page: HostCapabilitySession
            lateinit var sheet: HostSheet
            val url = "https://dns.google/mpegts.m3u8"
            scenario.onActivity { activity ->
                page = HostCapabilitySession(activity,"test","video","v1","b1",listOf("dns.google"),false,false)
                sheet = requireNotNull(VideoLibrary.offer(activity,page,url,"test"))
                sheet.show()
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                try {
                    assertTrue(sheet.isShowing)
                    sheet.dismiss()
                    task = page.videoRequest(url,"test")
                    page.pauseMedia()
                } finally { page.close() }
            }
        }
        val dir = File.createTempFile("video","test",context.cacheDir).apply { delete(); mkdirs() }
        try {
            val keys = listOf(ByteArray(16) { it.toByte() },ByteArray(16) { (it+16).toByte() })
            val requested = mutableListOf<String>()
            val file = VideoDownload(context,JSONObject(task.toString()),dir,{_,_,_->}) { req ->
                val path = req.url.pathSegments.last()
                requested.add(path)
                when {
                    path.endsWith("m3u8") -> {
                        val playlist = String(media(req)).replace("#EXT-X-MEDIA-SEQUENCE:0","#EXT-X-MEDIA-SEQUENCE:7")
                            .replaceFirst("#EXTINF:","#EXT-X-KEY:METHOD=AES-128,URI=\"key0\"\n#EXTINF:")
                            .replace("mpegts0.ts","mpegts0.ts\n#EXT-X-KEY:METHOD=AES-128,URI=\"key1\",IV=0x2a")
                        response(req,playlist.toByteArray()).build()
                    }
                    path.startsWith("key") -> response(req,keys[path.last().digitToInt()])
                        .header("Cache-Control","no-store").build()
                    else -> {
                        val i = if (path.endsWith("0.ts")) 0 else 1
                        val iv = ByteArray(16).also { it[15] = if (i==0) 7 else 42 }
                        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
                        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,javax.crypto.spec.SecretKeySpec(keys[i],"AES"),
                            javax.crypto.spec.IvParameterSpec(iv))
                        response(req,cipher.doFinal(media(req))).build()
                    }
                }
            }.run()
            assertEquals(listOf("mpegts.m3u8","key0","mpegts0.ts","key1","mpegts1.ts"),requested)
            assertTrue(verifyVideo(file,4000000) in 3800L..4300L)
            assertFalse(dir.resolve("parts").exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun protectedOrUnauthorizedSourcesFailBeforeAnySegment() {
        for (key in listOf("METHOD=SAMPLE-AES,URI=\"key\"",
                "METHOD=AES-128,URI=\"https://unlisted.example/key\"",
                "METHOD=AES-128,URI=\"key\",KEYFORMAT=\"other\"")) {
            val dir = File.createTempFile("video","test",context.cacheDir).apply { delete(); mkdirs() }
            try {
                var calls = 0
                val job = VideoDownload(context,request("mpegts.m3u8"),dir,{_,_,_->}) { req ->
                    calls++
                    val data = String(media(req)).replaceFirst("#EXTINF:","#EXT-X-KEY:$key\n#EXTINF:")
                    response(req,data.toByteArray()).build()
                }
                assertTrue(runCatching { job.run() }.isFailure)
                assertEquals(1,calls)
                assertFalse(dir.resolve("video.mp4").exists())
            } finally { dir.deleteRecursively() }
        }
    }

    @Test fun incompletePlaylistNeverPublishedAndRetryUsesDownloadedParts() {
        val dir = File.createTempFile("video", "test",context.cacheDir).apply { delete(); mkdirs() }
        try {
            var calls = 0
            var missing = true
            val download = VideoDownload(context,request("mpegts.m3u8"),dir,{_,_,_->}) { req ->
                if (req.url.encodedPath.endsWith("0.ts")) calls++
                val reply = response(req,media(req))
                if (missing && req.url.encodedPath.endsWith("1.ts")) reply.code(404)
                reply.build()
            }
            assertTrue(runCatching { download.run() }.isFailure)
            assertFalse(dir.resolve("video.mp4").exists())
            assertFalse(dir.resolve("analysis").exists())
            missing = false
            assertTrue(download.run().isFile)
            assertEquals(1,calls)
        } finally { dir.deleteRecursively() }
    }

    @Test fun unauthorizedSegmentsAreNeverRequested() {
        val dir = File.createTempFile("video", "test",context.cacheDir).apply { delete(); mkdirs() }
        try {
            val calls = mutableListOf<String>()
            val download = VideoDownload(context,request("mpegts.m3u8"),dir,{_,_,_->}) { req ->
                calls.add(req.url.host)
                response(req,String(media(req)).replace("mpegts0.ts","https://unlisted.example/0.ts").toByteArray()).build()
            }
            assertTrue(runCatching { download.run() }.isFailure)
            assertEquals(listOf("8.8.8.8"),calls)
            assertFalse(dir.resolve("video.mp4").exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun localHttpDownloadResumesOnlyWithRememberedOrigin() {
        val owner = "video-test-"+java.util.UUID.randomUUID()
        val app = "lan"
        val grants = context.getSharedPreferences(ServiceOrigin.scope(owner,app),0)
        val dir = File(context.cacheDir,owner).apply { mkdirs() }
        val host = InstrumentationRegistry.getArguments().getString("videoTestBind","127.0.0.1")
        require(ServiceOrigin.local(host))
        val server = java.net.ServerSocket(0,4,java.net.InetAddress.getByName(host))
        val origin = "http://$host:${server.localPort}"
        val task = request("sample.mp4").put("url","$origin/video.mp4").put("appId",app)
            .put("owner",owner).put("anyHost",true)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val data = VideoDownload(context,request("fmp4.m3u8"),dir.resolve("source"),{_,_,_->}) {
                response(it,media(it)).build()
            }.run().readBytes()
            val split = data.size/2
            dir.resolve("parts").mkdirs()
            dir.resolve("parts/validator").writeText("v1")
            dir.resolve("assembling.mp4").writeBytes(data.copyOf(split))
            fun download() = VideoDownload(context,JSONObject(task.toString()),dir,{_,_,_->}).run()
            assertTrue(runCatching { download() }.exceptionOrNull() is VideoFailure)
            grants.edit().putStringSet("origins",setOf(origin)).commit()
            val served = executor.submit {
                server.soTimeout = 10000
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val headers = socket.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
                    assertTrue(headers.contains("Host: $host:${server.localPort}"))
                    assertTrue(headers.contains("Range: bytes=$split-"))
                    val out = socket.getOutputStream()
                    out.write(("HTTP/1.1 206 Partial Content\r\nContent-Length: ${data.size-split}\r\n"+
                        "Content-Range: bytes $split-${data.lastIndex}/${data.size}\r\nETag: v1\r\nConnection: close\r\n\r\n").toByteArray())
                    out.write(data,split,data.size-split)
                    out.flush()
                }
            }
            assertArrayEquals(data,download().readBytes())
            served.get()
        } finally {
            server.close()
            executor.shutdownNow()
            grants.edit().clear().commit()
            dir.deleteRecursively()
        }
    }

    @Test fun lanPlaylistChecksEveryOriginAndRevocation() {
        val owner = "video-test-"+java.util.UUID.randomUUID()
        val app = "lan"
        val origin = "http://192.168.1.22:8080"
        val other = "http://192.168.1.22:8081"
        val grants = context.getSharedPreferences(ServiceOrigin.scope(owner,app),0)
        val dir = File(context.cacheDir,owner).apply { mkdirs() }
        val task = request("unused").put("owner",owner).put("appId",app).put("anyHost",true)
            .put("url","$origin/media/list").put("storageConsent","$owner.storage")
        val calls = mutableListOf<String>()
        fun download(replace: String? = null, revoke: Boolean = false): File {
            calls.clear()
            return VideoDownload(context,task,dir,{_,_,_->}) { req ->
                calls.add(req.url.encodedPath)
                if (req.url.encodedPath == "/media/list") {
                    assertEquals("sid=test-session",req.header("Cookie"))
                    val playlist = String(instrumentation.context.assets.open("video-test/mpegts.m3u8").use { it.readBytes() })
                    if (revoke) grants.edit().remove("origins").commit()
                    response(req,playlist.replace("mpegts0.ts",replace ?: "mpegts0.ts").toByteArray())
                        .header("Content-Type","application/vnd.apple.mpegurl").build()
                } else {
                    assertNull(req.header("Cookie"))
                    response(req,media(req)).build()
                }
            }.run()
        }
        try {
            val target=ServiceOrigin.parse("$origin/media/list")
            NetworkSessions(grants).save(target,listOf(checkNotNull(okhttp3.Cookie.parse(target,"sid=test-session; Path=/media/list; HttpOnly"))))
            grants.edit().putStringSet("origins",setOf(origin,other)).commit()
            for (key in listOf("owner","appId")) {
                val old = task.getString(key)
                task.put(key,"unrelated")
                assertTrue(runCatching { download() }.exceptionOrNull() is VideoFailure)
                assertTrue(calls.isEmpty())
                task.put(key,old)
            }
            for (address in listOf(other,"http://example.com","https://192.168.1.22:8080")) {
                assertTrue(runCatching { download("$address/mpegts0.ts") }.exceptionOrNull() is VideoFailure)
                assertTrue(calls.all { it == "/media/list" })
            }
            assertTrue(runCatching { download(revoke=true) }.exceptionOrNull() is VideoFailure)
            assertEquals(listOf("/media/list"),calls)
            grants.edit().putStringSet("origins",setOf(origin)).commit()
            assertTrue(download().isFile)
            assertTrue("/media/mpegts0.ts" in calls)
        } finally {
            grants.edit().clear().commit()
            dir.deleteRecursively()
        }
    }

    @Test fun mp4ResumeAndOfflineJob() {
        // Exercise scheduling as a foreground user. A background-only test process
        // can remain deferred by the device's JobScheduler for the whole test.
        launchRuntimeFixture().use { checkLocalAnalysis() }
    }

    private fun checkLocalAnalysis() {
        val owner = "video-test-"+java.util.UUID.randomUUID().toString()
        val id = HostMediaFiles.digest(owner)
        val folder = VideoLibrary.dir(context,id).apply { mkdirs() }
        val task = request("sample.mp4").put("id",id).put("owner",owner).put("title","视频测试").put("keep",false)
        try {
            val data = VideoDownload(context,request("fmp4.m3u8"),folder.resolve("source"),{_,_,_->}) { req ->
                response(req,media(req)).build()
            }.run().readBytes()
            val split = data.size/2
            folder.resolve("parts").mkdirs()
            folder.resolve("parts/validator").writeText("v1")
            folder.resolve("assembling.mp4").writeBytes(data.copyOf(split))
            val result = VideoDownload(context,task,folder,{_,_,_->}) { req ->
                assertEquals("bytes=$split-",req.header("Range"))
                assertEquals("v1",req.header("If-Range"))
                response(req,data.copyOfRange(split,data.size)).code(206).header("ETag","v1")
                    .header("Content-Range","bytes $split-${data.lastIndex}/${data.size}").build()
            }.run()
            assertArrayEquals(data,result.readBytes())
            assertTrue(VideoLibrary.enqueue(context,task))
            assertFalse(VideoLibrary.enqueue(context,task))
            assertTrue(VideoLibrary.list(context,owner+"-other").isEmpty())
            val until = android.os.SystemClock.elapsedRealtime()+45000
            while (VideoLibrary.list(context,owner).single().optBoolean("active") &&
                android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(250)
            val done = VideoLibrary.list(context,owner).single()
            assertEquals("已完成",done.getString("state"))
            assertEquals(3,VideoLibrary.tracks(folder).size)
            assertFalse(VideoLibrary.action(context,id,"media"))
            assertTrue(result.exists())
            assertFalse(VideoLibrary.action(context,id,"redo",VideoPlan(false)))
            assertFalse(VideoLibrary.action(context,id,"redo",VideoPlan(false,setOf("missing"))))
            assertEquals(3,VideoLibrary.tracks(folder).size)
            assertTrue(VideoLibrary.action(context,id,"analysis"))
            assertEquals(0,VideoLibrary.tracks(folder).size)
            assertTrue(result.exists())
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val brightness = requireNotNull(VideoLibrary.brightness(context))
                assertTrue(VideoLibrary.action(context,id,"redo",VideoPlan(false,setOf(brightness.digest))))
                val deadline = android.os.SystemClock.elapsedRealtime()+45000
                while (VideoLibrary.list(context,owner).single().optBoolean("active") &&
                    android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(250)
                assertEquals("画面亮度",VideoLibrary.tracks(folder).single().name)
            }
            assertTrue(VideoLibrary.action(context,id,"delete"))
            assertFalse(folder.exists())
            assertTrue(VideoLibrary.list(context,owner).isEmpty())
        } finally {
            VideoLibrary.action(context,id,"pause")
            VideoLibrary.action(context,id,"delete")
            folder.deleteRecursively()
        }
    }

    private fun checkStream(kind: String) {
        val dir = File.createTempFile("video", "test", context.cacheDir).apply { delete(); mkdirs() }
        try {
            val file = VideoDownload(context,request("$kind.m3u8"),dir,{_,_,_->}) { req ->
                response(req,media(req)).build()
            }.run()
            val duration = verifyVideo(file,4000000)
            assertTrue(duration in 3800L..4300L)
            val output = dir.resolve("analysis")
            analyzeAudio(context,file,output,duration,HostChatCall()) {}
            val hook = VideoHook(context.assets.open("video-hooks/brightness.js").bufferedReader().use { it.readText() })
            hook.run(context,file,output,duration) {}
            val tracks = VideoLibrary.tracks(dir)
            assertEquals(4,tracks.size)
            assertTrue(tracks.first { it.name == "画面亮度" }.values.first() in 0.1f..0.9f)
            assertTrue(output.resolve("events.jsonl").readText().contains("whispering"))
        } finally { dir.deleteRecursively() }
    }
    @Test fun audioDependencyRerunUsesOnlyVerifiedCurves() {
        val owner = "reuse-"+java.util.UUID.randomUUID()
        val dir = File(context.cacheDir,owner).apply { check(mkdir()) }
        val code = context.assets.open("video-hooks/voice-level.js").bufferedReader().use { it.readText() }
        val hook = VideoLibrary.install(context,owner,code)
        try {
            val file = VideoDownload(context,request("fmp4.m3u8"),dir,{_,_,_->}) { req ->
                response(req,media(req)).build()
            }.run()
            val duration = verifyVideo(file,4000000)
            val output = dir.resolve("analysis")
            val start = System.nanoTime()
            analyzeAudio(context,file,output,duration,HostChatCall()) {}
            val scoreMs = (System.nanoTime()-start)/1000000
            check(AudioOutputs.reusable(dir))
            val times = List(120) {
                val t = System.nanoTime()
                check(AudioOutputs.reusable(dir))
                (System.nanoTime()-t)/1000
            }.sorted()
            val originals = VideoTimeline.audio.map { output.resolve("$it.track") } +
                listOf(output.resolve("events.jsonl"),output.resolve(AudioOutputs.BINDING))
            fun snapshot() = originals.map { it.lastModified() to HostMediaFiles.checksum(it) }
            val before = snapshot()
            val args = mapOf("selected" to listOf(hook.id),"selectedDigests" to mapOf(hook.id to hook.digest),
                "reuseAudio" to true)
            val plan = VideoTimeline.request(args,VideoLibrary.catalog(context,owner,true)).plan
            val outcome = runCatching {
                VideoLibrary.analyze(context,dir,owner,plan,duration,true) { name,_ ->
                    assertEquals(hook.name,name)
                    throw InterruptedException()
                }
            }
            assertTrue(outcome.exceptionOrNull() is InterruptedException)
            val journal = requireNotNull(AnalysisResume.read(dir))
            assertEquals(true,journal.snapshot()["reuseAudio"])
            assertEquals(false,journal.snapshot()["sound"])
            fun rerun(restart: Boolean) = VideoLibrary.analyze(context,dir,owner,plan,duration,restart) { name,_ ->
                assertEquals(hook.name,name)
            }
            val resume = System.nanoTime()
            assertEquals("已完成",rerun(false))
            val reusedMs = (System.nanoTime()-resume)/1000000
            assertNull(AnalysisResume.read(dir))
            assertEquals("已完成",rerun(true))
            assertEquals(before,snapshot())
            val original = VideoTrack.load(output.resolve("voice.track"))
            val result = VideoTrack.load(output.resolve("${hook.digest}.track"))
            assertEquals(original.values.first(),result.values.single(),0.00001f)
            assertNotEquals("无采样",result.labels[0])
            check(output.resolve("activity.track").delete())
            assertFalse(AudioOutputs.reusable(dir))
            assertTrue(runCatching { rerun(true) }.isFailure)
            assertFalse(output.resolve("activity.track").exists())
            instrumentation.sendStatus(0,android.os.Bundle().apply {
                putString("stream","VideoLibrary audioReuse clipMs=$duration scoreMs=$scoreMs hookResumeMs=$reusedMs metadata120P95Us=${times[113]} repeat=ok missing=blocked curves+events=unchanged\n")
            })
        } finally {
            VideoLibrary.uninstall(context,owner,hook)
            dir.deleteRecursively()
        }
    }

    @Test fun tsAudioAndFrames() = checkStream("mpegts")
    @Test fun fragmentedAudioAndFrames() = checkStream("fmp4")
    @Test fun rejectAdditionalPermissions() {
        val code = context.assets.open("video-hooks/brightness.js").bufferedReader().use { it.readText() }
        assertTrue(runCatching { VideoHook(code.replace("video.frames.read","network.request")) }.isFailure)
    }
}
