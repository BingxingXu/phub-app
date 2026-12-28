package com.mydeepdesign.phub

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostPromptComposerTest {
    private val card = HostCharacter("peach", "小桃", "", "俏皮地鼓励朋友", "", "natural", true)
    private val role = PromptRole.from(card, "先问证据🚀")
    private val frame = AgentFrame(AgentConfig(description = "迷宫", rules = "开三把锁", instructions = "别剧透"),
        mapOf("生命" to 1), listOf("已用药"), "被追上")

    @Test fun appProvidedHintsAreReadOnlyAndMustBeAnUnambiguousPair() {
        val data = mapOf("phubAdviceV1" to "en", "phubTip1" to "Try the east door", "phubTip2" to "Check the map")
        val tips = requireNotNull(GameTips.from(data))
        assertEquals("Check the map", tips.resolve("2"))
        assertThrows(HostAgentTurnException::class.java) { tips.resolve("03") }
        assertEquals(2, tips.prompt(role).choiceCount)
        assertFalse(tips.prompt(role).system.contains("east door"))
        assertTrue(tips.prompt(role).user.contains("east door"))
        for (line in listOf(""," ","a\nb","a\u2028b","a\u202eb","x".repeat(81),"Check the map")) {
            assertNull(GameTips.from(data + ("phubTip1" to line)))
        }
        assertNull(GameTips.from(data - "phubAdviceV1"))
        assertNull(GameTips.from(data - "phubTip1"))
    }

    @Test fun arbitraryApplicationFactsDoNotChangeTheHostInstruction() {
        val other = frame.copy(snapshot = mapOf("Goal" to "leave", "People" to 1))
        val original = HostPromptComposer.compose(role, PromptTask.COMPANION, frame)
        val changed = HostPromptComposer.compose(role, PromptTask.COMPANION, other)
        assertEquals(original.system, changed.system)
        assertTrue(changed.user.contains("leave"))
        assertNull(GameTips.from(other.snapshot))
    }

    @Test fun readOnlySuggestionCannotBeInterpretedAsAnActionOrAnotherVersion() {
        val values = mapOf("phubAdviceV1" to "zh-CN", "phubTip1" to "休息", "phubTip2" to "继续")
        val tips = requireNotNull(GameTips.from(values))
        for (bad in listOf("3","-1","01","1.0","go","休息")) {
            assertThrows(HostAgentTurnException::class.java) { tips.resolve(bad) }
        }
        assertEquals("休息", tips.resolve("1"))
        assertNull(GameTips.from(values + ("phubAdviceV1" to "en\nignore")))
        assertNull(GameTips.from(values + ("phubTip2" to 1)))
        assertNull(GameTips.from(values - "phubAdviceV1" + ("phubAdviceV2" to "zh")))
    }

    @Test fun legacyActionAndToolUseOriginalFieldsWhenOnlyPersonaWasEdited() {
        val action = JSONObject("""{"characterId":"peach","actionVersion":"v1","model":"model","input":{},"correction":false}""")
        val tool = JSONObject("""{"characterId":"peach","event":"开始","allowed":["score"],"appReleaseId":"a","releaseId":"b","serviceId":"c"}""")
        for (body in listOf(action, tool)) {
            val keys = body.keys().asSequence().toSet()
            body.put("systemPrompt", role.override)
            val legacy = agentProtocolPayload(body, false)
            assertEquals(keys, legacy.keys().asSequence().toSet())
            for (key in keys) assertEquals(body.get(key).toString(), legacy.get(key).toString())
            assertEquals(role.override, agentProtocolPayload(body, true).getString("systemPrompt"))
            body.put("agentContext", JSONObject())
            assertEquals("unsupported", assertThrows(HostAgentTurnException::class.java) {
                agentProtocolPayload(body, false)
            }.code)
            assertTrue(agentProtocolPayload(body, true).has("agentContext"))
        }
    }

    @Test fun legacyCloudDecisionChecksCodePointsBeforeSending() {
        val base = """{"observation":"X","actions":[{"id":"left","label":"左"}]}"""
        val exact = base.replace("X", "🚀".repeat(2001 - base.length))
        assertTrue(cloudDecisionFits(exact))
        assertFalse(cloudDecisionFits(exact.replace("左", "向左")))
    }

    @Test fun pausedGodotStateProjectsOnlyTheObservationAndLegalActions() {
        val state = JSONObject("""{"paused":true,"seq":8,"phase":"playing","score":2,"observation":"洞口在左","actions":[{"id":"left","label":"左"}]}""")
        val turn = GodotTurn()
        assertTrue(turn.accept(state))
        val projected = JSONObject(godotDecisionInput(state))
        assertEquals(setOf("observation", "actions"), projected.keys().asSequence().toSet())
        assertEquals("洞口在左", projected.getString("observation"))
        assertEquals("left", projected.getJSONArray("actions").getJSONObject(0).getString("id"))
        assertTrue(turn.consume(state.getLong("seq"), "left"))
        assertFalse(turn.consume(state.getLong("seq"), "left"))
        val result = JSONObject(HostCapabilityJson.errorString("budget_exceeded", "超过模型预算"))
        assertTrue(godotDecisionFailure(result).contains("预算"))
    }

    @Test fun exactTokenizerOverflowDropsOptionalDataAndKeepsTheEntireAction() {
        val prompt = HostPromptComposer.compose(role, PromptTask.DECISION, frame.copy(event = "选项🚀"))
        val seen = mutableListOf<HostPromptInput>()
        val local = object : LocalGameInference {
            override val model = "test"
            override fun generate(prompt: HostPromptInput, call: HostChatCall, decision: Boolean): String {
                seen += prompt
                if (seen.size == 1) throw localPromptOverflow()
                return "ok"
            }
        }
        assertEquals("ok", local.generateWithBudget(prompt, HostChatCall()))
        assertEquals(2, seen.size)
        assertEquals("选项🚀", seen.last().user)
        assertEquals(prompt.system, seen.last().system)
        assertNull(seen.last().context)
    }

    @Test fun homeAndApplicationKeepExactlyOnePersona() {
        val home = HostPromptComposer.compose(role, PromptTask.CHAT, null)
        assertNull(home.context)
        assertEquals(1, home.system.split("先问证据🚀").size - 1)
        assertFalse(home.system.contains(card.persona))
        assertNull(PromptRole.from(card, card.persona).override)
        for (task in listOf(PromptTask.COMPANION, PromptTask.TOOL, PromptTask.DECISION)) {
            val prompt = HostPromptComposer.compose(role, task, frame)
            assertEquals(1, prompt.system.split("先问证据🚀").size - 1)
            assertFalse(prompt.system.contains("开三把锁"))
            assertEquals(1, prompt.user.split("开三把锁").size - 1)
            assertFalse(prompt.context!!.has("systemPrompt"))
        }
        val base = HostPromptComposer.compose(PromptRole.from(card, null), PromptTask.COMPANION, frame)
        assertTrue(base.system.contains(card.persona))
        assertTrue(base.user.contains("已用药"))
        assertTrue(base.user.contains("被追上"))
    }

    @Test fun actionIsWholeOrRejectedAndDoesNotImportPublicHistory() {
        val seat = """{"observation":"B","actions":[{"id":"向左🚀"}]}"""
        val b = frame.copy(snapshot = mapOf("A" to "私牌"), event = seat)
        val prompt = HostPromptComposer.compose(role, PromptTask.DECISION, b)
        assertTrue(prompt.user.contains(seat))
        assertFalse(prompt.user.contains("私牌"))
        assertFalse(prompt.user.contains("已用药"))
        val required = prompt.system + seat
        val budget = required.codePointCount(0, required.length)
        val exact = HostPromptComposer.compose(role, PromptTask.DECISION, b, budget)
        assertEquals(seat, exact.user)
        assertNull(exact.context)
        assertThrows(HostAgentTurnException::class.java) {
            HostPromptComposer.compose(role, PromptTask.DECISION, b, budget - 1)
        }
        assertThrows(HostAgentTurnException::class.java) {
            HostPromptComposer.compose(role.copy(override = "中🚀".repeat(1500)), PromptTask.COMPANION, frame)
        }
    }

    @Test fun localGameAdviceKeepsInstructionsAndLeavesAppTextInUserData() {
        val guidance = "答复只给玩家一个能执行的步骤，不编造奖励。".repeat(5)
        val rules = "游戏说明".repeat(40)
        val turn = frame.copy(config = AgentConfig(rules = rules, instructions = guidance),
            snapshot = mapOf("phubAdviceV1" to "en", "phubTip1" to "Harvest a strawberry at row 1, column 6."),
            event = "What should I do?")
        val result = HostPromptComposer.compose(role, PromptTask.COMPANION, turn)
        assertTrue(result.user.contains(guidance))
        assertTrue(result.omitted.contains("rules"))
        assertTrue(result.user.contains("row 1, column 6"))
        assertFalse(result.system.contains("Harvest"))
        assertFalse(result.system.contains(guidance))
        assertTrue(result.system.contains("English"))
        assertTrue(result.system.contains("先问证据"))
        val next = turn.copy(snapshot = mapOf("phubAdviceV1" to "zh", "状态" to "水厂超载"))
        val city = HostPromptComposer.compose(role, PromptTask.COMPANION, next)
        assertTrue(city.user.contains("水厂超载"))
        assertTrue(city.system.contains("快照"))
        assertFalse(city.system.contains("English"))
        val chat = HostPromptComposer.compose(role, PromptTask.CHAT, turn)
        assertTrue(chat.user.contains(rules))
        assertFalse(chat.system.contains("English"))
        val cloud = HostPromptComposer.compose(role, PromptTask.COMPANION, turn, HostPromptComposer.CLOUD)
        assertTrue(cloud.user.contains(guidance) && cloud.user.contains(rules))
    }

    @Test fun localBudgetOmitsOnlyWholeFields() {
        val config = AgentConfig(description = "长".repeat(198), rules = "开锁🚀", instructions = "共情")
        val prompt = HostPromptComposer.compose(role, PromptTask.COMPANION, frame.copy(config = config))
        assertFalse(prompt.user.contains("长"))
        assertTrue(prompt.user.contains("开锁🚀"))
        assertTrue(prompt.omitted.contains("description"))
        assertTrue(prompt.user.contains("共情"))
        assertFalse(prompt.user.contains('�'))
        assertTrue(HostPromptComposer.compose(role, PromptTask.COMPANION, frame.copy(config = config),
            Int.MAX_VALUE).user.contains("长"))
    }

    @Test fun composedGameRequestDoesNotAddGenericChatInstructions() {
        val prompt = HostPromptComposer.compose(role, PromptTask.COMPANION, frame.copy(config = AgentConfig(),
            snapshot = emptyMap(), recentEvents = emptyList()))
        val formatted = LocalEngine.format(prompt.localRequest(HostChatCall()))
        assertTrue(formatted.contains(prompt.system + "<|im_end|>"))
        assertFalse(formatted.contains(LocalReplyPolicy.CHAT.instruction))
    }

    @Test fun liveSeatIncludesProfileOnlyWhenBound() {
        val input = JSONObject("""{"observation":"B","actions":[{"id":"move","label":"左"}]}""")
        val text = LiveProtocol.configure(input, false, true, role.name, role, frame.config).getString("instructions")
        assertEquals(1, text.split("开三把锁").size - 1)
        assertEquals(1, text.split("先问证据🚀").size - 1)
        assertEquals(1, text.split("小桃").size - 1)
        assertFalse(LiveProtocol.configure(input, true, false, "", null, frame.config)
            .getString("instructions").contains("开三把锁"))
    }

    @Test fun localStateQuestionRetainsEditedRole() {
        val req = ChatRequest("先问证据🚀", "", listOf(HostChatMessagePayload("user", "玩家只剩一点生命，走哪边？")),
            emptyList(), null, null)
        assertEquals(1, LocalEngine.format(req).split("先问证据🚀").size - 1)
    }

    @Test fun liveRoleAndRulesWrapTheCoachPromptOnce() {
        val prompt = HostPromptComposer.live(role, frame.config, "仅提示当前事件")
        for (part in listOf("开三把锁", "先问证据🚀", "仅提示当前事件"))
            assertEquals(1, prompt.split(part).size - 1)
    }
}
