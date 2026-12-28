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
            analyzeAudio(context,file,output,duration) {}
            val hook = VideoHook(context.assets.open("video-hooks/brightness.js").bufferedReader().use { it.readText() })
            hook.run(context,file,output,duration) {}
            val tracks = VideoLibrary.tracks(dir)
            assertEquals(4,tracks.size)
            assertTrue(tracks.first { it.name == "画面亮度" }.values.first() in 0.1f..0.9f)
            assertTrue(output.resolve("events.jsonl").readText().contains("whispering"))
        } finally { dir.deleteRecursively() }
    }
    @Test fun tsAudioAndFrames() = checkStream("mpegts")
    @Test fun fragmentedAudioAndFrames() = checkStream("fmp4")
    @Test fun rejectAdditionalPermissions() {
        val code = context.assets.open("video-hooks/brightness.js").bufferedReader().use { it.readText() }
        assertTrue(runCatching { VideoHook(code.replace("video.frames.read","network.request")) }.isFailure)
    }
}
