package com.mydeepdesign.phub

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class HostVideoLayoutTest {
    private val actions = object : HostVideoControls.Actions {
        override fun togglePlayback() {}
        override fun seekTo(positionMs: Long) {}
        override fun retry() {}
        override fun speed(value: Float) {}
        override fun mute(value: Boolean) {}
        override fun fullscreenChanged(fullscreen: Boolean) {}
        override fun controlsChanged(visible: Boolean) {}
    }

    private fun View.findControl(label: String): View? {
        if (contentDescription == label) return this
        if (this is ViewGroup) {
            for (i in 0 until childCount) getChildAt(i).findControl(label)?.let { return it }
        }
        return null
    }

    @Test fun fullscreenFollowsVideoAndManualOverrideUntilExit() {
        launchRuntimeFixture().use { scenario ->
            lateinit var picture: View
            lateinit var controls: HostVideoControls
            var before = 0
            try {
                scenario.onActivity { activity ->
                    before = activity.requestedOrientation
                    picture = View(activity)
                    controls = HostVideoControls(activity,picture,actions)
                    controls.setControls(true)
                    controls.quality(VideoQualityMenu(mapOf("sd" to "360P"), "sd")) {}
                    val button = requireNotNull(controls.findViewWithTag<View>("video-quality"))
                    assertTrue(button.visibility == View.GONE)
                    controls.quality(VideoQualityMenu(mapOf("sd" to "360P", "hd" to "720P"), "sd")) {}
                    assertTrue(button.visibility == View.VISIBLE)
                    controls.videoSize(360,640)
                    assertTrue(controls.setFullscreen(true))
                    assertTrue(!controls.horizontal)
                    assertTrue(button.isShown)
                    val rotate = requireNotNull((picture.parent as View).findControl("切换横竖屏，长按旋转画面"))
                    rotate.performClick()
                    controls.videoSize(720,1280)
                    assertTrue(controls.horizontal)
                    rotate.performLongClick()
                    assertTrue(picture.rotation == 90f)
                    controls.setFullscreen(false)
                }
                // Dialog delivers its dismiss listener via the main looper.
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertTrue(!controls.isFullscreen)
                    assertTrue(picture.rotation == 0f)
                    assertTrue(activity.requestedOrientation == before)
                }
            } finally { scenario.onActivity { controls.release() } }
        }
    }

    @Test fun playIsCenteredAndSeekBarIsNextToToolbar() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            val density = context.resources.displayMetrics.density
            fun dp(value: Int) = (density * value).roundToInt()
            fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec(value, View.MeasureSpec.EXACTLY)
            val video = View(context)
            val controls = HostVideoControls(context, video, actions)
            fun bounds(view: View) = Rect(0, 0, view.width, view.height).apply {
                controls.offsetDescendantRectToMyCoords(view, this)
            }
            try {
                controls.setControls(true)
                controls.quality(VideoQualityMenu(mapOf("sd" to "360P", "hd" to "720P"), "sd")) {}
                for ((width, height) in listOf(240 to 203, 400 to 240, 360 to 203, 820 to 412)) {
                    repeat(2) {
                        controls.measure(exact(dp(width)), exact(dp(height)))
                        controls.layout(0, 0, dp(width), dp(height))
                    }
                    val picture = bounds(video)
                    val right = bounds(requireNotNull(controls.findControl(tr(R.string.host_videocontrols_full_screen))))
                    assertTrue("fullscreen clipped at $width", right.right <= dp(width))
                    assertTrue(controls.findViewWithTag<View>("video-quality").width >= dp(48))
                    val download = requireNotNull(controls.findControl(tr(R.string.video_downloads)))
                    assertTrue(download is android.widget.ImageButton)
                    assertTrue(download.width == dp(48) && download.height == dp(48))
                    assertTrue(download.width - download.paddingLeft - download.paddingRight == dp(24))
                    val play = bounds(requireNotNull(controls.findControl("播放视频")))
                    val seek = bounds(requireNotNull(controls.findControl("播放进度")))
                    val button = bounds(requireNotNull(controls.findControl("播放")))
                    assertTrue(abs(play.centerX() - picture.centerX()) <= 1)
                    assertTrue(abs(play.centerY() - picture.centerY()) <= 1)
                    assertTrue(play.bottom < seek.centerY())
                    assertTrue(seek.bottom == button.top && seek.height() > 0)
                    assertTrue(button.top - seek.centerY() <= dp(19))
                }
            } finally {
                controls.release()
            }
        }
    }
}
