package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import com.k2fsa.sherpa.onnx.GeneratedAudio
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class HostOfflineVoiceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun tinyMixPunctuation() {
        assumeTrue(app.packageName.endsWith(".voicetest"))
        assertTrue(tinyMixPack.installed(app))
        val pairs = listOf(
            "等一下……你刚才说什么？！" to "等一下，你刚才说什么？",
            "打开《设置》——选择 Wi-Fi！" to "打开设置，选择 Wi-Fi！",
            "Wait... don't go!!!" to "Wait, don't go!",
            "他说：「你好…今天怎么样？」" to "他说，你好，今天怎么样？",
        )
        TinyMix.acquire(app)
        try {
            for (speaker in 0..1) {
                assertTrue(TinyMix.synthesize("……——？！", speaker).samples.isEmpty())
                for ((index, pair) in pairs.withIndex()) {
                    val samples = TinyMix.synthesize(pair.first, speaker).samples
                    assertTrue(samples.all { it.isFinite() } && samples.any { it > .01f })
                    assertEquals(pair.first, TinyMix.synthesize(pair.second, speaker).samples.size, samples.size)
                    if (InstrumentationRegistry.getArguments().getString("save") == "true") {
                        val pcm = java.nio.ByteBuffer.allocate(samples.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        pcm.asFloatBuffer().put(samples)
                        app.cacheDir.resolve("punct-$speaker-$index.f32").writeBytes(pcm.array())
                    }
                }
            }
        } finally {
            TinyMix.release()
        }
    }

    @Test fun tinyMixOffline() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(app.packageName.endsWith(".voicetest"))
        if (InstrumentationRegistry.getArguments().getString("download") == "true") {
            tinyMixPack.start(app)
            val deadline = android.os.SystemClock.elapsedRealtime() + 240000
            while (tinyMixPack.state.value.active && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
        }
        if (InstrumentationRegistry.getArguments().getString("download") == "true") assertTrue(tinyMixPack.installed(app))
        assumeTrue(tinyMixPack.installed(app))
        val cases = instrumentation.context.assets.open("tiny-mix.txt").bufferedReader().use { it.readLines() }
        fun pss() = android.os.Debug.getPss()
        fun now() = android.os.SystemClock.elapsedRealtime()
        val before = pss()
        val start = now()
        TinyMix.acquire(app)
        try {
            android.util.Log.i("MixBench", "base=$before loadMs=${now()-start} loaded=${pss()}")
            assertTrue(TinyMix.synthesize("🙂", 0).samples.isEmpty())
            var first: FloatArray? = null
            for (style in listOf(VoiceStyle.TINY_FEMALE, VoiceStyle.TINY_MALE)) {
                assertSame(tinyMixPack, VoiceChoice.resolve(app, style.name)!!.pack)
                for ((index, text) in cases.withIndex()) {
                    val t = now()
                    val audio = TinyMix.synthesize(text, style.tinySpeaker)
                    val ms = now() - t
                    assertEquals(24000, audio.sampleRate)
                    assertTrue(audio.samples.all { it.isFinite() } && audio.samples.any { it > .01f })
                    if (index == 0) {
                        assertFalse(audio.samples.contentEquals(first))
                        first = audio.samples
                    }
                    if (InstrumentationRegistry.getArguments().getString("save") == "true") {
                        val pcm = java.nio.ByteBuffer.allocate(audio.samples.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        pcm.asFloatBuffer().put(audio.samples)
                        app.cacheDir.resolve("mix-${style.tinySpeaker}-$index.f32").writeBytes(pcm.array())
                    }
                    android.util.Log.i("MixBench", "${style.name} $index $ms ${audio.samples.size} ${pss()}")
                }
            }
            assertTrue(TinyMix.synthesize("今天是１２月。".repeat(12), 1).samples.size > 48000)
        } finally {
            TinyMix.release()
            android.util.Log.i("MixBench", "after=${pss()}")
        }
        val player = HostOfflinePlayer(app, VoiceChoice(VoiceStyle.TINY_MALE))
        val done = java.util.concurrent.CountDownLatch(1)
        var success = false
        try {
            player.prepare()
            player.enqueue("打开 Bluetooth。", {}) { success = it; done.countDown() }
            assertTrue(done.await(15, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(success)
        } finally { player.shutdown() }
    }

    @Test fun tinyMixRepeatedSessions() {
        assumeTrue(app.packageName.endsWith(".voicetest") && tinyMixPack.installed(app))
        val sentence = "重庆的银行今天还开门吗？这个 weekend 我想去 hiking。"
        fun log(step: String) = android.util.Log.i("MixCycles", "$step ${android.os.Debug.getPss()}")
        log("base")
        repeat(6) { cycle ->
            TinyMix.acquire(app)
            try {
                TinyMix.acquire(app)
                TinyMix.release()
                assertTrue(TinyMix.synthesize(sentence.repeat(3), cycle % 2).samples.size > 48000)
                log("loaded-$cycle")
            } finally {
                TinyMix.release()
            }
            Thread.sleep(1000)
            log("released-$cycle")
        }
        Thread.sleep(5000)
        log("idle")
    }

    @Test fun bundledLtVoxMatchesOfficialDemo() {
        assertTrue(ltvoxPack.installed(app))
        assertTrue(LtVox.synthesize("！").samples.isEmpty())
        assertSame(ltvoxPack, VoiceChoice.resolve(app, "LTVOX")!!.pack)
        val audio = LtVox.synthesize("早上好，我是你的 AI 助理。请打开 Remotion。Keep the wings level.")
        assertEquals(16000, audio.sampleRate)
        assertEquals(87600, audio.samples.size)
        val crc = java.util.zip.CRC32()
        for (sample in audio.samples) {
            val value = (sample * 32768).toInt()
            crc.update(value)
            crc.update(value shr 8)
        }
        assertEquals(0x4853b7a2L, crc.value)
    }

    @Test fun freshSandboxPlaysWithoutDownloads() {
        assumeTrue(app.packageName.endsWith(".voicetest"))
        assumeTrue(!app.getSharedPreferences("chat-settings", 0).contains("meloStyle"))
        assertFalse(meloPack.installed(app))
        assertFalse(zipVoicePack.installed(app))
        val choice = VoiceChoice.saved(app)
        assertEquals(VoiceStyle.LTVOX, choice.mode)
        val player = HostOfflinePlayer(app, choice)
        val done = java.util.concurrent.CountDownLatch(1)
        var started = false
        var success = false
        try {
            player.prepare()
            player.enqueue("你好。", { started = true }) { success = it; done.countDown() }
            assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(started && success)
            assertFalse(ltvoxPack.directory(app).exists())
        } finally {
            player.shutdown()
        }
    }

    @Test fun defaultsAndMixedText() {
        assertNull(VoiceStyle.from("kokoro-3"))
        assertEquals(1, VoiceStyle.entries.count { it.pack == meloPack })
        for (key in listOf("CHAT", "SOFT", "BRIGHT", "STEADY", "ORIGINAL")) {
            assertEquals(VoiceStyle.CHAT, VoiceChoice.resolve(app, key)?.mode)
        }
        assertSame(malePack, VoiceChoice.resolve(app, "MALE")?.pack)
        assertEquals("请用python读取json，wifi和bluetooth", VoiceStyle.normalize("请用Python读取JSON，Wi-Fi和Bluetooth"))
        assertEquals("JSONParser", VoiceStyle.normalize("JSONParser"))
        assertTrue(app.assets.open("tts/melo.txt").bufferedReader().use { it.readText() }.contains("还款 h uan"))
    }

    @Test fun installedMaleVoiceSynthesizes() {
        assumeTrue(malePack.installed(app))
        val tts = VoiceStyle.MALE.open(malePack.directory(app))
        try {
            val audio = VoiceStyle.MALE.synthesize(tts, VoiceStyle.SAMPLE, null)
            assertEquals(8000, audio.sampleRate)
            assertTrue(audio.samples.all { it.isFinite() } && audio.samples.any { it > .01f })
        } finally {
            tts.release()
        }
    }

    @Test fun installedStylesSynthesize() {
        assumeTrue(meloPack.installed(app))
        for (style in VoiceStyle.entries.filter { it.pack == meloPack }) {
            val tts = style.open(meloPack.directory(app))
            try {
                val audio = tts.generate(VoiceStyle.normalize("银行行长用Wi-Fi。"), 0, 1f)
                assertEquals(44100, audio.sampleRate)
                assertTrue(audio.samples.any { it > .01f })
            } finally {
                tts.release()
            }
        }
    }

    @Test fun zipVoiceSettings() {
        assertEquals(4, VoiceStyle.from("ZIP_FAST")!!.generationConfig(app)!!.numSteps)
        assertEquals(8, VoiceStyle.ZIP_QUALITY.generationConfig(app)!!.numSteps)
        assertSame(meloPack, VoiceStyle.from("CHAT")!!.pack)
        assertSame(zipVoicePack, VoiceStyle.ZIP_FAST.pack)
    }

    @Test fun installedZipVoiceSynthesis() {
        assumeTrue(zipVoicePack.installed(app))
        if (app.packageName.endsWith(".voicetest")) {
            val intent = requireNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName))
            app.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val style = VoiceStyle.ZIP_FAST
        val tts = style.open(zipVoicePack.directory(app))
        try {
            for (mode in listOf(style, VoiceStyle.ZIP_QUALITY)) {
                val config = requireNotNull(mode.generationConfig(app))
                val texts = if (mode == style) listOf("你好，欢迎回来。", "别急，我在听。", VoiceStyle.SAMPLE,
                    "你可以先休息一下，等天气凉快了，我们再一起出去走走，看看海边的晚霞。",
                    "Good morning! How was your weekend?", "这个版本支持Wi-Fi和Bluetooth吗？",
                    "银行行长步行去重庆。", VoiceStyle.SAMPLE) else listOf(VoiceStyle.SAMPLE)
                for ((index, text) in texts.withIndex()) {
                    val start = android.os.SystemClock.elapsedRealtime()
                    val audio = mode.synthesize(tts, text, config)
                    val ms = android.os.SystemClock.elapsedRealtime() - start
                    assertEquals(24000, audio.sampleRate)
                    assertTrue(audio.samples.all { it.isFinite() } && audio.samples.any { it > .01f })
                    android.util.Log.i("ZipVoiceTest", "${mode.steps} $index $ms ${audio.samples.size}")
                    if (app.packageName.endsWith(".voicetest")) {
                        GeneratedAudio(audio.samples, audio.sampleRate).save(java.io.File(app.cacheDir, "zip-${mode.steps}-$index.wav").path)
                    }
                }
            }
        } finally {
            tts.release()
        }
    }

    @Test fun roleVoiceImports() {
        assumeTrue(app.packageName.endsWith(".voicetest"))
        val wav = java.io.File(app.cacheDir, "sample.wav")
        val mp3 = java.io.File(app.cacheDir, "sample.mp3")
        assumeTrue(wav.exists() && mp3.exists() && zipVoicePack.installed(app))
        val intent = requireNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName))
        app.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        val owner = java.util.UUID.randomUUID().toString()
        val prefs = app.getSharedPreferences("home_role_profiles", 0)
        val saved = mutableListOf<VoiceSample>()
        val texts = listOf("今天有点累吧？早点休息，明天见。", VoiceStyle.SAMPLE)
        try {
            val mode = VoiceStyle.ZIP_FAST
            for ((i, file) in listOf(wav, mp3).withIndex()) {
                val sample = kotlinx.coroutines.runBlocking {
                    file.inputStream().use { VoiceSamples.add(app, it, "test-$i-${owner.take(6)}", texts[i]) }
                }
                saved.add(sample)
                val choice = VoiceChoice(mode, sample)
                prefs.edit().putString("melo:$owner:$i", choice.key).apply()
                assertEquals(choice, VoiceChoice.role(app, owner, i.toString()))
                assertNull(VoiceChoice.role(app, "other-$owner", i.toString()))
            }
            val tts = mode.open(zipVoicePack.directory(app))
            try {
                for (i in saved.indices) {
                    val selected = requireNotNull(VoiceChoice.role(app, owner, i.toString()))
                    val config = requireNotNull(mode.generationConfig(app, selected.sample))
                    assertEquals(texts[i], config.referenceText)
                    assertEquals(24000, config.referenceSampleRate)
                    assertTrue(config.referenceAudio!!.size in 24000..360000)
                    val result = mode.synthesize(tts, "晚上好，今天过得怎么样？", config)
                    assertTrue(result.samples.all { it.isFinite() } && result.samples.any { it > .01f })
                    assertTrue(GeneratedAudio(result.samples, result.sampleRate).save(java.io.File(app.cacheDir, "role-$i.wav").path))
                }
            } finally { tts.release() }
            VoiceSamples.remove(app, saved[0])
            assertNull(VoiceChoice.role(app, owner, "0"))
            assertEquals(saved[1], VoiceChoice.role(app, owner, "1")?.sample)
        } finally {
            saved.forEach { VoiceSamples.remove(app, it) }
        }
    }
}
