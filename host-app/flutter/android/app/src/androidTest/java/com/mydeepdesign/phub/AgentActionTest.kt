package com.mydeepdesign.phub

import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.Rule
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AgentActionTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun oneShotConsentAndCancellation() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val packet = JSONObject("""{"scene":"过桥","observation":"门厅","actions":[{"id":"left","label":"向左"}]}""")
        launchRuntimeFixture().use { scenario ->
            for (mode in listOf("reject","cancel","revoke","accept")) {
                val permitted = AtomicBoolean(true)
                val replies = mutableListOf<Result<JSONObject>>()
                val finished = CountDownLatch(1)
                val sent = CountDownLatch(1)
                val allow = CountDownLatch(1)
                lateinit var action: HostAgentAction
                scenario.onActivity { activity ->
                    action = HostAgentAction(activity,"account",packet,
                        catalog = { AgentCatalog(listOf(AgentRole("1","测试角色","v1")),listOf("model")) },
                        allowed = permitted::get,
                        decide = { _,_,_ ->
                            sent.countDown()
                            allow.await(5,TimeUnit.SECONDS)
                            JSONObject().put("actionId","left")
                        }) { replies.add(it); finished.countDown() }
                    action.start()
                }
                // The role row is Compose inside the sheet. Its footer uses native buttons.
                val role = compose.onNodeWithText("测试角色")
                compose.waitUntil(5000) { role.isDisplayed() }
                role.performClick()
                compose.waitForIdle()
                onView(withText(if (mode == "reject") "取消" else "确认一次")).perform(click())
                if (mode!="reject") assertTrue(sent.await(4,TimeUnit.SECONDS))
                if (mode=="cancel") scenario.onActivity { action.cancel() }
                if (mode=="revoke") permitted.set(false)
                allow.countDown()
                assertTrue(finished.await(5,TimeUnit.SECONDS))
                instrument.waitForIdleSync()
                assertEquals(mode=="accept",replies.single().isSuccess)
                assertEquals(if (mode=="reject") 1L else 0L,sent.count)
            }
        }
    }

    @Test fun nativeChoiceHasNoHiddenFields() {
        val input = JSONObject("""{"observation":"门厅","actions":[{"id":"show:photo","label":"出示","lineIds":["C1"]}],"expression":"lines"}""")
        AgentContract.validateInput(input)
        val choice = JSONObject("""{"actionId":"show:photo","lineId":"C1"}""")
        AgentContract.validateChoice(input, choice)
        choice.put("secret", "not public")
        assertTrue(runCatching { AgentContract.validateChoice(input,choice) }.isFailure)
    }

    @Test fun cancelledTurnNeverDispatchesALateNetworkCall() {
        val pending = HostChatCall()
        pending.cancel()
        val late = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("https://example.invalid/").build())
        pending.attach(late)
        assertTrue(late.isCanceled())
    }
}
