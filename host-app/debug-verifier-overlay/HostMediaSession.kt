package __PACKAGE__

import android.app.Activity
import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID

/** Only the native host sees access tokens, preview grants, and server session IDs. */
internal class HostMediaSession(private val activity: Activity) {
    private val large = mutableMapOf<String, File>()
    private var mediaReleased = false
    fun releaseMedia() = synchronized(large) {
        mediaReleased = true
        large.values.forEach { it.delete() }
        large.clear()
    }

    private val app = requireNotNull(activity.intent.getStringExtra("app"))
    private val build = requireNotNull(activity.intent.getStringExtra("build"))
    private val account = requireNotNull(activity.intent.getStringExtra("user"))
    private val origin = requireNotNull(hostClientConfig.releaseOrigin).also { require(it.isHttps) }.toString().trimEnd('/')
    private val development = activity.intent.getBooleanExtra("development", false)
    private val release = requireNotNull(activity.intent.getStringExtra("release"))
    private val channel = if (development) "previews" else "releases"
    private val wire = MediaSessionWire
    private val base = "$origin/api/${wire.route}/$channel/$app/$build" + if (development) "" else "/$release"
    private val store = HostSessionStore(activity)
    private val prefs = activity.getSharedPreferences(MediaStorageKeys.PROGRESS, Context.MODE_PRIVATE)
    private val key = HostMediaFiles.digest("$channel:$account:$app:$build")
    private val cache by lazy { HostMediaCache.get(activity).files(MediaStorageKeys.media(channel,account,app)) }
    @Volatile private var grant = ""
    @Volatile private var session = prefs.getString(key, "").orEmpty()
    @Volatile private var revision = 0L
    private val warming by lazy { HostMediaCache.get(activity).preload(key) }
    private val groups by lazy { HostMediaGroup(HostMediaCache.get(activity).preload(MediaStorageKeys.group(key))) }
    @Volatile private var completed: HostMediaGroup.Plan? = null
    @Volatile private var currentGroup: String? = null
    fun groupUsage() = groups.usage()
    fun clearGroups() { completed = null; groups.clear() }
    fun groupPlan(): HostMediaGroup.Plan {
        val branch = session
        val rev = revision
        val list = request("/sessions/$branch/${wire.groupPath}?revision=$rev",null)
        return groups.plan(branch,rev,wire.groupId(list),list).also { if (it.missing == 0L) completed = it }
    }
    fun download(plan: HostMediaGroup.Plan, progress: (Int) -> Unit) {
        fun current() = !Thread.currentThread().isInterrupted && session == plan.branch && revision == plan.revision
        check(current() && wifi() && activity.cacheDir.usableSpace > plan.missing + 64L*1048576)
        groups.download(plan,{ item, file ->
            check(current() && wifi())
            val path = "/sessions/${plan.branch}/${wire.groupPath}/${item.handle}?revision=${plan.revision}"
            val get = open(path,"GET",token())
            try {
                check(get.responseCode == 200)
                payload(get,item.bytes).use { input -> file.outputStream().use { out ->
                    var next = 0L
                    HostNativeImagePolicy.copyBounded(input,out,item.bytes) {
                        check(current())
                        if (out.channel.position() >= next) {
                            check(wifi())
                            next += 524288
                        }
                    }
                }}
                if (get.getHeaderField(wire.external) != null)
                    check(HostMediaFiles.checksum(file) == get.getHeaderField("ETag").trim('"'))
                check(current())
            } finally { get.disconnect() }
        },progress)
        completed = plan
    }
    private val network by lazy { activity.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager }
    private val capacityKey = "preload-$key"
    val capacity: Int get() = prefs.getInt(capacityKey,16)
    fun usage() = warming.groupBytes()
    val capacities = listOf(0,16,64,128)
    fun setCapacity(mb: Int) {
        require(mb in capacities)
        prefs.edit().putInt(capacityKey,mb).apply()
        check(warming.trimGroup(mb * 1048576L) <= mb * 1048576L)
    }
    private fun wifi(): Boolean {
        val caps = network.getNetworkCapabilities(network.activeNetwork) ?: return false
        return caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    // Only warm deterministic upcoming assets. Reading a cached file for
    // display still requires an authorized HEAD on the current frame.
    fun preload(onVideo: (String, File) -> Unit = { _, _ -> }) {
        val branch = session
        val rev = revision
        val limit = capacity * 1048576L
        fun current() = !Thread.currentThread().isInterrupted && session == branch && revision == rev &&
            capacity * 1048576L == limit
        if (limit == 0L || branch.isEmpty() || !current() || !wifi()) return
        if (completed?.let { it.group == currentGroup && groups.complete(it) } == true) return
        val path = "/sessions/$branch/preload"
        val list = request("$path?revision=$rev",null,false)
        check(list.getLong("revision") == rev)
        val assets = list.getJSONArray("assets")
        val seen = mutableSetOf<String>()
        var remaining = limit
        var offered = false
        for (i in 0 until minOf(assets.length(),48)) {
            if (!current() || !wifi()) return
            val asset = assets.getJSONObject(i)
            val size = asset.getLong("bytes")
            val digest = asset.getString("sha256")
            val id = asset.getString("id")
            require(digest.matches(Regex("[0-9a-f]{64}")) && id.matches(Regex("[a-zA-Z0-9_-]{1,128}")))
            if (!seen.add(digest) || size !in 1..minOf(remaining,32L*1048576)) continue
            fun offer(file: File) {
                if (!offered && asset.optBoolean("video") && current()) {
                    offered = true
                    onVideo(digest, file)
                }
            }
            val cached = cache.verified(digest,size)
            if (cached != null) { offer(cached); continue }
            remaining -= size
            val warm = warming.verified(digest,size)
            if (warm != null) { offer(warm); continue }
            if (activity.cacheDir.usableSpace < size + 64L*1048576) return
            warming.storeLimited(digest,size,limit) { target ->
                val get = open("$path/$id?revision=$rev","GET",token())
                try {
                    check(current() && get.responseCode == 200)
                    payload(get,size).use { input -> target.outputStream().use { out ->
                        var next = 0L
                        HostNativeImagePolicy.copyBounded(input,out,size) {
                            check(current())
                            if (out.channel.position() >= next) {
                                check(wifi())
                                next += 524288
                            }
                        }
                    }}
                    check(HostMediaFiles.checksum(target) == digest && current())
                } finally { get.disconnect() }
            }?.let { offer(it) }
        }
    }
    private var failed: Pair<String, JSONObject>? = null

    init {
        listOf(app,build,account,release).forEach { require(UUID.fromString(it).toString() == it) }
    }

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    @Volatile private var verified = false
    fun firstFrame(millis: Long) {
        if (!development && verified && millis in 1L..600000L) {
            request("/first-frame", JSONObject().put("launch", UUID.randomUUID().toString()).put("millis", millis), false)
        }
    }

    fun player(): ByteArray {
        val root = File(activity.cacheDir, DebugBundleVerifier.cacheDirectory(development))
        val file = File(root, "$app/$release/$build/main.lynx.bundle")
        require(file.length() in 1..(48L * 1024 * 1024))
        return file.readBytes().also { require(hash(it) == activity.intent.getStringExtra("playerDigest")); verified = true }
    }

    @Synchronized private fun token(refresh: String? = null): String {
        val auth = HostAuthClient(requireNotNull(hostClientConfig.authOrigin), hostClientConfig.authKey, store)
        check(auth.restore()?.userId == account)
        val current = if (refresh == null) auth.requireSession() else auth.refreshAfterUnauthorized(refresh)
        check(current.userId == account)
        return current.accessToken
    }

    private fun payload(c: HttpURLConnection, size: Long, cached: File? = null): java.io.InputStream {
        c.getHeaderField(wire.external)?.let { address ->
            val digest = c.getHeaderField("ETag").orEmpty().trim('"')
            val scope = c.getHeaderField(ResourceGrant.HEADER)?.let { JSONObject(it) }
            val url = ResourceGrant.external(scope,address,digest,size)
            if (cached != null && cached.length() == size && HostMediaFiles.checksum(cached) == digest)
                return cached.inputStream()
            return ResourceGrant.fetch(url,size)
        }
        if (c.getHeaderField(HostDirectStorage.HEADER) == "1") {
            val plan = HostDirectStorage.readPlan(c.inputStream)
            return HostDirectStorage.stream(plan, cached)
        }
        check(c.contentLengthLong == size)
        return c.inputStream
    }

    private fun open(path: String, method: String, access: String): HttpURLConnection =
        (URL(base + path).hostConnection() as HttpURLConnection).apply {
            requestMethod = method
            setRequestProperty(wire.external,"1")
            if (method == "GET") setRequestProperty(HostDirectStorage.HEADER,"migrate")
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = 8000
            readTimeout = 48000
            setRequestProperty("Authorization","Bearer $access")
            if (path == "/grant" && !development && verified) setRequestProperty(wire.verified,"1")
            if (path != "/grant") setRequestProperty(wire.grant,grant)
        }

    class SlotConflict(val slot: String) : java.io.IOException()

    private fun request(path: String, body: JSONObject?, retry: Boolean = true): JSONObject {
        val access = token()
        val c = open(path, if (body == null) "GET" else "POST", access)
        try {
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type","application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            when (c.responseCode) {
                200 -> return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                    .putOpt("cacheGroup",c.getHeaderField("X-Phub-Session-Group"))
                401 -> if (retry) {
                    token(access)
                    return request(path,body,false)
                }
                404 -> if (retry && path != "/grant") {
                    renew()
                    return request(path,body,false)
                }
                412 -> if (path.endsWith("/saves")) throw SlotConflict(requireNotNull(body).getString("slot"))
                409 -> if (path.endsWith("/sync")) throw OfflineConflict() else if (path.endsWith("/actions")) return request("/sessions/$session", null)
            }
            throw java.io.IOException("Media HTTP ${c.responseCode}")
        } finally { c.disconnect() }
    }

    private fun renew() { grant = request("/grant",JSONObject()).getString("grant") }

    class OfflineBoundary : java.io.IOException()
    class OfflineConflict : java.io.IOException()
    private val pendingKey = "offline:$key:$release"
    private data class Route(val data: JSONObject, val until: Long, val assets: Map<String,Pair<String,Long>>, val position: Int)
    @Volatile private var route: Route? = null
    val offline get() = route != null
    val released get() = !development

    private fun valid(r: Route) {
        if (android.os.SystemClock.elapsedRealtime() >= r.until || store.load()?.userId != account) throw OfflineBoundary()
    }

    @Volatile private var cancelDownload = false
    fun cancelOffline() { cancelDownload = true }
    fun prepare(progress: (Int) -> Unit): JSONObject {
        cancelDownload = false
        fun checkDownload() {
            if (cancelDownload || Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        }
        check(!development && session.isNotBlank() && route == null)
        val start = android.os.SystemClock.elapsedRealtime()
        val root = "/sessions/$session/offline"
        val data = request(root,JSONObject().put("revision",revision).put("requestId",UUID.randomUUID().toString()))
        val id = UUID.fromString(data.getString("id"))
        val files = data.getJSONArray("assets")
        require(files.length() <= 96 && data.getJSONArray("frames").length() in 2..128)
        val assets = mutableMapOf<String,Pair<String,Long>>()
        val local = Route(data,start+data.getLong("ttl").coerceIn(0L,1800000L),assets,0)
        var bytes = 0L
        for (i in 0 until files.length()) {
            checkDownload()
            valid(local)
            val item = files.getJSONObject(i)
            val hash = item.getString("sha256")
            val size = item.getLong("bytes")
            val asset = item.getString("id")
            require(hash.matches(Regex("[0-9a-f]{64}")) && size in 1L..(96L shl 20)-bytes)
            bytes += size
            assets[asset] = hash to size
            progress(i*100/files.length())
            if (cache.verified(hash,size) != null) continue
            requireNotNull(cache.store(hash,size) { target ->
                val c = open("$root/$id/${Uri.encode(asset)}?revision=$revision","GET",token())
                try {
                    verifyMedia(c.responseCode)
                    payload(c,size).use { input -> target.outputStream().use { output ->
                        HostNativeImagePolicy.copyBounded(input,output,size,::checkDownload)
                    }}
                    require(HostMediaFiles.checksum(target) == hash)
                } finally { c.disconnect() }
            })
        }
        valid(local)
        check(assets.values.all { (hash,size) -> cache.verified(hash,size) != null })
        checkDownload()
        route = local
        return data.getJSONArray("frames").getJSONObject(0).getJSONObject("frame")
    }

    private fun advance(local: Route, name: String, value: String): JSONObject {
        valid(local)
        val frames = local.data.getJSONArray("frames")
        val node = frames.getJSONObject(local.position)
        if (name == "ready") return node.getJSONObject("frame")
        val action = if (name=="next" && node.getJSONObject("frame").optJSONObject("video")?.optBoolean("skippable")==true) "ended" else name
        val edges = node.getJSONArray("edges")
        val edge = (0 until edges.length()).map { edges.getJSONObject(it) }
            .firstOrNull { it.getString("action")==action && it.getString("value")==value } ?: throw OfflineBoundary()
        val next = edge.getInt("to")
        val frame = frames.getJSONObject(next).getJSONObject("frame")
        val pending = JSONObject().put("requestId",UUID.randomUUID().toString()).put("revision",revision)
            .put("action",next.toString()).put("value",local.data.getString("id"))
        check(prefs.edit().putString(pendingKey,pending.toString()).commit())
        route = local.copy(position=next)
        return frame
    }

    fun act(name: String, value: String): JSONObject {
        if (name=="offline") return prepare {}
        if (name!="sync" && name!="discard") route?.let { return advance(it,name,value) }
        if (grant.isEmpty()) renew()
        val pending = prefs.getString(pendingKey,"").orEmpty()
        val action = when {
            name=="discard" -> "/sessions/$session" to null
            pending.isNotBlank() -> "/sessions/$session/sync" to JSONObject(pending)
            name=="sync" -> "/sessions/$session" to null
            name=="retry" -> failed
            else -> null
        }
        val body = JSONObject().put("requestId", UUID.randomUUID().toString())
        val (path, data) = action ?: when {
            name == "ready" || name == "retry" -> if (session.isBlank()) "/sessions" to body else "/sessions/$session" to null
            name == "load" -> "/sessions" to body.put("slot",wire.slot(value))
            name == "save" -> "/sessions/$session/saves" to body.put("revision",revision).put("slot",wire.slot(value))
            else -> "/sessions/$session/actions" to body.put("revision",revision).put("action",name).put("value",value)
        }
        failed = data?.let { path to it }
        val response = try { request(path,data) } catch (conflict: SlotConflict) {
            failed = null
            throw conflict
        }
        failed = null
        if (name == "save" || path.endsWith("/saves")) return JSONObject().put("saved",true)
        revision = response.getLong("revision")
        session = response.getString("sessionId")
        route = null
        prefs.edit().putString(key,session).putString(pendingKey,"").apply()
        return response.getJSONObject("frame").also { currentGroup = wire.currentGroup(response) }
    }

    data class Source(val uri: Uri, val headers: Map<String,String> = emptyMap(), val digest: String? = null)

    private class AccessFailure(val status: Int) : java.io.IOException()
    private fun verifyMedia(status: Int) {
        if (status != 200) throw AccessFailure(status)
    }

    fun media(id: String): Source {
        route?.let { local ->
            valid(local)
            val (hash,size) = local.assets[id] ?: throw OfflineBoundary()
            return Source(Uri.fromFile(requireNotNull(cache.verified(hash,size))))
        }
        val branch = session
        val access = token()
        return try {
            authorizedMedia(branch,id,access)
        } catch (error: AccessFailure) {
            if (session != branch) throw error
            val refreshed = when (error.status) {
                401 -> token(access)
                404 -> { renew(); token() }
                else -> throw error
            }
            authorizedMedia(branch,id,refreshed)
        }
    }

    private fun authorizedMedia(branch: String, id: String, access: String): Source {
        val path = "/sessions/$branch/media/${Uri.encode(id)}"
        val head = open(path,"HEAD",access)
        head.setRequestProperty(wire.cache,"1")
        head.setRequestProperty(HostDirectStorage.HEADER,"1")
        val direct: Boolean
        val handle: String?
        val secret: String?
        val size: Long
        val digest: String
        try {
            verifyMedia(head.responseCode)
            direct = head.getHeaderField(HostDirectStorage.HEADER) == "1" || head.getHeaderField(wire.external) != null
            handle = head.getHeaderField(wire.handle)
            secret = head.getHeaderField(wire.key)
            size = head.contentLengthLong
            digest = head.getHeaderField("ETag").orEmpty().trim('"')
            require(digest.matches(Regex("[0-9a-f]{64}")))
        } finally { head.disconnect() }
        check(session == branch && size > 0)
        val hit = cache.verified(digest,size) ?: warming.verified(digest,size)
            ?: if (direct) null else groups.unlock(handle,secret,size,digest,cache)
        if (hit != null) return Source(Uri.fromFile(hit), digest = digest)
        if (!direct && size > 32L*1024*1024) return Source(Uri.parse(base+path), mapOf(
            "Authorization" to "Bearer $access", wire.grant to grant,
            "android-allow-cross-domain-redirect" to "0"))
        val cached = if (direct) groups.ciphertext(handle) else null
        fun download(target: File, sealed: File?) {
            val get = open(path,"GET",access)
            try {
                verifyMedia(get.responseCode)
                payload(get,size,sealed).use { input -> target.outputStream().use { output ->
                    HostNativeImagePolicy.copyBounded(input,output,size) {
                        check(session == branch && !Thread.currentThread().isInterrupted)
                    }
                }}
                check(HostMediaFiles.checksum(target) == digest)
            } finally { get.disconnect() }
        }
        val file = if (size <= 256L * 1048576) cache.store(digest,size) { target ->
            try { download(target,cached) } catch (e: Exception) {
                if (cached == null || e is AccessFailure || session != branch || Thread.currentThread().isInterrupted) throw e
                cached.delete()
                download(target,null)
            }
        } else {
            synchronized(large) { large[digest] } ?: run {
                require(size <= 500L * 1048576 && activity.cacheDir.usableSpace > size + 64L * 1048576)
                val temp = File.createTempFile("media-large-", ".media",activity.cacheDir)
                try {
                    download(temp,null)
                    synchronized(large) {
                        check(!mediaReleased)
                        large[digest]?.also { temp.delete() } ?: temp.also { large[digest] = it }
                    }
                } catch (e: Exception) { temp.delete(); throw e }
            }
        }
        check(session == branch)
        return Source(Uri.fromFile(requireNotNull(file)))
    }
}
