package __PACKAGE__

internal data class CatalogLabels(val category: String, val tags: List<String>)

internal data class HostReaction(val liked: Boolean, val favorite: Boolean, val likes: Long)

internal data class DirectoryItem(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val tags: List<String>,
    val summary: String = description,
) {
    fun matches(query: String, group: String?, tag: String?) =
        (group == null || category == group) && (tag == null || tag in tags) &&
            (query.isBlank() || (listOf(name, description, summary, category) + tags).any { it.contains(query, ignoreCase = true) })
}

internal fun marketColumns(widthDp: Float) = when {
    widthDp >= 1040f -> 3
    widthDp >= 680f -> 2
    else -> 1
}

internal fun cleanMarketTags(values: List<String>): List<String> {
    val statuses = setOf("已下载", "未下载", "可更新", "有更新", "downloaded", "not downloaded", "update available")
    return values.map { it.trim().trimStart('#').trim() }
        .filter { it.isNotEmpty() && it.lowercase() !in statuses }.distinctBy { it.lowercase() }
}
