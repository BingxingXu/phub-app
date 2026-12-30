package __PACKAGE__

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class VideoQualityMenu(val options: Map<String, String> = emptyMap(), val current: String? = null) {
    fun json(): JSONObject = JSONObject().put("current", current ?: JSONObject.NULL)
        .put("options", JSONArray(options.map { (id, label) -> JSONObject().put("id", id).put("label", label) }))

    companion object {
        private val identifier = Regex("[A-Za-z0-9_-]{1,64}")
        fun parse(raw: String?): VideoQualityMenu? = runCatching {
            require(raw != null && raw.length <= 16384)
            val data = JSONObject(raw)
            require(data.keys().asSequence().all { it == "current" || it == "options" })
            val list = data.getJSONArray("options")
            require(list.length() in 1..32)
            val options = linkedMapOf<String, String>()
            repeat(list.length()) {
                val item = list.getJSONObject(it)
                require(item.keys().asSequence().all { it == "id" || it == "label" })
                val id = item.get("id") as String
                val label = item.get("label") as String
                require(identifier.matches(id) && id != "auto" && id !in options)
                require(label.isNotBlank() && label.length <= 32 && label.none(Char::isISOControl))
                options[id] = label
            }
            val current = data.get("current") as String
            require(current in options)
            VideoQualityMenu(options, current)
        }.getOrNull()
    }
}

// Not a data class: authorization must never appear in toString, replies or menu metadata.
internal class QualityAuthorization(val kid: String, val key: String)

internal fun qualityAuthorization(request: JSONObject, isProtected: Boolean): QualityAuthorization? {
    if (!isProtected) {
        require(!request.has("clearKey"))
        return null
    }
    require(request.keys().asSequence().all { it in setOf("action", "token", "src", "clearKey") })
    val pair = requireNotNull(request.optJSONObject("clearKey"))
    val kid = requireNotNull(pair.opt("kid") as? String)
    val key = requireNotNull(pair.opt("key") as? String)
    val hex = Regex("[0-9a-fA-F]{32}")
    require(pair.length() == 2 && hex.matches(kid) && hex.matches(key))
    return QualityAuthorization(kid, key)
}

/** A reply is valid once, only on the player that asked for it. */
internal class QualityRequests {
    private var pending: Pair<String, String>? = null
    fun begin(id: String): String = UUID.randomUUID().toString().also { pending = it to id }
    fun cancel() { pending = null }
    fun take(token: String): String? {
        val request = pending ?: return null
        if (token != request.first) return null
        cancel()
        return request.second
    }
}

/** Keep the actual group and index. Equal heights can represent several codecs or bitrates. */
internal class AdaptiveQualities {
    private var overrides = emptyMap<String, TrackSelectionOverride>()

    fun update(tracks: Tracks, auto: String, selected: String?): VideoQualityMenu {
        val choices = sortedMapOf<Int, TrackSelectionOverride>(reverseOrder())
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (index in 0 until group.length) {
                val height = group.getTrackFormat(index).height
                if (height > 0 && group.isTrackSupported(index) && height !in choices)
                    choices[height] = TrackSelectionOverride(group.mediaTrackGroup, index)
            }
        }
        overrides = choices.mapKeys { it.key.toString() }
        if (overrides.size < 2) return VideoQualityMenu()
        val options = linkedMapOf("auto" to auto)
        overrides.keys.forEach { options[it] = "${it}P" }
        return VideoQualityMenu(options, selected?.takeIf { it in options } ?: "auto")
    }

    fun select(player: Player, id: String) {
        val builder = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        if (id != "auto") builder.setOverrideForType(requireNotNull(overrides[id]))
        player.trackSelectionParameters = builder.build()
    }
}

internal typealias QualityReply = (data: String?, error: String?) -> Unit

/** Main-thread state shared by the two control surfaces and the SDK. */
internal class VideoQualityController(
    private val player: Player,
    private val controls: HostVideoControls,
    private val handler: android.os.Handler,
    private val replace: (JSONObject) -> Unit,
    private val rollback: () -> Unit,
    private val fatal: (String) -> Unit,
) {
    var event: ((name: String, id: String, token: String?, error: String?) -> Unit)? = null
    private val adaptive = AdaptiveQualities()
    private val requests = QualityRequests()
    private var explicit = false
    private var menu = VideoQualityMenu()
    private var target: String? = null
    private var reply: QualityReply? = null
    private var preparing = false
    private val deadline = Runnable {
        if (target != null && !failed("timeout")) fatal("timeout")
    }

    private fun display(next: VideoQualityMenu) {
        if (menu == next) return
        menu = next
        controls.quality(menu) { select(it, null) }
    }

    fun reset(raw: String?) {
        cancel()
        if (!explicit && menu.current != null) adaptive.select(player, "auto")
        val parsed = VideoQualityMenu.parse(raw)
        explicit = parsed != null
        display(parsed ?: VideoQualityMenu())
    }

    fun updateMenu(raw: String?) {
        // Metadata can arrive after playback has begun. Never reopen the initial URL for it.
        if (!preparing) cancel()
        val parsed = VideoQualityMenu.parse(raw)
        val selected = menu.current
        explicit = parsed != null
        display(when {
            parsed == null -> VideoQualityMenu()
            selected != null && selected in parsed.options -> parsed.copy(current = selected)
            else -> parsed
        })
    }

    fun tracks(tracks: Tracks) {
        if (explicit || tracks.groups.isEmpty()) return
        val next = adaptive.update(tracks, tr(R.string.host_video_quality_auto), menu.current)
        if (menu.current != null && next.current != menu.current) adaptive.select(player, "auto")
        display(next)
    }

    fun cancel() {
        requests.cancel()
        handler.removeCallbacks(deadline)
        preparing = false
        target = null
        val previous = reply
        reply = null
        previous?.invoke(null, "cancelled")
    }

    private fun changed(id: String) {
        if (id in menu.options) display(menu.copy(current = id))
        event?.invoke("qualitychange", id, null, null)
    }

    private fun select(id: String, done: QualityReply?) {
        if (id !in menu.options || preparing || player.mediaItemCount == 0) {
            done?.invoke(null, if (preparing) "busy" else "invalid_value")
            return
        }
        cancel()
        if (menu.current == id) {
            done?.invoke("{}", null)
        } else if (!explicit) {
            adaptive.select(player, id)
            changed(id)
            done?.invoke("{}", null)
        } else {
            target = id
            reply = done
            handler.postDelayed(deadline, 15000)
            event?.invoke("qualityrequest", id, requests.begin(id), null)
        }
    }

    fun command(request: JSONObject, done: QualityReply) {
        when (request.getString("action")) {
            "list" -> done(menu.json().toString(), null)
            "select" -> select(request.getString("id"), done)
            "resolve", "reject" -> {
                if (requests.take(request.getString("token")) == null) return done(null, "cancelled")
                if (request.getString("action") == "reject") {
                    failed(request.optString("code"))
                } else {
                    handler.removeCallbacks(deadline)
                    handler.postDelayed(deadline, 15000)
                    preparing = true
                    try {
                        replace(request)
                    } catch (error: Exception) {
                        val code = error.message?.substringBefore(':') ?: "invalid_value"
                        if (!failed(code)) fatal("video_error")
                    }
                }
                done("{}", null)
            }
            else -> done(null, "invalid_value")
        }
    }

    fun firstFrame() {
        if (!preparing) return
        val id = target ?: return
        val done = reply
        reply = null
        cancel()
        changed(id)
        done?.invoke("{}", null)
    }

    fun playbackFailed(reason: String): Boolean {
        if (!preparing) {
            cancel()
            return false
        }
        return failed(reason)
    }

    /** Return true only if we recovered the player or the original is still playing. */
    private fun failed(reason: String): Boolean {
        val id = target ?: return false
        val code = reason.takeIf { it in setOf("timeout", "video_error", "network_error", "invalid_url",
            "invalid_value", "host_not_allowed", "blocked_address", "unavailable", "session_revoked",
            "consent_required", "not_declared", "closed", "background") } ?: "video_error"
        val restore = preparing && code !in setOf("session_revoked", "consent_required", "not_declared", "closed", "background")
        val wasPreparing = preparing
        val done = reply
        reply = null
        cancel()
        val recovered = !wasPreparing || (restore && runCatching(rollback).isSuccess)
        event?.invoke("qualityerror", id, null, code)
        done?.invoke(null, code)
        if (done == null) android.widget.Toast.makeText(controls.context,
            tr(R.string.host_video_quality_failed), android.widget.Toast.LENGTH_SHORT).show()
        return recovered
    }

    fun recoverAdaptive(): Boolean {
        val id = menu.current ?: return false
        if (explicit || id == "auto") return false
        adaptive.select(player, "auto")
        changed("auto")
        event?.invoke("qualityerror", id, null, "video_error")
        player.prepare()
        return true
    }
}
