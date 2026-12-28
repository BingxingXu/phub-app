package __PACKAGE__

import android.app.Activity
import android.text.InputType

/** One host sheet for all runtimes. Picking a card never grants permission to start. */
internal class CompanionMenu(
    private val owner: Activity,
    private val cards: List<HostCharacter>,
    initial: HostCharacter,
    private val active: () -> Boolean,
    private val enable: (Boolean, HostCharacter) -> Unit,
    private val select: (HostCharacter) -> Unit,
    private val voiceAvailable: Boolean,
    private val voice: () -> Boolean,
    private val setVoice: (Boolean) -> Unit,
    private val reactions: () -> Boolean,
    private val setReactions: (Boolean) -> Unit,
    private val prompt: (HostCharacter) -> String,
    private val edit: (HostCharacter, String?) -> Unit,
    private val chat: CompanionMenu.() -> Unit,
    private val disclosure: String? = null,
    private val extra: HostSheet.() -> Unit = {},
) {
    private val theme = HostTheme(owner)
    val sheet = HostSheet(owner, theme, "角色陪伴")
    private var card = initial
    private var child: HostPrompt? = null

    init {
        render()
        sheet.onClosed = { child?.dismiss() }
    }

    private fun open(dialog: HostPrompt) {
        child = dialog.show()
    }

    fun showHistory(text: String) {
        open(HostPrompt(owner).setTitle("聊天记录").setMessage(text))
    }

    private fun render(): Unit = with(sheet) {
        body.removeAllViews()
        toggle("开启陪伴", disclosure ?: "关闭后隐藏 Live2D 并停止角色回复和语音", active()) {
            enable(it, card)
            render()
        }
        row("选择角色", card.name) {
            open(HostPrompt(owner).setTitle("选择角色")
                .setSingleChoiceItems(cards.map { it.name }.toTypedArray(), cards.indexOf(card)) { index ->
                    val next = cards[index]
                    if (next.id != card.id) {
                        card = next
                        select(next)
                        render()
                    }
                })
        }
        if (!active()) return@with
        toggle("语音播报", if (voiceAvailable) "朗读角色回复" else "请先在「我的」选择可用音色",
            voiceAvailable && voice(), voiceAvailable, setVoice)
        toggle("动作与表情", "角色回复时播放 Live2D 动作与表情", reactions(), changed = setReactions)
        row("聊天记录") { chat() }
        row("角色设置", card.name) { settings() }
        extra()
    }

    private fun settings() {
        open(HostPrompt(owner).setTitle("角色设置").setItems(
            arrayOf("角色信息", "编辑个人提示词", "恢复默认提示词")) { index ->
            when (index) {
                0 -> open(HostPrompt(owner).setTitle(card.name)
                    .setMessage(card.description.ifBlank { card.persona.ifBlank { "暂无角色简介" } }))
                1 -> {
                    val input = theme.input("", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply {
                        setSingleLine(false)
                        setText(prompt(card))
                        minLines = 4
                        maxLines = 10
                    }
                    open(HostPrompt(owner).setTitle("${card.name} · 个人提示词").setView(input)
                        .setPositiveButton("保存") { edit(card, input.text.toString().trim().take(1200).ifEmpty { null }) }
                        .setNegativeButton("取消", null))
                }
                2 -> open(HostPrompt(owner).setTitle("恢复默认提示词？")
                    .setMessage("将清除${card.name}的个人提示词，其他设置保持不变。")
                    .setPositiveButton("恢复默认") { edit(card, null) }.setNegativeButton("取消", null))
            }
        })
    }
}
