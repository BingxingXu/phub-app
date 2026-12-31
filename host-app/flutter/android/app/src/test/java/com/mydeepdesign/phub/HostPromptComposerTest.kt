package com.mydeepdesign.phub

import org.json.JSONArray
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
        assertEquals(2, tips.request(role).getJSONArray("actions").length())
        assertFalse(tips.request(role).getString("persona").contains("east door"))
        assertTrue(tips.request(role).getJSONArray("actions").toString().contains("east door"))
        for (line in listOf(""," ","a\nb","a\u2028b","a\u202eb","x".repeat(81),"Check the map")) {
            assertNull(GameTips.from(data + ("phubTip1" to line)))
        }
        assertNull(GameTips.from(data - "phubAdviceV1"))
        assertNull(GameTips.from(data - "phubTip1"))
    }

    @Test fun arbitraryApplicationFactsDoNotChangeTheHostInstruction() {
        val other = frame.copy(snapshot = mapOf("Goal" to "leave", "People" to 1))
        val original = HostPromptComposer.compose(role, frame)
        val changed = HostPromptComposer.compose(role, other)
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
        val projected = JSONObject(godotDecisionInput(state))
        assertEquals(setOf("observation", "actions"), projected.keys().asSequence().toSet())
        assertEquals("洞口在左", projected.getString("observation"))
        assertEquals("left", projected.getJSONArray("actions").getJSONObject(0).getString("id"))
        val legacy = JSONObject(godotDecisionInput(state.put("actions", JSONArray("""[{"id":"left","state":"forged"}]"""))))
        val action = legacy.getJSONArray("actions").getJSONObject(0)
        assertEquals("left", action.getString("label"))
        assertFalse(action.has("state"))
        val result = JSONObject(HostCapabilityJson.errorString("budget_exceeded", "超过模型预算"))
        assertTrue(godotDecisionFailure(result).contains("预算"))
    }

    @Test fun homeAndApplicationKeepExactlyOnePersona() {
        val home = HostPromptComposer.compose(role, null)
        assertNull(home.context)
        assertEquals(1, home.system.split("先问证据🚀").size - 1)
        assertFalse(home.system.contains(card.persona))
        assertNull(PromptRole.from(card, card.persona).override)
        val prompt = gameRequest(role, requireNotNull(frame.event), frame.gameContext())
        assertEquals("先问证据🚀", prompt.getString("override"))
        assertFalse(prompt.has("system"))
        assertEquals("开三把锁", prompt.getJSONObject("context").getJSONObject("config").getString("rules"))
        assertFalse(prompt.getJSONObject("context").has("systemPrompt"))
        val base = HostPromptComposer.compose(PromptRole.from(card, null), frame)
        assertTrue(base.system.contains(card.persona))
        assertTrue(base.user.contains("已用药"))
        assertTrue(base.user.contains("被追上"))
    }

    @Test fun homeAndGameUseSeparateProjectionsOfTheSameSavedCard() {
        val saved = card.copy(name = "本机小桃", description = "公开描述", greeting = "私人问候",
            scenario = "私人设定", scenarioEdit = "私人改写")
        val home = saved.chatRoleData("玩家编辑")
        assertEquals(saved.persona, home["original"])
        assertEquals("玩家编辑", home["prompt"])
        assertEquals(saved.description, home["description"])
        assertEquals(saved.greeting, home["greeting"])
        assertEquals(saved.scenario, home["scenario"])
        assertEquals(saved.scenarioEdit, home["scenarioEdit"])
        assertFalse(home.containsKey("history"))
        val profile = PromptRole.from(saved, "玩家编辑")
        for (request in listOf(gameRequest(profile, "开始"),
            gameRequest(profile, "选择", actions = JSONArray("""[{"id":"a","label":"左"}]""")))) {
            assertEquals(saved.name, request.getString("name"))
            assertEquals(saved.persona, request.getString("persona"))
            assertEquals(saved.description, request.getString("description"))
            assertEquals("玩家编辑", request.getString("override"))
            assertFalse(request.toString().contains("私人"))
            for (field in listOf("role", "prompt", "scenario", "scenarioEdit", "greeting", "history", "memories"))
                assertFalse(request.has(field))
        }
    }

    @Test fun descriptionFallbackDoesNotReplaceTheRawPersonaOrAnEdit() {
        val saved = card.copy(persona = "", description = "描述")
        val profile = PromptRole.from(saved, null)
        val request = gameRequest(profile, "开始")
        assertEquals("", request.getString("persona"))
        assertEquals("描述", request.getString("description"))
        assertFalse(request.has("override"))
        assertEquals("", saved.chatRoleData(null)["prompt"])
        assertEquals("", saved.chatRoleData(null)["original"])
        assertEquals("描述", profile.effective)
        val edited = PromptRole.from(saved, "  修改  ")
        assertEquals("修改", edited.effective)
        assertEquals("修改", gameRequest(edited, "开始").getString("override"))
    }

    @Test fun gameRequestPassesAdviceAsPageDataOnly() {
        val guidance = "答复只给玩家一个能执行的步骤，不编造奖励。".repeat(5)
        val rules = "游戏说明".repeat(40)
        val turn = frame.copy(config = AgentConfig(rules = rules, instructions = guidance),
            snapshot = mapOf("phubAdviceV1" to "en", "phubTip1" to "Harvest a strawberry at row 1, column 6."),
            event = "What should I do?")
        val request = gameRequest(role, requireNotNull(turn.event), turn.gameContext())
        val context = request.getJSONObject("context")
        assertEquals(guidance, context.getJSONObject("config").getString("instructions"))
        assertEquals(rules, context.getJSONObject("config").getString("rules"))
        assertEquals("en", context.getJSONObject("snapshot").getString("phubAdviceV1"))
        assertFalse(request.has("instruction"))
        assertFalse(request.has("system"))
        assertTrue(context.getJSONObject("snapshot").getString("phubTip1").contains("row 1, column 6"))
    }

    @Test fun localBudgetOmitsOnlyWholeFields() {
        val config = AgentConfig(description = "长".repeat(198), rules = "开锁🚀", instructions = "共情")
        val prompt = HostPromptComposer.compose(role, frame.copy(config = config))
        assertFalse(prompt.user.contains("长"))
        assertTrue(prompt.user.contains("开锁🚀"))
        assertTrue(prompt.omitted.contains("description"))
        assertTrue(prompt.user.contains("共情"))
        assertFalse(prompt.user.contains('�'))
        assertTrue(HostPromptComposer.compose(role, frame.copy(config = config),
            Int.MAX_VALUE).user.contains("长"))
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
