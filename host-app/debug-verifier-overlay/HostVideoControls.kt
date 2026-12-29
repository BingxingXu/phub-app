package __PACKAGE__

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs
import kotlin.math.roundToLong

/** One host-owned control surface. Every media action returns to the scoped playable. */
internal class HostVideoControls(context: Context, private val video: View, private val actions: Actions) : FrameLayout(context) {
    interface Actions {
        fun togglePlayback()
        fun seekTo(positionMs: Long)
        fun download(owner: Activity, title: String): HostSheet? = null
        fun retry()
        fun speed(value: Float)
        fun mute(value: Boolean)
        fun fullscreenChanged(fullscreen: Boolean)
        fun controlsChanged(visible: Boolean)
    }

    data class Snapshot(val playing: Boolean, val playIntent: Boolean, val buffering: Boolean,
        val position: Long, val duration: Long, val buffered: Long, val speed: Float, val muted: Boolean,
        val ended: Boolean = false, val error: String? = null)

    private val handler = Handler(Looper.getMainLooper())
    private val activity = findActivity(context)
    private val accent = Color.rgb(217, 167, 255)
    private val content = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
    private val wave=HostWaveformView(context,actions::seekTo)
    private var waveMode="off"
    private var waveButtonEnabled=true
    private val waveButton=label(14f).apply {
        gravity=Gravity.CENTER
        visibility=GONE
        setBackgroundColor(0xb0000000.toInt())
        setOnClickListener { setWaveMode(if(waveMode=="off") "pinned" else "off") }
    }
    fun bindWave(data:HostAudioTimeline?) {
        wave.timeline=data
        updateWave()
    }
    fun setWaveMode(value:String) { waveMode=value; updateWave() }
    fun setWaveButton(value:Boolean) { waveButtonEnabled=value; updateWave() }
    private fun updateWave() {
        val data=wave.timeline
        val titleParams=title.layoutParams as? LayoutParams
        val right=dp(104 + if(data!=null && waveButtonEnabled) 78 else 0)
        if(titleParams!=null && titleParams.rightMargin!=right) {
            titleParams.rightMargin=right
            title.layoutParams=titleParams
        }
        waveButton.visibility=if(data!=null && waveButtonEnabled) VISIBLE else GONE
        waveButton.text=when {
            data?.state=="failed" -> tr(R.string.host_videocontrols_analysis_failed)
            waveMode=="off" -> tr(R.string.host_videocontrols_waveform_off)
            else -> tr(R.string.host_videocontrols_waveform_on)
        }
        wave.visibility=if(data!=null && (waveMode=="pinned" || waveMode=="controls" && controlsVisible)) VISIBLE else GONE
        val lp=wave.layoutParams as? LayoutParams ?: return
        val margin=if(controlsVisible) dp(if(curve.visibility==VISIBLE) 114 else 86) else dp(8)
        if(lp.bottomMargin!=margin) { lp.bottomMargin=margin; wave.layoutParams=lp }
        wave.invalidate()
    }
    private val curve = VideoCurve(context)
    fun tracks(tracks: List<VideoTrack>) { curve.bind(tracks); updateWave() }
    private val download = icon("download", tr(R.string.video_downloads)) { showDownload() }
    private fun showDownload() {
        val owner = activity ?: return
        if (released || controlSheet != null || owner.isFinishing || owner.isDestroyed) return
        val sheet = actions.download(owner,title.text.toString()) ?: return
        handler.removeCallbacks(hide)
        controlSheet = sheet
        sheet.onClosed = { controlSheet = null; scheduleHide() }
        sheet.show()
    }
    private val rotate = icon("rotate", "切换横竖屏，长按旋转画面") {
        manual = true
        orient(!horizontal)
    }.apply {
        visibility = GONE
        setOnLongClickListener {
            video.rotation = (video.rotation + 90f) % 360f
            resizePicture()
            true
        }
    }
    private var manual = false
    private var landscapeVideo = true
    var horizontal = false
        private set
    fun videoSize(width: Int, height: Int, ratio: Float = 1f) {
        if (width <= 0 || height <= 0) return
        landscapeVideo = width * ratio > height
        if (isFullscreen && !manual && horizontal != landscapeVideo) orient(landscapeVideo)
    }
    private fun orient(landscape: Boolean) {
        horizontal = landscape
        activity?.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        actions.fullscreenChanged(true)
    }
    private fun resizePicture() {
        val swap = video.rotation % 180 != 0f
        val w = if (swap) content.height - content.paddingTop - content.paddingBottom else -1
        val h = if (swap) content.width - content.paddingLeft - content.paddingRight else -1
        if (video.layoutParams.width != w || video.layoutParams.height != h)
            video.layoutParams = LayoutParams(w, h, Gravity.CENTER)
    }
    private val overlay = FrameLayout(context)
    private val bottom = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val row = object : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val compact = qualityButton.visibility == VISIBLE && width < dp(314)
            rate.visibility = if (showRate && !compact) VISIBLE else GONE
            mute.visibility = if (compact && width < dp(244)) GONE else VISIBLE
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }.apply { gravity = Gravity.CENTER_VERTICAL }
    private val title = label(14f).apply {
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(10),0,dp(10),0); visibility=GONE
    }
    private val time = label(12f).apply { typeface = android.graphics.Typeface.create("sans-serif", 0) }
    private val feedback = label(14f).apply { gravity = Gravity.CENTER; visibility = GONE }
    private val center = FrameLayout(context)
    private val play = icon("play", tr(R.string.host_play)) { actions.togglePlayback() }
    private val centerPlay = icon("play", tr(R.string.host_videocontrols_play_video)) { actions.togglePlayback() }
    private val mute = icon("volume", tr(R.string.host_videocontrols_mute)) { actions.mute(!snapshot.muted) }
    private val fullscreen = icon("fullscreen", tr(R.string.host_videocontrols_full_screen)) { setFullscreen(!isFullscreen) }
    private val back = icon("back", tr(R.string.host_videocontrols_exit_full_screen)) { setFullscreen(false) }
    private val rate = label(13f).apply {
        gravity = Gravity.CENTER; minWidth = dp(52); minimumHeight = dp(48)
        isFocusable = true; isClickable = true
        background = ripple()
        setOnClickListener { showRates() }
    }
    private val qualityButton = label(13f).apply {
        tag = "video-quality"
        gravity = Gravity.CENTER
        isFocusable = true
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        background = ripple()
        visibility = GONE
    }
    private val progress = SeekBar(context).apply {
        max = 10000; minimumHeight = dp(32)
        progressTintList = ColorStateList.valueOf(accent)
        secondaryProgressTintList = ColorStateList.valueOf(0x77999999)
        progressBackgroundTintList = ColorStateList.valueOf(0x66777777)
        thumbTintList = ColorStateList.valueOf(accent)
        contentDescription = tr(R.string.host_videocontrols_playback_position)
        setPadding(dp(12), dp(8), dp(12), 0)
    }
    private val loading = ProgressBar(context).apply { indeterminateTintList = ColorStateList.valueOf(Color.WHITE); visibility = GONE }
    private val failure = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; visibility = GONE }
    private val errorText = label(13f).apply { gravity = Gravity.CENTER; maxLines = 3 }
    private val retry = label(14f).apply {
        text = tr(R.string.host_videocontrols_retry_playback); contentDescription = tr(R.string.host_videocontrols_retry_playback); gravity = Gravity.CENTER
        minimumHeight = dp(48); setPadding(dp(20),0,dp(20),0); isFocusable = true
        background = ripple(); setOnClickListener { actions.retry() }
    }
    private var snapshot = Snapshot(false, false, false, 0, 0, 0, 1f, false)
    // Bare legacy XElement callers keep their custom controls; HostVideo passes true.
    private var enabled = false
    private var controlsVisible = false
    private var showFullscreen = true
    private var showRate = true
    private var progressGesture = true
    private var dragging = false
    private var dialog: Dialog? = null
    private var controlSheet: HostSheet? = null
    private var previousOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var released = false
    private var dragStartPosition = 0L
    private var gestureSeeking = false
    private val hide = Runnable { if (canAutoHide()) showControls(false) }
    val isFullscreen: Boolean get() = dialog != null

    init {
        overlay.visibility=GONE
        content.addView(video, LayoutParams(-1, -1))
        content.addView(overlay, LayoutParams(-1, -1))
        overlay.addView(View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xdd000000.toInt(), 0x00000000))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(-1, dp(120), Gravity.BOTTOM))
        overlay.addView(View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x88000000.toInt(), Color.TRANSPARENT))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(-1, dp(64), Gravity.TOP))
        overlay.addView(title, LayoutParams(-1, dp(44), Gravity.TOP).apply { leftMargin=dp(14); rightMargin=dp(14) })
        row.addView(play, LinearLayout.LayoutParams(dp(48), dp(48)))
        row.addView(time, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin=dp(2) })
        time.maxLines = 1
        time.ellipsize = android.text.TextUtils.TruncateAt.END
        row.addView(qualityButton, LinearLayout.LayoutParams(dp(72), dp(48)))
        row.addView(rate, LinearLayout.LayoutParams(dp(52), dp(48)))
        row.addView(mute, LinearLayout.LayoutParams(dp(48), dp(48)))
        row.addView(fullscreen, LinearLayout.LayoutParams(dp(48), dp(48)))
        bottom.addView(curve, LinearLayout.LayoutParams(-1, dp(28)).apply { leftMargin = dp(16); rightMargin = dp(16) })
        bottom.addView(progress, LinearLayout.LayoutParams(-1, dp(36)))
        bottom.addView(row, LinearLayout.LayoutParams(-1, dp(48)))
        bottom.setPadding(dp(4), 0, dp(4), dp(2))
        overlay.addView(bottom, LayoutParams(-1, -2, Gravity.BOTTOM))
        overlay.addView(waveButton, LayoutParams(dp(78),dp(44),Gravity.TOP or Gravity.RIGHT).apply { rightMargin=dp(96) })
        overlay.addView(download, LayoutParams(dp(48),dp(48),Gravity.TOP or Gravity.RIGHT))
        overlay.addView(rotate, LayoutParams(dp(48),dp(48),Gravity.TOP or Gravity.RIGHT).apply { rightMargin=dp(48) })
        content.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> resizePicture() }
        updateWave()
        content.addView(wave, LayoutParams(-1,dp(40),Gravity.BOTTOM))
        center.addView(centerPlay, LayoutParams(dp(64), dp(64), Gravity.CENTER))
        center.addOnLayoutChangeListener { _, _, top, _, bottomEdge, _, _, _, _ ->
            val size = dp(if (bottomEdge - top < dp(236)) 48 else 64)
            if (centerPlay.layoutParams.width != size) {
                centerPlay.layoutParams = LayoutParams(size, size, Gravity.CENTER)
            }
        }
        centerPlay.background=GradientDrawable().apply { shape=GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
        content.addView(center, LayoutParams(-1, -1))
        content.addView(loading, LayoutParams(dp(32), dp(32), Gravity.CENTER))
        failure.addView(errorText, LinearLayout.LayoutParams(-1, -2))
        failure.addView(retry, LinearLayout.LayoutParams(-2, dp(48)).apply { topMargin=dp(4) })
        failure.setPadding(dp(20),dp(12),dp(20),dp(12))
        failure.setBackgroundColor(0xdd000000.toInt())
        content.addView(failure, LayoutParams(-1, -1))
        content.addView(feedback, LayoutParams(-2, dp(48), Gravity.CENTER))
        content.addView(back, LayoutParams(dp(48),dp(48), Gravity.TOP or Gravity.LEFT))
        back.visibility = GONE
        back.background=GradientDrawable().apply { shape=GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
        addView(content, LayoutParams(-1,-1))
        progress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging=true; handler.removeCallbacks(hide); parent?.requestDisallowInterceptTouchEvent(true) }
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                if (user) time.text = clock(snapshot.duration * value / 10000) + " / " + clock(snapshot.duration)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                if (snapshot.duration > 0) actions.seekTo(snapshot.duration * bar.progress / 10000)
                dragging=false; parent?.requestDisallowInterceptTouchEvent(false); scheduleHide()
            }
        })
        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent): Boolean { dragStartPosition=snapshot.position; gestureSeeking=false; return true }
            override fun onSingleTapConfirmed(event: MotionEvent): Boolean { if (enabled) showControls(!controlsVisible); return true }
            override fun onDoubleTap(event: MotionEvent): Boolean { if (enabled) actions.togglePlayback(); return true }
            override fun onScroll(first: MotionEvent?, next: MotionEvent, dx: Float, dy: Float): Boolean {
                if (!enabled || !progressGesture || first == null || snapshot.duration <= 0) return false
                val distance = next.x - first.x
                if (!gestureSeeking && (abs(distance) < dp(20) || abs(distance) <= abs(next.y-first.y)*1.5f)) return false
                gestureSeeking=true; dragging=true; content.parent?.requestDisallowInterceptTouchEvent(true)
                val target = gestureTarget(distance)
                feedback.text = clock(target) + " / " + clock(snapshot.duration); feedback.visibility=VISIBLE
                showControls(true); return true
            }
        })
        content.setOnTouchListener { _, event ->
            if (!enabled) return@setOnTouchListener false
            val handled=detector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (gestureSeeking && event.actionMasked == MotionEvent.ACTION_UP) actions.seekTo(gestureTarget(event.x - gestureStartX))
                gestureSeeking=false; dragging=false; feedback.visibility=GONE
                content.parent?.requestDisallowInterceptTouchEvent(false); scheduleHide()
            }
            if (event.actionMasked == MotionEvent.ACTION_DOWN) gestureStartX=event.x
            handled || gestureSeeking || event.actionMasked == MotionEvent.ACTION_DOWN
        }
        update(snapshot)
    }

    private var gestureStartX = 0f
    private fun gestureTarget(distance: Float): Long =
        (dragStartPosition + (distance / content.width.coerceAtLeast(1) * minOf(snapshot.duration, 120000L)).roundToLong()).coerceIn(0,snapshot.duration)

    fun addWatchControls(view:View) {
        overlay.addView(view, LayoutParams(-2,dp(42),Gravity.TOP or Gravity.CENTER_HORIZONTAL))
    }
    fun setTitle(value: String?) { title.text=value.orEmpty().take(200); title.visibility=if(value.isNullOrBlank()) GONE else VISIBLE }
    fun setControls(value: Boolean) {
        enabled=value
        if (!value) {
            dragging=false; gestureSeeking=false; feedback.visibility=GONE
            parent?.requestDisallowInterceptTouchEvent(false)
            content.parent?.requestDisallowInterceptTouchEvent(false)
            controlSheet?.dismiss()
        }
        showControls(value); update(snapshot)
    }
    fun showDownloadButton(show: Boolean) { download.visibility = if (show) VISIBLE else GONE }
    fun hideDownload() = showDownloadButton(false)
    private val watchButton by lazy {
        label(14f).apply {
            gravity = Gravity.CENTER
            setSingleLine()
            ellipsize = android.text.TextUtils.TruncateAt.END
            this@HostVideoControls.overlay.addView(this, LayoutParams(dp(88),dp(48),Gravity.TOP or Gravity.RIGHT).apply { rightMargin=dp(96) })
        }
    }
    fun watchSelector(role: String?, open: () -> Unit) {
        watchButton.text = role ?: "AI 陪看"
        watchButton.contentDescription = if (role == null) "选择陪看角色" else "切换陪看角色，当前为$role"
        watchButton.setOnClickListener { open() }
        (title.layoutParams as LayoutParams).also { it.rightMargin=dp(188); title.layoutParams=it }
    }
    fun setShowFullscreen(value: Boolean) { showFullscreen=value; fullscreen.visibility=if(value) VISIBLE else GONE }
    fun setShowRate(value: Boolean) { showRate=value; rate.visibility=if(value) VISIBLE else GONE }
    fun setProgressGesture(value: Boolean) { progressGesture=value }

    fun update(value: Snapshot) {
        if (released) return
        val wasPlaying = snapshot.playing
        snapshot=value
        curve.position(value.position, value.duration)
        wave.position=value.position
        wave.duration=value.duration
        if(wave.timeline!=null && wave.visibility==VISIBLE) wave.invalidate()
        content.keepScreenOn=value.playing
        if (!enabled) {
            center.visibility=GONE; loading.visibility=GONE; failure.visibility=GONE
            return
        }
        val showPause = value.playIntent && !value.ended
        play.setImageDrawable(HostVideoGlyph(if(showPause) "pause" else "play"))
        play.contentDescription=if(value.ended) tr(R.string.host_videocontrols_replay) else if(showPause) tr(R.string.host_pause) else tr(R.string.host_play)
        centerPlay.contentDescription=if(value.ended) tr(R.string.host_videocontrols_replay_video) else tr(R.string.host_videocontrols_play_video)
        mute.setImageDrawable(HostVideoGlyph(if(value.muted) "muted" else "volume"))
        mute.contentDescription=if(value.muted) tr(R.string.host_videocontrols_unmute) else tr(R.string.host_videocontrols_mute)
        rate.text=String.format(java.util.Locale.ROOT, "%s×", java.math.BigDecimal(value.speed.toString()).stripTrailingZeros().toPlainString())
        rate.contentDescription=tr(R.string.host_videocontrols_playback_speed, rate.text)
        if (!dragging) {
            time.text=clock(value.position)+" / "+clock(value.duration)
            progress.progress=if(value.duration>0) (value.position*10000/value.duration).toInt().coerceIn(0,10000) else 0
        }
        progress.isEnabled=value.duration>0 && value.error==null
        progress.secondaryProgress=if(value.duration>0) (value.buffered*10000/value.duration).toInt().coerceIn(0,10000) else 0
        center.visibility=if(enabled && !showPause && value.error==null) VISIBLE else GONE
        loading.visibility=if(value.buffering && value.error==null) VISIBLE else GONE
        failure.visibility=if(enabled && value.error!=null) VISIBLE else GONE
        errorText.text=value.error.orEmpty()
        if (!value.playing || value.error!=null) showControls(enabled)
        else if (!wasPlaying) scheduleHide()
        content.keepScreenOn=value.playing
    }

    private fun canAutoHide(): Boolean {
        val accessibility=context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return !released && controlSheet == null && enabled && snapshot.playing && !dragging && snapshot.error==null && accessibility?.isTouchExplorationEnabled!=true
    }

    private fun scheduleHide() { handler.removeCallbacks(hide); if(canAutoHide() && controlsVisible) handler.postDelayed(hide,3000) }
    private fun showControls(visible: Boolean) {
        if (released) return
        val show=visible && enabled
        handler.removeCallbacks(hide)
        if (controlsVisible!=show) {
            overlay.animate().cancel()
            if (ValueAnimator.areAnimatorsEnabled()) {
                if(show) {
                    overlay.alpha=0f; overlay.visibility=VISIBLE
                    overlay.animate().alpha(1f).setDuration(120).start()
                } else overlay.animate().alpha(0f).setDuration(100).withEndAction {
                    if(!controlsVisible) overlay.visibility=GONE
                }.start()
            } else {
                overlay.alpha=1f
                overlay.visibility=if(show) VISIBLE else GONE
            }
        } else if(show) overlay.visibility=VISIBLE
        back.visibility=if(show && isFullscreen) VISIBLE else GONE
        if (controlsVisible!=show) { controlsVisible=show; updateWave(); actions.controlsChanged(show) }
        if (show) scheduleHide()
    }

    private var qualitySheet: HostSheet? = null
    fun quality(menu: VideoQualityMenu, select: (String) -> Unit) {
        qualitySheet?.dismiss()
        val title = tr(R.string.host_video_quality)
        val label = menu.options[menu.current]
        qualityButton.visibility = if (menu.options.size > 1) VISIBLE else GONE
        qualityButton.text = label?.let { "$it ▾" }
        if (android.os.Build.VERSION.SDK_INT >= 26) qualityButton.tooltipText = title
        qualityButton.contentDescription = "$title $label"
        qualityButton.setOnClickListener {
            val owner = activity ?: return@setOnClickListener
            if (released || controlSheet != null) return@setOnClickListener
            showControls(true)
            val picker = HostSheet(owner, HostTheme(owner), title)
            qualitySheet = picker
            controlSheet = picker
            menu.options.forEach { (id, name) ->
                picker.row(name, selected = id == menu.current) {
                    picker.dismiss()
                    select(id)
                }
            }
            picker.onClosed = { qualitySheet = null; controlSheet = null; scheduleHide() }
            picker.show()
        }
    }

    private fun showRates() {
        val owner=activity ?: return
        if (released || controlSheet!=null) return
        showControls(true)
        val picker = HostSheet(owner, HostTheme(owner), tr(R.string.host_videocontrols_playback_speed_detail))
        controlSheet = picker
        for (value in listOf(.75f, 1f, 1.25f, 1.5f, 2f)) {
            picker.row("${value}×", selected = value == snapshot.speed) {
                actions.speed(value)
                picker.dismiss()
            }
        }
        picker.onClosed = { controlSheet = null; scheduleHide() }
        picker.show()
    }

    // Fullscreen owns another window. Move the single host mount with the video, under its controls.
    private var restoreAvatar: (() -> Unit)? = null
    fun mountFullscreenAvatar(mount: AvatarMount?) {
        if (!isFullscreen || restoreAvatar!=null || mount==null) return
        val home=mount.parent as? FrameLayout ?: return
        val index=home.indexOfChild(mount)
        val params=mount.layoutParams
        content.setViewTreeLifecycleOwner(activity as? androidx.lifecycle.LifecycleOwner)
        home.removeView(mount)
        content.addView(mount,content.indexOfChild(overlay),LayoutParams(-1,-1).apply {
            topMargin=dp(48)
            bottomMargin=dp(84)
        })
        restoreAvatar={
            content.removeView(mount)
            content.setViewTreeLifecycleOwner(null)
            if (home.isAttachedToWindow && activity?.isDestroyed==false)
                home.addView(mount,index.coerceIn(0,home.childCount),params)
        }
    }
    private fun restoreFullscreenAvatar() {
        restoreAvatar?.invoke()
        restoreAvatar=null
    }

    fun setFullscreen(value: Boolean): Boolean {
        if (released || value==isFullscreen) return !released
        val owner=activity ?: return false
        if (owner.isFinishing || owner.isDestroyed) return false
        if (!value) { dialog?.dismiss(); return true }
        val fullscreenDialog=Dialog(owner,android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        fullscreenDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        previousOrientation=owner.requestedOrientation
        dialog=fullscreenDialog
        (content.parent as? ViewGroup)?.removeView(content)
        fullscreenDialog.setContentView(content,ViewGroup.LayoutParams(-1,-1))
        fullscreenDialog.setOnDismissListener {
            restoreFullscreenAvatar()
            dialog=null
            horizontal=false
            rotate.visibility=GONE
            video.rotation=0f
            resizePicture()
            controlSheet?.dismiss()
            (content.parent as? ViewGroup)?.removeView(content)
            if (!released) addView(content,LayoutParams(-1,-1))
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(content,null)
            content.setPadding(0,0,0,0)
            (title.layoutParams as LayoutParams).apply { leftMargin=dp(14); title.layoutParams=this }
            owner.requestedOrientation=previousOrientation
            fullscreen.setImageDrawable(HostVideoGlyph("fullscreen")); fullscreen.contentDescription=tr(R.string.host_videocontrols_full_screen)
            showControls(true)
            if(!released) actions.fullscreenChanged(false)
        }
        fullscreenDialog.show()
        fullscreenDialog.window?.let { window ->
            window.setLayout(-1,-1)
            WindowCompat.setDecorFitsSystemWindows(window,false)
            WindowInsetsControllerCompat(window,content).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(content) { _, insets ->
                val safe=insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                // A one-sided camera cutout must not shift the picture or its controls.
                val side = maxOf(safe.left, safe.right)
                val bottom = insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures()).bottom
                content.setPadding(side, safe.top, side, maxOf(safe.bottom, bottom))
                insets
            }
        }
        manual=false
        rotate.visibility=VISIBLE
        (title.layoutParams as LayoutParams).apply { leftMargin=dp(56); title.layoutParams=this }
        fullscreen.setImageDrawable(HostVideoGlyph("exit-fullscreen")); fullscreen.contentDescription=tr(R.string.host_videocontrols_exit_full_screen)
        showControls(true)
        orient(landscapeVideo)
        return true
    }

    fun interrupt() { controlSheet?.dismiss(); dialog?.dismiss(); handler.removeCallbacks(hide); showControls(true) }
    fun release() {
        if (released) return
        released=true; handler.removeCallbacksAndMessages(null)
        overlay.animate().cancel()
        restoreFullscreenAvatar()
        controlSheet?.dismiss(); dialog?.dismiss(); content.keepScreenOn=false
        content.setOnTouchListener(null)
    }

    private fun label(size: Float)=TextView(context).apply { textSize=size; setTextColor(Color.WHITE); gravity=Gravity.CENTER_VERTICAL; includeFontPadding=false }
    private fun icon(glyph: String, description: String, action: () -> Unit)=ImageButton(context).apply {
        setImageDrawable(HostVideoGlyph(glyph)); contentDescription=description; background=ripple(); setPadding(dp(12),dp(12),dp(12),dp(12))
        minimumWidth=dp(48); minimumHeight=dp(48); setOnClickListener { showControls(true); action() }
    }
    private fun ripple()=RippleDrawable(ColorStateList.valueOf(0x44ffffff),null,android.graphics.drawable.ColorDrawable(Color.WHITE))
    private fun dp(value: Int)=(resources.displayMetrics.density*value+.5f).toInt()
    private fun clock(ms: Long): String { val seconds=ms.coerceAtLeast(0)/1000; return if(seconds>=3600) String.format(java.util.Locale.ROOT,"%d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60) else String.format(java.util.Locale.ROOT,"%d:%02d",seconds/60,seconds%60) }
    private fun findActivity(start: Context): Activity? { var current=start; repeat(12) { if(current is Activity) return current as Activity; current=(current as? ContextWrapper)?.baseContext ?: return null }; return null }
}

/** Small consistent vector icon set; labels live on the native buttons. */
private class HostVideoGlyph(private val glyph: String): Drawable() {
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.WHITE; strokeWidth=1.8f; strokeCap=Paint.Cap.ROUND; strokeJoin=Paint.Join.ROUND }
    override fun draw(canvas: Canvas) {
        canvas.save(); canvas.translate(bounds.left.toFloat(),bounds.top.toFloat()); canvas.scale(bounds.width()/24f,bounds.height()/24f)
        paint.style=Paint.Style.STROKE
        when(glyph) {
            "download" -> {
                canvas.drawLine(12f,3f,12f,15f,paint)
                canvas.drawPath(Path().apply { moveTo(7f,10f); lineTo(12f,15f); lineTo(17f,10f) },paint)
                canvas.drawPath(Path().apply {
                    moveTo(4f,15f); lineTo(4f,19f); quadTo(4f,20f,5f,20f)
                    lineTo(19f,20f); quadTo(20f,20f,20f,19f); lineTo(20f,15f)
                },paint)
            }
            "rotate" -> {
                canvas.drawArc(4f,4f,20f,20f,-30f,300f,false,paint)
                canvas.drawPath(Path().apply { moveTo(9f,1.5f); lineTo(12f,4f); lineTo(9f,7f) },paint)
            }
            "play" -> { paint.style=Paint.Style.FILL; canvas.drawPath(Path().apply{moveTo(8f,5f);lineTo(19f,12f);lineTo(8f,19f);close()},paint) }
            "pause" -> { paint.style=Paint.Style.FILL; canvas.drawRect(6f,5f,10f,19f,paint);canvas.drawRect(14f,5f,18f,19f,paint) }
            "back" -> canvas.drawPath(Path().apply{moveTo(15f,5f);lineTo(8f,12f);lineTo(15f,19f)},paint)
            "fullscreen", "exit-fullscreen" -> {
                val inward=glyph=="exit-fullscreen"
                for ((x,y) in listOf(5f to 5f,19f to 5f,5f to 19f,19f to 19f)) {
                    val dx=if(x<12) 1 else -1; val dy=if(y<12) 1 else -1
                    val ax=if(inward)x+dx*4 else x; val ay=if(inward)y+dy*4 else y
                    val direction=if(inward)-1 else 1
                    canvas.drawLine(ax,ay,ax+dx*4*direction,ay,paint);canvas.drawLine(ax,ay,ax,ay+dy*4*direction,paint)
                }
            }
            else -> {
                canvas.drawPath(Path().apply{moveTo(4f,9f);lineTo(8f,9f);lineTo(13f,5f);lineTo(13f,19f);lineTo(8f,15f);lineTo(4f,15f);close()},paint)
                if(glyph=="muted") {canvas.drawLine(17f,9f,22f,15f,paint);canvas.drawLine(22f,9f,17f,15f,paint)}
                else canvas.drawArc(9f,5f,22f,19f,-55f,110f,false,paint)
            }
        }
        canvas.restore()
    }
    override fun setAlpha(alpha: Int){paint.alpha=alpha}
    override fun setColorFilter(filter: android.graphics.ColorFilter?){paint.colorFilter=filter}
    @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
}
