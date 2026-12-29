package __PACKAGE__

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.compose.ui.platform.ComposeView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import dev.irisui.buttons.IrisTextButton
import dev.irisui.core.IrisText
import dev.irisui.core.IrisTheme

/** A session-owned timeline. It shares presentation with private chat, never its store or role. */
internal class WatchChatDrawer(
    private val owner: Activity,
    private val roleName: () -> String,
    private val stop: () -> Unit,
    private val send: (String) -> Unit,
) {
    private data class Line(val message: HostChatMessage, val bulletLabel: String?)
    private val lines = mutableStateListOf<Line>()
    private var nextId = 0L
    private var sheet: ComponentDialog? = null
    private var draft by mutableStateOf("")
    var generating by mutableStateOf(false)
    var partial by mutableStateOf("")
    val visible get() = sheet?.isShowing == true

    fun add(author: WatchParticipant, text: String, bullet: Boolean) {
        val role = if (author.id == "user") "user" else "assistant"
        val message = HostChatMessage(role, text, System.currentTimeMillis(), ++nextId)
        lines.add(0, Line(message, if (bullet) "${author.name} · 弹幕" else null))
        if (lines.size > 60) lines.removeAt(lines.lastIndex)
    }

    fun appendPartial(chunk: String) {
        partial = (partial + chunk).take(400)
    }

    fun dismiss() { sheet?.dismiss() }

    fun clear() {
        dismiss()
        draft = ""
        forgetMessages()
    }

    fun forgetMessages() {
        partial = ""
        generating = false
        lines.clear()
    }

    fun show() {
        if (visible || owner.isFinishing || owner.isDestroyed) return
        val theme = HostTheme(owner)
        val dialog = ComponentDialog(owner, if (theme.night) android.R.style.Theme_Material_NoActionBar
            else android.R.style.Theme_Material_Light_NoActionBar)
        sheet = dialog
        dialog.setContentView(ComposeView(dialog.context).apply {
            setContent {
                PhubTheme(theme) {
                    ChatElementsTheme { Drawer(dialog::dismiss) }
                }
            }
        })
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener { if (sheet === dialog) sheet = null }
        val window = checkNotNull(dialog.window)
        window.setGravity(Gravity.END)
        window.setDimAmount(.22f)
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        window.setBackgroundDrawable(ColorDrawable(theme.surface))
        WindowCompat.setDecorFitsSystemWindows(window, false)
        dialog.show()
        window.setLayout(minOf(theme.dp(420), owner.resources.displayMetrics.widthPixels), -1)
    }

    @Composable
    private fun Drawer(close: () -> Unit) {
        var scrollRequest by remember { mutableIntStateOf(0) }
        val list = rememberLazyListState()
        LaunchedEffect(scrollRequest) { list.scrollToItem(0) }
        val colors = IrisTheme.colors
        Column(Modifier.fillMaxSize().background(colors.background)
            .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))) {
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp).heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IrisText("和${roleName()}聊天", Modifier.weight(1f), style = IrisTheme.typography.headline)
                IrisTextButton("收起", close)
            }
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 14.dp),
                reverseLayout = true,
                verticalArrangement = Arrangement.Top,
                contentPadding = PaddingValues(vertical = 10.dp),
            ) {
                if (generating) item("reply") {
                    // Page tool calls and control markers must not flash in the chat.
                    val text = partial.trimStart()
                    if (text.isEmpty() || text.startsWith("{") || "SILENT".startsWith(text) ||
                        "【弹幕】".startsWith(text) || text.startsWith("【弹幕】")) TypingDots()
                    else ChatRow(HostChatMessage("assistant", text, 0), streaming = true)
                }
                items(lines, key = { it.message.rowId }) { line ->
                    line.bulletLabel?.let { label ->
                        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            contentAlignment = if (line.message.role == "user") Alignment.CenterEnd else Alignment.CenterStart) {
                            IrisText(label, style = IrisTheme.typography.caption, color = colors.contentSecondary)
                        }
                    }
                    ChatRow(line.message)
                }
                if (lines.isEmpty() && !generating) item("empty") {
                    IrisText("聊聊想看的影片，或问问刚才的剧情。\n关闭陪看后，本次聊天记录会清空。",
                        Modifier.padding(horizontal = 6.dp), style = IrisTheme.typography.bodySmall, color = colors.contentSecondary)
                }
            }
            ChatComposer(
                value = draft,
                onValueChange = { draft = it.take(400) },
                onSubmit = {
                    val text = draft.trim()
                    if (!generating && text.isNotEmpty()) {
                        draft = ""
                        scrollRequest++
                        send(text)
                    }
                },
                onStop = stop,
                busy = generating,
                placeholder = "和${roleName()}聊聊…",
                onFocus = { scrollRequest++ },
            )
        }
    }
}
