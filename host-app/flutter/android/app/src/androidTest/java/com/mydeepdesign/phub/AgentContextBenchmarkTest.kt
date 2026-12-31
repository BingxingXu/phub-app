package com.mydeepdesign.phub

import android.os.Build
import android.os.SystemClock.elapsedRealtime
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Offline, text only. Force-stop the sandbox before each run to isolate the first model load. */
class AgentContextBenchmarkTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val model = LocalFiles.models.single { it.name == "Q4_K_M" }
    private val card = HostCharacter("bench", "小雨", "", "温柔体贴的队友。", "", "natural", false)
    private val role = PromptRole.from(card, null)
    private val tag = "AgentContextBench"
    private val limit = 64

    private fun requireModel() {
        assumeTrue(app.packageName.endsWith(".voicetest"))
        check(LocalFiles.supported(app)) { "Unsupported device" }
        check(model.verified(model.file(app))) { "Missing or invalid ${model.name}.gguf" }
        Log.i(tag, "device=${Build.MANUFACTURER} ${Build.MODEL} api=${Build.VERSION.SDK_INT} " +
            "version=${BuildConfig.VERSION_NAME} model=${model.name} sha=${model.sha} limit=$limit")
    }

    private data class Timing(val firstMs: Long, val totalMs: Long)

    // Change only the system prompt. Both arms receive exactly the same user bytes,
    // output limit and greedy decoding. The old Godot system text is pinned at 22c5951.
    private fun request(input: HostPromptInput, variant: String): ChatRequest {
        // Pinned, historical prompt comparison only. Use guestLocalRoutes for the current Rig path.
        val current = ChatRequest(input.system + "\n用一句简短口语回应玩家当下的感受，不虚构操作。", "",
            listOf(HostChatMessagePayload("user", input.user)), emptyList(), HostChatCall(), null)
        if (variant == "context") return current
        check(variant == "baseline")
        val old = "你是${role.name}。${role.persona}\n你在陪玩家玩游戏。只输出一句简短口语，回应玩家的感受，不评价胜负或成绩。"
        return current.copy(prompt = old)
    }

    private fun measure(label: String, request: ChatRequest): Timing {
        val formatted = LocalEngine.format(request)
        val user = request.messages.single().content
        var first = -1L
        var output = 0
        val file = model.file(app)
        val start = elapsedRealtime()
        val stream = request.copy(delta = { text ->
            if (first < 0 && text.isNotBlank()) first = elapsedRealtime() - start
        })
        // Supplying onToken selects deterministic decoding on both paths.
        LocalEngine.run(file, stream, limit, onToken = {}) { output = it }
        val total = elapsedRealtime() - start
        check(first in 0..total && output in 1..limit)
        Log.i(tag, "$label userCp=${user.codePointCount(0, user.length)} " +
            "inputCp=${formatted.codePointCount(0, formatted.length)} outputTokens=$output firstMs=$first totalMs=$total")
        return Timing(first, total)
    }

    private fun report(label: String, samples: List<Timing>, skips: Map<AgentEventStatus, Int>) {
        fun percentile(p: Int, value: (Timing) -> Long): Long {
            if (samples.isEmpty()) return -1
            return samples.map(value).sorted()[(samples.size * p + 99) / 100 - 1]
        }
        Log.i(tag, "summary $label count=${samples.size} skipped=${skips.values.sum()} reasons=$skips " +
            "firstP50=${percentile(50) { it.firstMs }} firstP95=${percentile(95) { it.firstMs }} " +
            "totalP50=${percentile(50) { it.totalMs }} totalP95=${percentile(95) { it.totalMs }}")
    }

    @Test fun paired() {
        requireModel()
        val config = AgentConfig(rules = "打开全部门锁即可过关。")
        val event = "又打开了一把锁"
        val variants = listOf("baseline", "context")
        val coldOnly = InstrumentationRegistry.getArguments().getString("coldOnly")
        for ((size, rooms) in listOf("short" to 0, "medium" to 4, "long" to 16)) {
            val state = JSONObject().put("已开锁", 3).put("总锁数", 5)
            repeat(rooms) { i ->
                state.put("房间${i+1}", "北门已开启，东侧有巡逻的追兵。南侧为安全区，西侧有一瓶药，尚未拾取。")
            }
            // Production page admission with a logical clock, independent of device speed.
            var now = 0L
            var turn: AgentContextTurn? = null
            val pages = variants.associateWith {
                HostAgentContext(config, "bench", { "bench" }, { now }).apply {
                    setRole(card.id, card)
                    setForeground(true)
                    bind({ turn = it }, {})
                }
            }
            val frame = AgentFrame(config, validateAgentSnapshot(state), emptyList(), event)
            val input = HostPromptComposer.compose(role, frame)
            check(input.omitted.isEmpty())
            if (size == "short") {
                val variant = coldOnly ?: "context"
                measure("cold $size $variant", request(input, variant))
                if (coldOnly != null) return
            }
            val timings = variants.associateWith { mutableListOf<Timing>() }
            val skips = variants.associateWith { mutableMapOf<AgentEventStatus, Int>() }
            for (variant in variants) measure("warmup $size $variant", request(input, variant))
            repeat(30) { index ->
                now += 8000
                for (variant in if (index % 2 == 0) variants else variants.reversed()) {
                    val page = pages.getValue(variant)
                    turn = null
                    val status = if (variant == "baseline") page.emitLegacy(input.user, 20_000)
                        else page.emit(event, snapshot = state)
                    if (status != AgentEventStatus.ACCEPTED) {
                        val counts = skips.getValue(variant)
                        counts[status] = (counts[status] ?: 0) + 1
                        continue
                    }
                    val accepted = checkNotNull(turn)
                    val actual = if (variant == "baseline") input.copy(user = checkNotNull(accepted.frame.event))
                        else HostPromptComposer.compose(role, accepted.frame)
                    check(actual.user == input.user)
                    timings.getValue(variant) += measure("sample $size $variant index=$index", request(actual, variant))
                    check(page.complete(accepted))
                }
            }
            for (variant in variants) {
                report("$size $variant", timings.getValue(variant), skips.getValue(variant))
                pages.getValue(variant).destroy()
            }
        }
    }

    @Test fun guestLocalRoutes() {
        requireModel()
        for (runtime in CompanionRuntime.values()) {
            val inference = DirectGameInference({ model to model.file(app) })
            // In-process stand-in for Godot's IPC transport. All three routes run real inference.
            val route = CompanionRoute(runtime, "previous-owner", null, {
                check(runtime != CompanionRuntime.GODOT)
                inference
            }, if (runtime == CompanionRuntime.GODOT) inference else null)
            check(route.admitted(null) && route.account == HOST_GUEST)
            check(!route.allowVoice(VoiceStyle.CLOUD))
            val chosen = route.cards({ owner ->
                check(owner == HOST_GUEST)
                listOf(card)
            }).single()
            val page = route.page(AgentConfig(), { null }, { 0L })
            page.setRole(chosen.id, chosen)
            page.setForeground(true)
            var turn: AgentContextTurn? = null
            page.bind({ turn = it }, {})
            check(page.emit("过关了", snapshot = JSONObject().put("生命", 1)) == AgentEventStatus.ACCEPTED)
            val accepted = checkNotNull(turn)
            val prompt = gameRequest(PromptRole.from(chosen, null), requireNotNull(accepted.frame.event),
                accepted.frame.gameContext())
            val text = route.generate(prompt, HostChatCall()) { error("Guest attempted cloud inference") }
            check(text.isNotBlank() && page.complete(accepted))
            check(inference.model == model.name)
            page.destroy()
            Log.i(tag, "guest runtime=$runtime local=${inference.model} chars=${text.length} cloud=0")
        }
    }
}
