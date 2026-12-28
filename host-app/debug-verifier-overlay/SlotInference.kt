package __PACKAGE__

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Model files and the native engine are opened only by the main process. */
internal object SlotInference {
    private const val TOKEN = 1
    private const val DONE = 2
    private const val FAILED = 3
    private val worker = Executors.newSingleThreadExecutor()
    private val replies by lazy { HandlerThread("mini-model-results").apply { start() } }

    fun run(file: File, request: ChatRequest, limit: Int, tokens: (Int) -> Unit): String {
        check(Looper.myLooper() != Looper.getMainLooper())
        if (request.call?.isCancelled == true) throw HostChatCancelledException()
        val app = SlotProcess.app
        val params = Bundle().apply {
            putString("model",file.nameWithoutExtension)
            putString("prompt",request.prompt)
            putString("scenario",request.scenario)
            putStringArrayList("messages",ArrayList(request.messages.flatMap { listOf(it.role,it.content) }))
            putStringArrayList("experiences",ArrayList(request.experiences))
            putString("task",request.gameTask?.name)
            putInt("limit",limit)
            putInt("choiceCount", request.choiceCount)
            putBoolean("stream",request.delta != null)
            request.image?.invoke()?.let { image ->
                val out = ByteArrayOutputStream()
                check(image.compress(Bitmap.CompressFormat.PNG,100,out))
                putByteArray("image",out.toByteArray())
            }
        }
        val events = LinkedBlockingQueue<Pair<Int,Bundle>>()
        val receiver = Messenger(Handler(replies.looper) { msg ->
            if (msg.sendingUid == Process.myUid()) events.offer(msg.what to msg.data)
            true
        })
        val packet = params.pack(app).apply { putBinder("reply",receiver.binder) }
        val control = try {
            app.contentResolver.call(app.miniHostUri(),"infer",null,packet)?.getBinder("cancel")
                ?: throw unavailableGameModel()
        } finally {
            @Suppress("DEPRECATION")
            packet.getParcelable<ParcelFileDescriptor>("file")?.close()
        }
        val deadline = SystemClock.elapsedRealtime() + 180000
        try {
            while (control.isBinderAlive && SystemClock.elapsedRealtime() < deadline) {
                if (request.call?.isCancelled == true) throw HostChatCancelledException()
                val (kind,body) = events.poll(100,TimeUnit.MILLISECONDS) ?: continue
                val text = body.getString("text").orEmpty()
                when (kind) {
                    TOKEN -> request.delta?.invoke(text)
                    DONE -> { tokens(body.getInt("tokens")); return text }
                    FAILED -> if (text == "budget_exceeded") throw localPromptOverflow() else throw unavailableGameModel()
                }
            }
            throw unavailableGameModel()
        } finally {
            runCatching { Messenger(control).send(Message.obtain()) }
        }
    }

    fun accept(context: Context, packet: Bundle): Bundle {
        val reply = Messenger(requireNotNull(packet.getBinder("reply")))
        val input = packet.unpack()
        val call = HostChatCall()
        val death = IBinder.DeathRecipient { call.cancel() }
        reply.binder.linkToDeath(death,0)
        val cancel = Messenger(Handler(Looper.getMainLooper()) { m ->
            if (m.sendingUid == Process.myUid()) call.cancel()
            true
        })
        fun send(kind: Int, text: String, tokens: Int = 0) {
            reply.send(Message.obtain().apply {
                what = kind
                data = Bundle().apply { putString("text",text); putInt("tokens",tokens) }
            })
        }
        worker.execute {
            var bitmap: Bitmap? = null
            try {
                if (call.isCancelled) return@execute
                val model = LocalFiles.models.firstOrNull { it.name == input.getString("model") } ?: throw unavailableGameModel()
                val file = model.file(context)
                check(model.verified(file))
                val image = input.getByteArray("image")?.let { bytes ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
                    require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096)
                    checkNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
                }
                bitmap = image
                val projector = if (image != null) requireNotNull(model.projector).let {
                    it.file(context).also { path -> check(it.verified(path)) }
                } else null
                val messages = requireNotNull(input.getStringArrayList("messages")).chunked(2)
                    .map { HostChatMessagePayload(it[0],it[1]) }
                val request = ChatRequest(input.getString("prompt").orEmpty(), input.getString("scenario").orEmpty(),
                    messages,input.getStringArrayList("experiences").orEmpty(),call,
                    if (input.getBoolean("stream")) ({ piece -> send(TOKEN,piece) }) else null,
                    if (image == null) null else ({ image }),input.getString("task")?.let(PromptTask::valueOf),
                    input.getInt("choiceCount"))
                var count = 0
                val answer = LocalEngine.run(file,request,input.getInt("limit").coerceIn(1,512),projector) { count = it }
                if (!call.isCancelled) send(DONE,answer,count)
            } catch (e: Exception) {
                runCatching { send(FAILED,(e as? HostAgentTurnException)?.code.orEmpty()) }
            } finally {
                bitmap?.recycle()
                runCatching { reply.binder.unlinkToDeath(death,0) }
            }
        }
        return Bundle().apply { putBinder("cancel",cancel.binder) }
    }
}
