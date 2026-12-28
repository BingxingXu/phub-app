package com.mydeepdesign.phub

import org.json.JSONArray
import org.json.JSONObject

/** Local only. The first three native motion slots remain the public SDK/MCP clips. */
internal data class AvatarAction(
    val id: String, val duration: Int, val motion: ByteArray,
    val times: List<Int>, val tracks: Map<String, List<Double>>,
) {
    fun sample(axis: String, ms: Int, default: Float): Float {
        val values = tracks[axis] ?: return default
        val i = times.indexOfFirst { it >= ms }.let { if (it < 0) times.lastIndex else it.coerceAtLeast(1) }
        val t = ((ms - times[i-1]).toFloat() / (times[i] - times[i-1])).coerceIn(0f,1f)
        return (values[i-1] + (values[i]-values[i-1])*t*(3-2*t)).toFloat()
    }
}

internal data class ActionRule(val action: String, val delay: Int, val cooldown: Int, val words: List<String>)

internal class AvatarActions(val clips: List<AvatarAction>, private val rules: Map<String,List<ActionRule>>) {
    fun rule(event: String, text: String = ""): ActionRule? {
        val choices = rules[event]
        if (choices != null) return choices.firstOrNull { it.words.isEmpty() || it.words.any(text::contains) }
        val id = defaults[event] ?: return null
        if (clips.none { it.id == id }) return null
        return ActionRule(id, if (id == "thinking") 1200 else 0, if (id == "greeting") 60000 else 0, emptyList())
    }

    companion object {
        val empty = AvatarActions(emptyList(),emptyMap())
        private val defaults = mapOf("chat.enter" to "greeting", "chat.wait" to "thinking",
            "chat.interrupt" to "interrupt", "avatar.tap" to "touch", "game.enter" to "game_enter",
            "companion.start" to "companion_start", "chat.error" to "error",
            "game.start" to "game_start", "game.victory" to "victory", "game.defeat" to "defeat")
        private val replies = setOf("chat.reply","companion.reply")
        private val axes = mapOf("x" to -0.3..0.3, "y" to -0.3..0.3, "scale" to 0.7..1.35,
            "rotation" to -25.0..25.0)
        fun parse(actions: String, triggers: String?, amplitude: Float = 1f): AvatarActions {
            require(amplitude in .25f..1f)
            val doc = JSONObject(actions)
            require(doc.getInt("version") == 1)
            val list = doc.getJSONArray("actions")
            require(list.length() in 1..48)
            val clips = List(list.length()) { compile(list.getJSONObject(it),amplitude) }
            val ids = clips.map { it.id }.toSet()
            require(ids.size == clips.size)
            val rules = mutableMapOf<String,MutableList<ActionRule>>()
            if (triggers != null) {
                val config = JSONObject(triggers)
                require(config.getInt("version") == 1)
                val entries = config.getJSONArray("rules")
                require(entries.length() <= 96)
                repeat(entries.length()) {
                    val row = entries.getJSONObject(it)
                    val event = row.getString("event")
                    val id = row.getString("action")
                    require(id in ids && (event in defaults || event in replies))
                    val matches = row.optJSONArray("contains") ?: JSONArray()
                    require(matches.length() <= 24)
                    val words = List(matches.length()) { j -> matches.getString(j).also { require(it.length in 1..40) } }
                    val delay = row.optInt("delayMs",0)
                    val cooldown = row.optInt("cooldownMs",0)
                    require(delay in 0..5000 && cooldown in 0..3600000)
                    rules.getOrPut(event) { mutableListOf() }.add(ActionRule(id,delay,cooldown,words))
                }
            }
            return AvatarActions(clips,rules)
        }

        // Shared millisecond keyframes compile into concurrent linear Live2D parameter curves.
        private fun compile(row: JSONObject, amplitude: Float): AvatarAction {
            val id = row.getString("id")
            require(id.matches(Regex("[a-z][a-z0-9_]{0,39}")))
            val keys = row.getJSONArray("ms")
            require(keys.length() in 2..64)
            val times = List(keys.length()) { keys.getInt(it) }
            require(times.first() == 0 && times.last() in 200..8000 && times.zipWithNext().all { it.first < it.second })
            val tracks = row.getJSONObject("tracks")
            require(tracks.length() in 1..24)
            val curves = JSONArray()
            val transforms = mutableMapOf<String,List<Double>>()
            for (name in tracks.keys()) {
                val data = tracks.getJSONArray(name)
                require(data.length() == times.size)
                val range = axes[name] ?: when {
                    name.matches(Regex("ParamAngle[XYZ]")) -> -30.0..30.0
                    name.matches(Regex("ParamBodyAngle[XYZ]")) -> -10.0..10.0
                    name.matches(Regex("Param(Eye[LR](Open|Smile)|EyeBall[XY]|Brow[LR](X|Y|Angle|Form)|Cheek|MouthForm)")) -> -1.0..1.0
                    else -> error("Unknown action track")
                }
                val values = List(times.size) { data.getDouble(it).also { v -> require(v in range) } }
                if (name in axes) {
                    val rest = if (name == "scale") 1.0 else 0.0
                    require(values.first() == rest && values.last() == rest)
                    transforms[name] = values.map { rest + (it - rest) * amplitude }
                } else {
                    val points = JSONArray()
                    times.forEachIndexed { i, ms ->
                        if (i > 0) points.put(0)
                        // Keep blinks, expressions and speech independent of body motion.
                        val angle = name.startsWith("ParamAngle") || name.startsWith("ParamBodyAngle")
                        points.put(ms/1000.0).put(if (angle) values[i]*amplitude else values[i])
                    }
                    curves.put(JSONObject().put("Target","Parameter").put("Id",name).put("Segments",points))
                }
            }
            require(curves.length() > 0)
            val meta = JSONObject().put("Duration",times.last()/1000.0).put("Fps",30).put("Loop",false)
                .put("CurveCount",curves.length()).put("TotalSegmentCount",curves.length()*(times.size-1))
                .put("TotalPointCount",curves.length()*times.size)
            val motion = JSONObject().put("Version",3).put("Meta",meta).put("Curves",curves)
            return AvatarAction(id,times.last(),motion.toString().toByteArray(),times,transforms)
        }
    }
}
