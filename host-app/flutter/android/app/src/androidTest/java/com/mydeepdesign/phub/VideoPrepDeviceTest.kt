package com.mydeepdesign.phub

import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.test.platform.app.InstrumentationRegistry
import android.os.SystemClock
import android.view.ViewGroup
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*

class VideoPrepDeviceTest {
    @Test fun searxng() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        org.junit.Assume.assumeTrue(BuildConfig.DEBUG && context.packageName.endsWith(".videotest"))
        val search = RigSearch(context, HostOwner.read(context).local)
        val saved = search.settings()
        val call = HostChatCall()
        java.net.ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val address = "http://127.0.0.1:${server.localPort}/instance"
            try {
                assertNotNull(search.save("https://example.org/?key=x", true))
                assertNotNull(search.save("https://u:p@example.org/", true))
                assertNull(search.save(address, false))
                assertEquals("", search.lookup("chat", "搜索 private", call))
                assertNull(search.save(address, true))
                assertEquals("", search.lookup("chat", "你好", call))
                val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
                server.soTimeout = 5000
                val worker = kotlin.concurrent.thread {
                    repeat(3) {
                        server.accept().use { socket ->
                            socket.soTimeout = 2000
                            val reader = socket.getInputStream().bufferedReader()
                            val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                            requests.add(headers.joinToString("\n"))
                            val json = """{"results":[{"title":"海洋赶海","content":"鱼类","url":"https://example.org/ocean"}]}""".toByteArray()
                            val out = socket.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(json)
                        }
                    }
                }
                assertTrue(search.lookup("chat", "搜索 Rust", call).contains("海洋"))
                repeat(2) { assertTrue(search.lookup("video", "赶海", call).contains("鱼类")) }
                assertTrue(search.game(AgentConfig(), "Chess", call).description!!.contains("鱼类"))
                worker.join(6000)
                assertEquals(3, requests.size)
                assertTrue(requests[0].startsWith("GET /instance/search?format=json&q=Rust "))
                assertTrue(requests.none { it.contains("Authorization", true) || it.contains("Cookie:", true) })
                assertNull(search.save(address, false))
                assertEquals("", search.lookup("video", "赶海", call))
            } finally {
                search.save(saved["searchAddress"] as String, saved["searchEnabled"] as Boolean)
            }
        }
    }

    @Test fun onDemandAudioModel() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("downloadModels") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && context.packageName.endsWith(".videotest"))
        assertFalse(context.assets.list("")!!.contains("audio-tagging"))
        val tagger = HostAudioAnalyzer.createTagger(context)
        try {
            val scores = HostAudioAnalyzer.scores(tagger, FloatArray(32000))
            assertEquals(7, scores.size)
            assertTrue(scores.all { it.isFinite() })
        } finally { tagger.release() }
    }

    private fun relay(dir: File, body: JSONObject): JSONObject {
        val token=dir.resolve("token").readText().trim()
        val route = if (body.has("tools")) "chat" else "watch"
        val c=URL("http://127.0.0.1:18761/$route").openConnection() as HttpURLConnection
        c.connectTimeout=5000
        c.readTimeout=210000
        c.instanceFollowRedirects=false
        c.doOutput=true
        c.setRequestProperty("Authorization","Bearer $token")
        c.setRequestProperty("Content-Type","application/json")
        return try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally { c.disconnect() }
    }

    @Test fun sharedWatchAndPlan() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && app.packageName == "com.mydeepdesign.phub.community.rigchat.minigametest")
        val plan = RigTurn { error("unexpected callback") }.invoke(
            JSONObject().put("mode","videoPlan").put("durationMs",90001))
        assertEquals("[[0,45000],[45000,90001]]",plan.getJSONArray("spans").toString())
        val input = JSONObject().put("kind","chat").put("persona","小皮").put("input","回看")
            .put("tools",org.json.JSONArray().put(JSONObject().put("name","page.seek")))
        val first = RigWatchTurn.run(input,HostChatCall()) {
            JSONObject().put("local","""{"name":"page.seek","arguments":{"position":20}}""")
        }
        assertEquals("page.seek",first.tool?.getString("name"))
        assertTrue(first.text.isEmpty())
        val follow = RigWatchTurn.run(input.put("toolResult",JSONObject().put("frame",20)),HostChatCall()) {
            check(!it.toString().contains("page.seek") && it.toString().contains("frame"))
            JSONObject().put("local","定位好了")
        }
        assertNull(follow.tool)
        assertEquals("定位好了",follow.text)
    }

    @Test fun rigTimeline() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && BuildConfig.PHUB_RIG && (context.packageName.endsWith(".prep.videotest") ||
            context.packageName == "com.mydeepdesign.phub.community.rigchat.minigametest"))
        val service = VideoService(null, null, emptyList(), 0, 5000, {}, {})
        var rounds = 0
        var timelines = 0
        val rig = RigTurn { event ->
            when {
                event.optString("op") == "videoTimeline" -> {
                    assertEquals(2, rounds)
                    timelines++
                    service.timeline()
                }
                event.optString("op") == "model" -> {
                    assertFalse(event.toString().contains("anchors"))
                    if (++rounds == 1) {
                        JSONObject("""{"id":"v","object":"chat.completion","model":"vision","created":0,"choices":[
                            {"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
                            "tool_calls":[{"id":"f","type":"function","function":{"name":"video_inspect","arguments":"{\"times\":[100]}"}}]}}]}""")
                    } else JSONObject().put("local", """{"summary":"ok","cues":[[2,"b"],[77,"bad"],["F1","a"],[2,"dup"]]}""")
                }
                event.optString("method") == "tools/call" -> {
                    val data = when (event.getJSONObject("params").getString("name")) {
                        "video_transcribe" -> {
                            assertEquals(2, service.state)
                            service.state = 3
                            service.lines = org.json.JSONArray()
                            service.scenes = VideoScenes().apply { cuts.addAll(listOf(0,2100)) }
                            JSONObject().put("dialogue", service.lines)
                        }
                        "video_inspect" -> {
                            assertEquals(3, service.state)
                            service.state = 4
                            service.anchors.addAll(listOf(0,2500))
                            JSONObject().put("frameCount",2)
                        }
                        else -> error("unexpected tool")
                    }
                    JSONObject().put("jsonrpc","2.0").put("id",event.get("id"))
                        .put("result",JSONObject().put("isError",false).put("structuredContent", data))
                }
                else -> service.handle(event)
            }
        }
        val answer = rig.invoke(JSONObject().put("mode","video").put("timeline",true)
            .put("persona","朋友").put("previous","").put("durationMs",5000))
        assertEquals(1,timelines)
        assertFalse(answer.has("text"))
        val chunk = service.finishTurn(answer)
        assertEquals("""[[0,2100,"a"],[2500,5000,"b"]]""",chunk.getJSONArray("narration").toString())
        assertEquals("ok",chunk.getString("summary"))
    }

    /** Explicit sandbox-only E2E fixture. Input must already be staged in the test cache. */
    @Test fun preparePublicClip() {
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("publicPrep") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && context.packageName.endsWith(".videotest"))
        // Some devices freeze background instrumentation while Luna processes the frames.
        launchRuntimeFixture().use { scenario ->
            scenario.onActivity { it.window.decorView.keepScreenOn = true }
            prepareInForeground(context, requireNotNull(args.getString("publicTitle")),
                requireNotNull(args.getString("searchAddress")))
        }
    }

    private fun prepareInForeground(context: android.content.Context, title: String, address: String) {
        val dir = File(context.cacheDir, "prep-acceptance")
        val sample = dir.resolve("public.mp4")
        val duration = verifyVideo(sample, 0)
        val call = HostChatCall()
        val meta = JSONObject().put("video", JSONObject().put("title", title))
        val search = RigSearch(context, HostOwner.read(context).local)
        val saved = search.settings()
        val started = SystemClock.elapsedRealtime()
        try {
            assertNull(search.save(address, true))
            val web = search.lookup("video", title, call)
            val searchMs = SystemClock.elapsedRealtime() - started
            assertTrue(web.contains("https://"))
            val agent = VideoPrepAgent(context, call, {}) { body ->
                val messages = body.getJSONArray("messages").toString()
                check(messages.contains(title) && messages.contains("外部搜索摘要"))
                relay(dir, body)
            }
            val raw = agent.prepare(sample, VideoPrepAgent.models(context, call), duration.toInt(),
                "像一起看视频的朋友，简短解说画面中的关键变化，不复述台词。", meta, search)
            raw.put("searchMs", searchMs).put("elapsedMs", SystemClock.elapsedRealtime() - started)
            val track = VideoTracks(duration, raw)
            assertTrue(track.dialogue.isNotEmpty())
            val plan = WatchPlan(duration).apply { applyVideo(track) }
            val savedPlan = plan.save()
            val restored = WatchPlan(duration).apply { restore(savedPlan) }
            assertEquals(track.narration, restored.video!!.narration)
            assertEquals(track.dialogue, restored.video!!.dialogue)
            dir.resolve("public-plan.json").writeText(savedPlan)
        } finally {
            search.save(saved["searchAddress"] as String, saved["searchEnabled"] as Boolean)
        }
    }

    /** Opt-in, isolated E2E. Only the public lab fixture and an ephemeral relay token are accepted. */
    @Test fun timelinePlayback() {
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("timelinePlayback") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && context.packageName.endsWith(".prep.videotest"))
        val dir = File(context.cacheDir, "prep-acceptance")
        val owner = "timeline-fixture"
        val url = "http://127.0.0.1:18762/sample.mp4"
        val folder = VideoLibrary.dir(context,HostMediaFiles.digest(owner))
        val title = requireNotNull(args.getString("publicTitle"))
        val card = BuiltinRole.card(context).copy(id="fixture.ying",name="小映",persona=dir.resolve("persona.txt").readText())
        val roles = context.getSharedPreferences("home_role_profiles",0).edit()
        RoleLibrary(context,owner).save(roles,card,RoleAvatar(null))
        check(roles.commit())
        context.getSharedPreferences("chat-settings",0).edit().putStringSet("roles-$owner",setOf(card.id)).commit()
        val selected = savedRoleCards(context,owner).single { it.id == card.id }
        val persona = PromptRole.load(context,owner,selected)
        val grants = context.getSharedPreferences(ServiceOrigin.scope(owner,"fixture"),0)
        try {
            launchRuntimeFixture().use { scenario ->
                scenario.onActivity { it.window.decorView.keepScreenOn = true }
                val task = JSONObject().put("url",url).put("hosts",org.json.JSONArray().put("127.0.0.1"))
                    .put("anyHost",false).put("consent","fixture.network").put("owner",owner).put("appId","fixture")
                VideoPlan(false).write(task)
                check(grants.edit().putStringSet("origins",setOf(ServiceOrigin.key(ServiceOrigin.parse(url)))).commit())
                val sample = VideoDownload(context,task,folder,{_,_,_->}).run()
                val duration = verifyVideo(sample,0)
                assertTrue(duration in 10000..1199999)
                assertTrue(VideoLibrary.tracks(folder).isEmpty())
                val call = HostChatCall()
                val agent = VideoPrepAgent(context,call,{ android.util.Log.i("PrepTest",it) }) { body -> relay(dir,body) }
                val started = SystemClock.elapsedRealtime()
                val meta = JSONObject().put("video",JSONObject().put("title",title))
                val raw = agent.prepare(sample,VideoPrepAgent.models(context,call),duration.toInt(),
                    "像一起看视频的朋友，简短解说画面中的关键变化，不复述台词。",meta)
                val video = VideoTracks(duration,raw)
                assertTrue(video.dialogue.isNotEmpty())
                val saved = WatchPlan(duration).apply { applyVideo(video) }.save()
                folder.resolve("prep.json").publish(saved)
                val brightness = requireNotNull(VideoLibrary.brightness(context))
                val result = VideoLibrary.analyze(context,folder,owner,VideoPlan(true,setOf(brightness.digest)),
                    duration,true) { _,_ -> }
                assertEquals("已完成",result)
                val tracks = VideoLibrary.tracks(folder)
                assertEquals(4,tracks.size)
                dir.resolve("timeline.json").writeText(JSONObject().put("duration",duration).put("bytes",sample.length())
                    .put("role",persona.name).put("dialogue",video.dialogue.size).put("narration",video.narration.size)
                    .put("chunks",raw.getJSONArray("chunks").length()).put("usage",raw.getJSONArray("usage"))
                    .put("curves",org.json.JSONArray(tracks.map { it.id })).put("elapsed",SystemClock.elapsedRealtime()-started).toString())
            }
            playFixture(folder.resolve("video.mp4"),folder.resolve("prep.json"),"你是${persona.name}。${persona.override ?: persona.persona}")
            val turns = JSONObject(dir.resolve("public-play.json").readText()).getJSONArray("turns")
            assertTrue((0 until turns.length()).any { turns.getJSONObject(it).optInt("analysis") >= 3 })
        } finally {
            grants.edit().clear().commit()
            folder.deleteRecursively()
        }
    }

    @Test fun playPublicClip() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("publicPlayback") == "true")
        val dir = File(inst.targetContext.cacheDir,"prep-acceptance")
        playFixture(dir.resolve("public.mp4"),dir.resolve("public-plan.json"),"你是小皮，像朋友一起看视频。")
    }

    private fun playFixture(sample: File, file: File, persona: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val context = inst.targetContext
        check(BuildConfig.DEBUG && context.packageName.endsWith(".videotest"))
        val dir = File(context.cacheDir, "prep-acceptance")
        val title = requireNotNull(args.getString("publicTitle"))
        val plan = WatchPlan(verifyVideo(sample, 0)).apply { restore(file.readText()) }
        val video = checkNotNull(plan.video).withAnalysis(requireNotNull(file.parentFile))
        val search = RigSearch(context, HostOwner.read(context).local)
        val saved = search.settings()
        val events = org.json.JSONArray()
        val log = dir.resolve("public-play.json")
        val session = DownloadWatch(video, persona, search) { _, body ->
            val prompt = JSONObject(body.getJSONArray("messages").getJSONObject(1).getString("content"))
            val row = JSONObject().put("at", prompt.getJSONObject("观影状态").getLong("positionMs"))
                .put("analysis",prompt.getJSONObject("观影状态").optJSONArray("analysis")?.length() ?: 0)
                .put("background", prompt.optString("联网资料").contains("https://"))
            // Retain unanswered requests too, even if playback ends before the model returns.
            synchronized(events) { events.put(row) }
            val sent = SystemClock.elapsedRealtime()
            try {
                relay(dir, body).also { response ->
                    synchronized(events) {
                        row.put("usage", response.optJSONObject("usage"))
                            .put("answer", response.getJSONArray("choices").getJSONObject(0)
                                .getJSONObject("message").getString("content"))
                    }
                }
            } catch (error: Exception) {
                synchronized(events) { row.put("error", error.javaClass.simpleName) }
                throw error
            } finally {
                synchronized(events) { row.put("modelMs", SystemClock.elapsedRealtime() - sent) }
            }
        }
        try {
            args.getString("searchAddress")?.let { assertNull(search.save(it, true)) }
            val started = SystemClock.elapsedRealtime()
            val web = search.lookup("video", title, HostChatCall())
            val stats = JSONObject().put("searchMs", SystemClock.elapsedRealtime() - started)
                .put("searchHit", web.contains("https://")).put("turns", events)
            launchRuntimeFixture().use { scenario ->
                lateinit var player: ExoPlayer
                lateinit var overlay: WatchOverlay
                scenario.onActivity { activity ->
                    player = ExoPlayer.Builder(activity).build()
                    val view = PlayerView(activity)
                    activity.setContentView(view)
                    view.keepScreenOn = true
                    view.player = player
                    view.useController = false
                    overlay = WatchOverlay(activity) { player.currentPosition }
                    view.addView(overlay, ViewGroup.LayoutParams(-1, -1))
                    player.volume = 0f
                    player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(sample)))
                    player.prepare()
                    player.play()
                }
                try {
                    var ended = false
                    val deadline = SystemClock.elapsedRealtime() + video.duration + 30000L
                    while (!ended && SystemClock.elapsedRealtime() < deadline) {
                        inst.runOnMainSync {
                            check(player.playerError == null)
                            ended = player.playbackState == androidx.media3.common.Player.STATE_ENDED
                            if (player.isPlaying) {
                                val at = player.currentPosition
                                session.tick(at, title, stillCurrent = {
                                    val now = player.currentPosition
                                    val valid = player.isPlaying && now - at in 0L..12000L
                                    synchronized(events) {
                                        events.optJSONObject(events.length()-1)?.takeIf { it.optLong("at") == at }
                                            ?.put("returned", now)?.put("current", valid)
                                    }
                                    valid
                                }) { answer ->
                                    if (answer == null) stats.put("failed", true)
                                    else {
                                        overlay.send(answer, true)
                                        synchronized(events) {
                                            events.getJSONObject(events.length()-1).put("shown", player.currentPosition)
                                                .put("display", answer)
                                        }
                                    }
                                }
                            }
                        }
                        SystemClock.sleep(300)
                    }
                    stats.put("ended", ended).put("elapsedMs", SystemClock.elapsedRealtime() - started)
                    synchronized(events) { log.writeText(stats.toString()) }
                    assertTrue(ended && !stats.optBoolean("failed") && synchronized(events) {
                        (0 until events.length()).any { events.getJSONObject(it).has("answer") }
                    })
                } finally { inst.runOnMainSync { session.close(); player.release() } }
            }
        } finally { search.save(saved["searchAddress"] as String, saved["searchEnabled"] as Boolean) }
    }

    @Test fun savedWatch() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val dir = File(inst.targetContext.cacheDir,"prep-acceptance")
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("watchCloud") == "true")
        val raw = dir.resolve("watch.json").readText()
        val plan = WatchPlan(JSONObject(raw).getLong("duration")).apply { restore(raw) }
        val video = checkNotNull(plan.video)
        val at = video.narration[video.narration.size / 2].start
        val state = JSONObject().put("positionMs", at)
        val input = JSONObject().put("kind","chat").put("persona","你是小皮，像朋友一起看视频。")
            .put("state", state).put("input","刚刚发生了什么？只说一句话。")
            .put("evidence",video.evidence(at))
        val args = InstrumentationRegistry.getArguments()
        args.getString("searchAddress")?.let { base ->
            val ctx = inst.targetContext
            check(BuildConfig.DEBUG && ctx.packageName.endsWith(".videotest"))
            val search = RigSearch(ctx, HostOwner.read(ctx).local)
            val saved = search.settings()
            try {
                assertNull(search.save(base, true))
                val title = requireNotNull(args.getString("publicTitle"))
                val start = SystemClock.elapsedRealtime()
                val data = search.lookup("video", title, HostChatCall())
                state.put("searchMs", SystemClock.elapsedRealtime() - start)
                assertTrue(data.contains(title) && data.contains("https://"))
                input.put("webContext", data)
            } finally {
                search.save(saved["searchAddress"] as String, saved["searchEnabled"] as Boolean)
            }
        }
        val reply = RigWatchTurn.run(input,HostChatCall()) { relay(dir,it) }
        assertTrue(reply.text.isNotBlank())
        dir.resolve("watch-result.json").writeText(state.put("reply",reply.text)
            .put("evidence",video.evidence(at)).toString())
    }

    @Test fun realClip() {
        val inst=InstrumentationRegistry.getInstrumentation()
        val context=inst.targetContext
        check(BuildConfig.DEBUG && context.packageName.endsWith(".videotest"))
        val dir=File(context.cacheDir,"prep-acceptance")
        org.junit.Assume.assumeTrue(dir.resolve("sample.mp4").isFile)
        val rows=BusinessInventory(context,HOST_GUEST,"test").services()
        assertTrue(rows.any { it["builtIn"]==true && it["title"].toString().contains("Video Service") })
        val call=HostChatCall()
        val started=SystemClock.elapsedRealtime()
        val agent=VideoPrepAgent(context,call,{ android.util.Log.i("PrepTest",it) }) { body -> relay(dir, body) }
        val sample=dir.resolve("sample.mp4")
        val result=agent.prepare(sample, VideoPrepAgent.models(context,call),66000,"像朋友一样一起看电影")
        result.put("elapsedMs",SystemClock.elapsedRealtime()-started)
        val tracks=VideoTracks(66000,result)
        assertEquals(2,result.getJSONArray("usage").length())
        assertTrue(tracks.dialogue.isNotEmpty())
        val plan=WatchPlan(66000).apply { applyVideo(tracks) }
        dir.resolve("plan.json").writeText(plan.save())
        val restored=WatchPlan(66000).apply { restore(dir.resolve("plan.json").readText()) }
        assertEquals(plan.lines,restored.lines)
        val track=checkNotNull(restored.track())
        val target=tracks.narration.first { it.start>2000 && it.start<60000 }
        launchRuntimeFixture().use { scenario ->
            lateinit var player:ExoPlayer
            lateinit var overlay:WatchOverlay
            scenario.onActivity { activity ->
                player=ExoPlayer.Builder(activity).build()
                val surface=PlayerView(activity)
                surface.player=player
                surface.useController=false
                activity.setContentView(surface)
                overlay=WatchOverlay(activity){player.currentPosition}
                surface.addView(overlay,ViewGroup.LayoutParams(-1,-1))
                player.volume=0f
                player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(sample)),target.start-1400)
                player.prepare()
                player.play()
            }
            try {
                val deadline=SystemClock.elapsedRealtime()+18000
                var actual=-1L
                while(actual<0 && SystemClock.elapsedRealtime()<deadline){
                    inst.runOnMainSync {
                        if(player.isPlaying) {
                            val now=player.currentPosition
                            val cue=track.advance(now)
                            if(cue?.atMs==target.start) {
                                actual=now

                            }
                        }
                    }
                    SystemClock.sleep(50)
                }
                check(actual-target.start in 0..500) { "cue ${target.start}, clock $actual" }
                val answer = RigWatchTurn.run(JSONObject().put("kind","chat").put("persona","一起看电影的朋友")
                    .put("state",JSONObject().put("positionMs",actual)).put("input","刚才发生了什么？")
                    .put("evidence",tracks.evidence(actual)), HostChatCall()) { relay(dir,it) }
                assertTrue(answer.text.isNotBlank())
                inst.runOnMainSync { overlay.send(answer.text,true) }
                dir.resolve("playback.json").writeText(JSONObject().put("target",target.start).put("actual",actual).toString())
                SystemClock.sleep(3100)
                inst.uiAutomation.takeScreenshot().let { bitmap ->
                    dir.resolve("playback.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
                    bitmap.recycle()
                }
            } finally { inst.runOnMainSync { player.release() } }
        }
    }
}
