package __PACKAGE__

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import dev.ai.elements.ui.chat.PromptInput
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import dev.ai.elements.ui.theme.AiElementSlot
import dev.ai.elements.ui.theme.AiElementStyles
import dev.ai.elements.ui.theme.AiElementsTheme
import dev.ai.elements.ui.theme.AiSurfaceStyle
import dev.ai.elements.ui.theme.ProvideAiElementStyle
import dev.irisui.core.IrisTheme
import java.io.ByteArrayOutputStream

@Composable
internal fun ChatElementsTheme(content: @Composable () -> Unit) {
    val colors = IrisTheme.colors
    val type = IrisTheme.typography
    // Iris field and page colors nearly coincide in light mode. Keep the library's
    // composer layout and give its surface an explicit boundary in both palettes.
    val style = remember(colors) {
        AiElementStyles.Plain.withSurface(
            AiElementSlot.Composer,
            AiSurfaceStyle(
                containerColor = if (colors.isDark) colors.field else colors.surface,
                contentColor = colors.content,
                supportingColor = colors.contentSecondary,
                accentColor = colors.accent,
                shape = RoundedCornerShape(28.dp),
                border = BorderStroke(1.dp, colors.contentSecondary.copy(alpha = if (colors.isDark) .54f else .68f)),
            ),
        )
    }
    AiElementsTheme(
        darkTheme = colors.isDark,
        dynamicColor = false,
        colorScheme = MaterialTheme.colorScheme.copy(
            primary = colors.accent, onPrimary = colors.onAccent,
            tertiary = colors.accent, onTertiary = colors.onAccent,
            surfaceContainerHigh = colors.field, surfaceContainerHighest = colors.surface,
            onSurface = colors.content, onSurfaceVariant = colors.contentSecondary,
        ),
        typography = MaterialTheme.typography.copy(bodyLarge = type.body, bodyMedium = type.bodySmall),
        shapes = MaterialTheme.shapes,
    ) { ProvideAiElementStyle(style, content) }
}

/** Only the in-game watch drawer uses this composer. The host chat is Flutter. */
@Composable
internal fun ChatComposer(
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onStop: () -> Unit,
    busy: Boolean,
    placeholder: String,
    onFocus: () -> Unit,
) {
    PromptInput(
        value = value, onValueChange = onValueChange, onSubmit = onSubmit,
        onStop = onStop, busy = busy, placeholder = placeholder,
        modifier = Modifier.widthIn(max = 800.dp).imePadding().padding(12.dp, 8.dp)
            .onFocusChanged { if (it.hasFocus) onFocus() },
    )
}

internal class ChatImage(val bitmap: Bitmap, val jpeg: ByteArray)

// Flutter receives the bounded JPEG. Leave room for Base64 and the prompt in the 512 KiB Rig frame.
internal fun loadChatImage(context: Context, uri: Uri, remote: Boolean = false): ChatImage =
    chatImage(readLocalImage(context, uri, if (remote) 1024 else 512))

internal fun chatImage(bitmap: Bitmap): ChatImage {
    val bytes = ByteArrayOutputStream()
    for (quality in listOf(85, 72, 55, 40, 25, 15)) {
        bytes.reset()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bytes))
        if (bytes.size() <= 256 * 1024) break
    }
    require(bytes.size() <= 256 * 1024)
    return ChatImage(bitmap, bytes.toByteArray())
}
