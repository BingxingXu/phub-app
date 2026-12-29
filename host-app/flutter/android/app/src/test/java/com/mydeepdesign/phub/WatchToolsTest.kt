package com.mydeepdesign.phub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WatchToolsTest {
    @Test fun onlineConsentIsBoundToEpisodeSourceRoleLoginAndExactModel() {
        fun endpoint(path: String = "one", model: String = "a", key: String = "fixture") =
            requireNotNull(HostCustomModel.Endpoint.parse("https://model.example.invalid/$path",model,key))
        val scope = WatchMediaScope("episode-1","player-key","role")
        val login = HostSession("","",0,"user","",null)
        val consent = WatchCloudGrant(scope,login.loginId,endpoint())
        assertTrue(consent.matches(scope,login.copy(accessToken="rotated").loginId,endpoint()))
        for (other in listOf(null,scope.copy(episode="episode-2"),scope.copy(source="new"),
            scope.copy(role="other"))) assertFalse(consent.matches(other,login.loginId,endpoint()))
        assertFalse(consent.matches(scope,null,endpoint()))
        assertFalse(consent.matches(scope,"new-login",endpoint()))
        for (other in listOf(null,endpoint(path="two"),endpoint(model="b"),endpoint(key="rotated"))) {
            assertFalse(consent.matches(scope,login.loginId,other))
        }
    }

    @Test fun staleAutomaticTurnsAbortTransportInBothClockDirections() {
        val late = HostChatCall()
        assertFalse(late.expireVideoTurn(800L,12800L))
        assertFalse(late.isCancelled)
        assertTrue(late.expireVideoTurn(800L,12801L))
        assertTrue(late.isCancelled)
        val rewind = HostChatCall()
        assertTrue(rewind.expireVideoTurn(800L,799L))
        assertTrue(rewind.isCancelled)
        val http = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder()
            .url("https://never-called.example.invalid/").build())
        rewind.attach(http)
        assertTrue(http.isCanceled())
    }

    @Test fun preparationKeepsTheSharedFrameContractAndBoundsContext() {
        val prompt = VideoPrepAgent.preparationPrompt("语".repeat(451), "段".repeat(201))
        for (rule in listOf("video_inspect", "focus", "帧编号", "summary", "cues", "前段摘要仅供衔接")) {
            assertTrue(rule, prompt.contains(rule))
        }
        assertTrue(prompt.contains("语".repeat(450)) && !prompt.contains("语".repeat(451)))
        assertTrue(prompt.endsWith("段".repeat(200)) && !prompt.contains("段".repeat(201)))
    }

    @Test fun signedResourcesStayProtectedInSelectedFields() {
        val raw = """{"data":{"items":[{"url":"//cdn.example.org/a.json?auth_key=secret"}]}}"""
        assertThrows(IllegalArgumentException::class.java) {
            HostDirectPolicy.projectResponse(raw,listOf("data.items"),emptyList())
        }
    }

    @Test fun onlyDeclaredTracksAreRequested() = kotlinx.coroutines.runBlocking {
        val calls = mutableListOf<String>()
        lateinit var mcp: PageMcp
        mcp = PageMcp { request ->
            val args = request.getJSONObject("arguments")
            calls += args.getString("kind") + args.getInt("segment")
            mcp.resolve(request.getString("id"), JSONObject("""{"episode":"one","next":0,"rows":[]}"""))
        }
        mcp.register(JSONArray("""[{"name":"page.prepTracks","description":"prep","inputSchema":{"type":"object","properties":{},"additionalProperties":false}}]"""))
        suspend fun run(counts: String, expected: List<String>) {
            calls.clear()
            val output = JSONObject()
            mcp.prepareTracks(JSONObject().put("trackSegments",JSONObject(counts)), "one", output) { true }
            assertEquals(expected, calls)
            assertEquals(expected.isNotEmpty(), output.has("trackStatus"))
        }
        run("""{"danmaku":1}""", listOf("danmaku1"))
        run("""{"subtitles":2,"danmaku":0}""", listOf("subtitles1","subtitles2"))
        run("""{"subtitles":-1,"danmaku":241}""", emptyList())
        run("""{"subtitles":"1","danmaku":true}""", emptyList())
        run("""{"subtitles":1.5,"danmaku":1}""", listOf("danmaku1"))
        run("""{"subtitles":4294967297}""", emptyList())
    }

    @Test fun gatedTrackDoesNotPreventOtherSegments() = kotlinx.coroutines.runBlocking {
        lateinit var mcp: PageMcp
        mcp = PageMcp { request ->
            val reply = if (request.getJSONObject("arguments").getString("kind")=="subtitles")
                JSONObject("""{"error":"login_required"}""")
            else JSONObject("""{"episode":"example","next":0,"rows":[{"from":10,"text":"line"}]}""")
            mcp.resolve(request.getString("id"),reply)
        }
        mcp.register(JSONArray("""[{"name":"page.prepTracks","description":"prep","inputSchema":{"type":"object","properties":{},"additionalProperties":false}}]"""))
        val result=JSONObject()
        mcp.prepareTracks(JSONObject("""{"trackSegments":{"subtitles":1,"danmaku":2}}"""),"example",result) { true }
        assertEquals("login_required",result.getJSONObject("trackStatus").getString("subtitles"))
        assertEquals(2,result.getJSONArray("danmaku").length())
    }

    @Test fun fullTracksArePrivateAndReachLastSegment() = kotlinx.coroutines.runBlocking {
        lateinit var mcp: PageMcp
        mcp = PageMcp { request ->
            val args=request.getJSONObject("arguments")
            val start=(args.getInt("segment")-1)*360
            val reply=JSONObject("""{"episode":"B-1","next":0,"rows":[{"from":$start,"text":"line","uid":"secret"}]}""")
            mcp.resolve(request.getString("id"),reply)
        }
        mcp.register(JSONArray("""[{"name":"page.prepTracks","description":"prep","inputSchema":{"type":"object","properties":{},"additionalProperties":false}}]"""))
        assertNull(mcp.snapshot { _,_,_ -> fail() })
        val result = JSONObject()
        mcp.prepareTracks(JSONObject("""{"trackSegments":{"subtitles":1,"danmaku":3}}"""),"B-1",result) { true }
        assertFalse(result.toString().contains("secret"))
        assertEquals(3,result.getJSONArray("danmaku").length())
        assertEquals(1,VideoBackground.chunk(result,720000,721000)!!.getJSONArray("danmaku").length())
    }
    @Test fun privateTextIsExcludedFromSnapshotsTracksAndOldJobs() = kotlinx.coroutines.runBlocking {
        val page = JSONObject("""{"status":{"video":"ready"},"video":{"episode":"one","title":"Title",
          "description":"https://example.org/movie?signature=secret","url":"secret"},
          "comments":[{"text":"ACCESS_TOKEN=secret"},{"text":"Welcome","uid":"secret"}],
          "subtitles":[{"text":"https://example.org/secret","from":0},{"text":"Line","from":2,"key":"secret"}]}""")
        assertNull(VideoBackground.displayText("  //example.invalid/private",160))
        assertNull(VideoBackground.displayText("a".repeat(161)+"ACCESS_TOKEN=secret",160))
        assertEquals("Title", VideoBackground.displayText("Title",160))
        val saved = checkNotNull(VideoBackground.snapshot(page, "one"))
        for (data in listOf(saved,checkNotNull(VideoBackground.chunk(page,0,4000)))) {
            assertFalse(data.toString().contains("secret"))
            assertEquals("Title",data.getJSONObject("video").getString("title"))
            assertEquals("Welcome",data.getJSONArray("comments").getJSONObject(0).getString("text"))
            assertEquals("Line",data.getJSONArray("subtitles").getJSONObject(0).getString("text"))
        }
        lateinit var mcp: PageMcp
        mcp = PageMcp { request ->
            val rows = page.getJSONArray("subtitles").put(JSONObject().put("text","access_token=secret").put("from",3))
            val reply = JSONObject().put("episode","one").put("rows",rows).put("next",0)
            mcp.resolve(request.getString("id"),reply)
        }
        mcp.register(JSONArray("""[{"name":"page.prepTracks","description":"prep","inputSchema":{"type":"object","properties":{},"additionalProperties":false}}]"""))
        mcp.prepareTracks(JSONObject("""{"trackSegments":{"subtitles":1}}"""),"one",saved) { true }
        assertFalse(saved.toString().contains("secret"))
        assertEquals(1,saved.getJSONArray("subtitles").length())
    }

    @Test fun snapshotIsBoundToEpisodeAndCopiesOnlyDisplayFields() {
        val page = JSONObject("""{"status":{"video":"ready"},"video":{"episode":"BV1-12",
            "title":"赶海","description":"海边","url":"secret"},"comments":[{"text":"小鱼","uid":99}],
            "danmaku":[{"from":2.1,"text":"石缝"},{"from":-1,"text":"invalid"}],"token":"private"}""")
        assertNull(VideoBackground.snapshot(page, "BV1-13"))
        val meta = checkNotNull(VideoBackground.snapshot(page, "BV1-12"))
        assertEquals("海边",meta.getJSONObject("video").getString("description"))
        assertEquals(1,meta.getJSONArray("danmaku").length())
        assertEquals("小鱼",meta.getJSONArray("comments").getJSONObject(0).getString("text"))
        for (key in listOf("secret","uid","invalid","private")) assertFalse(meta.toString().contains(key))
    }
    @Test fun pageMetaUsesOnlyRegisteredReadAndRejectsWrongNonce() {
        kotlinx.coroutines.runBlocking {
            lateinit var mcp: PageMcp
            mcp = PageMcp { request ->
                assertEquals("page.metaInfo",request.getString("name"))
                mcp.resolve("wrong",JSONObject())
                mcp.resolve(request.getString("id"),JSONObject().put("ok", true))
            }
            assertNull(mcp.videoInfo())
            mcp.register(JSONArray("""[{"name":"page.metaInfo","description":"背景","inputSchema":{
                "type":"object","properties":{},"required":[],"additionalProperties":false}}]"""))
            assertTrue(checkNotNull(mcp.videoInfo()).getBoolean("ok"))
        }
    }

    @Test fun cuesUsePlayerTimeAndNeverBurstAfterSeek() {
        val track=WatchCueTrack(listOf(WatchCue(1500,"b"),WatchCue(500,"a")))
        assertNull(track.advance(0))
        assertEquals("a",track.advance(510)?.text)
        assertNull(track.advance(510))
        assertNull(track.advance(3400))
        assertNull(track.advance(400))
        assertEquals("b",track.advance(1600)?.text)
        track.reset()
        assertNull(track.advance(1520))
    }

    @Test fun serviceOriginPolicy() {
        for(ip in listOf("127.0.0.1","192.168.1.22","10.0.0.2","172.16.0.1","172.31.255.254")) {
            assertEquals("http://$ip:80",ServiceOrigin.key(ServiceOrigin.parse("http://$ip/path?q=x")))
        }
        for(host in listOf("172.15.1.1","172.32.0.1","192.169.0.1","127.0.0.2","169.254.1.2",
            "localhost","10.1","010.0.0.1","192.168.1.22.example","user@10.0.0.1","10.0.0.1:65536","example.com:443")) {
            assertTrue(host,runCatching { ServiceOrigin.parse("http://$host") }.isFailure)
        }
        assertTrue(ServiceOrigin.scoped(ServiceOrigin.parse("https://example.com:8443")))
        assertFalse(ServiceOrigin.scoped(ServiceOrigin.parse("https://example.com")))
    }

    @Test fun sparseEpisodePlanResumesOnlyMatchingMedia() {
        val data=WatchPlan(613416)
        assertEquals(10,data.times.size)
        assertEquals(30,WatchPlan(7200000).times.size)
        assertTrue(WatchPlan(12000).times.single() in 1..11999)
        val at=data.times.first()
        data.lines[at]="这段有意思"
        val next=WatchPlan(data.duration)
        next.restore(data.save())
        assertEquals(data.lines,next.lines)
        val track=checkNotNull(next.track())
        assertNull(track.advance(at-100))
        assertEquals(data.lines[at],track.advance(at+100)?.text)
        assertNull(track.advance(at+200))
        val other=WatchPlan(615000)
        other.restore(data.save())
        other.restore("invalid")
        assertNull(other.track())
    }
    private val list=JSONArray("""[{"name":"page.episode","description":"切换剧集","inputSchema":{"type":"object","properties":{"episode":{"type":"integer"}},"additionalProperties":false,"required":["episode"]}}]""")
    private fun call(value:Any)=JSONObject("""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"page.episode","arguments":{}}}""").also {
        it.getJSONObject("params").getJSONObject("arguments").put("episode",value)
    }
    @Test fun staleApprovalAndLateReplyCannotCrossPages(){
        var sent:JSONObject?=null
        val mcp=PageMcp { sent=it }
        mcp.register(list)
        lateinit var allow:()->Unit
        mcp.dispatch(call(2),{_,_,yes->allow=yes}) { fail() }
        assertNull(sent)
        mcp.register(list)
        allow()
        assertNull(sent)
        mcp.dispatch(call(3),{_,_,yes->yes()}) { fail() }
        val id=sent!!.getString("id")
        mcp.cancel()
        mcp.resolve(id,JSONObject())
    }
    @Test fun typedArgumentsAndSingleReply(){
        var sent:JSONObject?=null
        val mcp=PageMcp { sent=it }
        mcp.register(list)
        mcp.dispatch(call("3"),{_,_,_->fail()}) { assertTrue(it.has("error")) }
        var replies=0
        mcp.dispatch(call(3),{_,_,yes->yes()}) {
            assertEquals(7,it.getInt("id"))
            assertTrue(it.getJSONObject("result").getJSONObject("structuredContent").getBoolean("played"))
            replies++
        }
        mcp.resolve("forged",JSONObject())
        assertEquals(0,replies)
        repeat(2){mcp.resolve(sent!!.getString("id"),JSONObject().put("played",true))}
        assertEquals(1,replies)
    }
}
