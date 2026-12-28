package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exercise the real Rust stream transport without model downloads or account credentials. */
class RigChatProviderTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    private fun service(current: () -> Boolean = { true }): HostChatService {
        assumeTrue(BuildConfig.PHUB_RIG && BuildConfig.PHUB_FLUTTER_HOST &&
            app.packageName == "com.mydeepdesign.phub.community.minigametest")
        // The legacy build deliberately omits the optional Flutter source directory.
        val type = app.classLoader.loadClass("com.mydeepdesign.phub.RigChatProvider")
        val constructor = type.getConstructor(ChatModelProvider::class.java, Function0::class.java)
        return HostChatService(app, null, null, homeAgent = {
            constructor.newInstance(it, current) as ChatModelProvider
        })
    }

    @Test fun streamCommitsExactlyOnceAndNextTurnIncludesHistory() {
        val service = service()
        val account = HOST_GUEST
        val scope = HostChatLimits.newSession()
        val role = BuiltinRole.card(app)
        val chunks = StringBuilder()
        var calls = 0
        try {
            val provider = ChatModelProvider { request ->
                calls++
                assertEquals("问候", request.messages.last().content)
                val emit = checkNotNull(request.delta)
                emit("你")
                emit("好")
                "你好"
            }
            val reply = service.send(account, scope, role, "", "问候", HostChatCall(),
                provider = provider) { chunks.append(it) }
            assertEquals("你好", reply)
            assertEquals(reply, chunks.toString())
            assertEquals(1, calls)
            assertEquals(listOf("问候", "你好"), service.history(account, scope, role.id).map { it.content })
            val second = ChatModelProvider { request ->
                assertEquals(listOf("问候", "你好", "再见"), request.messages.takeLast(3).map { it.content })
                "挥手"
            }
            assertEquals("挥手", service.send(account, scope, role, "", "再见", HostChatCall(), provider = second))
            assertEquals(4, service.history(account, scope, role.id).size)
        } finally {
            service.clearThread(account, scope, role.id)
        }
    }

    @Test fun cancelledAndRevokedTurnsDoNotCommit() {
        var current = true
        val service = service { current }
        val account = HOST_GUEST
        val scope = HostChatLimits.newSession()
        val role = BuiltinRole.card(app)
        try {
            for (cancel in listOf(true, false)) {
                val call = HostChatCall()
                val model = ChatModelProvider { request ->
                    repeat(8) { request.delta!!.invoke("片") }
                    "片".repeat(8)
                }
                var count = 0
                assertThrows(HostChatCancelledException::class.java) {
                    service.send(account, scope, role, "", "停止", call, provider = model) {
                        count++
                        if (cancel) call.cancel() else current = false
                    }
                }
                assertEquals(1, count)
                assertTrue(service.history(account, scope, role.id).isEmpty())
            }
        } finally {
            service.clearThread(account, scope, role.id)
        }
    }
}
