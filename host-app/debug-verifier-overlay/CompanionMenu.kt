package __PACKAGE__

import android.app.Activity
import android.content.Intent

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
    private val account: String,
    private val chat: CompanionMenu.() -> Unit,
    private val disclosure: String? = null,
    private val extra: HostSheet.() -> Unit = {},
) {
    private val theme = HostTheme(owner)
    val sheet = HostSheet(owner, theme, "角色陪伴", runtime = true)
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
        clearRows()
        card {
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
            row("角色设置", card.name) { settings() }
        }
        if (!active()) return@with
        card {
            toggle("语音播报", if (voiceAvailable) "朗读角色回复" else "请先在「我的」选择可用音色",
                voiceAvailable && voice(), voiceAvailable, setVoice)
            toggle("动作与表情", "角色回复时播放 Live2D 动作与表情", reactions(), changed = setReactions)
            row("聊天记录") { chat() }
        }
        extra()
    }

    private fun settings() {
        val intent = Intent().setClassName(owner, "com.mydeepdesign.phub.HostFlutterActivity")
            .putExtra("companionRole", card.id)
            .putExtra("companionOwner", account)
        try {
            owner.startActivity(intent)
            sheet.dismiss()
        } catch (_: android.content.ActivityNotFoundException) {
            open(HostPrompt(owner).setTitle(card.name).setMessage(card.description.ifBlank { card.persona }))
        }
    }
}
