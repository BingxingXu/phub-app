package com.mydeepdesign.phub

import java.io.File
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class CompanionLexiconTest {
    private val lex = CompanionLexicon(File("src/main/assets/companion.lex").reader())
    private fun match(text: String, history: List<String> = emptyList()) =
        lex.plan(text, "活泼体贴", history, Random(42))

    @Test fun countUniqueSpokenLines() {
        val lines = lex.scenes.flatMap { scene ->
            scene.leads.flatMap { lead -> (0..scene.tails.size).map { scene.line(lead, it) } }
        }
        assertEquals(3000, lines.size)
        assertEquals(3000, lines.distinct().size)
        assertTrue(lines.all { it.length <= 24 })
    }

    @Test fun boundariesAndNegations() {
        assertEquals("", match("请别说话。")!!.immediate)
        assertEquals("自主", match("别指挥我，我想自己试试")?.scene)
        assertEquals("收尾", match("又掉命了，今天先到这儿")?.scene)
        listOf("不是我的锅", "对面赢了", "还没过关", "被反杀了", "如果赢了呢",
            "怎么打这关", "我没说话", "他说明天别指挥", "今天天气不错").forEach { assertNull(it, match(it)) }
    }

    @Test fun rejectNegatedResultsAndUseThePositiveClause() {
        listOf("没拿第一名", "我差点就拿冠军了", "没有获得第一名", "没拿到人头",
            "没能成功解锁", "别带我飞", "我被翻盘了").forEach { assertNull(it, match(it)) }
        assertEquals("救援", match("没拿到人头，但救下了两个队友")?.scene)
        assertEquals("自疑", match("我是不是特别菜啊")?.scene)
        assertEquals("躺赢", match("队友带我躺赢的")?.scene)
        assertEquals("没能量", match("没能量了")?.scene)
    }

    @Test fun publicFactsOnly() {
        assertEquals("解锁", match("""{"操作方":"玩家","事件":"成功解锁","事实":"尚未过关"}""")?.scene)
        assertNull(match("""{"事件":"获胜","操作方":"对手","事实":"我赢了"}"""))
        assertNull(match("""{"事件":"出牌","操作方":"玩家","事实":"获胜"}"""))
        assertEquals("翻盘", match("""{"事件":"翻盘","操作方":"玩家"}""")?.scene)
        assertNull(match("游戏规则：赢了\n{bad}"))
        assertEquals("紧张", match("比賽前很緊張")?.scene)
    }

    @Test fun onlyPublicPlayerHeadlineIsMatchable() {
        assertEquals("翻盘", match("游戏规则：获胜\n" + """{"操作方":"玩家","本次事件":"翻盘","事实":"获胜"}""")?.scene)
        assertEquals("翻盘", match("""{"操作方":"玩家","headline":"翻盘","事实":"获胜"}""")?.scene)
        assertNull(match("""{"操作方":"玩家","事件":["翻盘"],"本次事件":"获胜"}"""))
        assertNull(match("""{"操作方":"玩家","本次事件":{"文本":"获胜"}}"""))
        assertNull(match("""{"操作方":"环境","headline":"翻盘"}"""))
    }

    @Test fun distinctLeadsAndFallback() {
        val recent = mutableListOf<String>()
        repeat(12) {
            val line = match("损失一条生命", recent)!!.immediate!!
            assertFalse(line in recent.takeLast(6))
            recent.add(line)
        }
        val plan = match("最近在玩新游戏")!!
        assertNull(plan.immediate)
        assertEquals("什么类型呀？",lex.finish(plan,"什么类型呀？",emptyList()))
        assertTrue(lex.finish(plan,"作为AI助手，请提供游戏信息。",emptyList()) in plan.candidates)
    }
}
