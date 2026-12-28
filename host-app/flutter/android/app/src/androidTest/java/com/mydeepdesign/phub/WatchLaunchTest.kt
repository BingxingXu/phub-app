package com.mydeepdesign.phub

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import org.junit.Rule
import androidx.test.platform.app.InstrumentationRegistry
import android.os.SystemClock
import java.io.File
import java.util.UUID
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.Assert.*

class WatchLaunchTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun videoApp() {
        val inst=InstrumentationRegistry.getInstrumentation()
        val context=inst.targetContext
        val bundle=File(context.cacheDir,"video-app.bundle")
        assumeTrue(bundle.exists() && context.packageName.endsWith(".videotest"))
        val app=UUID.randomUUID().toString()
        val live=InstrumentationRegistry.getArguments().getString("watchOrigin")
        val grants=context.getSharedPreferences(ServiceOrigin.scope(HOST_GUEST,app),0)
        val name="workbench_host_kv_"+HostMediaFiles.digest(HOST_GUEST+"\u0000"+app).take(32)
        val service=context.getSharedPreferences(name,0)
        if(live!=null) {
            require(ServiceOrigin.local(ServiceOrigin.parse(live).host))
            val seed = org.json.JSONObject(InstrumentationRegistry.getArguments().getString("initialStorage","{}"))
            service.edit().apply {
                for (key in seed.keys()) putString("kv:$key",seed.get(key).toString())
            }.commit()
        }
        val build=UUID.randomUUID().toString()
        val root=File(context.cacheDir,DebugBundleVerifier.cacheDirectory(false)+"/"+app)
        val dir=File(root,"$build/$build")
        check(dir.mkdirs())
        // Optional pinned inputs exercise each app's declared capabilities. The
        // historical local server fixture uses its own synthetic permission set.
        val args = InstrumentationRegistry.getArguments()
        val pinned = args.containsKey("videoManifestSha") || args.containsKey("videoBundleSha")
        val release = if (pinned) {
            check(live == null)
            fun copyChecked(source: File, name: String, argument: String): File {
                val bytes = source.readBytes()
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                check(digest == args.getString(argument))
                return File(dir, name).apply { writeBytes(bytes) }
            }
            copyChecked(bundle, "main.lynx.bundle", "videoBundleSha")
            val file = copyChecked(File(context.cacheDir,"video-app.json"), "app.json", "videoManifestSha")
            val manifest = org.json.JSONObject(file.readText())
            val hosts = manifest.optJSONArray("networkHosts") ?: org.json.JSONArray()
            DebugBundleVerifier.VerifiedRelease(app,build,build,"Video App",HostAppKind.APP,dir,
                listOf("main.lynx.bundle","app.json"),List(hosts.length()) { hosts.getString(it) },
                manifest.optBoolean("storage"),false,false).apply {
                navigation = DebugBundleVerifier.Navigation.read(file)
            }
        } else {
            bundle.copyTo(File(dir,"main.lynx.bundle"))
            DebugBundleVerifier.VerifiedRelease(app,build,build,"Video App",HostAppKind.APP,dir,
                listOf("main.lynx.bundle"),emptyList(),true,false,false).apply { unrestrictedNetwork=true }
        }
        val owner = HOST_GUEST
        val accountRoles = context.getSharedPreferences("chat-settings",0)
        val profiles = context.getSharedPreferences("home_role_profiles",0)
        val library = RoleLibrary(context,owner)
        val fixture = HostCharacter("community-$app","陪伴测试角色","测试","只回答测试内容","","natural",true)
        val watchPrefs = context.getSharedPreferences("watch-app-"+HostMediaFiles.digest("$owner:$app"),0)
        val prompts=InstrumentationRegistry.getArguments().getString("companionReplies")?.toInt() ?: 0
        val speak=InstrumentationRegistry.getArguments().getString("companionVoice")=="true"
        if(prompts>0) watchPrefs.edit().putBoolean("enabled",true).putBoolean("voice",speak).commit()
        val monitor=inst.addMonitor(HostMiniappActivity::class.java.name,null,false)
        try {
            val modelFile = File(context.cacheDir,"market-role.zip")
            val testAvatar = if (modelFile.isFile) modelFile.inputStream().use { library.unpack(it) } else RoleAvatar(null)
            profiles.edit().also { library.save(it,fixture,testAvatar) }.commit()
            accountRoles.edit().putStringSet("roles-$owner",
                accountRoles.getStringSet("roles-$owner",emptySet()).orEmpty() + fixture.id).commit()
            launchRuntimeFixture().use { scenario ->
                scenario.onActivity { host ->
                    host.startActivity(HostMiniappActivity.launchIntent(host,"Video App",HostAppKind.APP, isolated = false) { reply ->
                        reply(HostMiniappActivity.LaunchResult.Ready(release,HOST_GUEST,""))
                    })
                }
                val activity=inst.waitForMonitorWithTimeout(monitor,12000) as HostMiniappActivity
                val field=activity.javaClass.getDeclaredField("capabilities").apply { isAccessible=true }
                var session:WatchSession?=null
                repeat(50) {
                    if(session?.registered!=true) {
                        SystemClock.sleep(200)
                        inst.runOnMainSync { session=(field.get(activity) as? HostCapabilitySession)?.watch }
                    }
                }
                assertTrue("Lynx watch registration",session?.registered==true)
                if (pinned) {
                    val ready = activity.javaClass.getDeclaredField("pageReady").apply { isAccessible=true }
                    val scope = field.get(activity) as HostCapabilitySession
                    assertFalse(scope.unrestrictedNetwork)
                    compose.waitUntil(10000) {
                        var rendered = false
                        inst.runOnMainSync { rendered = ready.getBoolean(activity) && !activity.isFinishing }
                        rendered
                    }
                    if (args.getString("videoSmokeOnly") == "true") {
                        inst.runOnMainSync { activity.finish() }
                        return@use
                    }
                }
                fun text(v:android.view.View,label:String):android.view.View? {
                    if(v is android.widget.TextView && v.text.toString()==label)return v
                    if(v is android.view.ViewGroup)for(i in 0 until v.childCount)text(v.getChildAt(i),label)?.let{return it}
                    return null
                }
                fun tapRow(label:String) {
                    if (label != "记住此选择") {
                        val name = when (label) {
                            "开启陪看", "关闭陪看" -> "开启陪伴"
                            "开启语音播报", "关闭语音播报" -> "语音播报"
                            else -> label
                        }
                        compose.onNodeWithText(name).performClick()
                        compose.waitForIdle()
                        SystemClock.sleep(350)
                        return
                    }
                    val footer="允许连接"
                    repeat(60) {
                        compose.waitForIdle()
                        val rect=android.graphics.Rect()
                        inst.runOnMainSync {
                            val action=android.view.inspector.WindowInspector.getGlobalWindowViews()
                                .firstNotNullOfOrNull { text(it,footer) } ?: return@runOnMainSync
                            val panel=action.parent.parent as? android.widget.LinearLayout ?: return@runOnMainSync
                            val scroll=panel.getChildAt(0) as? android.widget.ScrollView ?: return@runOnMainSync
                            val body=scroll.getChildAt(0) as android.widget.LinearLayout
                            val row=(0 until body.childCount).map { body.getChildAt(it) }
                                .filterIsInstance<androidx.compose.ui.platform.ComposeView>().firstOrNull() ?: return@runOnMainSync
                            if(row.width>0 && row.height>0) {
                                val point=IntArray(2)
                                row.getLocationOnScreen(point)
                                rect.set(point[0],point[1],point[0]+row.width,point[1]+row.height)
                            }
                        }
                        if(!rect.isEmpty) {
                            val t=SystemClock.uptimeMillis()
                            for(action in listOf(0,1)) {
                                val input=android.view.MotionEvent.obtain(t,SystemClock.uptimeMillis(),action,rect.exactCenterX(),rect.exactCenterY(),0)
                                input.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
                                inst.sendPointerSync(input)
                                input.recycle()
                            }
                            compose.waitForIdle()
                            SystemClock.sleep(450)
                            return
                        }
                        SystemClock.sleep(100)
                    }
                    fail("Missing host row: $label")
                }
                if(live!=null) {
                    fun choose(label:String,remember:Boolean=false) {
                        if(remember) tapRow("记住此选择")
                        repeat(100) {
                            compose.waitForIdle()
                            var clicked=false
                            inst.runOnMainSync {
                                val dialog=android.view.inspector.WindowInspector.getGlobalWindowViews()
                                    .firstOrNull { text(it,"允许连接")!=null } ?: return@runOnMainSync
                                clicked=text(dialog,label)!!.performClick()
                            }
                            if(clicked) { inst.waitForIdleSync(); return }
                            SystemClock.sleep(100)
                        }
                        fail("Missing LAN dialog")
                    }
                    val policy=android.security.NetworkSecurityPolicy.getInstance()
                    assertFalse(policy.isCleartextTrafficPermitted("public.example"))
                    // The asset server explicitly permits loopback. LAN literals still require the pinned alias.
                    val host=ServiceOrigin.parse(live).host
                    assertEquals(host=="127.0.0.1",policy.isCleartextTrafficPermitted(host))
                    assertFalse(policy.isCleartextTrafficPermitted("192.168.1.22"))
                    SystemClock.sleep(1800)
                    choose("允许连接",true)
                    if(prompts>0) {
                        // Real page events and local model. Additional turns are triggered through the UI.
                        val model=checkNotNull(activity.gameModel()) { "Install a local text model in the sandbox" }
                        val transcript=WatchSession::class.java.getDeclaredField("history").apply { isAccessible=true }
                        val voice=WatchSession::class.java.getDeclaredField("voice").apply { isAccessible=true }.get(session) as HostVoicePlayer
                        val embedded=HostVoicePlayer::class.java.getDeclaredField("embedded").apply { isAccessible=true }
                        repeat(prompts) { index ->
                            var line:String?=null
                            val until=SystemClock.elapsedRealtime()+90000
                            while (line==null && SystemClock.elapsedRealtime()<until) {
                                inst.runOnMainSync {
                                    val messages=transcript.get(session) as Collection<*>
                                    line=messages.elementAtOrNull(index)?.toString()
                                }
                                SystemClock.sleep(150)
                            }
                            assertFalse("No local reply #$index",line.isNullOrBlank())
                            inst.sendStatus(0,android.os.Bundle().apply { putString("stream","Model ${model.first.name} #$index $line\n") })
                            if(speak){
                                var position=0
                                val deadline=SystemClock.elapsedRealtime()+15000
                                while(position<50 && SystemClock.elapsedRealtime()<deadline){
                                    inst.runOnMainSync { position=(embedded.get(voice) as? HostOfflinePlayer)?.positionPermille() ?: 0 }
                                    SystemClock.sleep(50)
                                }
                                assertTrue("Audio playback did not advance",position>=50)
                                inst.sendStatus(0,android.os.Bundle().apply { putString("stream","Voice ${VoiceChoice.saved(context).mode} #$index position=$position/1000\n") })
                                compose.waitUntil(45000){ !voice.isSpeaking }
                            }
                        }
                        SystemClock.sleep(4000)
                        inst.runOnMainSync { activity.finish() }
                        return
                    }
                    val scope=field.get(activity) as HostCapabilitySession
                    val replies=java.util.concurrent.LinkedBlockingQueue<String>()
                    fun ask(url:String) { scope.authorizeService(url) { args -> replies.offer(args.first().toString()) } }
                    fun reply()=checkNotNull(replies.poll(4,java.util.concurrent.TimeUnit.SECONDS))
                    val base=live.substringBeforeLast(':')
                    val denied="$base:18081"
                    val temp="$base:18082"
                    ask(live)
                    assertTrue(reply().contains("origin"))
                    scope.request(live+InstrumentationRegistry.getArguments().getString("healthPath","/")) { args -> replies.offer(args.first().toString()) }
                    val status=org.json.JSONObject(reply())
                    assertEquals(200,status.getInt("status"))
                    assertTrue(status.getString("body").isNotBlank())
                    scope.request("http://example.com/") { args -> replies.offer(args.first().toString()) }
                    assertTrue(reply().contains("invalid_url"))
                    ask(denied)
                    choose("取消")
                    assertTrue(reply().contains("permission_denied"))
                    assertTrue(runCatching { scope.validateMediaUrl(denied) }.isFailure)
                    ask(temp)
                    choose("允许连接")
                    assertTrue(reply().contains("origin"))
                    scope.validateMediaUrl(temp)
                    assertEquals(setOf(live),grants.getStringSet("origins",emptySet()))
                    fun fresh(id:String)=HostServiceOrigins(activity,HOST_GUEST,id,"test",emptySet(),true){true}
                    fresh(app).validate(live)
                    assertTrue(runCatching { fresh(app).validate(temp) }.isFailure)
                    assertTrue(runCatching { fresh("other").validate(live) }.isFailure)
                    val otherUser=HostServiceOrigins(activity,"other",app,"test",emptySet(),true){true}
                    assertTrue(runCatching { otherUser.validate(live) }.isFailure)
                }
                val buddy=activity.javaClass.getDeclaredField("buddy").apply { isAccessible=true }
                SystemClock.sleep(1000)
                inst.runOnMainSync { assertTrue((buddy.get(activity) as android.view.View).performClick()) }
                SystemClock.sleep(550)
                fun tap(label:String) {
                    tapRow(label)
                    if(label.startsWith("开启") || label.startsWith("关闭")) {
                        compose.onNodeWithText("选择角色").assertExists()
                        inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        SystemClock.sleep(300)
                    }
                }
                compose.onNodeWithText("小皮").assertExists()
                compose.onNodeWithText("语音播报").assertDoesNotExist()
                compose.onNodeWithText("选择角色").performClick()
                compose.onNodeWithText(fixture.name).performClick()
                compose.waitForIdle()
                assertEquals(fixture.id,watchPrefs.getString("role",null))
                assertFalse(session!!.enabled)
                compose.onNodeWithText("开启陪伴").performClick()
                compose.onNodeWithText("动作与表情").assertExists()
                compose.onNodeWithText("角色设置").assertExists()
                compose.onNodeWithText("聊天记录").assertExists()
                assertTrue(session!!.enabled)
                if (modelFile.isFile) {
                    val preview = checkNotNull((field.get(activity) as HostCapabilitySession).avatar)
                    compose.waitUntil(15000) {
                        var rendered = false
                        inst.runOnMainSync { rendered = ((preview.getChildAt(0) as? AvatarLayer)?.player?.frames ?: 0) > 5 }
                        rendered
                    }
                    inst.sendStatus(0, android.os.Bundle().apply { putString("stream","Market avatar rendered\n") })
                }
                inst.runOnMainSync {
                    val page = checkNotNull(activity.agentContext)
                    assertEquals(fixture.id, page.boundCharacter?.id)
                    assertEquals(AgentEventStatus.STORED, page.emit("home", silent = true,
                        snapshot = org.json.JSONObject().put("position", "1:23")))
                    assertEquals("1:23", page.freeze().snapshot["position"])
                }
                compose.onNodeWithText("选择角色").performClick()
                compose.onNodeWithText("小皮").performClick()
                compose.waitForIdle()
                assertTrue(session!!.enabled)
                assertEquals(BuiltinRole.card(context).id,watchPrefs.getString("role",null))
                inst.runOnMainSync {
                    val page = checkNotNull(activity.agentContext)
                    assertEquals(BuiltinRole.card(context).id, page.boundCharacter?.id)
                    assertTrue(page.freeze().snapshot.isEmpty())
                }
                compose.onNodeWithText("开启陪伴").performClick()
                compose.onNodeWithText("动作与表情").assertDoesNotExist()
                assertFalse(session!!.enabled)
                inst.runOnMainSync {
                    assertEquals(AgentEventStatus.INACTIVE, activity.agentContext?.emit("search"))
                }
                val mount = checkNotNull((field.get(activity) as HostCapabilitySession).avatar)
                tap("开启陪看")
                assertTrue(session!!.enabled)
                assertTrue(mount.isActive)
                run {
                    compose.waitUntil(10000) {
                        var rendered = false
                        inst.runOnMainSync {
                            rendered = ((mount.getChildAt(0) as? AvatarLayer)?.player?.frames ?: 0) > 5
                        }
                        rendered
                    }
                    inst.sendStatus(0,android.os.Bundle().apply { putString("stream","Live2D rendered\n") })
                }
                inst.runOnMainSync { (buddy.get(activity) as android.view.View).performClick() }
                SystemClock.sleep(450)
                tap("关闭陪看")
                assertFalse(watchPrefs.getBoolean("enabled",true))
                inst.runOnMainSync {
                    session!!.resume()
                    assertFalse(mount.isActive)
                    assertEquals(0,mount.childCount)
                }
                assertFalse(session!!.enabled)
                if(live!=null) {
                    fun awaitState(label:String, test:()->Boolean) {
                        repeat(200) {
                            compose.waitForIdle()
                            var ok=false
                            inst.runOnMainSync { ok=test() }
                            if(ok) return
                            SystemClock.sleep(150)
                        }
                        fail("Timeout: $label")
                    }
                    fun invoke(name:String,args:String) {
                        awaitState("discover $name") { session!!.pageTurn("测试"){true}?.definitions?.contains(name)==true }
                        inst.runOnMainSync {
                            val turn=checkNotNull(session!!.pageTurn("测试"){true})
                            assertTrue(turn.consume("""{"name":"$name","arguments":$args}""") {})
                        }
                        awaitState("approve $name") {
                            val button=android.view.inspector.WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { text(it,"允许一次") }
                            button?.performClick()==true
                        }
                    }
                    val av=InstrumentationRegistry.getArguments().getString("watchAV")=="true"
                    val fixture=InstrumentationRegistry.getArguments().getString("watchFixtureTitle")
                    val keyword=InstrumentationRegistry.getArguments().getString("watchSearch")?.replace("_"," ") ?: "将军号"
                    if (fixture==null) invoke("page.search",org.json.JSONObject().put("keyword",keyword.substringBefore(" ")).toString())
                    invoke("page.open",org.json.JSONObject().put("title",fixture ?: keyword).toString())
                    awaitState("player mount") { session!!.player!=null }
                    inst.runOnMainSync { session!!.player!!.setMuted(true) }
                    awaitState("video first frame") {
                        val video=session!!.player!!
                        video.isPlaying() && video.getCurrentPosition()>1500 && video.watchFrame()?.let { it.recycle();true }==true
                    }
                    if(InstrumentationRegistry.getArguments().getString("watchPrep")=="true") {
                        val watch=checkNotNull(session)
                        inst.runOnMainSync { watch.configure() }
                        SystemClock.sleep(400)
                        tap("开启陪看")
                        inst.runOnMainSync { watch.configure() }
                        SystemClock.sleep(400)
                        tap("本集备课")
                        awaitState("start preparation") {
                            android.view.inspector.WindowInspector.getGlobalWindowViews()
                                .firstNotNullOfOrNull { text(it,"开始备课") ?: text(it,"继续备课") }?.performClick()==true
                        }
                        val slot=watch.javaClass.getDeclaredField("prepared").apply { isAccessible=true }
                        awaitState("real vision cue") { slot.get(watch)!=null }
                        inst.runOnMainSync {
                            val position=watch.player!!.getCurrentPosition()
                            watch.suspendPage()
                            watch.sourceChanged()
                            assertNull(slot.get(watch))
                            watch.tick(watch.player!!)
                            assertNotNull(slot.get(watch))
                            assertTrue(position>1500)
                        }
                        inst.sendStatus(0,android.os.Bundle().apply { putString("stream","PREP sampled, saved and restored\n") })
                    }
                    if(InstrumentationRegistry.getArguments().getString("watchUi")=="true") {
                        val watch=checkNotNull(session)
                        val scope=field.get(activity) as HostCapabilitySession
                        val video=checkNotNull(watch.player)
                        val mount=checkNotNull(scope.avatar)
                        val model=File(context.cacheDir,"watch-rig").listFiles()!!.single { it.name.endsWith(".model3.json") }
                        fun layer()=mount.getChildAt(0) as? AvatarLayer
                        fun visible()=layer()?.player?.let { it.frames>10 && it.isShown }==true
                        val home=mount.parent
                        fun mark(label:String) {
                            inst.sendStatus(0,android.os.Bundle().apply { putString("stream","UI $label\n") })
                        }
                        inst.runOnMainSync {
                            mount.bindRole(RoleAvatar(model))
                            watch.configure()
                        }
                        SystemClock.sleep(900)
                        if (!watch.enabled) tap("开启陪看")
                        else inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                        awaitState("inline avatar") { visible() }
                        inst.runOnMainSync {
                            watch.presentReply("这条消息只在聊天记录里显示。",false)
                            video.setFullscreen(true) { assertTrue(it) }
                        }
                        awaitState("fullscreen avatar") {
                            video.watchFullscreen && mount.parent!==home && mount.rootView!==activity.window.decorView && visible()
                        }
                        mark("fullscreen")
                        SystemClock.sleep(1300)
                        val point=FloatArray(2)
                        inst.runOnMainSync {
                            assertNotNull("mounted chat gesture",layer()?.doubleTap)
                            val sprite=checkNotNull(layer()).player
                            val location=IntArray(2)
                            sprite.getLocationOnScreen(location)
                            val probe=checkNotNull(sprite.getBitmap(48,72))
                            val target=(0 until 48*72).filter { probe.getPixel(it%48,it/48).ushr(24)>200 }
                                .minBy { kotlin.math.abs(it%48-24)+kotlin.math.abs(it/48-34) }
                            probe.recycle()
                            point[0]=location[0]+(target%48+.5f)*sprite.width*sprite.scaleX/48
                            point[1]=location[1]+(target/48+.5f)*sprite.height*sprite.scaleY/72
                        }
                        repeat(2) {
                            val t=SystemClock.uptimeMillis()
                            for(a in listOf(0,1)) {
                                val e=android.view.MotionEvent.obtain(t,SystemClock.uptimeMillis(),a,point[0],point[1],0)
                                e.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
                                inst.sendPointerSync(e)
                                e.recycle()
                            }
                            SystemClock.sleep(70)
                        }
                        fun displayed(label: String) = compose.onNodeWithText(label, substring = true, useUnmergedTree = true).isDisplayed()
                        fun closeChat() = compose.onNodeWithText("收起").performClick()
                        compose.waitUntil(8000) { displayed("这条消息只在聊天记录里显示") }
                        mark("drawer")
                        inst.runOnMainSync { watch.presentReply("聊天面板已更新。",false) }
                        compose.waitUntil(5000) { displayed("聊天面板已更新") }
                        compose.onNodeWithTag("add-attachment").assertDoesNotExist()
                        SystemClock.sleep(1300)
                        closeChat()
                        awaitState("dismissed") { video.isPlaying() }
                        inst.runOnMainSync { video.setFullscreen(false) { assertTrue(it) } }
                        awaitState("restored to original parent") { mount.parent===home && visible() }
                        mark("restored")
                        inst.runOnMainSync { watch.configure() }
                        SystemClock.sleep(650)
                        tap("聊天记录")
                        compose.waitUntil(5000) { displayed("聊天面板已更新") }
                        if (InstrumentationRegistry.getArguments().getString("watchSend") == "true") {
                            val input = compose.onNode(hasSetTextAction())
                            val send = compose.onNodeWithTag("send-button")
                            val stop = compose.onNodeWithTag("stop-button")
                            input.performTextInput("请详细讲讲小猪佩奇。")
                            send.performClick()
                            compose.waitUntil(5000) { stop.isDisplayed() }
                            stop.performClick()
                            compose.waitUntil(5000) { send.isDisplayed() }
                            mark("stopped")
                            input.performTextInput("只用一句话和我打招呼。")
                            send.performClick()
                            compose.waitUntil(5000) { stop.isDisplayed() }
                            compose.waitUntil(90000) { send.isDisplayed() }
                            val assistant = compose.onAllNodesWithTag("assistant-message", useUnmergedTree = true)
                            compose.waitUntil(5000) { assistant.fetchSemanticsNodes().size >= 3 }
                            mark("reply")
                            SystemClock.sleep(1600)
                        }
                        closeChat()
                        SystemClock.sleep(400)
                        inst.runOnMainSync { watch.configure() }
                        SystemClock.sleep(650)
                        tap("关闭陪看")
                        awaitState("disabled") { !watch.enabled && layer()==null && !watch.openChat() }
                        mark("disabled")
                    }
                    if(av) {
                        watchAV(activity,field.get(activity) as HostCapabilitySession) { label ->
                            inst.runOnMainSync { (buddy.get(activity) as android.view.View).performClick() }
                            SystemClock.sleep(350)
                            tap(label)
                        }
                    }
                    invoke("page.playback","""{"action":"seek","seconds":90}""")
                    awaitState("seek and decode video") {
                        val video=session!!.player!!
                        if(!video.isPlaying() || video.getCurrentPosition()<91000) false
                        else video.watchFrame()?.let { frame ->
                            val pixels=IntArray(frame.width*frame.height)
                            frame.getPixels(pixels,0,frame.width,0,0,frame.width,frame.height)
                            frame.recycle()
                            val light=pixels.count { android.graphics.Color.green(it)>40 }
                            light>pixels.size/40
                        }==true
                    }
                    inst.runOnMainSync {
                        val video=session!!.player!!
                        video.comment("测试弹幕")
                        println("Live playback ms="+video.getCurrentPosition()+", duration="+video.getDuration())
                    }
                    SystemClock.sleep(3500)
                    invoke("page.playback","""{"action":"pause","seconds":0}""")
                    awaitState("pause") { session!!.player?.isPlaying()==false }
                    val scope=field.get(activity) as HostCapabilitySession
                    inst.runOnMainSync { scope.revokeServiceAccess() }
                    assertFalse(grants.contains("origins"))
                    val result=java.util.concurrent.LinkedBlockingQueue<String>()
                    scope.request(live+InstrumentationRegistry.getArguments().getString("healthPath","/")) { args -> result.offer(args.first().toString()) }
                    assertTrue(result.poll(4,java.util.concurrent.TimeUnit.SECONDS)?.contains("host_not_allowed")==true)
                    assertTrue(runCatching { scope.validateMediaUrl(live.substringBeforeLast(':')+":18082") }.isFailure)
                }
                if (live == null) {
                    // Exercise the game/ordinary app controller on the same verified foreground page.
                    val route = CompanionRoute(CompanionRuntime.LYNX,owner,null,{
                        object : LocalGameInference {
                            override val model = "test"
                            override fun generate(prompt:HostPromptInput,call:HostChatCall,decision:Boolean) =
                                error("No inference expected")
                        }
                    })
                    val finished = java.util.concurrent.LinkedBlockingQueue<String>()
                    lateinit var controller: HostGameCompanion
                    inst.runOnMainSync {
                        session!!.request("register", org.json.JSONObject("""{"tools":[],"watch":false}""")) {}
                        controller = HostGameCompanion(activity,route,app,"test",build)
                        controller.avatar = { mount }
                        controller.request("start","") { finished.offer(it.first().toString()) }
                    }
                    compose.waitUntil(5000) { compose.onAllNodesWithText("开启陪伴").fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText("开启陪伴").performClick()
                    compose.onNodeWithText("语音播报").assertExists()
                    assertTrue(mount.isActive)
                    compose.onNodeWithText("开启陪伴").performClick()
                    compose.onNodeWithText("聊天记录").assertDoesNotExist()
                    assertFalse(mount.isActive)
                    inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                    assertFalse(org.json.JSONObject(finished.poll(3,java.util.concurrent.TimeUnit.SECONDS)!!).getBoolean("active"))
                    inst.runOnMainSync {
                        controller.request("restore","") { finished.offer(it.first().toString()) }
                    }
                    assertFalse(org.json.JSONObject(finished.poll(3,java.util.concurrent.TimeUnit.SECONDS)!!).getBoolean("active"))
                    assertEquals(0,mount.childCount)
                }
                SystemClock.sleep(1200)
                inst.runOnMainSync { activity.finish() }
            }
        } finally {
            inst.removeMonitor(monitor)
            library.discard(library.avatar(fixture.id))
            profiles.edit().also { library.remove(it,fixture.id) }.commit()
            accountRoles.edit().putStringSet("roles-$owner",
                accountRoles.getStringSet("roles-$owner",emptySet()).orEmpty() - fixture.id).commit()
            watchPrefs.edit().clear().commit()
            val gamePrefs = context.getSharedPreferences("game_companion",0)
            gamePrefs.edit().also { edit ->
                gamePrefs.all.keys.filter { it == "$owner/$app" || it.startsWith("$owner/$app/") }.forEach { edit.remove(it) }
            }.commit()
            grants.edit().clear().commit()
            service.edit().clear().commit()
            context.getSharedPreferences("watch-plan-"+HostMediaFiles.digest(HOST_GUEST+":"+app),0).edit().clear().commit()
            root.deleteRecursively()
        }
    }

    /** Opt in on the isolated video build with a staged local model and a test Live2D rig.
     * The prepared line goes through the same native output path as a live turn. */
    private fun watchAV(activity:HostMiniappActivity,scope:HostCapabilitySession,configure:(String)->Unit) {
        val inst=InstrumentationRegistry.getInstrumentation()
        val ctx=inst.targetContext
        val clock={ SystemClock.elapsedRealtime() }
        fun log(s:String) = inst.sendStatus(0,android.os.Bundle().apply {putString("stream","\nAV $s\n")})
        fun main(block:()->Unit)=inst.runOnMainSync { block() }
        fun waitFor(tag:String,timeout:Long=10000,test:()->Boolean) {
            val deadline=clock()+timeout
            while(clock()<deadline) {
                var ok=false
                main { ok=test() }
                if(ok)return
                SystemClock.sleep(32)
            }
            fail("Timeout $tag")
        }
        fun field(obj:Any,k:String)=obj.javaClass.getDeclaredField(k).apply {isAccessible=true}.get(obj)
        val session=checkNotNull(scope.watch)
        val video=checkNotNull(session.player)
        val mount=checkNotNull(scope.avatar)
        val voice=field(session,"voice") as HostVoicePlayer
        val prefs=field(session,"prefs") as android.content.SharedPreferences
        val oldVoice=prefs.getBoolean("voice",false)
        val original=prefs.contains("voice")
        val model=File(ctx.cacheDir,"watch-rig").listFiles()!!.single { it.name.endsWith(".model3.json") }
        val lines=org.json.JSONArray(File(ctx.cacheDir,"av-lines.json").readText())
        val track=field(session,"prepared") as? WatchCueTrack
        val cue=(track?.let { field(it,"ordered") } as? List<*>)?.firstOrNull() as? WatchCue
        if(InstrumentationRegistry.getArguments().getString("watchPrep")=="true") assertNotNull(cue)
        val line=cue?.text ?: lines.getString(0)
        val due=cue?.atMs ?: 135000L
        fun layer()=mount.getChildAt(0) as? AvatarLayer
        fun audio()=(field(voice,"embedded") as? HostOfflinePlayer)?.positionPermille() ?: -1
        fun bullets():List<String> {
            val overlay=field(video,"bullets") ?: return emptyList()
            return (field(overlay,"lines") as List<*>).map {field(it!!,"text").toString()}
        }
        var started=0L
        var ended=0L
        var starts=0
        try {
            main {
                mount.bindRole(RoleAvatar(model))
                voice.onPlaybackStart={started=clock();starts++}
                voice.onPlaybackEnd={ended=clock()}
                voice.problemListener={log("voiceError=$it")}
            }
            configure("开启陪看")
            if(!oldVoice)configure("开启语音播报")
            waitFor("avatar first frame"){ layer()?.player?.let{it.frames>8 && it.isShown}==true }
            val rig=checkNotNull(layer()).player
            log("ready frames=${rig.frames} clips=${rig.actions.clips.size} voice=${VoiceChoice.saved(ctx).mode}")
            main {
                if(cue==null) session.attachTrack(video, WatchCueTrack(listOf(WatchCue(due,line))))
                video.seek(due-2600)
            }
            waitFor("pre-roll",40000){video.isPlaying() && video.getCurrentPosition()>=due-200}
            var at=0L
            var frame=0
            var t=0L
            var base=0L
            waitFor("evidence clock",3500) { video.getCurrentPosition() >= due }
            main {
                assertFalse("raw evidence was displayed", bullets().any { it.contains(line) })
                // Exercise voice and avatar with a distinct, deterministic model reply.
                session.presentReply(lines.getString(1), true)
            }
            main {
                val overlay=checkNotNull(field(video,"bullets"))
                val first=(field(overlay,"lines") as List<*>).filterNotNull().first { field(it,"text").toString().contains(lines.getString(1)) }
                at=field(first,"at") as Long
                t=clock()
                frame=rig.frames
                base=video.getCurrentPosition()
                assertTrue("cue clock $at",at in due..(due+1200))
            }
            var open=0f
            var audible=0
            var samples=0
            var both=0
            var motion=false
            waitFor("prepared speech",25000) {
                samples++
                val head=audio()
                if(head in 1..999 && video.isPlaying()) {
                    audible++
                    if(rig.mouth>0.02f && bullets().any{it.contains(lines.getString(1))})both++
                }
                if(rig.lastMotion>=0)motion=true
                open=maxOf(open,rig.mouth)
                ended>0
            }
            log("prepared at=$at startMs=${started-t} endMs=${ended-t} frames=${rig.frames-frame} motion=${rig.lastMotion} mouthMax=$open samples=$samples audioVideo=$audible joint=$both videoDelta=${video.getCurrentPosition()-base}")
            assertTrue("voice and animation must overlap video and comment",started>=t && open>0.02f && both>0 && motion && rig.frames>frame)
            waitFor("mouth settled"){rig.mouth<0.02f}
            main {
                session.request("replay",org.json.JSONObject().put("text","普通弹幕")){}
                assertTrue(bullets().contains("普通弹幕"))
            }
            SystemClock.sleep(250)
            assertEquals(1,starts)
            val t2=clock()
            main {
                ended=0
                session.request("send",org.json.JSONObject().put("text","用一句话夸夸佩奇，带上哈哈。").put("bullet",false)){}
            }
            var liveOpen=0f
            waitFor("live inference",45000){
                if(starts>1)liveOpen=maxOf(liveOpen,rig.mouth)
                starts>1 && ended>=started
            }
            log("live modelToAudioMs=${started-t2} endMs=${ended-t2} motion=${rig.lastMotion} mouthMax=$liveOpen playing=${video.isPlaying()}")
            assertTrue(liveOpen>0.02f)
            fun interrupt(tag:String,action:()->Unit){
                val count=starts
                main { session.presentReply(lines.getString(1),true) }
                waitFor("start $tag"){starts>count && audio() in 1..800 && rig.mouth>0.02f}
                val before=clock()
                main(action)
                waitFor("stop $tag",2500){audio()<0 && (layer()==null || rig.mouth<0.02f)}
                log("$tag stoppedMs=${clock()-before} playing=${video.isPlaying()} avatar=${layer()!=null}")
            }
            interrupt("pause"){video.pause()}
            main { video.play() }
            waitFor("resume"){video.isPlaying()}
            interrupt("seek"){video.seek(160000)}
            waitFor("seek settled",40000){video.isPlaying() && video.getCurrentPosition()>=160000}
            main { assertTrue(bullets().isEmpty()) }
            configure("关闭语音播报")
            val count=starts
            main { session.presentReply(line,true);assertTrue(bullets().any{it.contains(line)}) }
            SystemClock.sleep(350)
            assertEquals(count,starts)
            configure("开启语音播报")
            main { session.presentReply(lines.getString(1),true) }
            waitFor("speech before disable"){starts>count && audio() in 1..800}
            main { session.request("send",org.json.JSONObject().put("text","再聊一句。")){} }
            configure("关闭陪看")
            waitFor("disable"){!session.enabled && layer()==null && audio()<0}
            main {
                assertFalse(bullets().any{it.startsWith("小皮 · ")})
                val before=bullets().size
                session.presentReply(line,true)
                assertEquals(before,bullets().size)
            }
            SystemClock.sleep(1800)
            assertEquals(count+1,starts)
            log("disabled speech=${audio()} avatar=${layer()!=null} video=${video.isPlaying()} totalStarts=$starts")
        } finally {
            main {
                voice.onPlaybackStart=null
                voice.onPlaybackEnd=null
                voice.problemListener=null
                if(original)prefs.edit().putBoolean("voice",oldVoice).apply() else prefs.edit().remove("voice").apply()
            }
        }
    }
}
