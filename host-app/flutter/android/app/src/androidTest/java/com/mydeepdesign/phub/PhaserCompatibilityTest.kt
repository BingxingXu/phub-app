package com.mydeepdesign.phub

import android.graphics.SurfaceTexture
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Only test APK assets can supply a fixture. Does not modify the trusted game or its gate. */
class PhaserCompatibilityTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val cases = listOf("pattern", "gradient", "line", "shadow", "text", "smoothing", "tileSprite", "tilePixels",
        "animation", "arcade", "matter", "tilemap", "particles", "tween", "mask", "camera", "scenePixels", "frame")
    private val game by lazy { instrumentation.context.assets.open("phaser/compatibility.js").use { it.readBytes() } }

    private fun verify(result: JSONObject) {
        assertEquals(result.toString(), emptyList<String>(), cases.filter { result.optString(it) != "ok" })
    }

    @Test fun androidInput() {
        instrumentation.runOnMainSync {
            val view = PhaserSurfaceView(app, 320, 180) {}
            view.layout(0, 0, 640, 360)
            view.acceptInput(true)
            val keys = mutableListOf<Int>()
            view.onGameKey = { code, _ -> keys.add(code) }
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            assertEquals(listOf(37), keys)
            fun touch(action: Int, count: Int) {
                val props = Array(count) { MotionEvent.PointerProperties().apply { id = if (action == MotionEvent.ACTION_UP) 4 else 3 + it } }
                val coords = Array(count) { MotionEvent.PointerCoords().apply { x = if (action == MotionEvent.ACTION_UP) 180f else 80f + 100f * it; y = 20f } }
                val e = MotionEvent.obtain(0, 1, action, count, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
                try { check(view.onTouchEvent(e)) } finally { e.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN, 1)
            touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
            touch(MotionEvent.ACTION_POINTER_UP, 2)
            touch(MotionEvent.ACTION_UP, 1)
            assertEquals(listOf(1,3,40,10, 1,4,90,10, 3,3,40,10, 3,4,90,10), view.drain().map { it.toInt() })
        }
    }

    @Test fun scorelessCanvasUsesPackageDimensions() {
        assumeTrue(BuildConfig.PHASER_NATIVE)
        for (config in listOf("""{"width":960,"height":640}""", """{"height":640,"width":1280}""")) {
            val canvas = PhaserCanvas.parse(config)
            val script = """
                new Phaser.Game({width:innerWidth, height:innerHeight, type:Phaser.CANVAS, scene:{create(){
                  this.add.rectangle(50,50,80,80,0x00ff00);
                  phub.game.ready();
                  phub.agent.setRecentProgress({current:innerWidth,total:innerWidth+innerHeight});
                }}});
            """.trimIndent().encodeToByteArray()
            val messages = mutableListOf<String>()
            val host = object : PhaserJni.Host {
                override fun read(path: String) = if (path == "game.js") script else null
                override fun emit(type: String, json: String) {
                    messages.add(type)
                    if (type == "agentContext") {
                        val request = JSONObject(json)
                        assertEquals("setRecentProgress", request.getString("op"))
                        val data = request.getJSONObject("data")
                        assertEquals(canvas.width, data.getInt("current"))
                        assertEquals(canvas.height + canvas.width, data.getInt("total"))
                    }
                }
                override fun audio(path: String, rate: Double) = error("Unexpected audio")
            }
            val handle = PhaserJni.open(app.assets, host, canvas.width, canvas.height,
                """{"renderer":"canvas2d","agentContext":true}""")
            val texture = SurfaceTexture(false)
            val surface = Surface(texture)
            try {
                check(PhaserJni.surface(handle, surface))
                check((0 until 30).any { PhaserJni.step(handle, 1_000_000L + it * 16667L, floatArrayOf()) > 0 })
                assertEquals(listOf("ready","agentContext"), messages)
            } finally {
                PhaserJni.close(handle)
                surface.release()
                texture.release()
            }
        }
    }

    @Test fun nativeWebGL() {
        assumeTrue(BuildConfig.PHASER_NATIVE)
        val glScene = instrumentation.context.assets.open("phaser/webgl.js").use { it.readBytes() }
        runNative(glScene, 5, restoreSurface = true, renderer = "webgl")
    }

    private fun webGLScene(name: String, expected: Int) {
        assumeTrue(BuildConfig.PHASER_NATIVE)
        val script = instrumentation.context.assets.open("phaser/$name.js").use { it.readBytes() }
        runNative(script, expected, renderer = "webgl")
    }

    @Test fun webGLExamples() = webGLScene("webgl-examples", 14)

    @Test fun webGLResourceBudget() = webGLScene("webgl-budget", 18)

    @Test fun rendererMatchesVerifiedSpec() {
        assumeTrue(BuildConfig.PHASER_NATIVE)
        for ((renderer, type) in listOf("webgl" to "CANVAS", "canvas2d" to "WEBGL")) {
            val mismatch = runCatching {
                runNative("new Phaser.Game({width:320,height:180,type:Phaser.$type})".encodeToByteArray(),
                    0, renderer = renderer)
            }.exceptionOrNull()
            check(mismatch?.message?.contains("renderer differs from verified package") == true) { "$mismatch" }
        }
        runNative("""
            new Phaser.Game({width:320, height:180, type:Phaser.AUTO, scene:{create(){
              if (this.renderer.type !== Phaser.WEBGL) throw Error('AUTO did not use WebGL');
              phub.game.snapshot({phase:'play', round:1, score:1});
            }}});
        """.trimIndent().encodeToByteArray(), 1, renderer = "webgl")
    }

    @Test fun nativeCanvas() = runNative(game, cases.size)

    @Test fun packImagesAndBinary() {
        assumeTrue(BuildConfig.PHASER_NATIVE)
        val bitmap = android.graphics.Bitmap.createBitmap(4, 3, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.RED)
        fun encode(format: android.graphics.Bitmap.CompressFormat) = java.io.ByteArrayOutputStream().use {
            check(bitmap.compress(format, 98, it))
            it.toByteArray()
        }
        val images = mapOf("red.jpg" to encode(android.graphics.Bitmap.CompressFormat.JPEG),
            "red.webp" to encode(android.graphics.Bitmap.CompressFormat.WEBP),
            "bytes.bin" to byteArrayOf(0, -1, 42))
        bitmap.recycle()
        runNative("""
          new Phaser.Game({ width: 320, height: 180, scene: {
            preload() {
              this.load.image('jpeg', 'red.jpg');
              this.load.image('webp', 'red.webp');
              this.load.binary('bytes', 'bytes.bin');
            },
            create() {
              for (const name of ['jpeg', 'webp']) {
                const image = this.textures.get(name).getSourceImage();
                if (image.width !== 4 || image.height !== 3) throw Error(name + ' dimensions');
                const c = document.createElement('canvas').getContext('2d');
                c.drawImage(image, 0, 0);
                if (c.getImageData(0,0,1,1).data[0] < 230) throw Error(name + ' decode');
              }
              const bytes = new Uint8Array(this.cache.binary.get('bytes'));
              if (bytes.join(',') !== '0,255,42') throw Error('binary data');
              phub.game.snapshot({phase:'play', round:1, score:3});
            }
          }});
        """.trimIndent().encodeToByteArray(), 3, images)
    }

    @Test fun audioControls() {
        assumeTrue(BuildConfig.PHASER_NATIVE)
        val commands = mutableListOf<String>()
        val wav = java.nio.ByteBuffer.allocate(44 + 1600).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".encodeToByteArray()).putInt(1636).put("WAVEfmt ".encodeToByteArray())
            putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            put("data".encodeToByteArray()).putInt(1600)
        }.array()
        runNative("""
            new Phaser.Game({ width: 320, height: 180, scene: {
              preload() { this.load.audio('ping', ['ping.wav']); },
              create() {
                const ping = this.sound.add('ping', { volume: 0, loop: true });
                if (!(ping.duration > 0 && ping.play())) throw Error('audio play');
                ping.setRate(1.2);
                ping.setSeek(0.02);
                if (!ping.pause() || !ping.resume()) throw Error('audio pause/resume');
                this.sound.stopAll();
                phub.game.snapshot({phase:'play', round:1, score:1});
              }
            }});
        """.trimIndent().encodeToByteArray(), 1, mapOf("ping.wav" to wav), commands)
        assertEquals(listOf("play", "mix", "seek", "pause", "play", "pause"), commands)
    }

    private fun runNative(script: ByteArray, expected: Int, files: Map<String, ByteArray> = emptyMap(),
                          audioCommands: MutableList<String>? = null, restoreSurface: Boolean = false,
                          renderer: String = "canvas2d") {
        assumeTrue(BuildConfig.PHASER_NATIVE)
        val result = JSONObject()
        val audio = audioCommands?.let { PhaserSounds(app) }
        files["ping.wav"]?.let { audio?.load("ping.wav", it) }
        val host = object : PhaserJni.Host {
            override fun read(path: String) = if (path == "game.js") script else files[path]
            override fun emit(type: String, json: String) {
                val message = JSONObject(json)
                when (type) {
                    "snapshot" -> result.put("count", message.getJSONObject("state").getInt("score"))
                    "phaserAudio" -> {
                        assertEquals("ping.wav", message.getString("path"))
                        assertEquals(0.0, message.getDouble("volume"), 0.001)
                        requireNotNull(audioCommands).add(message.getString("action"))
                        val player = requireNotNull(audio)
                        player.command(message)
                        assertEquals(message.getString("action") != "pause", player.isPlaying(message.getInt("id")))
                    }
                }
            }
            override fun audio(path: String, rate: Double) = error("Unexpected audio")
        }
        val handle = PhaserJni.open(app.assets, host, 320, 180, """{"audioControl":true,"renderer":"$renderer"}""")
        val texture = SurfaceTexture(false)
        val surface = Surface(texture)
        try {
            check(PhaserJni.surface(handle, surface)) { "Expected a GPU target" }
            var presented = false
            for (i in 0 until 30) {
                val frame = PhaserJni.step(handle, 1_000_000L + i * 16667L, floatArrayOf())
                if (frame > 0) { presented = true; break }
            }
            check(presented) { "No GPU frame" }
            assertEquals(expected, result.getInt("count"))
            if (restoreSurface) {
                result.remove("count")
                PhaserJni.visible(handle, false)
                PhaserJni.surface(handle, null)
                check(PhaserJni.surface(handle, surface))
                PhaserJni.visible(handle, true)
                var resumed = false
                for (i in 0 until 10) {
                    if (PhaserJni.step(handle, 2_000_000L + i * 16667L, floatArrayOf()) > 0) {
                        resumed = true
                        break
                    }
                }
                check(resumed) { "No GPU frame after resume" }
                assertEquals(expected, result.getInt("count"))
            }
        } finally {
            audio?.close()
            PhaserJni.close(handle)
            surface.release()
            texture.release()
        }
    }

    @Test fun webCanvas() {
        assumeTrue(BuildConfig.PHASER_NATIVE)
        val engine = app.assets.open("phaser-runtime/phaser.min.js").bufferedReader().use { it.readText() }
        val responses = LinkedBlockingQueue<String>()
        lateinit var web: WebView
        val script = "window.results={};\n$engine\n;"+game.decodeToString()
        instrumentation.runOnMainSync {
            web = WebView(app)
            web.settings.javaScriptEnabled = true
            web.evaluateJavascript(script, null)
        }
        try {
            repeat(80) {
                instrumentation.runOnMainSync { web.evaluateJavascript("window.results") { responses.offer(it) } }
                val value = responses.poll(2, TimeUnit.SECONDS) ?: error("No browser response")
                if (value.startsWith("{") && JSONObject(value).has("frame")) {
                    verify(JSONObject(value))
                    return
                }
                Thread.sleep(50)
            }
            error("WebView did not render the comparison game")
        } finally {
            instrumentation.runOnMainSync { web.destroy() }
        }
    }
}
