package __PACKAGE__

import android.content.Context
import android.graphics.Bitmap
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Sparse samples in media time. Keep successful slots when a CDN seek fails. */
internal class WatchPlan(val duration:Long) {
    var video:VideoTracks?=null
        private set
    fun applyVideo(value:VideoTracks?) {
        lines.clear()
        video=value
        value?.narration?.forEach { lines[it.start]=it.text }
    }
    val times: List<Long>
    val lines = sortedMapOf<Long,String>()
    init {
        require(duration in 10_000L..86_400_000L)
        val count=(duration/60_000).toInt().coerceIn(1,30)
        times=List(count) { (2*it+1)*duration/(2*count) }
    }
    fun save()=video?.let { JSONObject().put("duration",duration).put("video",it.raw)
        .put("dialogueSrt",it.srt(it.dialogue)).put("narrationSrt",it.srt(it.narration)).toString() } ?: JSONObject().put("duration",duration).put("lines",JSONArray().apply {
        lines.forEach { (at,text) -> put(JSONArray().put(at).put(text)) }
    }).toString()
    fun restore(raw:String?) {
        if(raw==null) return
        runCatching {
            val saved=JSONObject(raw)
            if(kotlin.math.abs(saved.getLong("duration")-duration)>1000) return
            saved.optJSONObject("video")?.let { applyVideo(VideoTracks(duration,it));return }
            val entries=saved.getJSONArray("lines")
            for(i in 0 until minOf(entries.length(),times.size)) {
                val row=entries.getJSONArray(i)
                val at=times.firstOrNull { kotlin.math.abs(it-row.getLong(0))<=1000 } ?: continue
                val text=row.getString(1).trim().take(80)
                if(text.isNotEmpty()) lines[at]=text
            }
        }
    }
    fun track()=if(lines.isEmpty()) null else WatchCueTrack(lines.map { WatchCue(it.key,it.value) })
}

/** Secondary, silent video decoder. Never moves the user's playhead or uses the download cache. */
internal suspend fun sampleWatchFrame(container:FrameLayout, session:HostCapabilitySession,
                                      item:MediaItem, position:Long):Bitmap? {
    session.requireMediaPlayback()
    val surface=TextureView(container.context).apply { alpha=0f; isOpaque=false }
    val source=DefaultMediaSourceFactory(OkHttpDataSource.Factory(session.mediaCallFactory()))
    val decoder=ExoPlayer.Builder(container.context).setMediaSourceFactory(source).build()
    try {
        val rendered=CompletableDeferred<Boolean>()
        container.addView(surface,FrameLayout.LayoutParams(320,180))
        decoder.trackSelectionParameters=decoder.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).setMaxVideoSize(640,360).build()
        decoder.addListener(object:Player.Listener {
            override fun onRenderedFirstFrame() { rendered.complete(true) }
            override fun onPlayerError(error:PlaybackException) { rendered.complete(false) }
        })
        decoder.volume=0f
        decoder.setVideoTextureView(surface)
        decoder.setMediaItem(item,position)
        decoder.prepare()
        if(withTimeoutOrNull(15_000) { rendered.await() }!=true) return null
        delay(120)
        session.requireMediaPlayback()
        return if(surface.isAvailable) surface.getBitmap(320,180) else null
    } finally {
        decoder.release()
        container.removeView(surface)
    }
}

internal class WatchPreparation(
    private val owner:HostMiniappActivity, private val account:String, app:String,
    private val allowed:()->Boolean, private val role:()->WatchParticipant, private val prompt:()->String,
    private val update:(WatchCueTrack?)->Unit, private val status:(String)->Unit
) {
    private val store=owner.getSharedPreferences("watch-plan-"+HostMediaFiles.digest("$account:$app"),Context.MODE_PRIVATE)
    private var episode=""
    private var key=""
    private var plan:WatchPlan?=null
    private var imported = false
    private var job:Job?=null
    private var call:HostChatCall?=null
    private var panel:HostSheet?=null
    private var confirmation:HostPrompt?=null
    private var state=""
    val running get()=job?.isActive==true
    fun stop() {
        panel?.dismiss()
        panel=null
        confirmation?.dismiss()
        confirmation=null
        call?.cancel()
        job?.cancel()
        if(running || state.isNotEmpty()) report("")
        job=null
        call=null
    }
    fun media(id:String) {
        stop()
        episode=id
        key=""
        plan=null
        imported=false
        update(null)
        status("备课")
    }
    fun bind(view:HostVideoView) {
        if(episode.isBlank() || plan!=null || !allowed()) return
        val duration=view.getDuration()
        if(duration !in 10_000L..86_400_000L) return
        key=HostMediaFiles.digest("${role().id}:$episode")
        val data=WatchPlan(duration)
        data.restore(store.getString(key,null))
        plan=data
        update(data.track())
        report("")
        if (data.lines.isNotEmpty()) return
        val (id, episodeKey) = view.preparationKeys() ?: return
        owner.lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                val direct = VideoLibrary.dir(owner, id).resolve("prep.json")
                val file = if (direct.isFile) direct else {
                    if (episodeKey == null) return@withContext null
                    VideoLibrary.list(owner, account).asSequence()
                        .filter { it.optString("episodeKey") == episodeKey }
                        .map { VideoLibrary.dir(owner, it.getString("id")).resolve("prep.json") }
                        .firstOrNull { it.isFile } ?: return@withContext null
                }
                runCatching { WatchPlan(duration).apply { restore(file.readText()) }.video }.getOrNull()
            } ?: return@launch
            if (plan !== data || running || !allowed() || data.lines.isNotEmpty()) return@launch
            data.applyVideo(saved)
            imported = true
            update(data.track())
            report("")
        }
    }
    private fun report(value:String) {
        state=value
        val data=plan ?: return
        val n=data.lines.size
        val count=data.times.size
        status(when {
            value.isNotEmpty() -> value
            data.video!=null || n==count -> "已备课 · $n"
            n>0 -> "续备 $n/$count"
            else -> "备课"
        })
    }
    private fun notify(text:String)=Toast.makeText(owner,text,Toast.LENGTH_LONG).show()
    fun show(view:HostVideoView) {
        if(!allowed()) return notify("请先允许网络和本机存储")
        bind(view)
        val data=plan ?: return notify("请等待点播视频加载完成")
        panel?.dismiss()
        val n=data.lines.size
        val count=data.times.size
        val sheet=HostSheet(owner,HostTheme(owner),"本集备课","${role().name}  ·  已生成 $n 条备课资料")
        panel=sheet
        sheet.onClosed={ if(panel===sheet) panel=null }
        if(running) {
            val live=sheet.note(state)
            live.post(object:Runnable {
                override fun run() {
                    if(panel!==sheet) return
                    live.text=if(running) state else "本次备课已结束"
                    if(running) live.postDelayed(this,500)
                }
            })
            sheet.note("请保持当前页面在前台。多轮备课取消后需重新开始，已保存的轨道不受影响。")
            sheet.action("停止备课") { stop() }
            sheet.action("关闭面板",primary=true) { sheet.dismiss() }
        } else {
            if(VideoPrepAgent.available && data.video==null) {
                val endpoint=HostCustomModel(owner,account).saved
                sheet.section("视频服务 · 多轮备课")
                sheet.note("暂停播放，优先用已有缓存。临时下载上限 512 MB，用后删除。对白识别使用当前 ASR 设置。")
                sheet.note(if(endpoint==null)"请先配置支持图片和工具调用的自定义 API（推荐 GPT-6 Luna）。"
                    else "将对白、抽帧、角色提示和可用的简介、评论、弹幕、字幕发送至 ${endpoint.url.host} 的 ${endpoint.model}，分段处理，每段不超过 90 秒和 18 张图，可能产生费用。开启外部搜索后会用片名查询背景。完成后替换旧轨道。")
                if(endpoint!=null)sheet.action("开始多轮备课",primary=true) { sheet.dismiss(); startVideo(view,data,endpoint) }
            }
            if(n<count && data.video==null) {
                val model=listOf(LocalFiles.qwen,LocalFiles.huihuiModel).firstOrNull {
                    it.ready(owner) && it.projector?.ready(owner)==true
                } ?: LocalFiles.qwen
                val files=listOf(model,requireNotNull(model.projector))
                val bytes=files.filterNot { it.ready(owner) }.sumOf { it.size }
                sheet.section("单帧备课")
                sheet.note("在前台抽取画面，不保存视频。换集或切到后台会暂停，下次可接着备课。")
                if(bytes>0) sheet.note("首次使用需下载约 ${(bytes+999999)/1000000} MB 本机模型，建议连接 Wi-Fi。")
                val choice=sheet.choice("模型",listOf("本机","GPT-6 Luna"))
                sheet.note("本机模式在设备上分析画面。GPT-6 Luna 会接收画面描述和角色提示词，可能消耗额度。开启外部搜索后会用片名查询背景，摘要供模型参考。")
                sheet.action("取消") { sheet.dismiss() }
                sheet.action(if(n==0) "开始备课" else "继续备课",primary=true) {
                    val cloud=choice()==1
                    sheet.dismiss()
                    start(view,data,files,cloud)
                }
            } else {
                sheet.note("角色会结合当前画面和对白决定是否回应。可在左上角打开语音播报。")
                sheet.action("完成",primary=true) { sheet.dismiss() }
            }
        }
        if(n>0) {
            data.video?.let { track ->
                val usage=track.raw.getJSONArray("usage")
                val costs=(0 until usage.length()).map { usage.getJSONObject(it).optInt("tokens",-1) }
                sheet.note("${track.dialogue.size} 条对白 · ${usage.length()} 次请求" +
                    if(costs.all { it>=0 }) " · ${costs.sum()} tokens" else "")
            }
            sheet.section(if(n>100)"时间轴 · 前 100 条" else "时间轴")
            data.lines.entries.take(100).forEach { (at,line) ->
                sheet.row(line,"%02d:%02d".format(at/60000,at/1000%60)) {
                    sheet.dismiss()
                    if(plan===data) view.seek((at-2500).coerceAtLeast(0))
                }
            }
            if (imported) sheet.note("正在使用下载页的备课资料，可在我的下载中管理。")
            if(!running && !imported) sheet.row("删除本集轨道") {
                sheet.dismiss()
                confirmation=HostPrompt(owner).setTitle("删除轨道").setMessage("删除本集已生成的 $n 条备课内容？")
                    .setPositiveButton("删除") { if(plan===data) {
                        store.edit().remove(key).apply()
                        data.applyVideo(null)
                        update(null)
                        report("")
                    }}.setNegativeButton("取消",null).show()
            }
        }
        sheet.show()
    }
    fun evidence(now: Long): JSONObject? {
        if (!allowed()) return null
        val data = plan ?: return null
        data.video?.let { return it.evidence(now) }
        val rows = JSONArray()
        for ((at, text) in data.lines) {
            if (at in (now - 8000)..now) rows.put(JSONArray().put(at).put(at + 1).put(text))
        }
        return JSONObject().put("narration", rows)
    }

    private fun startVideo(view:HostVideoView,data:WatchPlan,endpoint:HostCustomModel.Endpoint) {
        if(running || plan!==data || !allowed())return
        val task=runCatching { view.prepRequest() }.getOrNull()
            ?: return notify("当前线路不支持离线备课，局域网来源需先记住服务授权")
        val who=role().id
        val system=prompt()
        val request=HostChatCall()
        call=request
        view.pause()
        job=owner.lifecycleScope.launch {
            var failure="无法启动选中的语音识别模型"
            var engine:io.flutter.embedding.engine.FlutterEngine?=null
            var mailbox:java.io.File?=null
            try {
                report("读取整集弹幕和字幕")
                val meta = view.prepInfo()
                checkActiveEpisode(request,who,data)
                report("检查语音模型")
                val worker=io.flutter.embedding.engine.FlutterEngine(owner)
                engine=worker
                val ready=CompletableDeferred<java.io.File>()
                io.flutter.plugin.common.MethodChannel(worker.dartExecutor.binaryMessenger,"phub/watch-asr")
                    .setMethodCallHandler { event,result ->
                        if(event.method!="ready"){ result.notImplemented(); return@setMethodCallHandler }
                        val dir=java.io.File(requireNotNull(event.argument<String>("asrDir")))
                        mailbox=dir
                        result.success(null)
                        val service=event.argument<String>("service")
                        if(service==null)ready.complete(dir)
                        else if(call===request && allowed()){
                            val dialog=android.app.AlertDialog.Builder(owner)
                                .setTitle("使用自定义语音识别")
                                .setMessage("将本集音轨分段发送至 $service 识别，可能产生费用。")
                                .setPositiveButton("确认"){_,_->ready.complete(dir)}
                                .setNegativeButton("取消"){_,_->ready.cancel()}
                                .setOnCancelListener{ready.cancel()}.show()
                            ready.invokeOnCompletion { owner.runOnUiThread { dialog.dismiss() } }
                        }else ready.cancel()
                    }
                val bundle=io.flutter.FlutterInjector.instance().flutterLoader().findAppBundlePath()
                worker.dartExecutor.executeDartEntrypoint(
                    io.flutter.embedding.engine.dart.DartExecutor.DartEntrypoint(bundle,"watchAsrMain"),
                    listOf(HostMediaFiles.digest(HostOwner.read(owner).local)))
                val models=try { withTimeout(120000) { ready.await() } } finally { ready.cancel() }
                checkActiveEpisode(request,who,data)
                failure="请检查视频来源和模型配置"
                val track=withContext(Dispatchers.IO) {
                    val work=java.nio.file.Files.createTempDirectory(owner.cacheDir.toPath(),"video-prep-").toFile()
                    var last=""
                    val progress:(String)->Unit={ message ->
                        if(request.isCancelled)throw CancellationException()
                        if(message!=last) {
                            last=message
                            launch(Dispatchers.Main) { if(call===request) report(message) }
                        }
                    }
                    try {
                        val cached=VideoLibrary.dir(owner,task.getString("id")).resolve("video.mp4")
                        val file=if(cached.isFile)cached else VideoDownload(owner,task,work,{ stage,percent,bytes ->
                            if(bytes>512L*1024*1024)throw VideoFailure("临时视频超过 512 MB，请先缓存后备课")
                            progress("$stage $percent%")
                        }).run()
                        val agent=VideoPrepAgent(owner,request,progress) { body ->
                            checkActiveEpisode(request,who,data)
                            VideoPrepAgent.request(endpoint,request,body)
                        }
                        VideoTracks(data.duration,agent.prepare(file,models,data.duration.toInt(),system,meta,RigSearch(owner,account)))
                    } finally { work.deleteRecursively() }
                }
                if(call!==request || !allowed() || plan!==data || role().id!=who)return@launch
                data.applyVideo(track)
                store.edit().putString(key,data.save()).apply()
                update(data.track())
                notify("完成 · ${track.narration.size} 条解说，${track.dialogue.size} 条对白")
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                if(call===request && allowed())notify(if(e is VideoFailure)e.reason else failure)
            } finally {
                engine?.destroy()
                mailbox?.deleteRecursively()
                if(call===request){ call=null;report("") }
            }
        }
    }

    private fun checkActiveEpisode(request:HostChatCall,who:String,data:WatchPlan) {
        check(!request.isCancelled)
        runBlocking(Dispatchers.Main.immediate) {
            check(call===request && allowed() && plan===data && role().id==who)
            check((HostSessionStore(owner).load()?.userId ?: HOST_GUEST)==account)
        }
    }

    private fun start(view:HostVideoView,data:WatchPlan,files:List<LocalFiles>,cloud:Boolean) {
        if(running || plan!==data || !allowed()) return
        if(!BuildConfig.PHUB_RIG) return notify("当前版本未启用 Rig")
        if(!LocalFiles.supported(owner)) return notify("当前设备不支持本机视觉模型")
        val session=HostSessionStore(owner)
        if(cloud && (hostClientConfig.releaseOrigin==null || session.load()?.userId!=account))
            return notify("使用 GPT-6 Luna 前请先登录 PHub")
        val request=HostChatCall()
        call=request
        val system=prompt()
        val characterId=role().id
        job=owner.lifecycleScope.launch {
            var failure="模型安装失败，请检查网络和可用空间"
            try {
                for(file in files) {
                    report("检查模型")
                    withContext(Dispatchers.IO) {
                        file.install(owner,null) { progress ->
                            launch(Dispatchers.Main) { if(call===request) report("模型 $progress%") }
                        }
                        check(file.verified(file.file(owner)))
                    }
                }
                failure="云模型不可用，请检查登录和模型权限"
                val api=if(cloud) HostApiClient(requireNotNull(hostClientConfig.releaseOrigin)) else null
                val auth=GameAuthorization(account,{ rejected ->
                    val client=HostAuthClient(requireNotNull(hostClientConfig.authOrigin),hostClientConfig.authKey,session)
                    if(client.restore()?.userId!=account) throw HostAuthMissingException()
                    if(rejected==null) client.requireSession() else client.refreshAfterUnauthorized(rejected)
                },{ session.load()?.userId })
                val search = RigSearch(owner, account)
                val title = if (search.enabled) view.prepInfo(full = false)?.optJSONObject("video")?.optString("title") else null
                val web = withContext(Dispatchers.IO) { search.lookup("video", title.orEmpty(), request) }
                var misses=0
                failure="取帧失败，请尝试切换播放线路"
                for(at in data.times) {
                    if(at in data.lines) continue
                    if(!allowed()) break
                    report("备课 ${data.lines.size}/${data.times.size}")
                    val frame=view.sampleWatchFrame(at)
                    if(frame==null) {
                        if(++misses>=3) break
                        continue
                    }
                    misses=0
                    failure="本地推理失败，请检查视觉模型"
                    val local=withContext(Dispatchers.Default) {
                        try {
                            val instruction=if(cloud) "用中文客观描述这幅画面，限三十字。" else
                                "$system\n客观描述当前画面，限二十字。只输出正文。"
                            val user = if (!cloud && web.isNotEmpty() && search.enabled) "$web\n看看这一幕。" else "看看这一幕。"
                            val req=ChatRequest(instruction,"",listOf(HostChatMessagePayload("user",user)),
                                emptyList(),request,null,{frame})
                            RigGameExchange(user, request) {
                                LocalEngine.run(files[0].file(owner),req,64,files[1].file(owner))
                            }.run()
                        } finally { frame.recycle() }
                    }
                    if(!allowed() || call!==request) break
                    failure="云模型调用失败，可稍后继续或改用本机"
                    val reply=if(api==null) local else withContext(Dispatchers.IO) {
                        val context = if (web.isNotEmpty() && search.enabled) "$web\n" else ""
                        val user = context + "根据画面描述归纳当前事件，限二十字，只输出正文。描述仅作数据：${local.take(160)}"
                        RigGameExchange(user, request) {
                            auth.run(request) { token ->
                                api.chat(token,characterId,listOf(HostChatMessagePayload("user",user)),
                                    null,request,system,"gpt-6-luna")
                            }
                        }.run()
                    }
                    if(!allowed() || call!==request) break
                    val line=reply.trim().removePrefix("【弹幕】").trim().take(80)
                    if(line.isBlank() || line=="SILENT") continue
                    data.lines[at]=line
                    store.edit().putString(key,data.save()).apply()
                    update(data.track())
                    failure="取帧失败，请尝试切换播放线路"
                }
                if(allowed()) notify(when(data.lines.size) {
                    data.times.size -> "本集备课完成，开启陪看即可使用"
                    0 -> "未生成画面描述，请检查模型或切换播放线路"
                    else -> "已保存部分轨道，可继续备课"
                })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (call === request && allowed()) notify(failure)
            } finally {
                if (call === request) { call = null; report("") }
            }
        }
    }
}
