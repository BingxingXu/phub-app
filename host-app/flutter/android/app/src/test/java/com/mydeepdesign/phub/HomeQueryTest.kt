package com.mydeepdesign.phub

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeQueryTest {
    @Test fun lateResultCannotReplaceNewConversation() = runBlocking {
        val parent = Job()
        val query = HomeQuery<ThreadKey, String>(CoroutineScope(parent + Dispatchers.Unconfined))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = ThreadKey("alice", "home:session:1", "guide")
        val second = first.copy(scope = "home:session:2")
        query.load(first) {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            "old"
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertNull(query.state.value!!.result)
            query.load(second) { "new" }
        } finally {
            release.countDown()
        }
        parent.children.toList().joinAll()
        assertEquals(second, query.state.value!!.key)
        assertEquals("new", query.state.value!!.result!!.getOrThrow())
    }

    @Test fun accountResetDropsInFlightErrors() = runBlocking {
        val parent = Job()
        val query = HomeQuery<String, String>(CoroutineScope(parent + Dispatchers.Unconfined))
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        query.load("alice") {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            error("old account failed")
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        query.clear()
        release.countDown()
        parent.children.toList().joinAll()
        assertNull(query.state.value)
    }

    @Test fun retryReplacesFailureForSameOwner() {
        val query = HomeQuery<String, Int>(CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
        query.load("alice") { error("offline") }
        assertTrue(query.state.value!!.result!!.isFailure)
        query.load("alice") { 42 }
        assertEquals(42, query.state.value!!.result!!.getOrThrow())
    }
}
