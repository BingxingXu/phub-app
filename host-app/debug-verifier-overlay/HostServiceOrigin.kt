package __PACKAGE__

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

/** A private IPv4 literal is the destination. Never infer local trust from DNS. */
internal object ServiceOrigin {
    fun local(host:String):Boolean {
        val parts=host.split('.')
        if(parts.size!=4) return false
        val bytes=parts.map {
            val n=it.toIntOrNull() ?: return false
            if(n !in 0..255 || it!=n.toString()) return false
            n
        }
        return bytes[0]==10 || bytes[0]==172 && bytes[1] in 16..31 ||
            bytes[0]==192 && bytes[1]==168 || host=="127.0.0.1"
    }

    fun parse(raw:String):HttpUrl {
        val url=raw.toHttpUrlOrNull() ?: throw IOException("invalid_url: 服务地址无效")
        if(raw.length !in 1..4096 || raw.any { it<=' ' || it=='\\' } ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment!=null ||
            raw.substringAfter("://").substringBefore('/').substringBefore('?').contains('@'))
            throw IOException("invalid_url: 请使用不含凭据的服务地址")
        if(!url.isHttps && (!local(url.host) ||
            !raw.substringBefore('?').substringAfter("://").substringBefore('/').matches(
                Regex(Regex.escape(url.host)+"(:[0-9]{1,5})?"))))
            throw IOException("invalid_url: HTTP 仅允许局域网 IPv4 或 127.0.0.1")
        return url
    }

    fun key(url:HttpUrl):String {
        val host=if(':' in url.host) "[${url.host}]" else url.host
        return "${url.scheme}://$host:${url.port}"
    }

    fun scoped(url:HttpUrl) = !url.isHttps || local(url.host) || url.port!=443
    fun scope(user:String,app:String) = "service-origins-"+HostMediaFiles.digest("$user\u0000$app")

    /** Only a synthetic .invalid name is cleartext-enabled by Android. The per-origin DNS
     * resolver never asks the network and cannot route to another host. Keep the real Host
     * header, request identity and media base URI. HTTPS always uses normal TLS verification. */
    fun call(client:OkHttpClient, request:Request, authorized: () -> Boolean):Call {
        val url=request.url
        if(!ServiceOrigin.scoped(url)) return client.hostCall(request)
        val local=ServiceOrigin.local(url.host)
        val builder=client.newBuilder().followRedirects(false).followSslRedirects(false)
        val alias=if(url.isHttps) url.host else url.host.replace('.','-')+".phub-lan.invalid"
        if(local) {
            val address=InetAddress.getByAddress(url.host.split('.').map { it.toInt().toByte() }.toByteArray())
            builder.proxy(Proxy.NO_PROXY).dns(object:Dns {
                override fun lookup(hostname:String):List<InetAddress> {
                    if(hostname!=alias) throw UnknownHostException("invalid local route")
                    return listOf(address)
                }
            })
        }
        builder.addInterceptor { chain ->
            val original=chain.request()
            if(original.url!=url || !authorized()) throw IOException("host_not_allowed: 授权已失效")
            if(url.isHttps) chain.proceed(original)
            else {
                val wire=original.newBuilder().url(url.newBuilder().host(alias).build())
                    .header("Host",if(url.port==80) url.host else "${url.host}:${url.port}").build()
                chain.proceed(wire).newBuilder().request(original).build()
            }
        }
        return if(local) builder.build().newCall(request) else builder.build().hostCall(request)
    }
}

/** Main-thread consent, shared by SDK requests, native MiniServices, images and video. */
internal class HostServiceOrigins(
    private val activity:ComponentActivity, user:String, app:String, private val name:String,
    private val allowed:Set<String>, private val unrestricted:Boolean,
    private val available:()->Boolean
) {
    private val prefs=activity.applicationContext.getSharedPreferences(ServiceOrigin.scope(user,app),Context.MODE_PRIVATE)
    private val once=ConcurrentHashMap.newKeySet<String>()
    private var prompt:HostSheet?=null
    private val carried get()=prefs.getStringSet("origins",emptySet()).orEmpty()
    fun remembered(url: HttpUrl) = ServiceOrigin.key(url) in carried
    fun rememberForDownload(url: HttpUrl): Boolean {
        if (!available() || !trusted(url) || !ServiceOrigin.scoped(url)) return false
        val key = ServiceOrigin.key(url)
        if (key in carried) return true
        return prefs.edit().putStringSet("origins",carried+key).commit()
    }
    fun origins()=(carried+once).sorted()
    fun clear() { once.clear(); prefs.edit().remove("origins").apply(); dismiss() }
    fun dismiss() { prompt?.dismiss(); prompt=null }
    fun close() { once.clear(); dismiss() }

    private fun declared(url:HttpUrl)=unrestricted || url.host.trimEnd('.') in allowed
    private fun trusted(url:HttpUrl):Boolean {
        if(!url.isHttps && !ServiceOrigin.local(url.host)) return false
        if(!ServiceOrigin.local(url.host) && !declared(url)) return false
        if(!ServiceOrigin.scoped(url)) return true
        val key=ServiceOrigin.key(url)
        return key in once || key in carried
    }

    fun validate(raw:String):HttpUrl {
        val url=ServiceOrigin.parse(raw)
        if(!trusted(url)) throw IOException("host_not_allowed: 该服务地址未获授权")
        return url
    }

    fun authorize(raw:String, done:(String?,String?)->Unit) {
        val url=try { ServiceOrigin.parse(raw.trim()) } catch(e:IOException) {
            done(null,e.message); return
        }
        val local=ServiceOrigin.local(url.host)
        if(!available() || !local && !declared(url)) {
            done(null,"未声明服务主机或网络权限已关闭"); return
        }
        val key=ServiceOrigin.key(url)
        if(trusted(url)) { done(key,null);return }
        if(prompt!=null || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            activity.isFinishing || activity.isDestroyed) { done(null,"请返回小程序重试");return }
        var remember=false
        val sheet=HostSheet(activity,HostTheme(activity),if(local) "允许连接本地服务？" else "允许连接服务？",
            "$name 请求访问以下地址")
        sheet.section(key,0)
        sheet.note(if(url.isHttps) "将验证服务器的 HTTPS 证书。" else
            "HTTP 连接未加密，密码和传输内容可能被读取或更改。请仅在可信网络中使用。",error=!url.isHttps)
        sheet.toggle("记住此选择","仅对当前账号和小程序有效",false) { remember=it }
        var approved=false
        sheet.action("取消") { sheet.dismiss() }
        sheet.action("允许连接",primary=true) {
            if(available() && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                if(remember) prefs.edit().putStringSet("origins",carried+key).apply()
                else once.add(key)
                approved=true
            }
            sheet.dismiss()
        }
        prompt=sheet
        sheet.onClosed = {
            if(prompt===sheet) prompt=null
            if(approved && available() && trusted(url)) done(key,null)
            else done(null,"未允许连接此服务")
        }
        sheet.show()
    }

    fun call(client:OkHttpClient, request:Request):Call =
        ServiceOrigin.call(client,request) { available() && trusted(request.url) }
}
