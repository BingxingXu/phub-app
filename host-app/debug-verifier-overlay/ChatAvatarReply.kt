package __PACKAGE__

/** Only a leading control line belongs to the host. Keep it out of speech and persisted text,
 * even when a provider splits the marker across tokens or returns only a final response. */
internal class ChatAvatarReply(
    val instruction: String,
    private val dispatch: (String, String) -> Unit,
) {
    private val pending = StringBuilder()
    private var decided = false
    private val marker = "[avatar:"
    private val header = Regex("""^\[avatar:([A-Za-z0-9_一-龥-]{1,40}),([A-Za-z0-9_一-龥-]{1,40})]""")

    private fun parse(text: String, final: Boolean): String? {
        val value = text.trimStart()
        if (!final && marker.startsWith(value)) return null
        if (!value.startsWith(marker)) return text
        val end = value.indexOf(']')
        if (end < 0 && !final && value.length <= 96 && '\n' !in value) return null
        val match = header.find(value)
        if (!decided && match != null) dispatch(match.groupValues[1], match.groupValues[2])
        return if (end in 0..96) value.substring(end + 1).trimStart()
            else value.substringAfter('\n', "")
    }

    fun delta(chunk: String, emit: (String) -> Unit) {
        if (decided) return emit(chunk)
        pending.append(chunk)
        val visible = parse(pending.toString(), false) ?: return
        decided = true
        pending.clear()
        if (visible.isNotEmpty()) emit(visible)
    }

    fun finish(raw: String): String {
        val visible = checkNotNull(parse(raw, true)).trim()
        decided = true
        if (visible.isEmpty()) throw HostChatException("empty_reply", tr(R.string.host_local_empty))
        return visible
    }
}
