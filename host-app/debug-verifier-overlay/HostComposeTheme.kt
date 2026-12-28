package __PACKAGE__

import android.view.View
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.runtime.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.sp
import dev.irisui.core.IrisTheme
import dev.irisui.core.irisDarkColors
import dev.irisui.core.irisLightColors
import dev.irisui.content.IrisCard
import dev.irisui.effects.*
import kotlin.math.roundToInt
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/** Native sheets, Lynx chrome and Compose surfaces share the same day/night resources. */
@Composable
internal fun PhubTheme(theme: HostTheme, content: @Composable () -> Unit) {
    val base = if (theme.night) darkColorScheme() else lightColorScheme()
    val palette = base.copy(
        primary = Color(theme.accent),
        onPrimary = Color(theme.surface),
        primaryContainer = Color(theme.accent).copy(alpha = .14f).compositeOver(Color(theme.surface)),
        onPrimaryContainer = Color(theme.onSurface),
        surface = Color(theme.surface),
        background = Color(theme.surface),
        surfaceVariant = Color(theme.surfaceContainer),
        onSurface = Color(theme.onSurface),
        onBackground = Color(theme.onSurface),
        onSurfaceVariant = Color(theme.onSurfaceVariant),
        outline = Color(theme.outline),
        error = Color(theme.error),
    )
    val iris = remember(palette) {
        val dark = theme.night
        (if (dark) irisDarkColors() else irisLightColors()).copy(
            background = Color(theme.pageBackground),
            surface = if (dark) palette.surfaceVariant else palette.surface,
            field = if (dark) Color(0xff292b32) else palette.surfaceVariant,
            content = palette.onSurface,
            contentSecondary = palette.onSurfaceVariant,
            contentTertiary = palette.onSurfaceVariant,
            accent = palette.primary,
            onAccent = palette.onPrimary,
            destructive = palette.error,
        )
    }
    MaterialTheme(colorScheme = palette) {
        IrisTheme(darkTheme = theme.night, colors = iris) {
            CompositionLocalProvider(
                LocalContentColor provides palette.onSurface,
                LocalOverscrollFactory provides IrisOverscrollFactory,
                LocalColorOSHaptics provides rememberColorOSHaptics(),
                content = content,
            )
        }
    }
}
