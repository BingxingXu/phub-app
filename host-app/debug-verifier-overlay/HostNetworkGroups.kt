package __PACKAGE__

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

/**
 * Scoped to one verified Lynx page. A durable permission never doubles as a session
 * handle: even when the owner reopens the same app, its JS gets a new random ID.
 */
internal class HostNetworkGroups(
    private val activity: ComponentActivity,
    private val owner: String,
    private val appId: String,
    private val appName: String,
    private val preview: Boolean,
    private val manifest: JSONObject?,
    private val allowed: (HttpUrl) -> Boolean,
    private val active: () -> Boolean,
) {
    private class Lease(val group: NetworkGroup, val grant: String, val persist: Boolean) {
        val temporary = GroupedCookies(group)
        var volatileCookies = "[]"
    }

    private val context = activity.applicationContext
    private val store = store(context, owner)
    private val handles = ConcurrentHashMap<String, Lease>()
    private val page = UUID.randomUUID().toString()
    private var pending = false
    private var prompt: HostSheet? = null
    private var listening = false
    @Volatile private var closed = false

    var onRevoked: (Set<String>) -> Unit = {}
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val removed = intent.getStringArrayListExtra("removed") ?: return
            val stale = handles.filterValues { it.grant in removed }.keys
            stale.forEach { handles.remove(it) }
            if (!closed && stale.isNotEmpty()) onRevoked(stale)
        }
    }

    private fun foreground() = !closed && !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && active()

    private suspend fun ask(group: NetworkGroup, persist: Boolean): Boolean = suspendCancellableCoroutine { result ->
        val sheet = HostSheet(activity, HostTheme(activity), "允许共享登录状态？",
            "$appName${if (preview) "（预览）" else ""} 请求在以下来源间共享登录状态")
        prompt = sheet
        sheet.section(group.id, 0)
        group.origins.forEach { sheet.note(it) }
        sheet.note(if (persist) "允许后将记住授权，并在本机加密保存长期登录凭据。你可以随时撤销。"
            else "仅本次打开有效，关闭小程序后清除。")
        var approved = false
        sheet.action("取消") { sheet.dismiss() }
        sheet.action(if (persist) "允许并记住" else "允许本次", primary = true) {
            approved = foreground()
            sheet.dismiss()
        }
        sheet.onClosed = {
            if (prompt === sheet) prompt = null
            if (result.isActive) result.resume(approved)
        }
        result.invokeOnCancellation { activity.runOnUiThread { sheet.dismiss() } }
        sheet.show()
    }

    private fun scope(group: NetworkGroup) = HostMediaFiles.digest(JSONArray()
        .put(appId).put(preview).put(group.id).put(JSONArray(group.origins)).toString())

    fun create(url: HttpUrl, options: JSONObject, complete: (String?, String?) -> Unit) {
        if (pending) return complete(null, "busy")
        if (!foreground()) return complete(null, "permission_denied")
        val id = options.opt("group") as? String ?: return complete(null, "invalid_options")
        if (options.keys().asSequence().any { it != "group" && it != "persist" } ||
            options.has("persist") && options.opt("persist") !is Boolean) return complete(null, "invalid_options")
        val persist = options.optBoolean("persist", false)
        pending = true
        activity.lifecycleScope.launch {
            val handle = try {
                val group = withContext(Dispatchers.IO) { NetworkGroup.resolve(manifest, id) }
                if (!group.accepts(url) || !allowed(url) || !group.origins.all { allowed(it.toHttpUrl()) }) throw SecurityException()
                if (!listening) {
                    ContextCompat.registerReceiver(context, receiver, IntentFilter(action(context)),
                        ContextCompat.RECEIVER_NOT_EXPORTED)
                    listening = true
                }
                val key = scope(group)
                val (version, previous) = withContext(Dispatchers.IO) {
                    prune(context, store)
                    store.locked { ledger ->
                        ledger.revision to ledger.find(key, persist, page)
                    }
                }
                if (!foreground()) throw SecurityException()
                if (previous == null && !ask(group, persist)) throw SecurityException()
                if (!foreground()) throw SecurityException()
                withContext(Dispatchers.IO) {
                    if (!active()) throw SecurityException()
                    store.locked(write = previous == null) { ledger ->
                        if (closed || ledger.revision != version) throw SecurityException()
                        if (persist) NetworkGroupCipher.key(owner)
                        val grant = previous ?: ledger.issue(version, JSONObject()
                            .put("scope", key).put("appId", appId).put("appName", appName.take(96))
                            .put("preview", preview).put("group", group.id).put("origins", JSONArray(group.origins))
                            .put("persist", persist).put("page", if (persist) "" else page)
                            .put("pid", if (persist) 0 else android.os.Process.myPid()))
                        ledger.requireGrant(grant)
                        handles.entries.firstOrNull { it.value.grant == grant }?.key ?: run {
                            val result = "ng:${UUID.randomUUID()}"
                            handles[result] = Lease(group, grant, persist)
                            result
                        }
                    }
                }
            } catch (_: Exception) {
                null
            } finally {
                pending = false
            }
            if (handle != null && foreground() && handles.containsKey(handle)) complete(handle, null)
            else complete(null, "permission_denied")
        }
    }

    private fun lease(id: String, url: HttpUrl? = null): Lease {
        val lease = handles[id] ?: throw SecurityException()
        if (closed || !active() || (url != null && (!lease.group.accepts(url) || !allowed(url)))) throw SecurityException()
        return lease
    }

    fun check(id: String, url: HttpUrl) {
        val lease = lease(id, url)
        store.locked { it.requireGrant(lease.grant) }
    }

    fun header(id: String, url: HttpUrl): String? = access(id, url, null)

    fun save(id: String, url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) check(id, url) else access(id, url, cookies)
    }

    private fun access(id: String, url: HttpUrl, updates: List<Cookie>?): String? {
        val lease = lease(id, url)
        return store.locked(write = lease.persist && updates != null) { ledger ->
            val row = ledger.requireGrant(lease.grant)
            if (closed) throw SecurityException()
            val aad = lease.grant + scope(lease.group)
            val jar = if (!lease.persist) lease.temporary else GroupedCookies(lease.group).apply {
                if (row.has("jar")) restore(NetworkGroupCipher.open(owner, aad, row.getString("jar")), true)
                restore(lease.volatileCookies, false)
            }
            if (updates != null) {
                jar.save(url, updates)
                if (lease.persist) {
                    row.put("jar", NetworkGroupCipher.seal(owner, aad, jar.encode(true)))
                    lease.volatileCookies = jar.encode(false)
                }
            }
            jar.header(url)
        }
    }

    fun clear(id: String) {
        if (!revoke(context, owner, lease(id).grant)) throw SecurityException()
    }

    fun revokeApp() = revokeApp(context, owner, appId, preview)

    fun close() {
        if (closed) return
        closed = true
        prompt?.dismiss()
        if (!listening) return
        context.unregisterReceiver(receiver)
        handles.clear()
        // The page may close just as IO finishes issuing a temporary grant. Page
        // cleanup must not cancel an unrelated prompt in a different window.
        runCatching {
            store.locked(write = true) { ledger ->
                ledger.revoke(invalidatePending = false) { _, row -> row.optString("page") == page }
            }
        }
    }

    companion object {
        private fun action(context: Context) = "${context.packageName}.NETWORK_GROUP_REVOKED"
        private fun store(context: Context, owner: String) =
            NetworkGroupStore(File(context.noBackupFilesDir, "network-groups-v1"), HostMediaFiles.digest(owner))

        // The OS can kill a slot without running Activity.onDestroy. No temporary
        // cookies are on disk. Drop only orphaned permission descriptions.
        private fun prune(context: Context, store: NetworkGroupStore) {
            val manager = context.getSystemService(ActivityManager::class.java) ?: return
            val candidates = store.locked { ledger ->
                ledger.ids().filter { !ledger.requireGrant(it).getBoolean("persist") }
                    .associateWith { ledger.requireGrant(it).getInt("pid") }
            }
            if (candidates.isEmpty()) return
            val alive = manager.runningAppProcesses?.filter { it.uid == android.os.Process.myUid() }
                ?.map { it.pid }?.toSet() ?: return
            if (android.os.Process.myPid() !in alive) return
            val dead = candidates.filterValues { it !in alive }.keys
            if (dead.isNotEmpty()) store.locked(write = true) { ledger ->
                ledger.revoke(invalidatePending = false) { id, _ -> id in dead }
            }
        }

        fun grants(context: Context, owner: String): List<Map<String, Any>> {
            val store = store(context, owner)
            prune(context, store)
            return store.locked { ledger ->
                ledger.ids().map { id ->
                    val row = ledger.requireGrant(id)
                    val origins = row.getJSONArray("origins")
                    mapOf("grantId" to id, "appId" to row.getString("appId"), "appName" to row.getString("appName"),
                        "preview" to row.getBoolean("preview"), "group" to row.getString("group"),
                        "origins" to List(origins.length()) { origins.getString(it) }, "persist" to row.getBoolean("persist"))
                }
            }
        }

        private fun remove(context: Context, owner: String, selector: (String, JSONObject) -> Boolean): Boolean {
            val removed = store(context, owner).locked(write = true) { it.revoke(predicate = selector) }
            if (removed.isEmpty()) return false
            context.sendBroadcast(Intent(action(context)).setPackage(context.packageName)
                .putStringArrayListExtra("removed", ArrayList(removed)))
            return true
        }

        fun revoke(context: Context, owner: String, grantId: String) =
            remove(context, owner) { id, _ -> id == grantId }

        fun revokeAll(context: Context, owner: String) = remove(context, owner) { _, _ -> true }

        fun revokeApp(context: Context, owner: String, appId: String, preview: Boolean) =
            remove(context, owner) { _, row ->
                row.getString("appId") == appId && row.getBoolean("preview") == preview
            }
    }
}

/** Called only while holding the account's file lock, including key creation in another process. */
private object NetworkGroupCipher {
    fun key(owner: String): SecretKey {
        val alias = "phub.network.v1." + HostMediaFiles.digest(owner)
        val provider = "AndroidKeyStore"
        val keys = KeyStore.getInstance(provider).apply { load(null) }
        return keys.getKey(alias, null) as? SecretKey ?:
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, provider).run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
                generateKey()
            }
    }

    fun seal(owner: String, aad: String, jar: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(owner))
        cipher.updateAAD(aad.toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(jar.toByteArray()), Base64.NO_WRAP)
    }

    fun open(owner: String, aad: String, encoded: String): String {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(owner), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(aad.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }
}
