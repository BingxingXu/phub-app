package com.mydeepdesign.phub

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.*
import android.widget.FrameLayout
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

internal object Rig {
    init {
        System.loadLibrary("ayatsuri_capi")
        System.loadLibrary("phub_avatar")
    }
    external fun open(surface: Surface, moc: ByteArray, physics: ByteArray, motions: Array<ByteArray>, expressions: Array<ByteArray>): Long
    external fun upload(handle: Long, index: Int, page: Bitmap): Long
    external fun renderFrame(handle: Long, dt: Float, expression: Int, motion: Int, physics: Boolean, mouth: Float, form: Float, amplitude: Float, preview: Float): Float
    external fun close(handle: Long): Long
}

private const val TAG = "PhubAvatar"
// Each curve starts and ends at the default pose. One command controls one 1.6 s clip.
internal const val AVATAR_CLIP_MS = 1600L
private fun clip(axis: String, head: String, body: String): ByteArray =
    """{"Version":3,"Meta":{"Duration":1.6,"Fps":30,"Loop":false,"CurveCount":2,"TotalSegmentCount":8,"TotalPointCount":10},"Curves":[
    {"Target":"Parameter","Id":"ParamAngle$axis","Segments":[0,0,$head,0,1.6,0]},
    {"Target":"Parameter","Id":"ParamBodyAngle$axis","Segments":[0,0,$body,0,1.6,0]}]}""".toByteArray()

// The torso follows the head with a short delay, within the rig's ±10° range.
internal val avatarMotions = linkedMapOf(
    "nod" to clip("Y","0,0.32,-30,0,0.65,21,0,1.1,-29","0,0.40,-10,0,0.73,6,0,1.18,-8"),
    "shake" to clip("X","0,0.32,-30,0,0.72,30,0,1.12,-29","0,0.40,-10,0,0.8,10,0,1.2,-9"),
    "tilt" to clip("Z","0,0.4,30,0,0.88,30,0,1.2,17","0,0.5,10,0,0.98,10,0,1.3,4"),
)

internal class AvatarLayer(context: Context, val scene: String, private val initialSize: Float = 1f,
    private val binding: RoleAvatar = RoleAvatar(AvatarTexture.model(context))) : FrameLayout(context) {
    val player = AvatarTexture(context,binding)
    private val prefs = context.getSharedPreferences("avatar-layout",0)
    private val density = resources.displayMetrics.density
    private var zoom = prefs.getFloat("$scene.size",initialSize)
    private var fx = prefs.getFloat("$scene.x",binding.defaults.x)
    private var fy = prefs.getFloat("$scene.y",binding.defaults.y)
    private var dx = 0f
    private var dy = 0f
    private var moved = false
    private var pinching = false
    private var span = 0f
    private var initialZoom = 1f
    private fun distance(e: MotionEvent) =
        hypot(e.getX(0)-e.getX(1), e.getY(0)-e.getY(1))
    init {
        isMotionEventSplittingEnabled = false
        player.pivotX=0f
        player.pivotY=0f
        addView(player,LayoutParams(1,1))
    }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        // Set dimensions before FrameLayout measures the child, even on the first layout.
        val base = minOf(272*density, MeasureSpec.getSize(widthSpec)*0.60f,
            MeasureSpec.getSize(heightSpec)*0.40f).coerceAtLeast(1f)
        player.layoutParams.width = base.toInt()
        player.layoutParams.height = (base*1.5f).toInt()
        super.onMeasure(widthSpec, heightSpec)
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        resize(zoom)
    }
    private fun rangeX()=(width-player.layoutParams.width*(if (dragging) player.scaleX else zoom)).coerceAtLeast(0f)
    private fun rangeY()=(height-player.layoutParams.height*(if (dragging) player.scaleY else zoom)).coerceAtLeast(0f)
    fun resize(value:Float){
        zoom=value.coerceIn(0.55f,1.65f)
        player.scaleX=zoom
        player.scaleY=zoom
        place()
    }
    // Optional normalized, host-owned docking zones. Never write a temporary
    // fit scale back to the user's zoom preference.
    private var suggestedAreas = emptyList<RectF>()
    private val docking get() = if (freelyPlaced) emptyList() else suggestedAreas
    private var freelyPlaced = prefs.getBoolean("$scene.free", false)
    private var dragging = false
    internal fun setDockingAreas(areas: List<RectF>) {
        if (areas == suggestedAreas) return
        suggestedAreas = areas
        if (!freelyPlaced) resize(zoom)
    }

    private fun place(){
        if (player.external) invalidate()
        player.translationX=fx*rangeX()
        player.translationY=fy*rangeY()
        if (dragging && docking.isNotEmpty()) return
        if (docking.isEmpty() || width == 0 || height == 0) return
        val pw = player.layoutParams.width.toFloat()
        val ph = player.layoutParams.height.toFloat()
        val preferredX = player.translationX + pw * zoom / 2
        val preferredY = player.translationY + ph * zoom / 2
        var distance = Float.POSITIVE_INFINITY
        for (zone in docking) {
            val x = zone.left * width
            val y = zone.top * height
            val w = zone.width() * width
            val h = zone.height() * height
            val fit = minOf(zoom,w/pw,h/ph)
            val dx = (preferredX - x - pw*fit/2).coerceIn(0f,max(0f,w-pw*fit))
            val dy = (preferredY - y - ph*fit/2).coerceIn(0f,max(0f,h-ph*fit))
            val delta = hypot(x+dx+pw*fit/2-preferredX,y+dy+ph*fit/2-preferredY)
            if (delta < distance) {
                distance = delta
                player.scaleX = fit
                player.scaleY = fit
                player.translationX = x+dx
                player.translationY = y+dy
            }
        }
    }
    private var animation: ValueAnimator? = null
    private var pending: Runnable? = null
    private val until = mutableMapOf<String,Long>()
    private var priority = 0
    private var busyUntil = 0L

    fun cancelAction() {
        pending?.let { removeCallbacks(it) }
        pending = null
        if (animation != null) {
            animation?.cancel()
            animation = null
            player.pivotX = 0f
            player.pivotY = 0f
            player.rotation = 0f
            resize(zoom)
            if (SystemClock.elapsedRealtime() < busyUntil) player.stopClip()
        }
        busyUntil = 0
    }

    override fun onDetachedFromWindow() {
        cancelTap()
        cancelAction()
        super.onDetachedFromWindow()
    }

    fun event(event: String, text: String = ""): Boolean {
        val rule = player.actions.rule(event,text) ?: return false
        val rank = when (event) {
            "avatar.tap", "game.start", "game.victory", "game.defeat" -> 4
            "chat.reply", "companion.reply", "chat.error", "chat.interrupt" -> 3
            "chat.wait" -> 1
            else -> 2
        }
        val index = player.actions.clips.indexOfFirst { it.id == rule.action }
        val clip = player.actions.clips[index]
        val start = Runnable {
            val now = SystemClock.elapsedRealtime()
            if (!isAttachedToWindow || !player.running || now < (until[clip.id] ?: 0L) ||
                (now < busyUntil && priority > rank)) return@Runnable
            cancelAction()
            priority = rank
            busyUntil = now + clip.duration
            until[clip.id] = now + rule.cooldown
            player.playClip(index)
            Log.i(TAG,"event=$event action=${clip.id} duration=${clip.duration}")
            animation = ValueAnimator.ofInt(0,clip.duration).apply {
                duration = clip.duration.toLong()
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener {
                    if (player.external) invalidate()
                    val ms = it.animatedValue as Int
                    // Keep motion inside the game-provided zone. Skeletal
                    // animation continues, without a second view transform.
                    if (docking.isNotEmpty()) {
                        player.pivotX = 0f
                        player.pivotY = 0f
                        player.rotation = 0f
                        place()
                        return@addUpdateListener
                    }
                    val scale = clip.sample("scale",ms,1f)
                    val w = player.width * zoom
                    val h = player.height * zoom
                    player.pivotX = player.width / 2f
                    player.pivotY = player.height / 2f
                    player.scaleX = zoom * scale
                    player.scaleY = zoom * scale
                    player.rotation = clip.sample("rotation",ms,0f)
                    player.translationX = fx*rangeX() + w*clip.sample("x",ms,0f) + (w-player.width)/2
                    player.translationY = fy*rangeY() + h*clip.sample("y",ms,0f) + (h-player.height)/2
                    if (ms == clip.duration) {
                        player.pivotX = 0f
                        player.pivotY = 0f
                        place()
                    }
                }
                start()
            }
        }
        pending?.let { removeCallbacks(it) }
        if (rule.delay == 0) start.run() else {
            pending = start
            postDelayed(start,rule.delay.toLong())
        }
        return true
    }

    fun reset(){
        freelyPlaced = false
        cancelAction()
        fx = binding.defaults.x
        fy = binding.defaults.y
        resize(initialSize)
        save()
    }
    private fun save(){
        prefs.edit().putBoolean("$scene.free", freelyPlaced).putFloat("$scene.size",zoom).putFloat("$scene.x",fx).putFloat("$scene.y",fy).apply()
    }
    var doubleTap: (() -> Boolean)? = null
    private var tapTime=0L
    private var tapX=0f
    private var tapY=0f
    private val singleTap=Runnable {
        tapTime=0L
        if(!event("avatar.tap")) player.nod=true
    }
    private fun cancelTap() {
        removeCallbacks(singleTap)
        tapTime=0L
    }
    private fun tap(ev: MotionEvent) {
        val timeout=ViewConfiguration.getDoubleTapTimeout().toLong()
        val second=tapTime>0 && ev.downTime-tapTime in 0L..timeout &&
            hypot(ev.x-tapX,ev.y-tapY)<=ViewConfiguration.get(context).scaledDoubleTapSlop
        cancelTap()
        if(second && doubleTap?.invoke()==true) return
        if(doubleTap==null) {
            singleTap.run()
            return
        }
        // Keep the avatar still until we know this isn't the start of a double tap.
        tapTime=ev.eventTime
        tapX=ev.x
        tapY=ev.y
        postDelayed(singleTap,timeout)
    }
    // Decide ownership only on DOWN. Returning false lets the underlying page own the whole gesture.
    override fun dispatchTouchEvent(ev:MotionEvent):Boolean{
        if(ev.actionMasked==MotionEvent.ACTION_DOWN){
            val local = floatArrayOf(ev.x,ev.y)
            val inverse = android.graphics.Matrix()
            if (!player.matrix.invert(inverse)) return false
            inverse.mapPoints(local)
            if((player.visibility!=VISIBLE && !player.external) || !player.hit(local[0],local[1]))return false
            removeCallbacks(singleTap)
            cancelAction()
            dragging = docking.isNotEmpty()
            dx=ev.x-player.x
            dy=ev.y-player.y
            moved=false
            pinching=false
        }
        when(ev.actionMasked){
            MotionEvent.ACTION_POINTER_DOWN -> if(ev.pointerCount==2){
                pinching=true
                initialZoom=zoom
                span=distance(ev).coerceAtLeast(1f)
            }
            MotionEvent.ACTION_MOVE -> if(pinching && ev.pointerCount==2){
                resize(initialZoom*distance(ev)/span)
            } else if(!pinching){
                if(hypot(ev.x-dx-player.x,ev.y-dy-player.y)>ViewConfiguration.get(context).scaledTouchSlop)moved=true
                if(moved){
                    fx=((ev.x-dx)/max(1f,rangeX())).coerceIn(0f,1f)
                    fy=((ev.y-dy)/max(1f,rangeY())).coerceIn(0f,1f)
                    place()
                }
            }
            MotionEvent.ACTION_UP -> {
                if (moved && !pinching && !freelyPlaced) {
                    freelyPlaced = true
                    // A dock can temporarily shrink the model. Preserve its preferred
                    // zoom and keep the point under the finger fixed when undocking.
                    if (dragging) {
                        val ratio = zoom / player.scaleX.coerceAtLeast(.001f)
                        dragging = false
                        fx = ((ev.x - dx * ratio) / max(1f, rangeX())).coerceIn(0f, 1f)
                        fy = ((ev.y - dy * ratio) / max(1f, rangeY())).coerceIn(0f, 1f)
                        resize(zoom)
                    }
                }
                dragging = false
                place()
                if (!moved && !pinching) tap(ev) else cancelTap()
                save()
            }
            MotionEvent.ACTION_CANCEL -> { if (dragging) { dragging = false; place() }; cancelTap();save() }
        }
        return true
    }
}

internal class AvatarTexture(context:Context, private val binding: RoleAvatar = RoleAvatar(model(context))):TextureView(context),TextureView.SurfaceTextureListener {
    @Volatile private var amplitude = binding.defaults.motion
    @Volatile private var previewStart = 0L

    // Editor only. Retain the same GL surface when the user steps through values.
    fun previewMotion(value: Float, replay: Boolean = false) {
        if (!replay && previewStart != 0L && value == amplitude) return
        amplitude = value
        previewStart = SystemClock.elapsedRealtimeNanos()
    }

    @Volatile var speechPose: (() -> MouthPose)? = null
    @Volatile var mouth = 0f
        private set
    @Volatile var physics=true
    private val nextMotion = AtomicInteger(-1)
    private val nextExpression = AtomicInteger(-2)
    @Volatile var faces: Map<String,Int> = emptyMap()
        private set
    @Volatile var actions = AvatarActions.empty
        private set
    fun playClip(index: Int) { nextMotion.set(avatarMotions.size + index) }
    fun stopClip() {
        val neutral = avatarMotions.size + actions.clips.size
        nextMotion.updateAndGet { if (it in 0 until avatarMotions.size) it else neutral }
    }
    @Volatile var motionIndices = avatarMotions.keys.withIndex().associate { it.value to it.index }
        private set
    fun motion(name: String) { motionIndices[name]?.let { nextMotion.set(it) } }
    var nod: Boolean
        get() = nextMotion.get() == 0
        set(value) { if (value) motion("nod") }
    var expression: Int
        get() = nextExpression.get()
        set(value) { nextExpression.set(value) }
    @Volatile var lastMotion = -1
        private set
    @Volatile var activeExpression = -1
        private set
    @Volatile var frames=0
    @Volatile var failure:String?=null
    @Volatile var running=true
    var status:(String)->Unit={}
    @Volatile private var owner: Handler?=null
    private val probe=Bitmap.createBitmap(96,144,Bitmap.Config.ARGB_8888)
    init {isOpaque=false;surfaceTextureListener=this}
    private var externalTexture: SurfaceTexture? = null
    private var releaseEntry: (() -> Unit)? = null
    val external get() = externalTexture != null
    private var sampled = false
    private val main = Handler(android.os.Looper.getMainLooper())
    fun renderInto(texture: SurfaceTexture, release: () -> Unit) {
        visibility = INVISIBLE
        externalTexture = texture
        releaseEntry = release
        onSurfaceTextureAvailable(texture,480,720)
    }
    fun stopExternal() {
        val texture = externalTexture ?: return
        externalTexture = null
        onSurfaceTextureDestroyed(texture)
        releaseEntry?.invoke()
        releaseEntry = null
    }
    private fun sample(surface: Surface, texture: SurfaceTexture) {
        if (externalTexture !== texture || !surface.isValid) return
        val bitmap = Bitmap.createBitmap(96,144,Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(surface,bitmap,{ result ->
                if (externalTexture === texture) {
                    if (result == PixelCopy.SUCCESS) {
                        android.graphics.Canvas(probe).drawBitmap(bitmap,0f,0f,
                            android.graphics.Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC) })
                        sampled = true
                    }
                    main.postDelayed({ sample(surface,texture) },500)
                }
                bitmap.recycle()
            }, main)
        } catch (_: IllegalArgumentException) { bitmap.recycle() }
    }
    fun hit(px:Float,py:Float):Boolean{
        if((!isAvailable && !external) || px<0 || py<0 || px>=width || py>=height)return false
        val b=if (external) { if (!sampled) return false else probe } else getBitmap(probe)?:return false
        return b.getPixel((px*96/width).toInt().coerceIn(0,95),(py*144/height).toInt().coerceIn(0,143)).ushr(24)>36
    }
    private fun expressionBytes(file:File):ByteArray {
        val o=JSONObject(file.readText())
        val ps=o.getJSONArray("Parameters")
        for(i in 0 until ps.length()){
            val p=ps.getJSONObject(i)
            p.put("Value",p.getDouble("Value"))
        }
        return o.toString().toByteArray()
    }
    companion object {
        fun model(context: Context): File? {
            if (!android.os.Process.is64Bit() || "arm64-v8a" !in android.os.Build.SUPPORTED_ABIS) return null
            val installed = File(context.applicationContext.filesDir,"avatar/model.model3.json")
            if (installed.isFile) return installed
            if (BuildConfig.DEBUG) return File(context.applicationContext.filesDir,"avatar-p0/SlimeModel.model3.json").takeIf { it.isFile }
            return null
        }
    }
    override fun onSurfaceTextureAvailable(texture:SurfaceTexture,w:Int,h:Int){
        texture.setDefaultBufferSize(480,720)
        val surface=Surface(texture)
        val registered = external
        if (registered) main.postDelayed({ sample(surface,texture) },180)
        val thread=HandlerThread("PhubAvatar").apply{start()}
        val handler=Handler(thread.looper)
        frames=0
        lastMotion = -1
        activeExpression = -1
        owner=handler
        failure=null
        var handle=0L
        var previous=0L
        var started=0L
        var renders=0
        var cost=0L
        val tick=object:Runnable{
            override fun run(){
                if(owner!==handler)return
                if(!running){previous=0;started=0;renders=0;cost=0;handler.postDelayed(this,100);return}
                val now=SystemClock.elapsedRealtimeNanos()
                if(started==0L)started=now
                val dt=if(previous==0L)1f/30 else ((now-previous)*1e-9f).coerceIn(0f,0.1f)
                previous=now
                val face = nextExpression.getAndSet(-2)
                val move = nextMotion.getAndSet(-1)
                val pose = speechPose?.invoke() ?: MouthPose.rest
                val level = pose.open
                val target = if (level == 0f) 0f else mouth + (level - mouth) * 0.85f
                val start = previewStart
                val preview = if (start == 0L) 0f else ((now-start)*1e-9f/1.6f).coerceIn(0f,1f)
                val rendered = Rig.renderFrame(handle,dt,face,move,physics,target,pose.form,amplitude,preview)
                if (rendered.isNaN()) {
                    failure="GL frame"
                    post{if(owner===handler)status("渲染暂停")}
                    return
                }
                mouth = rendered
                if (move >= 0) lastMotion = move
                if (face != -2) activeExpression = face
                val elapsed=SystemClock.elapsedRealtimeNanos()-now
                frames++; renders++; cost+=elapsed
                if (frames == 1) post { if (owner === handler) status("ready") }
                if(now-started>=2_000_000_000L){
                    val fps=(renders-1)*1e9/(now-started)
                    val info="%.1f fps  ·  %.1f ms".format(fps,cost/1e6/renders)
                    post{if(owner===handler)status(info)}
                    Log.i(TAG,info)
                    started=0;renders=0;cost=0
                }
                handler.postDelayed(this,((33_333_333-elapsed)/1_000_000).coerceAtLeast(1))
            }
        }
        handler.post {
            try{
                val manifest = checkNotNull(binding.manifest)
                val dir = checkNotNull(manifest.parentFile).canonicalFile
                val ref = JSONObject(manifest.readText()).getJSONObject("FileReferences")
                fun file(name: String) = File(dir,name).canonicalFile.also {
                    require(it.path.startsWith(dir.path + "/") && it.isFile && it.length() in 1..33554432)
                }
                val list = ref.optJSONArray("Expressions")
                val names = if (BuildConfig.DEBUG && manifest == File(context.applicationContext.filesDir,"avatar-p0/SlimeModel.model3.json")) {
                    listOf("ExclaimationMark","Disgust","ShowCheese","Shadow").map { "$it.exp3.json" }
                } else (0 until minOf(list?.length() ?: 0,MAX_AVATAR_EXPRESSIONS)).map { list!!.getJSONObject(it).getString("File") }
                val aliases = listOf("surprised","disgust","cheese","shadow")
                faces = buildMap {
                    names.indices.forEach { i ->
                        val raw = list?.getJSONObject(i)?.optString("Name") ?: aliases.getOrNull(i).orEmpty()
                        val label = when (raw.lowercase()) {
                            "exclaimationmark", "exclamationmark" -> "surprised"
                            "disgust", "shadow" -> raw.lowercase()
                            "showcheese" -> "cheese"
                            else -> raw.replace(Regex("[^A-Za-z0-9_一-龥-]"),"_").take(40)
                        }
                        val valid = label.isNotBlank() && label !in setOf("neutral","none") && !containsKey(label)
                        put(if (valid) label else "face_${i+1}",i)
                    }
                }
                val expressions = names.map { expressionBytes(file(it)) }.toTypedArray()
                val physicsBytes = ref.optString("Physics").takeIf { it.isNotBlank() }?.let { file(it).readBytes() }
                val pages = ref.getJSONArray("Textures")
                require(pages.length() in 1..4)
                if (owner!==handler) return@post
                val moc = file(ref.getString("Moc")).readBytes()
                val custom = File(dir,"phub/actions.json")
                actions = when {
                    custom.isFile -> AvatarActions.parse(custom.readText(),File(dir,"phub/triggers.json").takeIf { it.isFile }?.readText(),binding.defaults.motion)
                    HostServicePolicy.sha256Hex(moc) == "edd79490147c4920d16dc7c80dffe3fc998db0e599c9024c884fd9d4e1041f9b" -> {
                        fun asset(name: String) = context.assets.open("aqi/$name.json").bufferedReader().use { it.readText() }
                        AvatarActions.parse(asset("actions"),asset("triggers"),binding.defaults.motion)
                    }
                    else -> AvatarActions.empty
                }
                val localMotions = actions.clips.map { it.motion } + if (actions.clips.isEmpty()) emptyList()
                    else listOf(clip("X","0,0.32,0,0,0.65,0,0,1.1,0","0,0.4,0,0,0.73,0,0,1.18,0"))
                val native = modelMotions(ref)
                val files = native.values.distinct()
                val offset = avatarMotions.size + localMotions.size
                motionIndices = avatarMotions.keys.withIndex().associate { it.value to it.index } +
                    native.mapValues { offset + files.indexOf(it.value) }
                handle=Rig.open(surface,moc,physicsBytes ?: byteArrayOf(),(avatarMotions.values.map { bytes ->
                    if (binding.defaults.motion == 1f) return@map bytes
                    val clip = JSONObject(bytes.decodeToString())
                    val curves = clip.getJSONArray("Curves")
                    repeat(curves.length()) { i ->
                        val points = curves.getJSONObject(i).getJSONArray("Segments")
                        for (j in 4 until points.length() step 3) points.put(j,points.getDouble(j)*binding.defaults.motion)
                    }
                    clip.toString().toByteArray()
                } + localMotions + files.map { file(it).readBytes() }).toTypedArray(),expressions)
                check(handle!=0L){"model or EGL"}
                for(i in 0 until pages.length()){
                    if (owner!==handler) return@post
                    val path = file(pages.getString(i)).path
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(path,options)
                    require(options.outWidth in 1..8192 && options.outHeight in 1..8192)
                    options.inJustDecodeBounds = false
                    options.inSampleSize = 1
                    while (max(options.outWidth,options.outHeight) > 2048*options.inSampleSize)
                        options.inSampleSize *= 2
                    options.inPreferredConfig = Bitmap.Config.ARGB_8888
                    val bitmap = checkNotNull(BitmapFactory.decodeFile(path,options))
                    try{check(Rig.upload(handle,i,bitmap)!=0L)}finally{bitmap.recycle()}
                }
                handler.post(tick)
            }catch(t:Throwable){
                failure=t.javaClass.simpleName
                Log.e(TAG,"loading failed",t)
                post{if(owner===handler)status("未加载 · 请检查本机模型")}
            }
        }
        cleanup={
            handler.post{
                handler.removeCallbacksAndMessages(null)
                if(handle!=0L)Rig.close(handle)
                surface.release()
                if (!registered) texture.release()
                thread.quitSafely()
            }
        }
    }
    private var cleanup:()->Unit={}
    override fun onSurfaceTextureDestroyed(texture:SurfaceTexture):Boolean{
        owner=null
        cleanup()
        cleanup={}
        return false
    }
    override fun onSurfaceTextureSizeChanged(texture:SurfaceTexture,w:Int,h:Int){texture.setDefaultBufferSize(480,720)}
    override fun onSurfaceTextureUpdated(texture:SurfaceTexture){}
}
