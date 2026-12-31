package __PACKAGE__

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.*
import java.io.File
import java.util.WeakHashMap

/** Only the app UID may use this endpoint. No component exposes it to the page bridge. */
class MiniHostProvider : ContentProvider() {
    private val sessionChanges = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        val app = requireNotNull(context)
        app.contentResolver.notifyChange(app.miniHostUri().buildUpon().appendPath("workbench_host_session").build(),null)
    }
    private val companionChanges = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key.startsWith(COMPANION_POLICY_PREFIX)) {
            val app = requireNotNull(context)
            app.contentResolver.notifyChange(app.miniHostUri().buildUpon().appendPath(COMPANION_PREFS).build(), null)
        }
    }
    override fun onCreate(): Boolean {
        requireNotNull(context).getSharedPreferences(COMPANION_PREFS, 0)
            .registerOnSharedPreferenceChangeListener(companionChanges)
        requireNotNull(context).getSharedPreferences("workbench_host_session",0)
            .registerOnSharedPreferenceChangeListener(sessionChanges)
        return true
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, where: String?, args: Array<out String>?) = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid() == Process.myUid())
        val app = requireNotNull(context)
        if (method == "infer") return SlotInference.accept(app,requireNotNull(extras))
        val name = requireNotNull(arg)
        if (method == "guestInstallation") return Bundle().apply {
            putString("installation", AppGuestInstallation.read(app, name))
        }
        if (method == "refresh") {
            val used = requireNotNull(requireNotNull(extras).unpack().getString("used"))
            val status = try {
                val client = HostAuthClient(requireNotNull(hostClientConfig.authOrigin),
                    hostClientConfig.authKey, HostSessionStore(app))
                if (client.restore()?.userId != name) throw HostAuthMissingException()
                client.refreshAfterUnauthorized(used)
                200
            } catch (_: HostAuthMissingException) {
                -1
            } catch (_: HostNetworkException) {
                -2
            } catch (error: HostAuthHttpException) {
                error.status
            }
            return Bundle().apply { putInt("status", status) }
        }
        require(sharedNamespace(name))
        val prefs = app.getSharedPreferences(name,0)
        val input = requireNotNull(extras).unpack()
        return when (method) {
            "read" -> {
                val key = input.getString("key")
                val out = Bundle()
                if (key == null) prefs.all.forEach { (k,v) -> out.putSetting(k,v) }
                else if (prefs.contains(key)) out.putSetting(key,prefs.all[key])
                out.pack(app)
            }
            "write" -> {
                val edit = prefs.edit()
                if (input.getBoolean("clear")) edit.clear()
                val changes = requireNotNull(input.getBundle("changes"))
                for (k in changes.keySet()) when (val v = changes.get(k)) {
                    null -> edit.remove(k)
                    is String -> edit.putString(k,v)
                    is Int -> edit.putInt(k,v)
                    is Boolean -> edit.putBoolean(k,v)
                    is Float -> edit.putFloat(k,v)
                    is Long -> edit.putLong(k,v)
                    is ArrayList<*> -> edit.putStringSet(k,v.filterIsInstance<String>().toSet())
                    else -> error("Invalid preference")
                }
                val ok = if (input.getBoolean("sync")) edit.commit() else { edit.apply(); true }
                Bundle().apply { putBoolean("ok",ok) }
            }
            else -> error("Unknown operation")
        }
    }
}

private val namespaces = setOf("phub_model","chat-settings","game_companion","home_role_profiles","miniGame","avatar-layout",
    "installed-role-media","zipvoice-samples","app_proxy","host-language","video-library-v1","mini-runtime-errors")
internal fun sharedNamespace(name: String) = '/' !in name && (name in namespaces ||
    listOf("workbench_","service-origins-","watch-","installed-service-names:").any(name::startsWith))

internal fun Context.miniHostUri(): Uri = Uri.parse("content://$packageName.mini.host")

private fun Bundle.putSetting(key: String, v: Any?) {
    when (v) {
        null -> putString(key,null)
        is String -> putString(key,v)
        is Boolean -> putBoolean(key,v)
        is Int -> putInt(key,v)
        is Long -> putLong(key,v)
        is Float -> putFloat(key,v)
        is Set<*> -> putStringArrayList(key,ArrayList(v.filterIsInstance<String>()))
        else -> error("Unsupported setting")
    }
}

// Large game saves and catalogs must not exhaust the process-wide Binder transaction buffer.
// Both sides own their descriptor. The cache file is unlinked before it leaves the sender.
internal fun Bundle.pack(context: Context): Bundle {
    val parcel = Parcel.obtain()
    try {
        parcel.writeBundle(this)
        if (parcel.dataSize() < 96000) return Bundle().apply { putBundle("inline",this@pack) }
        val temp = File.createTempFile("mini-ipc-",null,context.cacheDir)
        try {
            temp.writeBytes(parcel.marshall())
            return Bundle().apply { putParcelable("file",ParcelFileDescriptor.open(temp,ParcelFileDescriptor.MODE_READ_ONLY)) }
        } finally { temp.delete() }
    } finally { parcel.recycle() }
}

@Suppress("DEPRECATION")
internal fun Bundle.unpack(): Bundle {
    getBundle("inline")?.let { return it }
    val fd = requireNotNull(getParcelable<ParcelFileDescriptor>("file"))
    val bytes = ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
    val parcel = Parcel.obtain()
    try {
        parcel.unmarshall(bytes,0,bytes.size)
        parcel.setDataPosition(0)
        return requireNotNull(parcel.readBundle())
    } finally { parcel.recycle() }
}

@Suppress("DEPRECATION")
internal fun Context.hostCall(method: String, name: String, request: Bundle): Bundle {
    val packed = request.pack(this)
    return try {
        requireNotNull(contentResolver.call(miniHostUri(),method,name,packed))
    } finally { packed.getParcelable<ParcelFileDescriptor>("file")?.close() }
}

/** Single writer for shared settings. Editors send only changed keys, never stale snapshots. */
@Suppress("DEPRECATION")
internal class SlotPreferences(private val app: Context, private val name: String) : SharedPreferences {
    private fun read(key: String? = null) =
        app.hostCall("read",name,Bundle().apply { putString("key",key) }).unpack()
    override fun getAll(): Map<String, *> {
        val values = read()
        return values.keySet().associateWith { key ->
            val v = values.get(key)
            if (v is ArrayList<*>) v.toSet() else v
        }
    }
    override fun contains(key: String) = read(key).containsKey(key)
    override fun getString(key: String, default: String?) = read(key).getString(key) ?: default
    override fun getStringSet(key: String, default: MutableSet<String>?) =
        read(key).getStringArrayList(key)?.toMutableSet() ?: default
    override fun getBoolean(key: String, default: Boolean) = read(key).getBoolean(key,default)
    override fun getInt(key: String, default: Int) = read(key).getInt(key,default)
    override fun getLong(key: String, default: Long) = read(key).getLong(key,default)
    override fun getFloat(key: String, default: Float) = read(key).getFloat(key,default)
    override fun edit(): SharedPreferences.Editor = Editor()
    private inner class Editor : SharedPreferences.Editor {
        private val changes = Bundle()
        private var clear = false
        override fun putString(key: String, value: String?) = apply { changes.putString(key,value) }
        override fun putStringSet(key: String, value: MutableSet<String>?) = apply { changes.putSetting(key,value) }
        override fun putBoolean(key: String, value: Boolean) = apply { changes.putBoolean(key,value) }
        override fun putInt(key: String, value: Int) = apply { changes.putInt(key,value) }
        override fun putLong(key: String, value: Long) = apply { changes.putLong(key,value) }
        override fun putFloat(key: String, value: Float) = apply { changes.putFloat(key,value) }
        override fun remove(key: String) = putString(key,null)
        override fun clear() = apply { clear = true }
        override fun commit() = send(true)
        override fun apply() { send(false) }
        private fun send(sync: Boolean): Boolean {
            val result = app.hostCall("write",name,Bundle().apply {
                putBoolean("sync",sync)
                putBoolean("clear",clear)
                putBundle("changes",changes)
            })
            changes.clear()
            clear = false
            return result.getBoolean("ok")
        }
    }

    // Account invalidation is also enforced at the task root, even for suspended renderers.
    private val listeners = WeakHashMap<SharedPreferences.OnSharedPreferenceChangeListener,Unit>()
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            synchronized(listeners) { listeners.keys.toList() }.forEach { it.onSharedPreferenceChanged(this@SlotPreferences,null) }
        }
    }
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        synchronized(listeners) {
            if (listeners.isEmpty()) app.contentResolver.registerContentObserver(app.miniHostUri().buildUpon().appendPath(name).build(),false,observer)
            listeners[listener] = Unit
        }
    }
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        synchronized(listeners) {
            if (listeners.remove(listener) != null && listeners.isEmpty()) app.contentResolver.unregisterContentObserver(observer)
        }
    }
}
