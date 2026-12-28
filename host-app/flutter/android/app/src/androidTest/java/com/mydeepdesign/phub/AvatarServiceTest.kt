package com.mydeepdesign.phub

import android.app.Activity
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class AvatarServiceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private fun uuid() = UUID.randomUUID().toString()

    @Test fun nativeSessionIsPageBound() {
        inst.runOnMainSync {
            val scope = HostServicePageScope()
            val surface = FrameLayout(context)
            val bridge = HostServiceBroker.get(context).nativePage(scope,HostAvatarService.ID,surface,"test")
            fun send(op: String, request: JSONObject, owner: String = scope.id): ServiceBridgeReply {
                var result: ServiceBridgeReply? = null
                bridge.dispatch(owner,op,request) { result = it }
                return checkNotNull(result)
            }
            val open = JSONObject().put("serviceId",HostAvatarService.ID).put("versionRange","^1.0.0").put("apiVersion",1)
            fun code(result: ServiceBridgeReply) = (result as ServiceBridgeReply.Failure).code
            assertEquals("permission_denied",code(send("openSession",open,uuid())))
            assertEquals("version_mismatch",code(send("openSession",open.put("apiVersion",2))))
            val reply = send("openSession",open.put("apiVersion",1)) as ServiceBridgeReply.Success
            val sid = (reply.result as JSONObject).getString("sessionId")
            val call = JSONObject().put("sessionId",sid).put("requestId",uuid()).put("method","getState")
                .put("params",JSONObject())
            assertTrue(send("invoke",call) is ServiceBridgeReply.Success)
            assertEquals("invalid_params",code(send("invoke",call.put("params",JSONObject().put("path","bad")))))
            assertEquals("permission_denied",code(send("invoke",call,uuid())))
            assertEquals("session_closed",code(send("close",JSONObject().put("sessionId",uuid()))))
            assertTrue(send("close",JSONObject().put("sessionId",sid)) is ServiceBridgeReply.Success)
            assertEquals("session_closed",code(send("invoke",call)))
            bridge.closeScope(scope.id)
            assertEquals("session_closed",code(send("openSession",open)))
            assertEquals(0,surface.childCount)
        }
    }

    private fun find(view: View): AvatarMount? {
        if (view is AvatarMount) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
        return null
    }
    private fun ready(activity: Activity): AvatarMount {
        repeat(140) {
            var result: AvatarMount? = null
            inst.runOnMainSync {
                val mount = find(activity.window.decorView)
                val layer = mount?.getChildAt(0) as? AvatarLayer
                if (layer != null && layer.player.frames > 8 && layer.player.isShown) result = mount
            }
            result?.let { return it }
            SystemClock.sleep(100)
        }
        error("no rendered avatar in ${activity.localClassName}")
    }

    private fun gestures(activity: Activity, mount: AvatarMount) {
        inst.runOnMainSync {
            val layer = mount.getChildAt(0) as AvatarLayer
            mount.command("reset")
            val p = layer.player
            val origin = IntArray(2)
            p.getLocationInWindow(origin)
            val bmp = checkNotNull(p.getBitmap(96,144))
            val i = (0 until 96*144).first { i ->
                i%96 in 40..56 && i/96 in 54..90 && bmp.getPixel(i%96,i/96).ushr(24)>160
            }
            val x = origin[0]+(i%96+0.5f)*p.width*p.scaleX/96
            val y = origin[1]+(i/96+0.5f)*p.height*p.scaleY/144
            val t = SystemClock.uptimeMillis()
            fun event(kind: Int, dx: Float=0f, span: Float=0f) {
                val count = if (span>0) 2 else 1
                val props = Array(count) { k -> MotionEvent.PointerProperties().apply {
                    id=k; toolType=MotionEvent.TOOL_TYPE_FINGER
                }}
                val coords = Array(count) { k -> MotionEvent.PointerCoords().apply {
                    this.x=x+dx-k*span; this.y=y; pressure=1f; size=1f
                }}
                val ev = MotionEvent.obtain(t,SystemClock.uptimeMillis(),kind,count,props,coords,0,0,1f,1f,
                    0,0,android.view.InputDevice.SOURCE_TOUCHSCREEN,0)
                activity.dispatchTouchEvent(ev)
                ev.recycle()
            }
            val oldX = p.x
            event(0); event(2,-120f); event(1,-120f)
            assertTrue("drag ${p.x} from $oldX",oldX-p.x>60)
            mount.command("reset")
            val scale = p.scaleX
            event(0); event(261,span=120f); event(2,span=180f); event(262,span=180f); event(1)
            assertTrue("pinch ${p.scaleX}",p.scaleX > scale+0.1f)
            assertTrue(p.y+p.height*p.scaleY<=layer.height+1)
            mount.command("nod")
        }
    }

    private fun record(name: String) {
        if (InstrumentationRegistry.getArguments().getString("avatarScreens") != "true") return
        SystemClock.sleep(600)
        val bitmap = inst.uiAutomation.takeScreenshot()
        File(context.cacheDir,"avatar-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
        bitmap.recycle()
    }

    @Test fun chatOverlayResumesAndPassesThrough() {
        assumeTrue(AvatarTexture.model(context)!=null)
        launchRuntimeFixture().use { scenario ->
            lateinit var host: RuntimeFixtureActivity
            var clicked = false
            val owner = ThreadKey("avatar-test","home","guide")
            scenario.onActivity { a ->
                host = a
                a.setContentView(FrameLayout(a).apply {
                    addView(View(a).apply { setOnClickListener { clicked = true } })
                    addView(AvatarMount(a, "chat:${owner.account}:${owner.character}",
                        RoleLibrary(a, owner.account).visibleAvatar(owner.character)))
                })
            }
            val mount = ready(host)
            scenario.onActivity { a ->
                val p = (mount.getChildAt(0) as AvatarLayer).player
                val xy = IntArray(2)
                p.getLocationInWindow(xy)
                val now = SystemClock.uptimeMillis()
                for (kind in listOf(0,1)) {
                    val ev = MotionEvent.obtain(now,now,kind,xy[0]+4f,xy[1]+4f,0)
                    a.dispatchTouchEvent(ev)
                    ev.recycle()
                }
            }
            inst.waitForIdleSync()
            assertTrue("transparent area blocked the underlying view",clicked)
            gestures(host,mount)
            record("chat")
            scenario.moveToState(Lifecycle.State.CREATED)
            inst.runOnMainSync { assertEquals(0,mount.childCount) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            val next = ready(host)
            scenario.onActivity {
                assertTrue((next.getChildAt(0) as AvatarLayer).player.scaleX>1f)
                next.command("reset")
                next.enabledByUser=false
                assertEquals(0,next.childCount)
                next.enabledByUser=true
            }
            ready(host)
        }
    }

    @Test fun splitChatControlDoesNotReachVoiceOrHistory() {
        val raw = "[avatar:tilt,surprised]哇！"
        for (split in 0..raw.length) {
            val calls = mutableListOf<String>()
            val stream = StringBuilder()
            val reply = ChatAvatarReply("") { m,e -> calls.add("$m,$e") }
            reply.delta(raw.take(split)) { stream.append(it) }
            reply.delta(raw.drop(split)) { stream.append(it) }
            assertEquals("哇！",reply.finish(raw))
            assertEquals("哇！",stream.toString())
            assertEquals(listOf("tilt,surprised"),calls)
        }
        val plain = ChatAvatarReply("") { _,_ -> fail() }
        assertEquals("正常回复",plain.finish("正常回复"))
        assertEquals("你好",ChatAvatarReply("") { _,_ -> fail() }.finish("[avatar:bad!]你好"))
    }

    @Test fun offlineChatReactionAndSpeech() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("avatarOffline") == "true")
        val model = LocalFiles.models.first()
        check(model.ready(context) && AvatarTexture.model(context) != null)
        launchRuntimeFixture().use { scenario ->
            lateinit var host: RuntimeFixtureActivity
            lateinit var provider: LocalProvider
            val owner = ThreadKey(HOST_GUEST, HostChatLimits.newSession(), uuid())
            scenario.onActivity { a ->
                host = a
                val settings = HostCustomModel(a)
                if (InstrumentationRegistry.getArguments().getString("selectLocal") == "true") {
                    check(settings.selectLocal(model))
                    provider = settings.provider(a) as LocalProvider
                } else provider = LocalProvider(model.file(a))
                a.setContentView(AvatarMount(a, "chat:${owner.account}:${owner.character}",
                    RoleLibrary(a, owner.account).visibleAvatar(owner.character)))
            }
            val mount = ready(host)
            lateinit var view: AvatarTexture
            lateinit var agent: AvatarAgentTurn
            scenario.onActivity {
                view = (mount.getChildAt(0) as AvatarLayer).player
                agent = checkNotNull(mount.agentTurn(owner.account,uuid(),1,SystemClock.elapsedRealtime()+120000))
            }
            val service = HostChatService(context,null,null)
            val role = HostCharacter(owner.character,"测试","","","","natural",false)
            val stream = StringBuilder()
            val calls = mutableListOf<String>()
            val reaction = ChatAvatarReply(agent.chatInstruction) { m,e ->
                calls.add("$m,$e")
                inst.runOnMainSync { agent.react(m,e) }
            }
            try {
                val reply = service.send(owner.account,owner.scope,role,"","我抽中了头奖！",provider=provider,
                    systemPrompt="你是我的朋友。请务必调用歪头动作 tilt 和惊讶表情 surprised，再用中文祝贺我。",
                    avatarReply=reaction,onDelta={ stream.append(it) })
                android.util.Log.i("PhubP3","offline calls=$calls reply=$reply")
                assertEquals(reply,stream.toString().trim())
                assertFalse(reply.contains("avatar:"))
                assertEquals(reply,service.history(owner.account,owner.scope,role.id).last().content)
                assertEquals(listOf("tilt,surprised"),calls)
                SystemClock.sleep(200)
                assertEquals(avatarMotions.keys.indexOf("tilt"),view.lastMotion)
                assertEquals(view.faces.getValue("surprised"),view.activeExpression)
                val done = java.util.concurrent.CountDownLatch(1)
                scenario.onActivity {
                    service.voice.speak(reply,VoiceChoice(VoiceStyle.LTVOX)) { done.countDown() }
                    mount.followSpeech(service.voice)
                }
                val levels = mutableListOf<Float>()
                fun capture(label: String) {
                    if (InstrumentationRegistry.getArguments().getString("avatarScreens") != "true") return
                    lateinit var frame: Bitmap
                    inst.runOnMainSync { frame = checkNotNull(view.getBitmap(480,720)) }
                    File(context.cacheDir,"avatar-$label.png").outputStream().use {
                        frame.compress(Bitmap.CompressFormat.PNG,100,it)
                    }
                    frame.recycle()
                }
                var captured = false
                while (done.count > 0 && levels.size < 900) {
                    SystemClock.sleep(30)
                    levels.add(view.mouth)
                    if (!captured && view.mouth > 0.7f) {
                        captured = true
                        capture("speaking")
                    }
                }
                SystemClock.sleep(160)
                android.util.Log.i("PhubP3","mouth peak=${levels.maxOrNull()} moving=${levels.count { it>0.05f }} rest=${view.mouth}")
                assertEquals(0L,done.count)
                assertTrue(levels.count { it>0.05f } >= 3)
                val start = view.frames
                repeat(20) { i ->
                    assertEquals(0f,view.mouth,0f)
                    if (i == 0 || i == 19) capture("rest-$i")
                    SystemClock.sleep(60)
                }
                assertTrue("render loop stopped",view.frames > start + 8)
                // No explicit action or expression requested in these independent conversations.
                for ((i,input) in listOf("我刚刚中了五百万！", "好恶心，我的饭里有虫子！").withIndex()) {
                    service.clearThread(owner.account,owner.scope,role.id)
                    scenario.onActivity {
                        agent = checkNotNull(mount.agentTurn(owner.account,uuid(),i+2L,SystemClock.elapsedRealtime()+120000))
                    }
                    val chosen = mutableListOf<String>()
                    val natural = ChatAvatarReply(agent.chatInstruction) { m,e ->
                        chosen.add("$m,$e")
                        inst.runOnMainSync { agent.react(m,e) }
                    }
                    val answer = service.send(owner.account,owner.scope,role,"",input,provider=provider,
                        systemPrompt="你是我的朋友，用中文自然地回应我。",avatarReply=natural)
                    android.util.Log.i("PhubP3","natural case=$i calls=$chosen reply=$answer")
                    assertFalse(answer.contains("avatar:"))
                    assertEquals(1,chosen.size)
                    val (motion,face) = chosen.single().split(',')
                    assertTrue(motion == "none" || motion in avatarMotions)
                    assertTrue(face in listOf("none","neutral") || face in view.faces)
                    SystemClock.sleep(180)
                    if (motion != "none") assertEquals(avatarMotions.keys.indexOf(motion),view.lastMotion)
                    if (face in view.faces) assertEquals(view.faces.getValue(face),view.activeExpression)
                }
            } finally {
                inst.runOnMainSync { service.voice.shutdown() }
                service.clearThread(owner.account,owner.scope,role.id)
            }
        }
    }

    @Test fun foregroundPriorityDoesNotReplayLateDecisions() {
        val priority = AvatarPriority()
        val event = priority.snapshot()
        priority.reserve("playMotion",1000)
        assertTrue(priority.blocked("playMotion",event,10000))
        assertFalse(priority.blocked("setExpression",event,1000))
        assertTrue(priority.blocked("playMotion",priority.snapshot(),2599))
        assertFalse(priority.blocked("playMotion",priority.snapshot(),2600))
    }

    @Test fun mcpUsesOnlyOfferedNamesAndRejectsExpiredOrRepeatedTurns() {
        val contract = context.assets.open("miniservices/avatar/api.json").use { it.readBytes() }
        val executed = mutableListOf<String>()
        fun turn(valid: Boolean = true, deadline: Long = Long.MAX_VALUE) = AvatarAgentTurn(
            ToolPrincipal("guest",uuid(),uuid(),uuid(),uuid()),3,deadline,contract,
            listOf("nod","tilt"),listOf("neutral","surprised"),{ valid }) { method, name ->
                executed.add("$method:$name")
                "ok"
            }
        val event = turn()
        assertTrue(event.prompt.contains("avatar_motion") && event.prompt.contains("surprised"))
        assertFalse(event.prompt.contains("cheese"))
        val reply = """{"reply":"漂亮！","calls":[{"name":"avatar_motion","arguments":{"name":"tilt"}},{"name":"avatar_expression","arguments":{"name":"surprised"}}]}"""
        assertEquals("漂亮！",event.finish(reply))
        assertNull(event.finish(reply))
        assertEquals(listOf("playMotion:tilt","setExpression:surprised"),executed)
        executed.clear()
        turn(false).finish(reply)
        turn(deadline=0).finish(reply)
        turn().finish(reply.replace("tilt","unknown").replace("surprised","cheese"))
        turn().finish(reply.replace("avatar_motion","stop").replace("avatar_expression","reset"))
        assertTrue(executed.isEmpty())
        assertEquals("继续！",turn().finish("继续！"))
        assertNull(turn().finish("{invalid"))
        turn().finish(reply.replace("avatar_expression","avatar_motion").replace("surprised","nod"))
        assertEquals(listOf("playMotion:tilt"),executed)
    }

    @Test fun lynxPage() = verifiedPage(false)
    @Test fun webGamePage() = verifiedPage(true)

    private fun verifiedPage(game: Boolean) {
        assumeTrue(AvatarTexture.model(context)!=null)
        val app = uuid()
        val build = uuid()
        val root = File(context.cacheDir,DebugBundleVerifier.cacheDirectory(true)+"/"+app)
        val dir = File(root,"$build/$build")
        check(dir.mkdirs())
        val target = if (game) MiniGameActivity::class.java else HostMiniappActivity::class.java
        val watcher = inst.addMonitor(target.name,null,false)
        try {
            val spec = MiniGameSpec("index.html",1,"html","none",null,"web","landscape",emptySet(),true)
            val probe = InstrumentationRegistry.getArguments().getString("avatarLynx") == "true"
            val files = if (game) mapOf(
                "index.html" to """<!DOCTYPE html><body style="background:#162952;color:white;font:26px sans-serif;padding:70px">WebView · MiniGame<p id="result"></p>
                <script>
                async function cue() {
                    const state = await phub.avatar.getState();
                    if (state.status === 'loading') return setTimeout(cue,100);
                    const motion = await phub.avatar.playMotion('shake');
                    const face = await phub.avatar.setExpression('surprised');
                    document.getElementById('result').textContent = [state.status,motion.status,face.status].join(' · ');
                }
                window.addEventListener('load',cue);
                </script></body>""".toByteArray(),
                "game.json" to """{"deviceOrientation":"landscape"}""".toByteArray(),
                "phub-game.json" to spec.encode().toString().toByteArray()
            ) else if (probe) mapOf("main.lynx.bundle" to File(context.cacheDir,"avatar-probe.bundle").readBytes())
            else mapOf("main.lynx.bundle" to context.assets.open("example-miniapp/main.lynx.bundle").use { it.readBytes() })
            val index = files.map { (path,bytes) ->
                File(dir,path).writeBytes(bytes)
                MiniGameFile(path,bytes.size.toLong(),HostServicePolicy.sha256Hex(bytes))
            }
            val kind = if (game) HostAppKind.GAME else HostAppKind.APP
            val release = DebugBundleVerifier.VerifiedRelease(app,build,build,"Avatar",kind,dir,files.keys.toList(),
                emptyList(),false,false,true,miniGame=if(game) MiniGamePackage(app,build,build,spec,index) else null)
            launchRuntimeFixture().use { scenario ->
                scenario.onActivity { a ->
                    a.startActivity(HostMiniappActivity.launchIntent(a,"Avatar",kind, isolated = false) { reply ->
                        reply(HostMiniappActivity.LaunchResult.Ready(release,HOST_GUEST,""))
                    })
                }
                val activity = checkNotNull(inst.waitForMonitorWithTimeout(watcher,12000))
                try {
                    val mount = ready(activity)
                    val player = (mount.getChildAt(0) as AvatarLayer).player
                    if (game || probe) {
                        val end = SystemClock.elapsedRealtime()+3500
                        while ((player.lastMotion != 1 || player.activeExpression != 0) &&
                            SystemClock.elapsedRealtime()<end) SystemClock.sleep(50)
                        assertEquals("SDK shake",1,player.lastMotion)
                        assertEquals("SDK surprised",0,player.activeExpression)
                    }
                    record(if(game) "web" else "lynx")
                    gestures(activity,mount)
                    lateinit var stale: AvatarAgentTurn
                    val answer = """{"reply":"好险！","calls":[{"name":"avatar_motion","arguments":{"name":"tilt"}},{"name":"avatar_expression","arguments":{"name":"disgust"}}]}"""
                    inst.runOnMainSync {
                        assertEquals("unsupported",mount.sdk("setExpression","bad").getString("status"))
                        assertEquals("invalid",mount.sdk("show","").getString("status"))
                        stale = checkNotNull(mount.agentTurn("guest",build,1,Long.MAX_VALUE))
                        assertEquals("ok",mount.sdk("playMotion","shake").getString("status"))
                        stale.finish(answer)
                    }
                    SystemClock.sleep(300)
                    assertEquals("game motion wins",1,player.lastMotion)
                    SystemClock.sleep(2300)
                    inst.runOnMainSync {
                        checkNotNull(mount.agentTurn("guest",build,2,Long.MAX_VALUE)).finish(answer)
                    }
                    SystemClock.sleep(350)
                    assertEquals("Agent tilt",2,player.lastMotion)
                    assertEquals("Agent disgust",1,player.activeExpression)
                    record(if(game) "web-agent" else "lynx-agent")
                    inst.runOnMainSync {
                        stale = checkNotNull(mount.agentTurn("guest",build,3,Long.MAX_VALUE))
                        mount.enabledByUser = false
                        assertEquals("unavailable",mount.sdk("playMotion","nod").getString("status"))
                        mount.enabledByUser = true
                    }
                    val restored = ready(activity)
                    inst.runOnMainSync { stale.finish(answer) }
                    SystemClock.sleep(150)
                    inst.runOnMainSync { assertEquals(-1,(restored.getChildAt(0) as AvatarLayer).player.lastMotion) }
                } finally { inst.runOnMainSync { activity.finish() } }
            }
        } finally {
            inst.removeMonitor(watcher)
            root.deleteRecursively()
        }
    }
}
