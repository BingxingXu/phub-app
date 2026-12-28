package __PACKAGE__

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** Only exact HTTPS origins. OkHttp uses its public suffix data, including private suffixes. */
internal class NetworkGroup private constructor(val id: String, val origins: List<String>) {
    fun accepts(url: HttpUrl) = url.isHttps && url.port == 443 && url.username.isEmpty() &&
        url.password.isEmpty() && url.fragment == null && "https://${url.host}" in origins

    companion object {
        private val name = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")
        private val origin = Regex("https://[a-zA-Z0-9.-]+(:443)?/?")
        private val label = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

        fun resolve(manifest: JSONObject?, id: String): NetworkGroup {
            val rows = requireNotNull(manifest?.optJSONArray("networkGroups"))
            require(rows.length() in 1..16 && name.matches(id))
            val row = (0 until rows.length()).map { rows.getJSONObject(it) }
                .single { it.opt("id") == id }
            val raw = row.getJSONArray("origins")
            require(raw.length() in 1..16)
            val urls = List(raw.length()) { i ->
                val value = raw.get(i) as String
                require(value.length <= 272 && origin.matches(value))
                value.toHttpUrl().also { url ->
                    require(url.host.length <= 253 && url.host.split('.').all(label::matches))
                }
            }
            val domain = requireNotNull(urls.first().topPrivateDomain())
            require(urls.all { it.topPrivateDomain() == domain })
            val origins = urls.map { "https://${it.host}" }.sorted()
            require(origins.distinct().size == origins.size)
            return NetworkGroup(id, origins)
        }
    }
}

/** Remember the setting origin so reparsing never promotes a host-only cookie. */
internal class GroupedCookies(private val group: NetworkGroup) {
    private data class Row(val source: String, val cookie: Cookie)
    private val rows = mutableListOf<Row>()

    fun header(url: HttpUrl, now: Long = System.currentTimeMillis()): String? {
        if (!group.accepts(url)) throw SecurityException()
        return rows.map { it.cookie }.filter { it.expiresAt > now && it.matches(url) }
            .sortedByDescending { it.path.length }.joinToString("; ") { "${it.name}=${it.value}" }.ifEmpty { null }
    }

    fun save(url: HttpUrl, cookies: List<Cookie>, now: Long = System.currentTimeMillis()) {
        if (!group.accepts(url)) throw SecurityException()
        for (c in cookies) {
            if (c.toString().length > 4096) continue
            if (c.name.startsWith("__Host-") && (!c.hostOnly || !c.secure || c.path != "/")) continue
            if (c.name.startsWith("__Secure-") && !c.secure) continue
            if (c.hostOnly && c.domain != url.host) continue
            if (!c.hostOnly && c.domain != url.host && !url.host.endsWith(".${c.domain}")) continue
            val base = runCatching { "https://${c.domain}".toHttpUrl().topPrivateDomain() }.getOrNull() ?: continue
            if (base != url.topPrivateDomain()) continue
            rows.removeAll {
                val old = it.cookie
                old.name == c.name && old.domain == c.domain && old.path == c.path
            }
            if (c.expiresAt > now) rows.add(Row("https://${url.host}", c))
        }
        rows.removeAll { it.cookie.expiresAt <= now }
        while (rows.size > 48) rows.removeAt(0)
    }

    fun encode(persistent: Boolean): String {
        val result = JSONArray()
        for ((source, cookie) in rows) {
            if (cookie.persistent == persistent) result.put(JSONArray().put(source).put(cookie.toString()))
        }
        return result.toString()
    }

    fun restore(value: String, persistent: Boolean) {
        val data = JSONArray(value)
        require(data.length() <= 48)
        for (i in 0 until data.length()) {
            val row = data.getJSONArray(i)
            val source = row.getString(0).toHttpUrl()
            if (!group.accepts(source)) continue
            val cookie = Cookie.parse(source, row.getString(1)) ?: continue
            if (cookie.persistent == persistent) save(source, listOf(cookie))
        }
    }
}

/**
 * One private index per account. Lock a sibling inode across atomic replacement, and
 * serialize threads in each JVM because FileChannel throws on overlapping local locks.
 * IDs are never reused. Both granting and writing cookies check the live index under
 * that same lock, so a delayed response cannot repopulate a revoked grant.
 */
internal class NetworkGroupStore(private val root: File, private val account: String) {
    class Ledger(private val index: JSONObject) {
        private val grants = index.getJSONObject("grants")
        val revision get() = index.getString("revision")
        fun ids() = grants.keys().asSequence().toList()
        fun requireGrant(id: String): JSONObject = grants.optJSONObject(id) ?: throw SecurityException()
        fun find(scope: String, persist: Boolean, page: String): String? = ids().firstOrNull {
            val grant = requireGrant(it)
            grant.getString("scope") == scope && grant.getBoolean("persist") == persist &&
                (persist || grant.getString("page") == page)
        }

        fun issue(expected: String, metadata: JSONObject): String {
            if (expected != revision) throw SecurityException()
            // Another window may have received consent while this sheet was open.
            // Reuse its durable grant, so revocation invalidates both windows.
            find(metadata.getString("scope"), metadata.getBoolean("persist"), metadata.getString("page"))
                ?.let { return it }
            require(grants.length() < 128)
            val id = UUID.randomUUID().toString()
            grants.put(id, metadata)
            return id
        }

        fun revoke(invalidatePending: Boolean = true, predicate: (String, JSONObject) -> Boolean): List<String> {
            val removed = ids().filter { predicate(it, requireGrant(it)) }
            removed.forEach { grants.remove(it) }
            // Invalidate pending consent even when the old account had no grants.
            if (invalidatePending) index.put("revision", UUID.randomUUID().toString())
            return removed
        }
    }

    fun <T> locked(write: Boolean = false, block: (Ledger) -> T): T = synchronized(monitor) {
        check(root.isDirectory || root.mkdirs())
        RandomAccessFile(File(root, "$account.lock"), "rw").use { lock ->
            lock.channel.lock().use {
                val file = File(root, "$account.json")
                val exists = file.isFile
                val index = if (exists) JSONObject(file.readText()) else JSONObject()
                    .put("revision", UUID.randomUUID().toString()).put("grants", JSONObject())
                val result = block(Ledger(index))
                if (!exists || write) {
                    val tmp = File(root, "$account.tmp")
                    try {
                        tmp.outputStream().use { output ->
                            output.write(index.toString().toByteArray())
                            output.fd.sync()
                        }
                        check(tmp.renameTo(file))
                    } finally { tmp.delete() }
                }
                result
            }
        }
    }

    private companion object { val monitor = Any() }
}
