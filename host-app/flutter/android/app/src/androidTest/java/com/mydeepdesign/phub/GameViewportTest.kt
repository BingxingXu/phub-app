package com.mydeepdesign.phub

import android.graphics.Bitmap
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.View.MeasureSpec
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class GameViewportTest {
    @Test fun flatBackdropDropsStrayPixelsButPreservesGradientAndSideEdges() {
        val sample = Bitmap.createBitmap(6, 2, Bitmap.Config.ARGB_8888)
        val sky = 0xff7ccfe2.toInt()
        val gradient = IntArray(6) { sky + it }
        sample.eraseColor(sky)
        sample.setPixel(2, 0, -1)
        sample.setPixels(gradient, 0, 6, 0, 1, 6, 1)
        sample.smoothGameSkyline()
        for (x in gradient.indices) {
            assertEquals(sky, sample.getPixel(x, 0))
            assertEquals(gradient[x], sample.getPixel(x, 1))
        }
        sample.setPixels(gradient, 0, 6, 0, 0, 6, 1)
        sample.smoothGameSkyline()
        for (x in gradient.indices) assertEquals(gradient[x], sample.getPixel(x, 0))
    }

    @Test fun cutoutMovesControlsWithoutCroppingGodotOrCoveringLegacyCanvas() {
        launchRuntimeFixture().use { scenario ->
            scenario.onActivity { host ->
                val theme = HostTheme(host)
                val page = FrameLayout(host)
                val frame = FrameLayout(host)
                val bar = host.gameBar(theme, {}, {})
                val height = theme.dp(GAME_BAR_DP)
                page.addView(frame, FrameLayout.LayoutParams(-1, -1))
                page.addView(bar, FrameLayout.LayoutParams(-1, height))
                for (fullScene in listOf(true, false)) {
                    val surface = FrameLayout(host)
                    frame.addView(surface, FrameLayout.LayoutParams(-1, -1).apply {
                        topMargin = if (fullScene) 0 else height
                    })
                    for (inset in listOf(theme.dp(36), 0, theme.dp(24))) {
                        val side = if (inset == 0) theme.dp(28) else 0
                        bar.positionGameControls(frame, inset, fullScene, side, 0)
                        page.measure(MeasureSpec.makeMeasureSpec(theme.dp(360), MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(theme.dp(720), MeasureSpec.EXACTLY))
                        page.layout(0, 0, page.measuredWidth, page.measuredHeight)
                        assertEquals(inset, bar.top)
                        assertEquals(inset + height, bar.bottom)
                        assertEquals(if (fullScene) 0 else bar.bottom, surface.top)
                        assertEquals(if (fullScene) 0 else side, surface.left)
                        assertEquals(page.height, surface.bottom)
                    }
                    frame.removeView(surface)
                }
            }
        }
    }

    @Test fun companionEntryKeepsMiniappMenuReachable() {
        launchRuntimeFixture().use { scenario ->
            scenario.onActivity { host ->
                val theme = HostTheme(host)
                var opened = 0
                var more = 0
                val bar = FrameLayout(host)
                val buddy = host.companionButton { opened++ }
                buddy.showCompanionState(false,false)
                bar.addView(buddy,FrameLayout.LayoutParams(theme.dp(COMPANION_WIDTH_DP),-1,android.view.Gravity.START)
                    .apply { marginStart = theme.dp(8) })
                val capsule = host.hostActionCapsule(theme,HostAppKind.APP,false,theme.onSurface,{ more++ },{})
                bar.addView(capsule,FrameLayout.LayoutParams(-2,-2,android.view.Gravity.END))
                val width = theme.dp(320)
                val height = theme.dp(GAME_BAR_DP)
                bar.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height,MeasureSpec.EXACTLY))
                bar.layout(0,0,width,height)
                assertTrue(buddy.right <= capsule.left)
                assertEquals("角色陪伴",buddy.contentDescription)
                assertFalse(buddy.isActivated)
                assertNotNull(buddy.compoundDrawablesRelative[2])
                buddy.performClick()
                buddy.showCompanionState(true,false)
                assertTrue(buddy.isActivated)
                assertEquals("角色陪伴，已开启",buddy.contentDescription)
                buddy.showCompanionState(true,true)
                assertFalse(buddy.isEnabled)
                capsule.getChildAt(0).performClick()
                assertEquals(1,opened)
                assertEquals(1,more)
            }
        }
    }

    @Test fun gameBarKeepsOneCapsuleAndRoutesBothActions() {
        launchRuntimeFixture().use { scenario ->
            scenario.onActivity { host ->
                val theme = HostTheme(host)
                var info = 0
                var close = 0
                val bar = host.gameBar(theme, { info++ }, { close++ })
                val width = theme.dp(360)
                val height = theme.dp(GAME_BAR_DP)
                bar.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
                bar.layout(0, 0, width, height)
                assertEquals(1, bar.childCount)
                val capsule = bar.getChildAt(0) as LinearLayout
                assertEquals(width - theme.dp(8), capsule.right)
                assertEquals(height, capsule.height)
                capsule.getChildAt(0).performClick()
                assertEquals(1, info)
                assertEquals(0, close)
                capsule.getChildAt(capsule.childCount - 1).performClick()
                assertEquals(1, close)
            }
        }
    }

    @Test fun flutterReplyReplacesAndClearsWithoutCoveringGameInput() {
        org.junit.Assume.assumeTrue(BuildConfig.RUNTIME_OVERLAY)
        val instrument = InstrumentationRegistry.getInstrumentation()
        val automation = instrument.uiAutomation
        fun AccessibilityNodeInfo.shows(label: String): Boolean {
            if (isVisibleToUser && (text?.contains(label) == true || contentDescription?.contains(label) == true)) return true
            return (0 until childCount).any { getChild(it)?.shows(label) == true }
        }
        fun awaitText(text: String, present: Boolean) {
            repeat(100) {
                val root = automation.rootInActiveWindow
                if (root != null && root.packageName == instrument.targetContext.packageName &&
                    root.shows(text) == present) return
                android.os.SystemClock.sleep(100)
            }
            fail("Flutter reply visibility did not become $present")
        }
        launchRuntimeFixture().use { scenario ->
            lateinit var slot: CompanionReplySlot
            var taps = 0
            scenario.onActivity { host ->
                val theme = HostTheme(host)
                val page = FrameLayout(host).apply {
                    setBackgroundColor(0xfff2f2f7.toInt())
                    setOnClickListener { taps++ }
                }
                slot = CompanionReplySlot(host)
                val bar = host.gameBar(theme, {}, {}) {
                    addView(slot, companionSlot(theme))
                    addView(host.companionButton {}.apply { isActivated = true },
                        FrameLayout.LayoutParams(theme.dp(COMPANION_WIDTH_DP), -1))
                }
                page.addView(bar, FrameLayout.LayoutParams(-1, theme.dp(GAME_BAR_DP)))
                host.installGameViewport(page)
                slot.showReply("前面有宝箱，记得开哦！")
            }
            awaitText("前面有宝箱", true)
            scenario.onActivity { host ->
                val xy = IntArray(2)
                slot.getLocationInWindow(xy)
                val now = android.os.SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val e = MotionEvent.obtain(now, now, action,
                        xy[0] + slot.width / 2f, xy[1] + slot.height / 2f, 0)
                    host.dispatchTouchEvent(e)
                    e.recycle()
                }
            }
            // View posts performClick to the main queue after ACTION_UP.
            instrument.waitForIdleSync()
            scenario.onActivity {
                assertEquals(1, taps)
                slot.showReply("新的陪玩消息".repeat(24))
            }
            awaitText("新的陪玩消息", true)
            awaitText("前面有宝箱", false)
            scenario.onActivity { slot.showReply("") }
            awaitText("新的陪玩消息", false)
        }
    }

    @Test fun companionStaysInBarWithoutMovingPage() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        var taps = 0
        launchRuntimeFixture().use { scenario ->
            scenario.onActivity { context ->
                val density = context.resources.displayMetrics.density
                fun dp(n: Int) = (n * density).toInt()
                val page = FrameLayout(context)
                val viewport = GameViewport(context, page)
                viewport.setPadding(dp(6), dp(28), dp(6), dp(12))
                context.setContentView(viewport)
                val button = Button(context).apply { setOnClickListener { taps++ } }
                page.addView(button, FrameLayout.LayoutParams(dp(44), dp(44)).apply { topMargin = dp(48) })
                val theme = HostTheme(context)
                val replyView = CompanionReplySlot(context)
                val bar = context.gameBar(theme, {}, {}) { addView(replyView, companionSlot(theme)) }
                page.addView(bar, FrameLayout.LayoutParams(-1, dp(GAME_BAR_DP)))
                val capsule = bar.getChildAt(1)
                fun measure(w: Int, h: Int) {
                    viewport.measure(MeasureSpec.makeMeasureSpec(dp(w), MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(dp(h), MeasureSpec.EXACTLY))
                    viewport.layout(0, 0, dp(w), dp(h))
                }
                measure(320, 640)
                val top = page.top
                assertEquals(dp(28), top)
                for (reply in listOf("加油", "这是一条很长的陪玩回复".repeat(8), "")) {
                    replyView.showReply(reply)
                    for ((width, height) in listOf(740 to 360, 320 to 640)) {
                        measure(width, height)
                        assertEquals(top, page.top)
                        assertEquals(0, replyView.top)
                        assertEquals(bar.height, replyView.bottom)
                        // With the integrated overlay the buddy lives in the end capsule.
                        assertEquals(theme.dp(if (BuildConfig.RUNTIME_OVERLAY) 12 else COMPANION_WIDTH_DP + 12), replyView.left)
                        assertTrue(replyView.right <= capsule.left)
                        assertFalse(replyView.isShown)
                        assertEquals(reply, replyView.message)
                        assertEquals(button.top, bar.bottom)
                    }
                    for (event in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val touch = MotionEvent.obtain(1, 2, event, (page.left + dp(20)).toFloat(),
                            (page.top + button.top + dp(20)).toFloat(), 0)
                        assertTrue(viewport.dispatchTouchEvent(touch))
                        touch.recycle()
                    }
                }
                // Seat revocation still has a separate, tappable control.
                viewport.notices.addView(Button(context), LinearLayout.LayoutParams(-2, -2))
                measure(360, 740)
                assertEquals(viewport.notices.bottom, page.top)
                viewport.notices.removeAllViews()
                measure(360, 740)
                assertEquals(dp(28), page.top)
            }
            instrument.waitForIdleSync()
            assertEquals(3, taps)
        }
    }
}
