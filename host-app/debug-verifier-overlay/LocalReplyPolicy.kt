package __PACKAGE__

internal enum class LocalReplyPolicy(val limit: Int, val precise: Boolean, val instruction: String = "") {
    CHAT(96, false, "只用一句简短口语回应玩家最新一句，最多30个字。不写动作或旁白，不复述之前的台词。"),
    GENERAL(512, false),
    PRECISE(512, true),
    GAME(96, true, "只根据玩家提供的事实给出一句简短准确的答案，不解释。");

    companion object {
        private val task = Regex("详细|解释|分析|介绍|总结|列出|步骤|攻略|故事|写一|写个|翻译|代码|为什么|怎么|如何|举例|长文|计划|推荐|\\d+\\s*[字句行段条个]")
        private val exact = Regex("选项[：:]|只(?:说|输出|回答|返回|照抄)|选择题|计算|JSON", RegexOption.IGNORE_CASE)
        private val state = Regex("游戏状态[：: ]|当前状态[：: ]|玩家.{0,48}(?:血量|生命|陷阱|追兵|能量|安全区)")
        fun forRequest(r: ChatRequest): LocalReplyPolicy {
            // A native game turn already carries an explicit task. Application text
            // cannot select another instruction or replace its output contract.
            r.gameTask?.let { return if (it == PromptTask.DECISION) PRECISE else GENERAL }
            val user = r.messages.last().content
            return when {
                r.image != null || exact.containsMatchIn(user) || exact.containsMatchIn(r.prompt) -> PRECISE
                state.containsMatchIn(user) && !task.containsMatchIn(user) &&
                    (user.endsWith("？") || user.endsWith("?")) -> GAME
                user.length <= 48 && user.any { it in '一'..'鿿' } && r.prompt.isNotBlank() &&
                    !task.containsMatchIn(user) && !task.containsMatchIn(r.prompt) -> CHAT
                else -> GENERAL
            }
        }
    }
}

// Only change the prompt copy. Keep user text and stored transcripts intact.
internal fun compactReply(text: String): String {
    if (text.length < 32) return text
    val seen = HashSet<String>()
    val loop = text.splitToSequence('。', '！', '？', '\n').map { it.trim() }
        .any { it.length >= 12 && !seen.add(it) }
    if (!loop) return text
    val first = text.trimStart().substringBefore('\n')
    val end = first.indexOfAny(charArrayOf('。', '？', '！'), 10)
    return first.take(if (end < 0) 120 else minOf(120, end + 1))
}

// Stream new text immediately. Hold a sentence prefix only while it matches a previous
// sentence, so a repeated sentence never reaches either the transcript or the TTS queue.
internal class LocalReplyStream(private val delta: ((String) -> Unit)?) {
    val result = StringBuilder()
    private val pending = StringBuilder()
    private val sentences = mutableSetOf<String>()
    private var sentenceStart = 0
    private var stopped = false
    private val tail = StringBuilder()

    // Catch loops without punctuation too. Three consecutive cycles, at least 18 characters.
    private fun looping(ch: Char): Boolean {
        if (tail.length == 144) tail.deleteCharAt(0)
        tail.append(ch)
        val n = tail.length
        if (n < 18) return false
        for (width in 1..n / 3) {
            val span = maxOf(width * 3, 18)
            if ((n - span + width until n).all { tail[it] == tail[it - width] }) return true
        }
        return false
    }

    private fun flush() {
        if (pending.isEmpty()) return
        val text = pending.toString()
        result.append(text)
        pending.clear()
        delta?.invoke(text)
    }

    fun append(text: String): Boolean {
        if (stopped) return false
        for (ch in text) {
            if (looping(ch)) {
                if (result.isEmpty()) flush()
                pending.clear()
                stopped = true
                return false
            }
            pending.append(ch)
            if (ch in "。！？!?\n") {
                val sentence = (result.substring(sentenceStart) + pending).trim()
                if (sentence.length >= 8 && !sentences.add(sentence)) {
                    pending.clear()
                    stopped = true
                    return false
                }
                flush()
                sentenceStart = result.length
            }
        }
        val prefix = pending.toString().trimStart()
        if (result.length != sentenceStart || sentences.none { it.startsWith(prefix) }) flush()
        return true
    }

    fun finish() { if (!stopped) flush() }
}
