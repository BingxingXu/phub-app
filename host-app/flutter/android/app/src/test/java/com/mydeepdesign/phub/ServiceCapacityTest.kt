package com.mydeepdesign.phub

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class ServiceCapacityTest {
    private fun exhausted(block: () -> Unit) {
        assertEquals("resource_exhausted", (runCatching(block).exceptionOrNull() as? HostServiceException)?.code)
    }

    @Test fun devicePairAndGenerationSafeRelease() {
        val pool = ServiceCapacity()
        val first = pool.reserveWorker(WorkerKind.DEVICE, "a")
        pool.reserveWorker(WorkerKind.DEVICE, "b")
        exhausted { pool.reserveWorker(WorkerKind.SESSION, "s") }
        List(20) { Thread { first.release() }.apply { start() } }.forEach { it.join() }
        pool.reserveWorker(WorkerKind.DEVICE, "a")
        first.release()
        assertEquals(2, pool.size())
        exhausted { pool.reserveWorker(WorkerKind.DEVICE, "c") }
    }

    @Test fun sessionLimitAndReclaimConfirmation() {
        val pool = ServiceCapacity()
        lateinit var session: ServiceCapacity.Permit
        session = pool.reserveWorker(WorkerKind.SESSION, "s") { session.release() }
        exhausted { pool.reserveWorker(WorkerKind.SESSION, "t") }
        pool.reserveWorker(WorkerKind.DEVICE, "a")
        exhausted { pool.reserveWorker(WorkerKind.DEVICE, "a") }
        assertEquals(2, pool.size())
        pool.reserveWorker(WorkerKind.DEVICE, "b")
        exhausted { pool.reserveWorker(WorkerKind.SESSION, "s") }
    }

    @Test fun timeoutDoesNotMintAnotherSlot() {
        val pool = ServiceCapacity(100)
        val requested = CountDownLatch(1)
        val session = pool.reserveWorker(WorkerKind.SESSION, "s") { requested.countDown() }
        pool.reserveWorker(WorkerKind.DEVICE, "a")
        exhausted { pool.reserveWorker(WorkerKind.DEVICE, "b") }
        assertTrue(requested.await(1, SECONDS))
        assertEquals(2, pool.size())
        session.release()
        pool.reserveWorker(WorkerKind.DEVICE, "b")
    }

    @Test fun concurrentDeviceRequestsShareOneReclaim() {
        val pool = ServiceCapacity()
        val requested = CountDownLatch(1)
        val session = pool.reserveWorker(WorkerKind.SESSION, "s") { requested.countDown() }
        pool.reserveWorker(WorkerKind.DEVICE, "a")
        val results = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val threads = List(12) { i -> Thread {
            try {
                pool.reserveWorker(WorkerKind.DEVICE, "new$i")
                results.add("created")
            } catch (e: HostServiceException) { results.add(e.code) }
        }.apply { start() } }
        assertTrue(requested.await(1, SECONDS))
        session.release()
        threads.forEach { it.join() }
        assertEquals(1, results.count { it == "created" })
        assertEquals(11, results.count { it == "resource_exhausted" })
        assertEquals(2, pool.size())
    }
}
