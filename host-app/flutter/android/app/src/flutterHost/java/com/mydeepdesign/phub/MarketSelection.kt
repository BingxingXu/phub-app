package com.mydeepdesign.phub

/** A website selection is a lookup key only. The host supplies every installable field. */
internal fun <T> marketItemById(
    id: String,
    key: (T) -> String,
    page: (String?) -> Pair<List<T>, String?>,
): T? {
    var cursor: String? = null
    val seen = mutableSetOf<String>()
    repeat(100) {
        val (items, next) = page(cursor)
        val matches = items.filter { key(it) == id }
        if (matches.isNotEmpty()) return matches.singleOrNull()
        if (next == null || !seen.add(next)) return null
        cursor = next
    }
    return null
}
