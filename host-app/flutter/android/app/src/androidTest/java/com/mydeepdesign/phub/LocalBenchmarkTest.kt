package com.mydeepdesign.phub

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock.elapsedRealtime
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.Assume.assumeTrue

internal object BenchmarkFiles {
    val twoB = LocalFiles("2B-Q4_K_M", 1280835840, "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223")
    val vision2 = LocalFiles("2B-mmproj", 668227264, "7035e9cb8d7c6a9681d07eef9a364783e86ea4cd73faab2eabb4f43a101830c7")
    val small = listOf(LocalFiles.models.first(),
        LocalFiles("UD-Q4_K_XL",558772480,"3177ebd67afe4438374da19e690bc1b98756f7e0fea9240e1be404336156a7b5"),
        LocalFiles("Q4_0",507154688,"444406ddd926550c724ec18d5120a9d40ded44908a063b0e66e9a7e5464c652c"))
}

class LocalBenchmarkTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val app = test.targetContext
    private fun main(action: () -> Unit) = test.runOnMainSync { action() }

    private fun generate(
        role: HostCharacter, history: MutableList<HostChatMessagePayload>, question: String,
        provider: LocalProvider, image: ChatImage? = null, onDelta: (String) -> Unit,
    ): String {
        val prompt = HostPromptComposer.compose(PromptRole.from(role, null), null)
        val request = ChatRequest(prompt.system, "", history + HostChatMessagePayload("user", question),
            emptyList(), HostChatCall(), onDelta, image?.let { photo -> { photo.bitmap } })
        val reply = provider.generate(request)
        history += HostChatMessagePayload("user", question)
        history += HostChatMessagePayload("assistant", reply)
        return reply
    }

    @Test fun settingsSpeed() {
        assumeTrue(app.packageName.endsWith(".voicetest"))
        val models = listOf(LocalFiles.models.single { it.name == "Q4_K_M" }, LocalFiles.huihuiModel)
        assumeTrue(models.all { it.ready(app) && it.projector?.ready(app) == true })
        val image = Bitmap.createBitmap(224, 224, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        for (model in models) {
            val file = model.file(app)
            LocalEngine.prewarm(file)
            check(!LocalEngine.prewarm(file))
            val speed = LocalEngine.benchmark(file, HostChatCall())
            check(speed.count in 2..64 && speed.tokensPerSecond > 0)
            val request = ChatRequest("", "", listOf(HostChatMessagePayload("user", "图片是什么颜色？")),
                emptyList(), null, null, image = { image })
            val answer = LocalEngine.run(file, request, limit = 16)
            Log.i("PhubLLM", "${model.name} tps=${speed.tokensPerSecond} firstMs=${speed.firstMs} count=${speed.count} vision=$answer")
        }
    }

    @Test fun conversationWithSpeech() {
        assumeTrue(app.packageName.endsWith(".voicetest"))
        val style = VoiceChoice(VoiceStyle.LTVOX)
        val role = HostCharacter("loop-test", "阿刺", "",
            "你叫阿刺，和玩家一队，像熟人搭档，毒舌又护短。说话短、干、有画面。日常闲聊不硬扯游戏。",
            "手柄归你，嘴归我。要是掉坑里，我先审审那个坑。", "natural", false)
        val player = HostVoicePlayer(app)
        val cases = listOf("你好呀", "什么玩意儿？", "我牛的不行不行的", "刚才跳早了，又掉坑了。",
            "认真点，玩家剩1点生命，左边有陷阱，右边安全，走哪边？",
            "玩家只剩1点生命，右边有陷阱，左边安全，走哪边？")
        try {
            for (model in LocalFiles.models) {
                check(model.ready(app))
                val file = model.file(app)
                LocalEngine.prewarm(file)
                val history = mutableListOf<HostChatMessagePayload>()
                try {
                    val replies = mutableSetOf<String>()
                    for ((index, question) in cases.withIndex()) {
                        var first = -1L
                        var audio = -1L
                        var count = 0
                        val stream = StringBuilder()
                        val done = CountDownLatch(1)
                        val start = elapsedRealtime()
                        main {
                            player.onPlaybackStart = { audio = elapsedRealtime() - start }
                            player.onPlaybackEnd = { done.countDown() }
                            player.begin(style)
                        }
                        val reply = generate(role, history, question,
                            provider = LocalProvider(file) { count = it },
                            onDelta = { chunk -> main {
                                if (first < 0) first = elapsedRealtime() - start
                                stream.append(chunk)
                                player.append(chunk)
                            } })
                        val gen = elapsedRealtime() - start
                        main { player.append("", true) }
                        check(done.await(45, TimeUnit.SECONDS) && audio >= 0)
                        check(reply == stream.toString().trim())
                        check(history.last().content == reply)
                        Log.i("PhubRepeat", "${model.name} case=$index first=$first audio=$audio gen=$gen end=${elapsedRealtime()-start} count=$count reply=$reply")
                        check(replies.add(reply) && compactReply(reply) == reply && count <= 96)
                        if (index == 4) check("右" in reply)
                        if (index == 5) check("左" in reply)
                    }
                } finally { history.clear() }
            }
        } finally { main { player.shutdown() } }
    }

    @Test fun compare() {
        assumeTrue(app.packageName.endsWith(".voicetest"))
        val dir = File(app.noBackupFilesDir, "llm")
        val twoB = InstrumentationRegistry.getArguments().getString("compare") == "2B"
        assumeTrue((if (twoB) BenchmarkFiles.vision2 else LocalFiles.vision).ready(app))
        val style = checkNotNull(VoiceChoice.resolve(app, "LTVOX"))
        val picture = Bitmap.createBitmap(336,336,Bitmap.Config.ARGB_8888)
        Canvas(picture).apply {
            drawColor(Color.WHITE)
            drawCircle(85f,168f,64f,Paint().apply { color = Color.RED })
            drawRect(182f,104f,310f,232f,Paint().apply { color = Color.BLUE })
        }
        val cases = listOf("我叫小林，今天第一次骑车上班。用一句话鼓励我。",
            "我叫什么，今天怎么去上班？", "我有十二颗糖，分给三个孩子每人两颗，还剩几颗？只说答案。",
            "图中左右各是什么形状和颜色？", "图中左右各是什么形状和颜色？",
            "朋友来杭州玩一天，推荐两个景点并说明理由。")
        val models = if (twoB)
            listOf(BenchmarkFiles.twoB.name) else listOf("Q4_0","Q4_K_M","UD-Q4_K_XL")
        val rounds = InstrumentationRegistry.getArguments().getString("rounds")?.toInt() ?: 1
        val role = HostCharacter("bench","小雨","","你是小雨，友好的中文助手。回答不超过三十个字。","","natural",false)
        val player = HostVoicePlayer(app)
        for (round in 0 until rounds) for (offset in models.indices) {
            val q = models[(offset+round)%models.size]
            val file = File(dir,"$q.gguf")
            check(file.exists())
            val history = mutableListOf<HostChatMessagePayload>()
            try {
                for ((index, question) in cases.withIndex()) {
                    if (index > 1) history.clear()
                    val done = CountDownLatch(1)
                    var first = -1L
                    var audio = -1L
                    var end = -1L
                    var count = 0
                    var error: String? = null
                    val start = elapsedRealtime()
                    main {
                        player.onPlaybackStart = { audio = elapsedRealtime()-start }
                        player.onPlaybackEnd = { end = elapsedRealtime()-start; done.countDown() }
                        player.problemListener = { error = it; done.countDown() }
                        player.begin(style)
                    }
                    val stream = StringBuilder()
                    val reply = generate(role, history, question,
                        provider = LocalProvider(file, (if (twoB) BenchmarkFiles.vision2 else LocalFiles.vision).file(app)) { count = it },
                        image = if (index in 3..4) chatImage(picture) else null,
                        onDelta = { chunk -> main {
                            if (first < 0) first = elapsedRealtime()-start
                            stream.append(chunk)
                            player.append(chunk)
                        } })
                    check(stream.toString().trim() == reply)
                    check(history.last().content == reply)
                    val gen = elapsedRealtime()-start
                    main { player.append("", true) }
                    check(done.await(90, TimeUnit.SECONDS) && error == null && audio >= 0) { "TTS failed $error" }
                    Log.i("PhubBench","$q round=$round case=$index first=$first audio=$audio gen=$gen end=$end tokens=$count reply=$reply")

                }
            } finally {
                history.clear()
                main { player.shutdown() }
            }
        }
    }
}
