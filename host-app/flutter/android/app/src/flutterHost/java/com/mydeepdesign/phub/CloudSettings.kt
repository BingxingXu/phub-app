package com.mydeepdesign.phub

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Only the display catalog is persisted. Access tokens stay in HostAuthClient. */
internal data class CloudCatalog(val models: List<Pair<String, String>>, val updated: Long) {
    fun contains(id: String) = models.any { it.first == id }

    fun fresh(now: Long) = models.isNotEmpty() && now - updated in 0 until 6 * 3600_000L

    fun snapshot(now: Long) = mapOf(
        "cloudModels" to models.map { mapOf("id" to it.first, "label" to it.second) },
        "cloudRefresh" to !fresh(now),
    )

    fun encode(): String {
        val rows = JSONArray()
        for ((id, label) in models) rows.put(JSONArray().put(id).put(label))
        return JSONObject().put("updated", updated).put("models", rows).toString()
    }

    companion object {
        fun key(user: String, voice: Boolean) = "catalog-v1-${if (voice) "tts" else "chat"}-$user"

        fun decode(raw: String?): CloudCatalog = try {
            val obj = JSONObject(requireNotNull(raw))
            val rows = obj.getJSONArray("models")
            CloudCatalog(List(rows.length()) {
                val row = rows.getJSONArray(it)
                row.getString(0) to row.getString(1)
            }, obj.getLong("updated"))
        } catch (_: Exception) {
            CloudCatalog(emptyList(), 0L)
        }
    }
}

// The game host and role chat read the same per-account display snapshot.
internal fun android.content.SharedPreferences.chatSnapshot(user: String): JSONObject {
    val snapshot = CloudCatalog.decode(getString(CloudCatalog.key(user, false), null))
    return JSONObject().put("ids", JSONArray(snapshot.models.map { it.first }))
        .put("updated", snapshot.updated).put("now", System.currentTimeMillis())
}

internal fun cloudVoiceKey(user: String) = "phub-voice-$user"

// Only settings previews and automatic chat narration opt into PHub.
// Offline features and manual replays continue to use the device voice.
internal fun chatVoice(context: Context, owner: HostOwner, auth: HostAuthClient?): VoiceChoice {
    val user = owner.signedIn
    if (user != null && auth != null) {
        val id = context.getSharedPreferences("chat-settings", 0).getString(cloudVoiceKey(user), null)
        if (id != null) return VoiceChoice(VoiceStyle.CLOUD, phub = PhubSpeech(user, id, auth))
    }
    return VoiceChoice.saved(context)
}
