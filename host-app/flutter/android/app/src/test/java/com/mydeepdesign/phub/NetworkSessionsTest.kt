package com.mydeepdesign.phub

import android.content.SharedPreferences
import okhttp3.Cookie
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class NetworkSessionsTest {
    private val data=mutableMapOf<String,String>()
    private inline fun <reified T> mock(noinline fn:(Any,String,Array<out Any?>)->Any?) =
        Proxy.newProxyInstance(T::class.java.classLoader,arrayOf(T::class.java)) { self,m,a ->
            fn(self,m.name,a?:emptyArray())
        } as T
    private val prefs=mock<SharedPreferences> { _,op,a ->
        when(op) {
            "getString" -> data[a[0]] ?: a[1]
            "edit" -> mock<SharedPreferences.Editor> { self,method,p ->
                if(method=="putString") data[p[0] as String]=p[1] as String
                if(method=="remove") data.remove(p[0])
                self
            }
            else -> error(op)
        }
    }

    @Test fun scopedSessionSurvivesReopenAndRespectsExpiryAndPath() {
        val url=ServiceOrigin.parse("https://example.org/a/login")
        val jar=NetworkSessions(prefs)
        fun set(value:String)=jar.save(url,listOf(checkNotNull(Cookie.parse(url,value))))
        set("id=test; HttpOnly; Secure; Path=/a")
        assertEquals("id=test",NetworkSessions(prefs).header(url))
        for (other in listOf("https://example.org/b","https://example.org:444/a","https://cdn.example.org/a"))
            assertNull(jar.header(ServiceOrigin.parse(other)))
        set("id=x; Path=/a; Max-Age=0")
        assertNull(jar.header(url))
        set("id=other; Path=/")
        jar.clear(url)
        assertNull(jar.header(url))
    }

    @Test fun requestsRejectCredentialsAndUnknownMethods() {
        fun parse(raw:String)=HostNetworkOptions.parse(raw) {}
        assertEquals("GET",parse("{}").method)
        assertEquals("{}",parse("""{"method":"POST","body":"{}","headers":{"Content-Type":"application/json"}}""").body)
        for (raw in listOf("""{"method":"CONNECT"}""","""{"body":"1"}""","""{"headers":{"Cookie":"x"}}""","""{"timeout":0}"""))
            assertTrue(runCatching { parse(raw) }.isFailure)
    }
}
