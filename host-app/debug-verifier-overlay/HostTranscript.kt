package __PACKAGE__

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import dev.irisui.core.IrisTheme
import dev.irisui.inputs.IrisLoadingSpinner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import dev.ai.elements.ui.chat.MessageItem
import dev.ai.elements.core.model.FilePart
import dev.ai.elements.ui.chat.FileLoader
import dev.ai.elements.ui.chat.LocalFileLoader
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.ai.elements.core.model.Message
import dev.ai.elements.core.model.TextPart
import dev.ai.elements.core.model.Role
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.round
import dev.irisui.popups.IrisPopupMenuBox
import androidx.compose.ui.platform.testTag
import dev.ai.elements.ui.markdown.MarkdownContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private val ReplyInset = 16.dp
private val MessageSpacing = 6.dp

@Composable
internal fun TypingDots() {
    val label = tr(R.string.host_reply_pending)
    val color = IrisTheme.colors.accent
    val phase by rememberInfiniteTransition(label = "Typing").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
        label = "Dot wave",
    )
    Canvas(
        Modifier.padding(horizontal = ReplyInset, vertical = MessageSpacing)
            .size(30.dp, 24.dp)
            .semantics { contentDescription = label },
    ) {
        val radius = 3.dp.toPx()
        repeat(3) { index ->
            // Stagger the hops and leave a short rest between waves.
            val t = ((phase - index * .15f) / .42f).coerceIn(0f, 1f)
            val hop = 4f * t * (1f - t)
            drawCircle(
                color = color,
                radius = radius,
                center = Offset(radius + index * 12.dp.toPx(), center.y + 2.dp.toPx() - hop * 6.dp.toPx()),
                alpha = .55f + .45f * hop,
            )
        }
    }
}

internal data class TranscriptState(
    val owner: ThreadKey,
    val name: String,
    val greeting: String,
    val history: List<HostChatMessage>,
    val pending: HostChatMessage?,
    val loading: Boolean,
    val error: String?,
    val readOnly: Boolean,
    val interrupted: Boolean,
)

@Composable
internal fun Transcript(
    state: TranscriptState,
    stream: () -> String,
    scrollRequest: Int,
    retry: () -> Unit,
    actions: @Composable (HostChatMessage) -> Unit,
) = key(state.owner) {
    val context = LocalContext.current.applicationContext
    val owner = state.owner
    val loader = remember(context, owner) {
        FileLoader { url -> withContext(Dispatchers.IO) { HostChatStore.get(context).image(owner, url) } }
    }
    CompositionLocalProvider(LocalFileLoader provides loader) {
        TranscriptList(state, stream, scrollRequest, retry, actions)
    }
}

@Composable
private fun TranscriptList(
    state: TranscriptState,
    stream: () -> String,
    scrollRequest: Int,
    retry: () -> Unit,
    actions: @Composable (HostChatMessage) -> Unit,
) {
    // Keep the newest row anchored during streaming without stealing scroll from a reader.
    val list = rememberLazyListState()
    val history = remember(state.history) { state.history.asReversed() }
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(scrollRequest) { list.scrollToItem(0) }
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize().background(IrisTheme.colors.background),
        reverseLayout = true,
        verticalArrangement = Arrangement.Top,
        contentPadding = PaddingValues(vertical = 10.dp),
    ) {
        if (state.pending != null || state.interrupted) {
            item("reply") {
                val text = stream()
                if (text.isEmpty()) TypingDots()
                else ChatRow(HostChatMessage("assistant", text, 0L),
                    if (state.interrupted) actions else null, state.interrupted, streaming = !state.interrupted)
            }
        }
        state.pending?.let { pending ->
            item("draft") {
                ChatRow(pending, actions)
            }
        }
        items(history, key = { it.rowId }) { message ->
            ChatRow(message, actions)
        }
        if (state.loading) item("loading") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IrisLoadingSpinner(size = 20.dp)
                Text(tr(R.string.host_loading_chat), color = colors.onSurfaceVariant)
            }
        }
        state.error?.let { error ->
            item("error") {
                dev.irisui.buttons.IrisTextButton(tr(R.string.host_retry_chat, error), retry, color = colors.error)
            }
        }
        if (state.greeting.isNotBlank()) {
            item("greeting") {
                key(state.greeting, state.pending != null) {
                    ChatRow(HostChatMessage("assistant", state.greeting, 0L), actions)
                }
            }
        } else if (!state.loading && state.error == null && history.isEmpty() && state.pending == null && !state.interrupted) {
            item("empty") {
                Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (state.readOnly) tr(R.string.host_history_empty) else tr(R.string.host_chat_start, state.name),
                        color = colors.onSurface, style = MaterialTheme.typography.titleMedium)
                    Text(if (state.readOnly) tr(R.string.host_chat_unavailable) else tr(R.string.host_local_messages),
                        color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

internal fun HostChatMessage.toElement(streaming: Boolean): Message {
    val id = "$role:$rowId"
    return Message(
        id = id,
        role = if (role == "user") Role.USER else Role.ASSISTANT,
        parts = buildList {
            imageUrl?.let { add(FilePart("$id:image", "image/jpeg", it)) }
            add(TextPart(id, content, isStreaming = streaming))
        },
        createdAt = createdAt,
    )
}

@Composable
internal fun ChatRow(
    message: HostChatMessage,
    actions: (@Composable (HostChatMessage) -> Unit)? = null,
    interrupted: Boolean = false,
    streaming: Boolean = false,
) {
    val element = remember(message, streaming) { message.toElement(streaming) }
    val content: @Composable () -> Unit = {
        if (streaming || message.role == "user") {
            MessageItem(element)
        } else {
            MarkdownContent(message.content, Modifier.fillMaxWidth().padding(horizontal = ReplyInset).testTag("assistant-message"))
        }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = MessageSpacing)) {
        if (actions == null) {
            content()
        } else {
            var expanded by remember(message) { mutableStateOf(false) }
            var anchor by remember(message) { mutableStateOf(Offset.Zero) }
            val label = tr(R.string.host_message_actions)
            Box(Modifier.semantics {
                onLongClick(label) { expanded = true; true }
            }.pointerInput(message) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val press = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                    anchor = press.position
                    expanded = true
                    do {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                }
            }) {
                content()
                IrisPopupMenuBox(expanded, { expanded = false },
                    modifier = Modifier.offset { anchor.round() }.size(1.dp),
                    menu = { actions(message) }, anchor = {})
            }
        }
        if (interrupted) Text(tr(R.string.host_reply_interrupted), color = MaterialTheme.colorScheme.error)
    }
}
