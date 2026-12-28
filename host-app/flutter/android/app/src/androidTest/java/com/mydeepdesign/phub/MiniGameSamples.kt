package com.mydeepdesign.phub

import android.os.SystemClock
import org.json.JSONArray
import org.junit.Assert.assertEquals

/** Only consume the public host projection. Exercise the same unmodified package as preview. */
internal fun MiniGameDevice.playCanvasCards() {
    waitFor("card table") { js("document.querySelectorAll('canvas').length") == "1" }
    fun press(x: Int, y: Int) {
        val view = JSONArray(js("[innerWidth,innerHeight]"))
        val w = view.getDouble(0)
        val h = view.getDouble(1)
        val top = js("tt.getSystemInfoSync().safeArea.top").toDouble()
        val scale = minOf(w / 360, (h - top) / 720)
        tap(.5 + (x - 180) * scale / w, (h + top) / (2 * h) + (y - 360) * scale / h)
    }
    fun turn() = state()?.optInt("turn", -1)
    fun awaitTurn(n: Int) = waitFor("turn $n") { turn() == n }
    press(180, 494)
    awaitTurn(0)
    press(324, 40)
    press(139, 588)
    awaitTurn(1)
    press(36, 40)
    repeat(3) { background() }
    SystemClock.sleep(1300)
    assertEquals(1, turn())
    press(180, 386)
    awaitTurn(2)
    waitFor("solo settlement", 120_000) {
        if (state()?.optString("phase") == "end") return@waitFor true
        val before = requireNotNull(turn())
        for (slot in listOf(57, 139, 221, 303)) {
            press(slot, 588)
            if (turn() != before) break
        }
        waitFor("computer reply or settlement") {
            state()?.optString("phase") == "end" || turn() == before + 2
        }
        false
    }
    press(180, 548)
    awaitTurn(0)
    press(36, 40)
    press(180, 456)
    for (players in 2..4) {
        waitFor("menu") { state()?.optString("phase") == "menu" }
        press(76 + 104 * (players - 2), 582)
        awaitTurn(0)
        repeat(players) { seat ->
            press(303, 588)
            assertEquals("covered hand", seat, turn())
            press(180, 462)
            press(303, 588)
            awaitTurn(seat + 1)
        }
        assertEquals("end", state()?.optString("phase"))
        assertEquals(players, state()?.optInt("cats"))
        press(180, 616)
    }
}

// Pointer coordinates after Phaser FIT scaling need not be whole pixels.
internal fun sceneCoordinate(raw: String): Double = raw.toDouble().also { require(it.isFinite()) }

internal fun MiniGameDevice.playStars() {
    val scene = "GameGlobal.game.scene.getScene('Stars')"
    fun read(field: String) = js("$scene.$field")
    fun press(x: Double, y: Double, fromX: Double = x) {
        val rect = JSONArray(js("""(()=>{
            const b=GameGlobal.game.canvas.getBoundingClientRect()
            return [b.x,b.y,b.width,b.height,innerWidth,innerHeight]
        })()"""))
        fun horizontal(n: Double) = (rect.getDouble(0) + rect.getDouble(2) * n / 1080) / rect.getDouble(4)
        tap(horizontal(x), (rect.getDouble(1) + rect.getDouble(3) * y / 540) / rect.getDouble(5), horizontal(fromX))
    }
    waitFor("landscape scene") { js("innerWidth>innerHeight && $scene?.phase==='play'") == "true" }
    assertEquals("true", js("document.querySelectorAll('canvas').length===1 && document.querySelector('canvas')===GameGlobal.game.canvas"))
    assertEquals("true", js("$scene.textures.exists('star') && $scene.cache.audio.exists('chime') && $scene.level.target===3"))
    press(1020.0, 54.0)
    waitFor("pause") { read("phase") == "\"pause\"" }
    val position = read("star.y")
    repeat(3) { background() }
    assertEquals(position, read("star.y"))
    press(540.0, 363.0)
    val initial = read("drop")
    waitFor("missed star") { read("drop") != initial }
    assertEquals("0", read("score"))
    for (n in 1..3) {
        val target = sceneCoordinate(read("star.x"))
        press(target, 420.0, sceneCoordinate(read("saucer.x")))
        waitFor("drag") { kotlin.math.abs(sceneCoordinate(read("saucer.x")) - target) < 10 }
        waitFor("score $n") { state()?.optInt("score") == n }
    }
    assertEquals("end", state()?.optString("phase"))
    press(540.0, 363.0)
    waitFor("restart") { state()?.optInt("round") == 2 && read("score") == "0" }
}
