package __PACKAGE__

import org.json.JSONObject
import java.io.Reader
import kotlin.math.ln
import kotlin.random.Random

/** Only the current public event is a query. Never index a role, rules or previous turns. */
internal class CompanionLexicon(reader: Reader, val custom: Map<String, List<String>> = emptyMap()) {
    internal class Scene(val name: String, val keys: List<String>, val leads: List<String>, val tails: List<String>) {
        val tf = keys.flatMap { it.windowed(2) }.groupingBy { it }.eachCount()
        val length = tf.values.sum()
        fun line(lead: String, suffix: Int): String {
            val text = if (suffix == 0) lead else "$lead，${tails[suffix - 1]}"
            return text + if (text.endsWith("吗") || text.endsWith("么") || text.endsWith("怎么样")) "？" else "。"
        }
    }
    val scenes = reader.useLines { lines ->
        lines.filter { it.isNotBlank() }.map {
            val (name, keys, leads, tails) = it.split('|')
            Scene(name, keys.split(' '), leads.split(' '), tails.split(' '))
        }.toList()
    }
    private val average = scenes.map { it.length }.average()
    private val idf = scenes.flatMap { it.tf.keys }.groupingBy { it }.eachCount().mapValues { (_, df) ->
        ln(1 + (scenes.size - df + 0.5) / (df + 0.5))
    }

    // BM25 on overlapping Chinese bigrams, k1=1.2, b=0.75. A rare fragment
    // alone isn't a trigger: require a complete cue and abstain on close scores.
    private fun rank(text: String): Scene? {
        val terms = text.windowed(2).toSet()
        val ranked = scenes.mapNotNull { scene ->
            if (scene.keys.none { it in text }) return@mapNotNull null
            val norm = 1.2 * (0.25 + 0.75 * scene.length / average)
            scene to terms.sumOf { term ->
                val tf = scene.tf[term] ?: return@sumOf 0.0
                idf.getValue(term) * (tf * 2.2) / (tf + norm)
            }
        }.sortedByDescending { it.second }
        val top = ranked.firstOrNull() ?: return null
        if (ranked.size > 1 && top.second < ranked[1].second * 1.20) return null
        return top.first
    }

    private val traditional = "贏輸賽隊遊戲剛個這開紀錄過關張氣緊來們場無麼覺長躺轉驚實興動發現說幫謝歡終獲嗎讓結沒對問點護與後時給".zip(
        "赢输赛队游戏刚个这开纪录过关张气紧来们场无么觉长躺转惊实兴动发现说帮谢欢终获吗让结没对问点护与后时给").toMap()
    private val quiet = Regex("^(请|先|你|能不能|麻烦你|麻烦)?(别说话|别出声|安静会儿?|让我静静|闭麦|别吵|别再说了)[了啦啊吧哦嘛]*$")
    // Match the affirmative part of a contrast, never a negated achievement.
    private val contrast = Regex("[，,。]?(?:但是|但|不过|可是|结果却)")
    private val negated = Regex("(?:没[有能]?|未能?|差点(?:就)?|不曾|险些)(?:拿到?|获得|得到|打出|完成|成功|能)?(?:第一|冠军|获胜|赢|过关|通关|翻盘|救|反杀|击杀|解锁|躺赢|拿到人头|抽到|破纪录|命中|打中|升级)")
    private val ambiguous = Regex("对面|对手|敌人|他说|她说|他们|被翻|被反杀|要是|如果|假如|以为|差点就?翻|差点就?赢了|并没有|没能(?!量)|没有|(?<!是)不是|不算|不想躺|不想赢|不想再来|不想继续|不紧张|不生气|别怪我|没抽中|不算赢|还没|没法|怎么打|攻略|怎么办|怎么走|怎么玩|为什么|[「“‘\"]")
    private val boundaries = setOf("自主", "收尾", "道歉")
    private val direct = setOf("自主", "收尾", "道歉", "掉命", "解锁", "脱险", "连败", "撞墙", "救援",
        "反杀", "散心", "手滑", "吐槽", "追兵", "甩开", "等待", "休息", "过关", "连击")
    private val crisp = Regex("高冷|冷静|寡言|简洁|少言")
    private val upbeat = Regex("活泼|元气|搞笑|调皮|幽默")
    private val invalid = Regex("作为|很高兴为|随时为|有什么.*帮助|建议您|很抱歉|无法提供|请提供|AI助手|<think>|[{}*#]|[。！？!?].+|\\n")

    internal class Plan(val scene: String, val candidates: List<String>, val immediate: String?, val hint: String) {
        fun acceptable(raw: String, recent: List<String>) =
            raw.trim().length in 2..24 && raw.any(Char::isLetter) && raw.trim() !in recent
    }

    /** Empty immediate means silence; null means generate. */
    fun plan(event: String, persona: String, recent: List<String>, random: Random = Random.Default): Plan? {
        val raw = event.trim().substringAfterLast('\n')
        val input = if (raw.startsWith("{")) {
            val data = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            if (data.optString("操作方") != "玩家") return null
            val primary = data.opt(if (data.has("headline")) "headline" else "事件")
            if (primary != null && primary !is String) return null
            (primary as? String)?.takeIf { it.isNotBlank() } ?: (data.opt("本次事件") as? String ?: return null)
        } else {
            if ('\n' in event || raw.length > 100) return null
            raw
        }
        val text = input.map { traditional[it] ?: it }.joinToString("").filter { !it.isWhitespace() }
        val plain = text.trimEnd('。', '！', '!', '？', '?', '，', '~', '～')
        if (quiet.matches(plain)) return Plan("安静", emptyList(), "", "")
        val focus = contrast.split(text).last().trimStart('，', ',')
        if (ambiguous.containsMatchIn(text) || negated.containsMatchIn(focus)) return null
        if (Regex("^(?:别|不要|不想|不需要|不必|不用)(?:带我|陪我|等我|再来|休息|再玩|躺赢|给我加油)").containsMatchIn(focus)) return null
        // Literal matches only. A custom keyword never becomes an executable pattern.
        val keyword = custom.keys.asSequence().filter { focus.contains(it, ignoreCase = true) }
            .maxByOrNull { it.length }
        if (keyword != null) {
            val all = custom.getValue(keyword)
            val replies = all.filterNot { it in recent }.ifEmpty { all }.shuffled(random).take(2)
            return Plan("custom", replies, replies.first(), "")
        }
        val scene = boundaries.firstNotNullOfOrNull { name ->
            scenes.firstOrNull { it.name == name && it.keys.any(focus::contains) }
        } ?: rank(focus) ?: return null
        val available = scene.leads.filter { lead -> recent.none { it.startsWith(lead) } }
        val leads = if (available.size >= 2) available else scene.leads.sortedBy { lead ->
            recent.indexOfLast { it.startsWith(lead) }
        }.take(2)
        val short = crisp.containsMatchIn(persona)
        val lively = !short && upbeat.containsMatchIn(persona)
        val candidates = leads.shuffled(random).take(2).map { lead ->
            val tail = if (short) 0 else random.nextInt(scene.tails.size + 1)
            val line = scene.line(lead, tail)
            if (lively && line.endsWith("。") && scene.name in setOf("获胜","过关","第一","翻盘","反杀","救援","解锁","连胜"))
                line.dropLast(1) + "！" else line
        }
        val hint = "只回一句24字内的中文口语，别解释。参考语气：${candidates.joinToString(" / ")}"
        return Plan(scene.name, candidates, candidates.first().takeIf { scene.name in direct }, hint)
    }

    fun finish(plan: Plan, raw: String, recent: List<String>): String {
        val line = raw.trim()
        return if (plan.acceptable(line, recent) && !invalid.containsMatchIn(line)) line
            else plan.candidates.firstOrNull { it !in recent } ?: line
    }
}
