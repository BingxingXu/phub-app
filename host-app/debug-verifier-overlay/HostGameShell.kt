package __PACKAGE__

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.widget.TextView
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

internal const val GAME_BAR_DP = 48

internal fun Activity.companionButton(open: () -> Unit) = TextView(this).apply {
    gravity = Gravity.CENTER
    textSize = 21f
    setTextColor(Color.WHITE)
    setOnClickListener { open() }
}

internal fun TextView.showCompanionState(active: Boolean, configuring: Boolean, available: Boolean = true) {
    text = if (configuring) "···" else "✦"
    contentDescription = if (active) "角色陪伴，已开启" else "角色陪伴"
    isEnabled = !configuring && available
    val inset = (resources.displayMetrics.density * 4).toInt()
    background = InsetDrawable(GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (active) 0xff107060.toInt() else 0xff4f43a5.toInt())
    },inset)
}

internal fun Activity.installGameViewport(page: FrameLayout, bottomInset: (Int) -> Unit = {}) =
    GameViewport(this, page).also {
        window.protectHostContent(it, bottomInset)
        setContentView(it)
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
        theme.addRow(body, theme.fieldLabel(tr(label)), 12)
        theme.addRow(body, theme.body(value).apply { setTextIsSelectable(true) }, 4)
    }

    private fun subpage(label: Int, populate: HostSheet.() -> Unit) {
        val sheet = HostSheet(activity, theme, info.name, tr(label))
        sheet.populate()
        sheet.action(tr(R.string.host_back), primary = true) { show() }
        present(sheet)
    }

    fun show() {
        val subtitle = if (info.development) R.string.host_preview_details else R.string.host_version_info
        val sheet = HostSheet(activity, theme, info.name, tr(subtitle))
        avatar?.takeIf { it.isActive }?.controls(sheet)
        sheet.field(R.string.host_version, HostVersionPresentation.version(info.version, info.buildId, info.builtAt))
        if (info.bundled) sheet.note(tr(R.string.host_included))
        else sheet.field(if (info.development) R.string.host_built_at else R.string.host_published_at,
            HostVersionPresentation.time(if (info.development) info.builtAt else info.publishedAt))
        sheet.row(tr(R.string.host_technical_details), tr(R.string.host_version_id)) {
            subpage(R.string.host_technical_details) {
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
        for ((label, run) in controls) sheet.row(label) {
            // Hand off before onClosed can release the pause.
            run()
            sheet.dismiss()
        }
        sheet.action(tr(R.string.host_done), primary = true) { sheet.dismiss() }
        present(sheet)
    }
}
