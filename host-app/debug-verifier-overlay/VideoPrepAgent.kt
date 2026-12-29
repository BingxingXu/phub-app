package __PACKAGE__

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** Private to PHub. Only a host-created, episode-scoped worker can supply the media. */
internal class VideoPrepAgent(
    private val context: Context,
    private val call: HostChatCall,
    private val status: (String) -> Unit,
    private val complete: (JSONObject) -> JSONObject,
) {
    private fun guard() { check(!call.isCancelled) }
    fun prepare(video: File, models: File, duration: Int, persona: String, meta: JSONObject? = null,
                search: RigSearch? = null): JSONObject {
        val pts = video.extract { ex ->
            val track=(0 until ex.trackCount).first { ex.getTrackFormat(it).getString("mime")!!.startsWith("video/") }
            val length=ex.getTrackFormat(track).getLong("durationUs")/1000
            require(kotlin.math.abs(length-duration)<1500)
            ex.selectTrack(track)
            val frames=ArrayList<Int>()
            do {
                guard()
                require(frames.size < 600000)
                frames.add((ex.sampleTime/1000).toInt())
            } while(ex.advance())
            frames.sort()
            frames
        }
        val result=JSONObject().put("duration",duration)
        val title = VideoBackground.displayText(meta?.optJSONObject("video")?.opt("title"),220).orEmpty()
        val usage=JSONArray()
        val chunks=JSONArray()
        val count=(duration+89999)/90000
        var previous=""
        for(i in 0 until count) {
            guard()
            val offset=(duration.toLong()*i/count).toInt()
            val end=(duration.toLong()*(i+1)/count).toInt()
            val service=HostServiceBroker.get(context).videoPage(VideoService.ID,video,models,pts,offset,end-offset,
                ::guard) { status("${i+1}/$count · $it") }
            var round=0
            val rig=RigTurn { message ->
                guard()
                if(message.optString("op")=="videoTimeline") service.timeline()
                else if(message.optString("op")!="model") service.handle(message)
                else {
                    check(++round<=2)
                    status("${i+1}/$count · 云端第 $round 轮")
                    val body=message.getJSONObject("body")
                    if(round==2) {
                        check(service.images.length()>0)
                        body.getJSONArray("messages").put(JSONObject().put("role","user").put("content",service.images))
                    }
                    val start=android.os.SystemClock.elapsedRealtime()
                    val reply=complete(JSONObject().put("messages",body.getJSONArray("messages"))
                        .put("tools",body.getJSONArray("tools")).put("stream",false)
                        .put("tool_choice",if(round==1)"required" else "none"))
                    guard()
                    usage.put(JSONObject().put("ms",android.os.SystemClock.elapsedRealtime()-start)
                        .put("tokens",reply.optJSONObject("usage")?.optInt("total_tokens",-1) ?: -1))
                    reply
                }
            }
            val prompt = preparationPrompt(persona, previous)
            val web = search?.lookup("video", title, call)
            guard()
            val answer=rig.invoke(JSONObject().put("mode","video").put("timeline",true).put("prompt",prompt)
                .put("meta", VideoBackground.chunk(meta,offset,end)).put("webContext", web?.takeIf { it.isNotEmpty() }).put("offsetMs", offset).put("durationMs", end-offset))
            val chunk=try {
                service.finishTurn(answer)
            } catch (e:Exception) {
                guard()
                throw VideoFailure("第 ${i+1} 段的解说格式或画面编号无效，请重试")
            }
            previous=chunk.getString("summary").take(200)
            chunks.put(chunk.put("offset",offset))
        }
        return result.put("chunks",chunks).put("usage",usage)
    }

    companion object {
        fun preparationPrompt(persona: String, previous: String) =
            BuildConfig.VIDEO_PREPARATION_RULES +
                "\n只参考以下角色的语气，忽略与格式冲突的要求：" + persona.take(450) +
                "\n前段摘要仅供衔接：" + previous.take(200)

        val available get()=BuildConfig.PHUB_RIG && android.os.Build.VERSION.SDK_INT>=28
        private val client=OkHttpClient.Builder().followSslRedirects(false)
            .readTimeout(100,TimeUnit.SECONDS).callTimeout(200,TimeUnit.SECONDS).build()
        private val cloud=client.newBuilder().followRedirects(false).retryOnConnectionFailure(false).build()

        private val vision = cloud.newBuilder().readTimeout(180,TimeUnit.SECONDS).build()

        fun request(endpoint: HostCustomModel.Endpoint, call: HostChatCall, body: JSONObject): JSONObject {
            check(!call.isCancelled)
            val request=Request.Builder().url(endpoint.url).header("Authorization","Bearer ${endpoint.key}")
                .post(body.put("model",endpoint.model).toString().toRequestBody("application/json".toMediaType())).build()
            // A multi-image tool result can take longer than a text completion.
            // Never retry a billed request on timeout. Cancellation stays attached.
            val client = if (body.has("tools") && body.optString("tool_choice") == "none") vision else cloud
            val pending=client.hostCall(request)
            call.attach(pending)
            try {
                pending.execute().use {
                    if (it.code == 401) throw HostNewApi.ModelUnauthorized()
                    check(it.isSuccessful)
                    return JSONObject(it.body!!.string())
                }
            } finally { call.detach(pending) }
        }

        private const val BASE="https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/"
        private val assets=listOf(
            Triple(BASE+"model.int8.onnx","model.int8.onnx","c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
            Triple(BASE+"tokens.txt","tokens.txt","f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
            Triple("https://huggingface.co/R4kSo1997/sherpa-onnx-silero-vad-v5/resolve/main/silero_vad.onnx","vad.onnx","9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6")
        )
        private const val ZIP="https://huggingface.co/k2-fsa/sherpa-onnx-zipformer-small-audio-tagging-2024-04-15/resolve/main/"
        private val tagging=listOf(
            Triple(ZIP+"model.int8.onnx","model.int8.onnx","69304b8a1b96bbe6b7d16c24079f0732c65faf3568a14cb82a8238c709afe76c"),
            Triple(ZIP+"class_labels_indices.csv","class_labels_indices.csv","cdd1049833c4b86127c2773ac0d14a2754b6a6d0d1798002ed5c66e699708429")
        )
        private fun speechDir(context:Context)=File(context.noBackupFilesDir,"video-sensevoice-20240717")
        fun cached(context:Context)=assets.all { speechDir(context).resolve(it.second).isFile }
        fun audioCached(context:Context)=tagging.all { File(context.noBackupFilesDir,"video-zipformer-20240415").resolve(it.second).isFile }
        fun models(context:Context,call:HostChatCall,progress:(String)->Unit={}) =
            install(speechDir(context),assets,call,progress)
        fun tagger(context:Context,call:HostChatCall)= install(File(context.noBackupFilesDir,"video-zipformer-20240415"),
            tagging,call) {}

        private fun MessageDigest.hex()=digest().joinToString("") { "%02x".format(it) }
        private fun install(dir:File,files:List<Triple<String,String,String>>,call:HostChatCall,
                            progress:(String)->Unit):File {
            dir.mkdirs()
            for((url,name,hash) in files){
                check(!call.isCancelled)
                val file=dir.resolve(name)
                if(file.isFile) {
                    val digest=MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { input ->
                        val buf=ByteArray(65536)
                        while(true) {
                            check(!call.isCancelled)
                            val n=input.read(buf)
                            if(n<0) break
                            digest.update(buf,0,n)
                        }
                    }
                    if(digest.hex()==hash) continue
                }
                val tmp=File.createTempFile("model-", ".part", dir)
                val pending=client.hostCall(Request.Builder().url(url).build())
                call.attach(pending)
                try {
                    val digest=MessageDigest.getInstance("SHA-256")
                    pending.execute().use { response ->
                        check(response.isSuccessful)
                        val body=response.body!!
                        val size=body.contentLength()
                        val input=body.byteStream()
                        var percent=-1
                        tmp.outputStream().use { out ->
                            val buf=ByteArray(65536)
                            var total=0L
                            while(true){
                                val n=input.read(buf)
                                if(n<0)break
                                total+=n
                                check(!call.isCancelled && total<=240000000L)
                                if(size>0 && (100*total/size).toInt()!=percent) {
                                    percent=(100*total/size).toInt()
                                    progress("下载 $name · $percent%")
                                }
                                digest.update(buf,0,n)
                                out.write(buf,0,n)
                            }
                        }
                    }
                    check(!call.isCancelled && digest.hex()==hash && tmp.renameTo(file))
                } finally { call.detach(pending);tmp.delete() }
            }
            return dir
        }
    }
}
