package __PACKAGE__

internal object MediaSessionWire {
    const val route = "media-sessions"
    const val module = "MediaSession"
    const val grant = "X-Phub-Session-Grant"
    const val cache = "X-Phub-Session-Cache"
    const val external = "X-Phub-Session-External"
    const val verified = "X-Phub-Session-Verified"
    const val handle = "X-Phub-Session-Handle"
    const val key = "X-Phub-Session-Key"
    const val groupPath = "group"
    const val HEADER = "X-Phub-Media-Session"

    fun negotiate(builder: okhttp3.Request.Builder) { builder.header(HEADER, "1") }

    fun groupId(json: org.json.JSONObject): String {
        return json.getString("group").also { require(it.matches(Regex("[a-zA-Z0-9_-]{1,96}"))) }
    }

    fun currentGroup(response: org.json.JSONObject): String? {
        return response.optString("cacheGroup").takeIf { it.isNotEmpty() }
    }

    fun slot(value: String): String {
        require(value.matches(Regex("[a-zA-Z0-9_-]{1,96}")))
        return value
    }

}

// Existing installations and rollback builds must address the same private
// files and pending commits. These identifiers grant no network access.
internal object MediaStorageKeys {
    const val PROGRESS = "vf-progress"
    const val PREVIEW = "local-vf"
    fun media(channel: String, account: String, app: String) = "vf-$channel:$account:$app"
    fun group(key: String) = "episode:$key"
    fun avatar(owner: String, app: String) = "vf:$owner:$app"
    fun preview(owner: String?) = "vf:$owner"
}
