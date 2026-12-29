package __PACKAGE__

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** Native full-screen pages share the same inset policy as the Compose route host. */
internal fun Window.protectHostContent(content: View, onGestureInset: ((Int) -> Unit)? = null) {
    WindowCompat.setDecorFitsSystemWindows(this, false)
    ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
        val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
        val gestures = insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())
        // A miniapp paints its own background and can inset just its interactive controls.
        val required = maxOf(safe.bottom, gestures.bottom)
        val bottom = if (onGestureInset == null) required else {
            insets.getInsets(WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout()).bottom
        }
        view.setPadding(safe.left, safe.top, safe.right, bottom)
        onGestureInset?.invoke(required - bottom)
        insets
    }
}

/** Shared palette and control metrics for the phone shell and trusted miniapp chrome. */
internal class HostTheme(private val activity: Activity) {
    val night: Boolean =
        (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun color(id: Int) = androidx.core.content.ContextCompat.getColor(activity, id)
    val surface = color(R.color.host_surface)
    val pageBackground = if (night) surface else 0xfff2f2f6.toInt()
    val onSurface = color(R.color.host_on_surface)
    val onSurfaceVariant = color(R.color.host_on_surface_variant).let { muted ->
        if (night) ColorUtils.blendARGB(muted, onSurface, .22f) else muted
    }
    val surfaceContainer = color(R.color.host_surface_container)
    val outline = color(R.color.host_outline)
    val accent = if (android.os.Build.VERSION.SDK_INT >= 31)
        color(if (night) android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
    else color(R.color.host_accent)
    val error = color(R.color.host_error)
    private val primaryGradient = intArrayOf(color(R.color.host_primary_0), color(R.color.host_primary_1), color(R.color.host_primary_2))

    fun dp(value: Int): Int = dp(value.toFloat())

    fun dp(value: Float): Int =
        (activity.resources.displayMetrics.density * value + 0.5f).toInt()

    fun text(
        sizeSp: Float,
        color: Int = onSurface,
        medium: Boolean = false,
        bold: Boolean = false,
    ): TextView = TextView(activity).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        includeFontPadding = false
        when {
            bold -> setTypeface(Typeface.create(typeface, Typeface.BOLD))
            medium -> setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        }
    }

    fun title(label: String): TextView = text(26f, onSurface, bold = true).apply {
        text = label
        letterSpacing = -0.025f
        ViewCompat.setAccessibilityHeading(this, true)
    }

    fun sectionTitle(label: String): TextView = text(17f, onSurface, bold = true).apply {
        text = label
        ViewCompat.setAccessibilityHeading(this, true)
    }

    fun body(label: String): TextView = text(16f, onSurface).apply {
        text = label
        setLineSpacing(0f, 1.15f)
    }

    fun caption(label: String): TextView = text(13f, onSurfaceVariant).apply {
        text = label
        setLineSpacing(0f, 1.12f)
    }

    fun fieldLabel(label: String): TextView = text(13f, onSurfaceVariant, medium = true).apply {
        text = label
    }

    fun input(hint: String, inputType: Int): EditText = EditText(activity).apply {
        this.hint = hint
        this.inputType = inputType
        isSaveEnabled = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        setTextColor(onSurface)
        setHintTextColor(onSurfaceVariant)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        highlightColor = withAlpha(accent, 0.22f)
        minHeight = dp(52)
        setSingleLine(true)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = rounded(surfaceContainer, 10f, outline)
    }

    fun button(label: String, primary: Boolean = false): Button {
        val content = if (primary) {
            GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, primaryGradient).apply {
                cornerRadius = dp(9).toFloat()
            }
        } else {
            rounded(surfaceContainer, 9f)
        }
        return Button(activity).apply {
            text = label
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(18), 0, dp(18), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(buttonInk(if (primary) Color.WHITE else onSurface))
            background = if (primary) {
                RippleDrawable(ColorStateList.valueOf(withAlpha(Color.BLACK, 0.12f)), content, null)
            } else {
                ripple(content, 0.12f)
            }
            stateListAnimator = null
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    fun textButton(label: String, color: Int = accent): Button =
        Button(activity).apply {
            text = label
            isAllCaps = false
            background = ripple(rounded(Color.TRANSPARENT, 9f), 0.12f)
            setTextColor(buttonInk(color))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            minHeight = dp(48)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), 0, dp(12), 0)
            stateListAnimator = null
        }

    fun listSurface() = rounded(surface, 18f, outline)

    fun card(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(surfaceContainer, 14f)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    fun divider(topMarginDp: Int = 0) = View(activity).apply {
        setBackgroundColor(outline)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(topMarginDp)
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    @Suppress("DEPRECATION")
    fun applySystemBars(root: View, window: Window = activity.window, background: Int = surface) {
        // Views and Compose already draw with the app-selected palette.
        if (Build.VERSION.SDK_INT >= 29) root.isForceDarkAllowed = false
        // Match the decor behind transparent bars and the inset areas on older Android versions.
        window.setBackgroundDrawable(ColorDrawable(background))
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
    }

    fun monogram(size: Int) = text(if (size >= 60) 27f else 17f, bold = true).apply {
        gravity = Gravity.CENTER
        background = rounded(surfaceContainer, size / 2f, outline)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun iconButton(label: String, kind: HostTabIconKind) = FrameLayout(activity).apply {
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        contentDescription = label
        isFocusable = true
        background = ripple(rounded(Color.TRANSPARENT, 24f), 0.12f)
        addView(HostTabIcon(activity, kind).apply {
            tintColor = onSurface
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
    }

    fun rounded(
        fill: Int,
        radiusDp: Float,
        strokeColor: Int? = null,
        strokeWidthDp: Float = 1f,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
        if (strokeColor != null) setStroke(dp(strokeWidthDp).coerceAtLeast(1), strokeColor)
    }

    fun ripple(content: Drawable?, alpha: Float): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(withAlpha(onSurface, alpha)), content,
            if (content == null) ColorDrawable(Color.WHITE) else null,
        )

    fun withAlpha(color: Int, alpha: Float): Int = ColorUtils.setAlphaComponent(
        color,
        (Color.alpha(color) * alpha.coerceIn(0f, 1f)).toInt().coerceIn(0, 255),
    )

    fun compactShortcut(row: LinearLayout, label: String, icon: View, open: () -> Unit): LinearLayout {
        val shortcut = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = ripple(rounded(Color.TRANSPARENT, 12f), 0.12f)
            isFocusable = true
            contentDescription = label
            setOnClickListener { open() }
        }
        shortcut.addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)))
        val name = caption(label).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addRow(shortcut, name, 4)
        row.addView(shortcut, LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT))
        return shortcut
    }

    fun addRow(parent: LinearLayout, view: View, topMarginDp: Int = 0) {
        parent.addView(
            view,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(topMarginDp) },
        )
    }

    private fun buttonInk(enabled: Int) = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(withAlpha(enabled, 0.56f), enabled),
    )
}

internal enum class HostTabIconKind { CHAT, MARKET, DEVICES, MINE, SCAN, ADD, REFRESH }

internal class HostTabIcon(
    context: Context,
    private val kind: HostTabIconKind,
) : View(context) {
    private val paint = hostGlyphPen(Color.GRAY)
    private val path = hostGlyphPath(kind)
    var filled = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var tintColor: Int = Color.GRAY
        set(value) {
            field = value
            paint.color = value
            invalidate()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (24 * resources.displayMetrics.density + 0.5f).toInt()
        setMeasuredDimension(
            resolveSize(size, widthMeasureSpec),
            resolveSize(size, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = width.coerceAtLeast(1) / 24f
        canvas.save()
        canvas.scale(scale, scale)
        paint.color = tintColor
        paint.style = Paint.Style.STROKE
        if (!filled) {
            canvas.drawPath(path, paint)
        } else {
            paint.style = Paint.Style.FILL
            when (kind) {
                HostTabIconKind.MARKET -> canvas.drawPath(path, paint)
                HostTabIconKind.CHAT -> {
                    canvas.drawPath(path, paint)
                    paint.color = context.getColor(R.color.host_surface)
                    canvas.drawRoundRect(7f, 8f, 17f, 10f, 1f, 1f, paint)
                    canvas.drawRoundRect(7f, 12f, 14f, 14f, 1f, 1f, paint)
                }
                HostTabIconKind.MINE -> {
                    canvas.drawCircle(12f, 12f, 10f, paint)
                    paint.color = context.getColor(R.color.host_surface)
                    canvas.drawCircle(12f, 9f, 3.2f, paint)
                    canvas.drawRoundRect(6.5f, 14f, 17.5f, 18f, 3f, 3f, paint)
                }
                HostTabIconKind.DEVICES -> {
                    canvas.drawRoundRect(3f, 1f, 21f, 23f, 7f, 7f, paint)
                    paint.color = context.getColor(R.color.host_surface)
                    paint.style = Paint.Style.STROKE
                    canvas.scale(.78f, .78f, 12f, 12f)
                    canvas.drawPath(path, paint)
                }
                HostTabIconKind.SCAN, HostTabIconKind.ADD, HostTabIconKind.REFRESH -> canvas.drawPath(path, paint)
            }
        }
        canvas.restore()
    }

}

private fun hostGlyphPen(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    this.color = color
    style = Paint.Style.STROKE
    strokeWidth = 1.8f
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
}

private fun hostGlyphPath(kind: HostTabIconKind) = Path().apply {
    when (kind) {
        HostTabIconKind.CHAT -> {
            moveTo(3f, 5f)
            lineTo(21f, 5f)
            lineTo(21f, 16f)
            lineTo(13f, 16f)
            lineTo(9f, 20f)
            lineTo(9f, 16f)
            lineTo(3f, 16f)
            close()
            moveTo(7f, 9.2f); lineTo(17f, 9.2f)
            moveTo(7f, 12.7f); lineTo(14f, 12.7f)
        }
        HostTabIconKind.MARKET -> {
            moveTo(3f, 10f)
            lineTo(12f, 3f)
            lineTo(21f, 10f)
            lineTo(21f, 20f)
            lineTo(15f, 20f)
            lineTo(15f, 14f)
            lineTo(9f, 14f)
            lineTo(9f, 20f)
            lineTo(3f, 20f)
            close()
        }
        HostTabIconKind.DEVICES -> {
            moveTo(12f, 2f)
            lineTo(19f, 7.5f)
            lineTo(5f, 18f)
            moveTo(12f, 2f)
            lineTo(12f, 22f)
            lineTo(19f, 16.5f)
            lineTo(5f, 6f)
        }
        HostTabIconKind.MINE -> {
            addCircle(12f, 12f, 9.4f, Path.Direction.CW)
            addCircle(12f, 9.5f, 2.7f, Path.Direction.CW)
            moveTo(6.8f, 18f)
            cubicTo(8f, 13.7f, 16f, 13.7f, 17.2f, 18f)
        }
        HostTabIconKind.ADD -> {
            moveTo(12f, 4f); lineTo(12f, 20f)
            moveTo(4f, 12f); lineTo(20f, 12f)
        }
        HostTabIconKind.REFRESH -> {
            addArc(3.5f, 3.5f, 20.5f, 20.5f, 15f, 312f)
            moveTo(19.2f, 2.5f); lineTo(19.2f, 7.5f); lineTo(14.2f, 7.5f)
        }
        HostTabIconKind.SCAN -> {
            moveTo(3f, 8f); lineTo(3f, 3f); lineTo(8f, 3f)
            moveTo(16f, 3f); lineTo(21f, 3f); lineTo(21f, 8f)
            moveTo(21f, 16f); lineTo(21f, 21f); lineTo(16f, 21f)
            moveTo(8f, 21f); lineTo(3f, 21f); lineTo(3f, 16f)
            moveTo(6f, 12f); lineTo(18f, 12f)
        }
    }
}

internal class HostTabView(
    context: Context,
    private val theme: HostTheme,
    val label: String,
    kind: HostTabIconKind,
) : LinearLayout(context) {
    private val icon = HostTabIcon(context, kind)
    private val iconHolder = FrameLayout(context).apply {
        addView(icon, FrameLayout.LayoutParams(theme.dp(24), theme.dp(24), Gravity.CENTER))
    }
    private val title = theme.text(11f, theme.onSurfaceVariant).apply {
        text = label
        gravity = Gravity.CENTER
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        minimumHeight = theme.dp(60)
        isClickable = true
        isFocusable = true
        setPadding(0, theme.dp(6), 0, theme.dp(6))
        contentDescription = label
        iconHolder.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        title.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(
            iconHolder,
            LayoutParams(theme.dp(48), theme.dp(28)).apply { gravity = Gravity.CENTER_HORIZONTAL },
        )
        addView(
            title,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = theme.dp(2)
            },
        )
        background = theme.ripple(null, 0.10f)
    }

    fun bindSelection(selected: Boolean) {
        isSelected = selected
        val color = if (selected) theme.accent else theme.onSurfaceVariant
        icon.tintColor = color
        title.setTextColor(color)
        title.setTypeface(
            Typeface.create(title.typeface, if (selected) Typeface.BOLD else Typeface.NORMAL),
        )
        contentDescription = if (selected) tr(R.string.host_selected_tab, label) else label
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            stateDescription = if (selected) tr(R.string.host_selection) else null
        }
    }
}
