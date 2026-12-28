package __PACKAGE__

import android.app.Activity
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.irisui.core.IrisText
import dev.irisui.core.IrisTheme
import dev.irisui.popups.IrisBottomSheet
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.WindowCompat

/** A host-owned modal. The title and actions stay put while long content scrolls. */
internal class HostSheet(
    private val activity: Activity,
    private val theme: HostTheme,
    title: String,
    subtitle: String? = null,
    scrollBody: Boolean = true,
    runtime: Boolean = false,
) {
    private val overlay = if (runtime) RuntimeOverlay.find(activity) else null
    private val heading = title
    private val caption = subtitle
    private var visible = false
    private val items = mutableListOf<Map<String,Any?>>()
    private val handlers = mutableMapOf<Int, () -> Unit>()
    private var sequence = 0
    private var sectionId = 0
    val overlayId = System.identityHashCode(this)
    fun overlayData() = mapOf("id" to overlayId, "title" to heading, "subtitle" to caption, "items" to items.toList())
    fun selectOverlay(id: Int) { if (visible) handlers[id]?.invoke() }
    fun clearRows() {
        body.removeAllViews()
        items.clear()
        handlers.clear()
        sectionId = 0
    }
    private fun addItem(label: String, detail: String?, kind: String, checked: Boolean = false,
        enabled: Boolean = true, callback: () -> Unit = {}) {
        if (overlay == null) return
        val id = ++sequence
        if (enabled) handlers[id] = callback
        items.add(mapOf("id" to id, "group" to sectionId, "label" to label, "detail" to detail,
            "kind" to kind, "checked" to checked, "enabled" to enabled))
    }

    // A floating window clips the Iris scrim above the navigation bar and below the status bar.
    private val dialog = ComponentDialog(activity, if (theme.night) android.R.style.Theme_Material_NoActionBar
        else android.R.style.Theme_Material_Light_NoActionBar)
    private var canDismiss by mutableStateOf(true)
    private val panel = object : LinearLayout(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = (activity.resources.displayMetrics.heightPixels * .88f).toInt()
            val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap else minOf(cap, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
        }
    }
    val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(theme.dp(20), 0, theme.dp(20), theme.dp(12))
    }
    private val footer = LinearLayout(activity).apply {
        setPadding(theme.dp(20), theme.dp(8), theme.dp(20), theme.dp(16))
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    var onClosed: (() -> Unit)? = null
    val isShowing: Boolean get() = visible || dialog.isShowing

    init {
        panel.apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            val content = if (scrollBody) {
                ScrollView(activity).apply { isVerticalScrollBarEnabled = false; addView(body) }
            } else body
            addView(content, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
            addView(footer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(ComposeView(dialog.context).apply {
            setContent {
                PhubTheme(theme) {
                    IrisBottomSheet(visible = true, onDismissRequest = ::dismiss, showHandle = true,
                        dismissible = canDismiss, modifier = Modifier.widthIn(max = 560.dp)
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                            .imePadding()) {
                        IrisText(title, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                            style = IrisTheme.typography.title)
                        if (!subtitle.isNullOrBlank()) {
                            IrisText(subtitle, Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 12.dp),
                                style = IrisTheme.typography.bodySmall, color = IrisTheme.colors.contentSecondary)
                        }
                        // Device provisioning updates these native controls in place while the sheet is open.
                        AndroidView(factory = { panel }, modifier = Modifier.fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.mandatorySystemGestures.only(WindowInsetsSides.Bottom)))
                    }
                }
            }
        })
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener { onClosed?.invoke() }
    }

    fun action(label: String, primary: Boolean = false, destructive: Boolean = false, onClick: () -> Unit): Button {
        addItem(label,null,"action",callback=onClick)
        val button = theme.textButton(label).apply {
            val fill = when { destructive -> theme.error; primary -> theme.accent; else -> theme.surfaceContainer }
            // Both error tokens are paired to the surface (dark red on light; light red on dark).
            val ink = if (destructive || primary) theme.surface else theme.onSurface
            setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(theme.withAlpha(ink, .5f), ink)))
            background = theme.ripple(theme.rounded(fill, 24f), .14f)
            textSize = 16f
            setOnClickListener { onClick() }
        }
        footer.addView(button, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (footer.childCount > 0) marginStart = theme.dp(10) })
        footer.visibility = View.VISIBLE
        return button
    }

    private var group: MutableList<@androidx.compose.runtime.Composable () -> Unit>? = null

    fun card(rows: HostSheet.() -> Unit) {
        check(group == null)
        sectionId++
        val entries = mutableListOf<@androidx.compose.runtime.Composable () -> Unit>()
        group = entries
        try { rows() } finally { group = null }
        if (entries.isEmpty()) return
        val view = ComposeView(activity)
        view.setContent {
            PhubTheme(theme) {
                dev.irisui.content.IrisGroupedList { entries.forEach { item(it) } }
            }
        }
        theme.addRow(body, view, if (body.childCount == 0) 0 else 12)
    }

    fun row(title: String, detail: String? = null, selected: Boolean = false, onClick: () -> Unit): View =
        makeRow(title, detail, selected, false, true) { onClick() }

    fun resetRow(label: String, onClick: () -> Unit) {
        makeRow(label, null, false, false, true, reset = true) { onClick() }
    }

    /** Small labelled section used by the device/service panels without adding a new style. */
    fun section(label: String, topMarginDp: Int = 14): TextView =
        theme.sectionTitle(label).also { theme.addRow(body, it, topMarginDp) }

    /** Inline status/help text; errors use the same paired error token as the host shell. */
    fun note(label: String, error: Boolean = false): TextView =
        theme.caption(label).apply {
            addItem(label,null,"note")
            if (error) setTextColor(theme.error)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setLineSpacing(0f, 1.15f)
            theme.addRow(body, this, 6)
        }

    fun toggle(title: String, detail: String, checked: Boolean, enabled: Boolean = true, changed: (Boolean) -> Unit) {
        makeRow(title, detail, checked, true, enabled, click = changed)
    }

    private fun makeRow(label: String, detail: String?, initial: Boolean, toggle: Boolean, enabled: Boolean,
        parent: LinearLayout = body, reset: Boolean = false, click: (Boolean) -> Unit): View {
        val row = ComposeView(activity)
        var selected by mutableStateOf(initial)
        fun select(value: Boolean) {
            if (toggle) selected = value
            click(value)
        }
        val itemId = sequence + 1
        addItem(label,detail,if (toggle) "toggle" else "row",initial,enabled) {
            select(if (toggle) !selected else selected)
            val index = items.indexOfFirst { it["id"] == itemId }
            if (toggle && index >= 0) items[index] = items[index] + ("checked" to selected)
        }
        val content: @androidx.compose.runtime.Composable () -> Unit = {
            dev.irisui.content.IrisListItem(label, supporting = detail,
                enabled = enabled, showChevron = !toggle && !selected && !reset,
                trailing = if (toggle) ({
                    dev.irisui.inputs.IrisSwitch(selected, ::select, enabled = enabled)
                }) else if (reset) ({
                    val ink = IrisTheme.colors.contentSecondary
                    androidx.compose.foundation.Canvas(Modifier.size(22.dp)) {
                        val stroke=2.dp.toPx()
                        drawArc(ink,205f,290f,false,
                            topLeft=androidx.compose.ui.geometry.Offset(size.width*.18f,size.height*.18f),
                            size=size*.64f,style=androidx.compose.ui.graphics.drawscope.Stroke(stroke))
                        val tip=androidx.compose.ui.geometry.Offset(size.width*.2f,size.height*.38f)
                        drawLine(ink,tip,tip.copy(y=size.height*.10f),stroke)
                        drawLine(ink,tip,tip.copy(x=size.width*.48f),stroke)
                    }
                }) else if (selected) ({
                    dev.irisui.core.IrisIcon(dev.irisui.core.IrisIcons.Check, tr(R.string.host_selection), tint = IrisTheme.colors.accent)
                }) else null,
                onClick = { select(if (toggle) !selected else selected) })
        }
        if (parent === body) group?.let { it.add(content); return row }
        row.setContent {
            PhubTheme(theme) { dev.irisui.content.IrisGroupedList { item(content) } }
        }
        theme.addRow(parent, row, if (parent.childCount == 0) 0 else 6)
        return row
    }

    /** Keep the current choice visible, expanding the list inside the same sheet. */
    fun choice(label: String, items: List<String>, initial: Int = 0): () -> Int {
        var index = initial
        var expanded = false
        val slot = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        theme.addRow(body, slot, 6)
        fun render() {
            slot.removeAllViews()
            makeRow(label, items[index], false, false, true, slot) {
                expanded = !expanded
                render()
            }
            if (expanded) items.forEachIndexed { i, name ->
                makeRow(name, null, i == index, false, true, slot) {
                    index = i
                    expanded = false
                    render()
                }
            }
        }
        render()
        return { index }
    }

    fun show() {
        if (overlay?.present(this) == true) { visible = true; return }
        val window = checkNotNull(dialog.window)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        dialog.show()
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        window.statusBarColor = Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        window.navigationBarColor = Color.TRANSPARENT
        WindowCompat.getInsetsController(window, panel).apply {
            isAppearanceLightNavigationBars = !theme.night
            isAppearanceLightStatusBars = !theme.night
        }
    }
    fun setCancelable(value: Boolean) { canDismiss = value; dialog.setCancelable(value) }
    fun hide() = dialog.hide()
    fun dismiss() {
        if (!visible) { dialog.dismiss(); return }
        visible = false
        overlay?.hide(this)
        onClosed?.invoke()
    }
}

/** Common prompts for media, permission and game flows. Dismiss before launching the next step. */
internal class HostPrompt(private val activity: Activity) {
    private var title = tr(R.string.host_notice)
    private var message: String? = null
    private var note: TextView? = null
    private var cancelable = true
    private var cancelled: (() -> Unit)? = null
    private var closed: (() -> Unit)? = null
    private var sheet: HostSheet? = null
    private val rows = mutableListOf<HostSheet.() -> Unit>()
    private val actions = mutableListOf<HostSheet.() -> Unit>()
    val isShowing get() = sheet?.isShowing == true
    fun setTitle(value: String) = apply { title = value }
    fun setMessage(value: String) = apply { message = value; note?.text = value }
    fun setCancelable(value: Boolean) = apply { cancelable = value }
    fun setOnCancelListener(block: () -> Unit) = apply { cancelled = block }
    fun setOnDismissListener(block: () -> Unit) = apply { closed = block }
    fun dismiss() { sheet?.dismiss() }
    private fun select(block: (() -> Unit)?) {
        if (!isShowing) return
        cancelled = null
        dismiss()
        block?.invoke()
    }
    fun setView(view: View) = apply {
        rows.add { body.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
    }
    fun setItems(items: Array<String>, click: (Int) -> Unit) = setSingleChoiceItems(items, -1, click)
    fun setSingleChoiceItems(items: Array<String>, selected: Int, click: (Int) -> Unit) = apply {
        items.forEachIndexed { i, label ->
            rows.add { row(label, selected = i == selected) { select { click(i) } } }
        }
    }
    fun setNeutralButton(label: String, click: () -> Unit) = apply {
        rows.add { row(label) { select(click) } }
    }
    fun setNegativeButton(label: String, click: (() -> Unit)?) = apply {
        actions.add(0) { action(label) { select(click) } }
    }
    fun setPositiveButton(label: String, click: () -> Unit) = apply {
        actions.add { action(label, primary = true) { select(click) } }
    }
    fun show() = apply {
        val panel = HostSheet(activity, HostTheme(activity), title)
        sheet = panel
        panel.setCancelable(cancelable)
        panel.onClosed = { cancelled?.invoke(); closed?.invoke() }
        message?.let { note = panel.note(it) }
        rows.forEach { it(panel) }
        actions.forEach { it(panel) }
        panel.show()
    }
}
