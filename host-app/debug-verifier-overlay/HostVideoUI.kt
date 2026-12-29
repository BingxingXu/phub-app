// Copyright 2026 The Lynx Authors. All rights reserved.
// Licensed under the Apache License Version 2.0 that can be found in the
// HostVideo-LICENSE.txt file beside this source.

// Derived from org.lynxsdk.lynx:xelement-video:4.2.0.
// Source archive: org.lynxsdk.lynx:xelement-video:4.2.0:sources (Maven Central).
// Host changes inject release-scoped networking and native lifecycle cancellation.
package __PACKAGE__

import com.lynx.xelement.video.LynxVideoPlayable

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import com.lynx.react.bridge.Callback
import com.lynx.react.bridge.JavaOnlyMap
import com.lynx.react.bridge.ReadableMap
import com.lynx.react.bridge.ReadableType
import com.lynx.tasm.behavior.LynxBehavior
import com.lynx.tasm.behavior.LynxContext
import com.lynx.tasm.behavior.LynxProp
import com.lynx.tasm.behavior.LynxUIMethod
import com.lynx.tasm.behavior.LynxUIMethodConstants
import com.lynx.tasm.behavior.ui.LynxUI
import com.lynx.tasm.event.LynxDetailEvent
import java.util.concurrent.ConcurrentLinkedQueue

@LynxBehavior(tagName = ["video"], isCreateAsync = false)
open class HostVideoUI(context: LynxContext, params: Any?) : LynxUI<View>(context, params), LynxVideoPlayable.Callback {

    constructor(context: LynxContext) : this(context, null)

    companion object {
        private const val DEFAULT_TIME_UPDATE_INTERVAL_SEC = 0.33f
        private const val MAX_SAFE_SEEK_POSITION_SEC = Long.MAX_VALUE / 1000.0
    }

    private var mPlayable: LynxVideoPlayable? = null
    private var mMode: String = "queue"
    private var mSrc: String? = null
    private var mediaSources: String? = null
    private var mediaTracks: String? = null
    private var qualityMenu: String? = null
    private var menuDirty = false
    private var pendingDanmaku: List<BulletCue>? = null
    private var mediaPlaybackId: String? = null
    private var cencKey: String? = null
    private var cencKid: String? = null
    private var analysisRequested = false
    private var analysisDirty = false
    private var sourceDirty = false
    private var mTimeUpdateIntervalSec: Float = DEFAULT_TIME_UPDATE_INTERVAL_SEC
    private var mDurationMs: Long = 0
    private var mHasPlaybackStarted = false
    private var mHasPlaybackEnded = false
    private var mIsTimeUpdateActive = false

    private val mHandler = Handler(Looper.getMainLooper())
    private val mTimeUpdateRunnable = object : Runnable {
        override fun run() {
            mHandler.removeCallbacks(this)
            if (!shouldPollTimeUpdate()) {
                return
            }
            dispatchTimeUpdate()
            if (shouldPollTimeUpdate()) {
                mHandler.postDelayed(this, timeUpdateDelayMs())
            }
        }
    }

    // UIMethod scheduling
    private data class UIMethodRequest(
        val method: String,
        val params: ReadableMap,
        val callback: Callback?
    )

    private sealed class RequestExecutionResult {
        object WaitForEvent : RequestExecutionResult()
        data class Finished(
            val code: Int,
            val msg: String? = null,
            val shouldDispatchErrorEvent: Boolean = false
        ) : RequestExecutionResult()
    }

    private val mPendingQueue = ConcurrentLinkedQueue<UIMethodRequest>()
    private var mLatestPending: UIMethodRequest? = null
    private var mIsExecuting = false
    private var mCurrentRequest: UIMethodRequest? = null

    init {
        (mPlayable as? HostVideoView)?.attachToSession()
    }

    override fun createView(context: Context, params: Any?): View {
        val videoView = HostVideoView(context, params as HostCapabilitySession) { reason ->
            cancelPendingSerialRequests("request canceled by $reason")
            mIsTimeUpdateActive = false
            stopTimeUpdatePolling()
        }
        videoView.setCallback(this)
        videoView.onFullscreenChange = { fullscreen ->
            val event=LynxDetailEvent(sign,"fullscreenchange")
            event.addDetail("fullScreen",fullscreen)
            event.addDetail("direction",if(fullscreen && videoView.horizontal) "horizontal" else "vertical")
            mContext?.eventEmitter?.sendCustomEvent(event)
        }
        videoView.onQualityEvent = { name, id, token, code ->
            val event = LynxDetailEvent(sign, name)
            event.addDetail("id", id)
            if (token != null) event.addDetail("token", token)
            if (code != null) event.addDetail("code", code)
            mContext?.eventEmitter?.sendCustomEvent(event)
        }
        videoView.onControlsChange = { visible ->
            val event=LynxDetailEvent(sign,"controlstoggle")
            event.addDetail("show",visible)
            mContext?.eventEmitter?.sendCustomEvent(event)
        }
        mPlayable = videoView
        return videoView.getPlayerView()
    }

    // Lynx delivers props in arbitrary order. Never open a bare URL while the
    // source-specific request policy from the same render is still pending.
    override fun onPropsUpdated() {
        super.onPropsUpdated()
        if (!sourceDirty && menuDirty) (mPlayable as? HostVideoView)?.updateQualityMenu(qualityMenu)
        if (!sourceDirty && analysisDirty) (mPlayable as? HostVideoView)?.setAnalysis(analysisRequested)
        analysisDirty = false
        menuDirty = false
        if (!sourceDirty) {
            applyDanmaku()
            return
        }
        sourceDirty = false
        mIsTimeUpdateActive = false
        mHasPlaybackStarted = false
        mHasPlaybackEnded = false
        stopTimeUpdatePolling()
        cancelPendingSerialRequests("request canceled by src change")
        val key = cencKey
        val kid = cencKid
        // A subsequent source must supply a fresh pair. Retain only the presence
        // of each prop, so a partial update cannot silently become a plain URL.
        cencKey = key?.let { "" }
        cencKid = kid?.let { "" }
        (mPlayable as? HostVideoView)?.setSources(mSrc, mediaSources, mediaTracks, mediaPlaybackId,
            qualityMenu, key, kid, analysisRequested)
        applyDanmaku()
    }

    @LynxProp(name = "danmaku")
    fun setDanmaku(value: String?) { pendingDanmaku = BulletCue.parse(value) }
    private fun applyDanmaku() {
        pendingDanmaku?.let { (mPlayable as? HostVideoView)?.setDanmaku(it) }
        pendingDanmaku = null
    }

    override fun destroy() {
        cencKey = null
        cencKid = null
        cancelPendingSerialRequests("request canceled by destroy")
        mHandler.removeCallbacksAndMessages(null)
        stopTimeUpdatePolling()
        mPlayable?.release()
        mPlayable = null
        super.destroy()
    }

    fun setAnalysis(enabled:Boolean) {
        analysisRequested = enabled
        analysisDirty = true
    }
    fun setWaveMode(value:String?) { (mPlayable as? HostVideoView)?.waveMode(value ?: "off") }
    fun setWaveButton(show:Boolean) { (mPlayable as? HostVideoView)?.waveButton(show) }

    @LynxUIMethod
    fun audioAnalysis(params:ReadableMap?,callback:Callback?) {
        val raw=params?.getString("request")
        Handler(Looper.getMainLooper()).post {
            try {
                val result=(mPlayable as? HostVideoView)?.audioCommand(org.json.JSONObject(raw ?: "{}")) ?: error("closed")
                val response=buildFinishResponse(LynxUIMethodConstants.SUCCESS,null)
                response["data"]=result.toString()
                callback?.invoke(LynxUIMethodConstants.SUCCESS,response)
            } catch(e:Exception) {
                val code=LynxUIMethodConstants.OPERATION_ERROR
                val reason=e.message?.substringBefore(':')?.takeIf { it in listOf("closed","consent_required","not_declared","unavailable","background") } ?: "invalid_value"
                val response=buildFinishResponse(code,reason)
                response["errorCode"]=reason
                callback?.invoke(code,response)
            }
        }
    }

    @LynxUIMethod
    fun quality(params: ReadableMap?, callback: Callback?) {
        val raw = params?.getString("request")
        mHandler.post {
            val reply: QualityReply = { data, error ->
                val code = if (error == null) LynxUIMethodConstants.SUCCESS else LynxUIMethodConstants.OPERATION_ERROR
                val response = buildFinishResponse(code, error)
                if (error == null) response["data"] = data else response["errorCode"] = error
                callback?.invoke(code, response)
            }
            try {
                require(raw != null && raw.length <= 80000)
                (mPlayable as? HostVideoView)?.qualityCommand(org.json.JSONObject(raw), reply) ?: reply(null, "closed")
            } catch (_: Exception) {
                reply(null, "invalid_value")
            }
        }
    }

    @LynxProp(name = "quality-menu")
    fun setQualityMenu(value: String?) {
        if (qualityMenu == value) return
        qualityMenu = value
        menuDirty = true
    }

    // --- LynxProps ---

    @LynxProp(name = "controls", defaultBoolean = false)
    fun setControls(value: Boolean) { (mPlayable as? HostVideoView)?.setControls(value) }

    @LynxProp(name = "title")
    fun setTitle(value: String?) { (mPlayable as? HostVideoView)?.setTitle(value) }

    @LynxProp(name = "poster")
    fun setPoster(value: String?) { (mPlayable as? HostVideoView)?.setPoster(value) }

    @LynxProp(name = "show-fullscreen-btn", defaultBoolean = true)
    fun setShowFullscreen(value: Boolean) { (mPlayable as? HostVideoView)?.setShowFullscreen(value) }

    @LynxProp(name = "show-playback-rate-btn", defaultBoolean = true)
    fun setShowRate(value: Boolean) { (mPlayable as? HostVideoView)?.setShowRate(value) }

    @LynxProp(name = "enable-progress-gesture", defaultBoolean = true)
    fun setProgressGesture(value: Boolean) { (mPlayable as? HostVideoView)?.setProgressGesture(value) }

    @LynxProp(name = "src")
    fun setSrc(src: String?) {
        mSrc = src
        sourceDirty = true
    }

    @LynxProp(name = "media-sources")
    fun setMediaSources(raw: String?) {
        mediaSources = raw
        sourceDirty = true
    }

    @LynxProp(name = "media-tracks")
    fun setMediaTracks(raw: String?) {
        mediaTracks = raw
        sourceDirty = true
    }

    @LynxProp(name = "playback-id")
    fun setPlaybackId(value: String?) {
        mediaPlaybackId = value
        sourceDirty = true
    }

    // Bound only by the explicit PropsSetter below.
    fun setCencKey(value: String?) {
        cencKey = value
        sourceDirty = true
    }

    fun setCencKid(value: String?) {
        cencKid = value
        sourceDirty = true
    }

    @LynxProp(name = "loop", defaultBoolean = false)
    fun setLoop(loop: Boolean) {
        mPlayable?.setLoop(loop)
    }

    @LynxProp(name = "volume", defaultFloat = 1.0f)
    fun setVolume(volume: Float) {
        mPlayable?.setVolume(volume.coerceIn(0f, 1f))
    }

    @LynxProp(name = "muted", defaultBoolean = false)
    fun setMuted(muted: Boolean) {
        mPlayable?.setMuted(muted)
    }

    @LynxProp(name = "speed", defaultFloat = 1.0f)
    fun setSpeed(speed: Float) {
        mPlayable?.setSpeed(speed.coerceIn(0.1f, 2.0f))
    }

    @LynxProp(name = "object-fit")
    fun setObjectFit(objectFit: String?) {
        mPlayable?.setObjectFit(objectFit)
    }

    @LynxProp(name = "mode")
    fun setMode(mode: String?) {
        mMode = mode ?: "queue"
    }

    @LynxProp(name = "timeupdate-interval", defaultFloat = 0.33f)
    fun setTimeUpdateInterval(interval: Float) {
        if (interval > 0f) {
            mTimeUpdateIntervalSec = interval
        }
    }

    // --- LynxUIMethods ---

    @LynxUIMethod
    fun requestFullscreen(params: ReadableMap?, callback: Callback?) { fullscreen(true, callback) }

    @LynxUIMethod
    fun exitFullscreen(params: ReadableMap?, callback: Callback?) { fullscreen(false, callback) }

    private fun fullscreen(value: Boolean, callback: Callback?) {
        val playable=mPlayable as? HostVideoView
        if(playable==null) { callback?.invoke(LynxUIMethodConstants.INVALID_STATE_ERROR,buildFinishResponse(LynxUIMethodConstants.INVALID_STATE_ERROR,"player unavailable")); return }
        playable.setFullscreen(value) { success ->
            val code=if(success) LynxUIMethodConstants.SUCCESS else LynxUIMethodConstants.OPERATION_ERROR
            callback?.invoke(code,buildFinishResponse(code,if(success) null else "fullscreen unavailable"))
        }
    }

    @LynxUIMethod
    fun play(params: ReadableMap?, callback: Callback?) {
        dispatchRequest("play", params, callback)
    }

    @LynxUIMethod
    fun pause(params: ReadableMap?, callback: Callback?) {
        dispatchRequest("pause", params, callback)
    }

    @LynxUIMethod
    fun stop(params: ReadableMap?, callback: Callback?) {
        dispatchRequest("stop", params, callback)
    }

    @LynxUIMethod
    fun seek(params: ReadableMap?, callback: Callback?) {
        dispatchRequest("seek", params, callback)
    }

    // --- UIMethod scheduling ---

    private fun dispatchRequest(method: String, params: ReadableMap?, callback: Callback?) {
        dispatchRequest(UIMethodRequest(method, params ?: JavaOnlyMap(), callback))
    }

    private fun dispatchRequest(request: UIMethodRequest) {
        // Pause/stop are interrupts: waiting for the first frame must never block them.
        if (request.method == "pause" || request.method == "stop") {
            cancelPendingSerialRequests("request interrupted by ${request.method}")
        }
        when (mMode) {
            "direct" -> executeDirectRequest(request)
            "latest" -> {
                if (mIsExecuting) {
                    mLatestPending = request
                } else {
                    executeRequest(request)
                }
            }
            else -> { // queue
                if (mIsExecuting) {
                    mPendingQueue.offer(request)
                } else {
                    executeRequest(request)
                }
            }
        }
    }

    private fun executeRequest(request: UIMethodRequest) {
        mIsExecuting = true
        mCurrentRequest = request
        when (val result = performRequest(request)) {
            is RequestExecutionResult.Finished -> finishRequest(result)
            RequestExecutionResult.WaitForEvent -> {
                // Serial modes complete when the matching player event is dispatched.
            }
        }
    }

    private fun executeDirectRequest(request: UIMethodRequest) {
        when (val result = performRequest(request)) {
            is RequestExecutionResult.Finished -> {
                invokeRequestCallback(request, result.code, result.msg)
                dispatchErrorEventIfNeeded(result)
            }
            RequestExecutionResult.WaitForEvent -> {
                invokeRequestCallback(request, LynxUIMethodConstants.SUCCESS)
            }
        }
    }

    private fun performRequest(request: UIMethodRequest): RequestExecutionResult =
        when (request.method) {
            "play" -> doPlay()
            "pause" -> doPause()
            "stop" -> doStop()
            "seek" -> doSeek(request)
            else -> RequestExecutionResult.Finished(
                LynxUIMethodConstants.METHOD_NOT_FOUND,
                "method not found"
            )
        }

    private fun doPlay(): RequestExecutionResult {
        val playable = mPlayable ?: return RequestExecutionResult.Finished(
            LynxUIMethodConstants.INVALID_STATE_ERROR,
            "video view is not ready"
        )
        if (playable.isPlaying()) {
            activateTimeUpdatePolling()
            return RequestExecutionResult.Finished(LynxUIMethodConstants.SUCCESS)
        }
        if (mSrc.isNullOrEmpty()) {
            return RequestExecutionResult.Finished(
                LynxUIMethodConstants.OPERATION_ERROR,
                "missing video source",
                shouldDispatchErrorEvent = true
            )
        }
        playable.play()
        return RequestExecutionResult.WaitForEvent
    }

    private fun doPause(): RequestExecutionResult {
        val playable = mPlayable ?: return RequestExecutionResult.Finished(
            LynxUIMethodConstants.INVALID_STATE_ERROR,
            "video view is not ready"
        )
        // A buffering player can have playWhenReady=true while isPlaying() is false.
        playable.pause()
        return RequestExecutionResult.WaitForEvent
    }

    private fun doStop(): RequestExecutionResult {
        val playable = mPlayable ?: return RequestExecutionResult.Finished(
            LynxUIMethodConstants.INVALID_STATE_ERROR,
            "video view is not ready"
        )
        playable.stop()
        return RequestExecutionResult.WaitForEvent
    }

    private fun doSeek(request: UIMethodRequest): RequestExecutionResult {
        val playable = mPlayable ?: return RequestExecutionResult.Finished(
            LynxUIMethodConstants.INVALID_STATE_ERROR,
            "video view is not ready"
        )
        if (!request.params.hasKey("position")) {
            return RequestExecutionResult.Finished(
                LynxUIMethodConstants.PARAM_INVALID,
                "missing position param"
            )
        }
        if (!isNumericParam(request.params, "position")) {
            return RequestExecutionResult.Finished(
                LynxUIMethodConstants.PARAM_INVALID,
                "position param must be a number"
            )
        }
        val positionSec = when (request.params.getType("position")) {
            ReadableType.Int -> request.params.getInt("position").toDouble()
            ReadableType.Long -> request.params.getLong("position").toDouble()
            else -> request.params.getDouble("position", Double.NaN)
        }
        val durationSec = playable.getDuration() / 1000.0
        if (positionSec.isNaN() || positionSec.isInfinite() ||
            positionSec < 0 || positionSec > MAX_SAFE_SEEK_POSITION_SEC ||
            (durationSec > 0 && positionSec > durationSec)) {
            return RequestExecutionResult.Finished(
                LynxUIMethodConstants.PARAM_INVALID,
                "position out of range"
            )
        }
        playable.seek((positionSec * 1000.0).toLong())
        return RequestExecutionResult.Finished(LynxUIMethodConstants.SUCCESS)
    }

    private fun isNumericParam(params: ReadableMap, name: String): Boolean =
        when (params.getType(name)) {
            ReadableType.Int, ReadableType.Long, ReadableType.Number -> true
            else -> false
        }

    private fun finishRequest(code: Int, msg: String? = null) {
        mCurrentRequest?.let { invokeRequestCallback(it, code, msg) }
        mCurrentRequest = null
        mIsExecuting = false

        when (mMode) {
            "latest" -> {
                mLatestPending?.let {
                    mLatestPending = null
                    executeRequest(it)
                }
            }
            "direct" -> {} // nothing pending
            else -> { // queue
                mPendingQueue.poll()?.let { executeRequest(it) }
            }
        }
    }

    private fun cancelPendingSerialRequests(msg: String) {
        val currentRequest = mCurrentRequest
        val latestRequest = mLatestPending
        val pendingRequests = mutableListOf<UIMethodRequest>()
        while (true) {
            val pendingRequest = mPendingQueue.poll() ?: break
            pendingRequests.add(pendingRequest)
        }

        mCurrentRequest = null
        mLatestPending = null
        mIsExecuting = false

        currentRequest?.let {
            invokeRequestCallback(it, LynxUIMethodConstants.OPERATION_ERROR, msg)
        }
        pendingRequests.forEach {
            invokeRequestCallback(it, LynxUIMethodConstants.OPERATION_ERROR, msg)
        }
        latestRequest?.let {
            invokeRequestCallback(it, LynxUIMethodConstants.OPERATION_ERROR, msg)
        }
    }

    private fun finishRequest(result: RequestExecutionResult.Finished) {
        finishRequest(result.code, result.msg)
        dispatchErrorEventIfNeeded(result)
    }

    private fun invokeRequestCallback(
        request: UIMethodRequest,
        code: Int,
        msg: String? = null
    ) {
        request.callback?.invoke(code, buildFinishResponse(code, msg))
    }

    private fun dispatchErrorEventIfNeeded(result: RequestExecutionResult.Finished) {
        if (result.shouldDispatchErrorEvent) {
            dispatchErrorEvent(result.code, result.msg ?: defaultErrorMessage(result.code))
        }
    }

    private fun buildFinishResponse(code: Int, msg: String?): JavaOnlyMap {
        val response = JavaOnlyMap()
        val success = code == LynxUIMethodConstants.SUCCESS
        response["success"] = success
        if (!success) {
            response["msg"] = msg ?: defaultErrorMessage(code)
            response["errorCode"] = code
        }
        return response
    }

    private fun defaultErrorMessage(code: Int): String =
        when (code) {
            LynxUIMethodConstants.METHOD_NOT_FOUND -> "method not found"
            LynxUIMethodConstants.PARAM_INVALID -> "parameter invalid"
            LynxUIMethodConstants.INVALID_STATE_ERROR -> "invalid state"
            LynxUIMethodConstants.OPERATION_ERROR -> "operation error"
            else -> "request failed"
        }

    // --- LynxVideoPlayable.Callback ---

    override fun onFirstFrame(durationMs: Long) {
        mDurationMs = durationMs
        val event = LynxDetailEvent(sign, "firstframe")
        event.addDetail("duration", durationMs / 1000f)
        mContext?.eventEmitter?.sendCustomEvent(event)
    }

    override fun onPlaying() {
        activateTimeUpdatePolling()
        val requestToFinish = mCurrentRequest?.takeIf { it.method == "play" }
        mContext?.eventEmitter?.sendCustomEvent(LynxDetailEvent(sign, "playing"))
        finishRequestAfterEvent(requestToFinish)
    }

    override fun onPaused() {
        dispatchTimeUpdate()
        mIsTimeUpdateActive = false
        val requestToFinish = mCurrentRequest?.takeIf { it.method == "pause" }
        mContext?.eventEmitter?.sendCustomEvent(LynxDetailEvent(sign, "paused"))
        finishRequestAfterEvent(requestToFinish)
    }

    override fun onStopped() {
        dispatchTimeUpdate()
        mIsTimeUpdateActive = false
        mHasPlaybackStarted = false
        mHasPlaybackEnded = false
        val requestToFinish = mCurrentRequest?.takeIf { it.method == "stop" }
        mContext?.eventEmitter?.sendCustomEvent(LynxDetailEvent(sign, "stopped"))
        finishRequestAfterEvent(requestToFinish)
    }

    private fun finishRequestAfterEvent(request: UIMethodRequest?) {
        if (request == null) {
            return
        }
        mHandler.post {
            if (mCurrentRequest === request) {
                finishRequest(LynxUIMethodConstants.SUCCESS)
            }
        }
    }

    override fun onTimeUpdate(currentMs: Long, durationMs: Long) {
        // Handled by polling
    }

    override fun onEnded() {
        if (mHasPlaybackEnded || sourceDirty) return
        dispatchTimeUpdate()
        mIsTimeUpdateActive = false
        mHasPlaybackEnded = true
        stopTimeUpdatePolling()
        val event = LynxDetailEvent(sign, "ended")
        mediaPlaybackId?.let { event.addDetail("playbackId",it) }
        mContext?.eventEmitter?.sendCustomEvent(event)
    }

    override fun onLooped() {
        mContext?.eventEmitter?.sendCustomEvent(LynxDetailEvent(sign, "looped"))
    }

    override fun onError(errorCode: Int, errorMsg: String) {
        mIsTimeUpdateActive = false
        stopTimeUpdatePolling()
        // Do not drain stale queued play commands after a policy or decoder failure.
        cancelPendingSerialRequests(errorMsg)
        dispatchErrorEvent(errorCode, errorMsg)
    }

    private fun dispatchErrorEvent(errorCode: Int, errorMsg: String) {
        val event = LynxDetailEvent(sign, "error")
        event.addDetail("errorCode", errorCode)
        event.addDetail("errorMsg", errorMsg)
        val policyCode = errorMsg.substringBefore(':')
        if (policyCode in setOf("closed", "background", "consent_required", "not_declared", "invalid_url", "host_not_allowed", "blocked_address", "session_revoked", "unavailable")) {
            event.addDetail("code", policyCode)
        }
        mContext?.eventEmitter?.sendCustomEvent(event)
    }

    override fun onBuffering(bufferedMs: Long) {
        val event = LynxDetailEvent(sign, "buffering")
        event.addDetail("buffering", bufferedMs / 1000f)
        mContext?.eventEmitter?.sendCustomEvent(event)
    }

    // --- TimeUpdate Polling ---

    private fun activateTimeUpdatePolling() {
        mIsTimeUpdateActive = true
        mHasPlaybackStarted = true
        mHasPlaybackEnded = false
        startTimeUpdatePolling()
    }

    private fun startTimeUpdatePolling() {
        stopTimeUpdatePolling()
        if (shouldPollTimeUpdate()) {
            mHandler.postDelayed(mTimeUpdateRunnable, timeUpdateDelayMs())
        }
    }

    private fun stopTimeUpdatePolling() {
        mHandler.removeCallbacks(mTimeUpdateRunnable)
    }

    private fun dispatchTimeUpdate() {
        val playable = mPlayable ?: return
        if (!shouldPollTimeUpdate()) {
            return
        }
        val current = playable.getCurrentPosition()
        val duration = playable.getDuration()
        if (duration > 0) {
            val event = LynxDetailEvent(sign, "timeupdate")
            event.addDetail("current", current / 1000f)
            event.addDetail("duration", duration / 1000f)
            mContext?.eventEmitter?.sendCustomEvent(event)
        }
    }

    private fun timeUpdateDelayMs(): Long =
        (normalizeTimeUpdateIntervalSec(mTimeUpdateIntervalSec) * 1000).toLong().coerceAtLeast(1L)

    private fun shouldPollTimeUpdate(): Boolean =
        mPlayable != null && mIsTimeUpdateActive && mHasPlaybackStarted && !mHasPlaybackEnded

    private fun normalizeTimeUpdateIntervalSec(interval: Float): Float =
        if (interval > 0f) interval else DEFAULT_TIME_UPDATE_INTERVAL_SEC
}

/** Explicit bindings match Lynx's generated binding ABI without adding annotation processing. */
class `HostVideoUI$$PropsSetter` : com.lynx.tasm.behavior.ui.`LynxUI$$PropsSetter`() {
    override fun setProperty(ui: com.lynx.tasm.behavior.ui.LynxBaseUI, name: String,
        props: com.lynx.tasm.behavior.StylesDiffMap) {
        val video = ui as HostVideoUI
        when (name) {
            "audio-analysis" -> video.setAnalysis(props.getBoolean(name,false))
            "waveform" -> video.setWaveMode(props.getString(name))
            "show-waveform-button" -> video.setWaveButton(props.getBoolean(name,true))
            "controls" -> video.setControls(props.getBoolean(name, false))
            "title" -> video.setTitle(props.getString(name))
            "poster" -> video.setPoster(props.getString(name))
            "show-fullscreen-btn" -> video.setShowFullscreen(props.getBoolean(name, true))
            "show-playback-rate-btn" -> video.setShowRate(props.getBoolean(name, true))
            "enable-progress-gesture" -> video.setProgressGesture(props.getBoolean(name, true))
            "src" -> video.setSrc(props.getString(name))
            "media-sources" -> video.setMediaSources(
                if (props.isNull(name)) null else runCatching { props.getString(name) }.getOrNull() ?: ""
            )
            "media-tracks" -> video.setMediaTracks(
                if (props.isNull(name)) null else runCatching { props.getString(name) }.getOrNull() ?: ""
            )
            "quality-menu" -> video.setQualityMenu(if (props.isNull(name)) null else runCatching { props.getString(name) }.getOrNull() ?: "")
            "danmaku" -> video.setDanmaku(if (props.isNull(name)) null else runCatching { props.getString(name) }.getOrNull())
            "playback-id" -> video.setPlaybackId(runCatching { props.getString(name) }.getOrNull())
            "cenc-key" -> video.setCencKey(if (props.isNull(name)) null else runCatching { props.getString(name) }.getOrNull() ?: "")
            "cenc-kid" -> video.setCencKid(if (props.isNull(name)) null else runCatching { props.getString(name) }.getOrNull() ?: "")
            "loop" -> video.setLoop(props.getBoolean(name, false))
            "muted" -> video.setMuted(props.getBoolean(name, false))
            "volume" -> video.setVolume(props.getFloat(name, 1f))
            "speed" -> video.setSpeed(props.getFloat(name, 1f))
            "object-fit" -> video.setObjectFit(props.getString(name))
            "mode" -> video.setMode(props.getString(name))
            "timeupdate-interval" -> video.setTimeUpdateInterval(props.getFloat(name, 0.33f))
            else -> super.setProperty(ui, name, props)
        }
    }
}

class `HostVideoUI$$MethodInvoker` : com.lynx.tasm.behavior.utils.LynxUIMethodInvoker<HostVideoUI> {
    private val parent = com.lynx.tasm.behavior.ui.`LynxUI$$MethodInvoker`()
    override fun invoke(ui: HostVideoUI, name: String, params: ReadableMap?, callback: Callback?) {
        when (name) {
            "quality" -> ui.quality(params, callback)
            "audioAnalysis" -> ui.audioAnalysis(params,callback)
            "requestFullscreen" -> ui.requestFullscreen(params, callback)
            "exitFullscreen" -> ui.exitFullscreen(params, callback)
            "play" -> ui.play(params, callback)
            "pause" -> ui.pause(params, callback)
            "stop" -> ui.stop(params, callback)
            "seek" -> ui.seek(params, callback)
            else -> parent.invoke(ui, name, params, callback)
        }
    }
}
