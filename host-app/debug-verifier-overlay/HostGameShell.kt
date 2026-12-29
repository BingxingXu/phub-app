package __PACKAGE__

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.widget.TextView
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

internal const val GAME_BAR_DP = 48
internal const val COMPANION_WIDTH_DP = 84

/** Contrast stays independent of the scene. Position also conveys state without color. */
private class CompanionIndicator(private val active: Boolean, density: Float) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    init { setBounds(0, 0, (26 * density).toInt(), (16 * density).toInt()) }
    override fun draw(canvas: android.graphics.Canvas) {
        val r = bounds.height() / 2f
        paint.color = if (active) 0xff8df5ce.toInt() else 0xff616977.toInt()
        canvas.drawRoundRect(android.graphics.RectF(bounds), r, r, paint)
        paint.color = if (active) 0xff095443.toInt() else Color.WHITE
        canvas.drawCircle(if (active) bounds.right - r else bounds.left + r, bounds.exactCenterY(), r * .71f, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

internal fun Activity.companionButton(open: () -> Unit) = TextView(this).apply {
    gravity = Gravity.CENTER
    setTextColor(Color.WHITE)
    setOnClickListener { open() }
    post { if (isAttachedToWindow) RuntimeOverlay.find(this@companionButton)?.companion(this) }
}

internal fun TextView.showCompanionState(active: Boolean, configuring: Boolean, available: Boolean = true) {
    val dp = resources.displayMetrics.density
    val fill = if (active) 0xf00b6557.toInt() else 0xd9202430.toInt()
    if (BuildConfig.RUNTIME_OVERLAY && (context as? Activity)?.let { RuntimeOverlay.find(it) } != null) {
        visibility = View.INVISIBLE
        isActivated = active
        isEnabled = !configuring && available
        return
    }
    text = if (configuring) "···" else "陪玩"
    textSize = 13f
    isActivated = active
    setCompoundDrawablesRelative(null, null, CompanionIndicator(active, dp), null)
    compoundDrawablePadding = (5 * dp).toInt()
    setPadding((10 * dp).toInt(), 0, (8 * dp).toInt(), 0)
    if (android.os.Build.VERSION.SDK_INT >= 26) setAutoSizeTextTypeUniformWithConfiguration(
        10, 13, 1, android.util.TypedValue.COMPLEX_UNIT_DIP)
    setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
    includeFontPadding = false
    isSingleLine = true
    contentDescription = if (active) "角色陪伴，已开启" else "角色陪伴"
    if (android.os.Build.VERSION.SDK_INT >= 30) stateDescription =
        if (configuring) "设置中" else if (active) "已开启" else "已关闭"
    isEnabled = !configuring && available
    alpha = if (available) 1f else .55f
    val capsule = GradientDrawable().apply {
        cornerRadius = 18 * dp
        setColor(fill)
        setStroke((dp * 1.25f).toInt().coerceAtLeast(1), if (active) 0xff93f5d1.toInt() else 0x99ffffff.toInt())
    }
    val inset = (dp * 8).toInt()
    background = RippleDrawable(android.content.res.ColorStateList.valueOf(0x33ffffff),
        android.graphics.drawable.InsetDrawable(capsule, 0, inset, 0, inset), null)
}

internal fun Activity.installGameViewport(page: FrameLayout, bottomInset: (Int) -> Unit = {}) =
    GameViewport(this, page).also {
        window.protectHostContent(it, bottomInset)
        setContentView(it)
        RuntimeOverlay.install(this as androidx.activity.ComponentActivity)
    }

internal fun Activity.mountGameAvatar(
    frame: FrameLayout, scene: String, owner: String, index: Int = -1, topInset: Int = 0,
): AvatarMount = AvatarMount(this, scene, RoleLibrary(this, owner).active()).also {
    it.activate(false)
    frame.addView(it, index, FrameLayout.LayoutParams(-1, -1).apply { topMargin = topInset })
}

/** Keep the host controls above the engine. Lynx can supply its own HUD underneath. */
internal fun Activity.gameBar(
    theme: HostTheme, more: () -> Unit, close: () -> Unit,
    dark: Boolean = true, background: Int = android.graphics.Color.TRANSPARENT,
    content: FrameLayout.() -> Unit = {},
) = FrameLayout(this).apply {
    setBackgroundColor(background)
    content()
    val ink = if (dark) 0xfffafafa.toInt() else 0xff171717.toInt()
    addView(hostActionCapsule(theme, HostAppKind.GAME, dark, ink, more, close),
        FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = theme.dp(8)
        })
}

// Reapply after returning from a dialog or when a native rendering surface takes focus.
internal fun Activity.gameSystemBars(root: View, showStatus: Boolean = false) {
    WindowCompat.getInsetsController(window, root).apply {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (showStatus) {
            isAppearanceLightStatusBars = false
            hide(WindowInsetsCompat.Type.navigationBars())
            show(WindowInsetsCompat.Type.statusBars())
        } else hide(WindowInsetsCompat.Type.systemBars())
    }
}

internal data class HostGameInfo(
    val name: String, val appId: String, val releaseId: String?, val buildId: String,
    val version: String?, val builtAt: String?, val publishedAt: String?, val development: Boolean,
    val bundled: Boolean = false,
)

/** One navigation stack. Moving between sheets must not resume the paused game. */
internal class HostGameMenu(
    private val activity: Activity,
    private val info: HostGameInfo,
    private val avatar: AvatarMount?,
    private val unrestricted: Boolean = false,
    private val permissions: (() -> Unit)? = null,
    private val capabilityNotes: List<String> = emptyList(),
    private val companionSettings: (() -> Unit)? = null,
    private val controls: List<Pair<String, () -> Unit>> = emptyList(),
    private val closed: () -> Unit = {},
) {
    private val theme = HostTheme(activity)
    private var current: HostSheet? = null

    private fun present(sheet: HostSheet) {
        val previous = current
        current = sheet
        previous?.dismiss()
        sheet.onClosed = {
            if (current === sheet) {
                current = null
                closed()
            }
        }
        sheet.show()
    }

    fun dismiss() { current?.dismiss() }

    private fun HostSheet.field(label: Int, value: String) {
        note(tr(label) + "  " + value).setTextIsSelectable(true)
    }

    private fun subpage(label: Int, populate: HostSheet.() -> Unit) {
        val sheet = HostSheet(activity, theme, info.name, tr(label), runtime = true)
        sheet.populate()
        sheet.action(tr(R.string.host_back), primary = true) { show() }
        present(sheet)
    }

    fun show() {
        val subtitle = if (info.development) R.string.host_preview_details else R.string.host_version_info
        val sheet = HostSheet(activity, theme, info.name, tr(subtitle) + " · " + HostVersionPresentation.version(info.version, info.buildId, info.builtAt), runtime = true)
        fun control(action: Pair<String, () -> Unit>) {
            sheet.row(action.first) {
                action.second()
                sheet.dismiss()
            }
        }
        sheet.card {
            companionSettings?.let { control(tr(R.string.game_companion_settings) to it) }
            avatar?.takeIf { it.isActive }?.controls(sheet)
        }
        sheet.card {
            controls.forEach(::control)
        }
        sheet.card {
            sheet.row(tr(R.string.host_technical_details), tr(R.string.host_version_id)) {
                subpage(R.string.host_technical_details) {
                    field(R.string.host_version, HostVersionPresentation.version(info.version, info.buildId, info.builtAt))
                    if (info.bundled) note(tr(R.string.host_included))
                    else field(if (info.development) R.string.host_built_at else R.string.host_published_at,
                        HostVersionPresentation.time(if (info.development) info.builtAt else info.publishedAt))

                    if (!info.development) info.releaseId?.let { field(R.string.host_release_id, it) }
                    field(R.string.host_build_id, info.buildId)
                    if (!info.bundled) field(R.string.host_built_at, HostVersionPresentation.time(info.builtAt))
                    field(R.string.host_app_id, info.appId)
                }
            }
            sheet.row(tr(R.string.host_permissions), tr(if (unrestricted) R.string.host_network_warning else R.string.host_app_access)) {
                if (permissions != null) {
                    sheet.dismiss()
                    permissions.invoke()
                } else subpage(R.string.host_permissions) { capabilityNotes.forEach { note(it) } }
            }
        }
        sheet.action(tr(R.string.host_done), primary = true) { sheet.dismiss() }
        present(sheet)
    }
}
