/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.concurrencylimit

import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ConcurrencyLimiterTest {

    private fun limiter(limit: Int, maxWaitTime: Duration) =
        ConcurrencyLimiter(ConcurrencyLimitName("test"), limit, maxWaitTime)

    @Test
    fun `awaitIdle does not return while a permit is handed over to a waiter`() = runBlocking {
        val limiter = limiter(limit = 1, maxWaitTime = 10.seconds)
        val waiterThread = Executors.newSingleThreadExecutor()
        val unblock = CountDownLatch(1)
        try {
            val first = assertNotNull(limiter.acquire(Unit))
            val waiter = async(waiterThread.asCoroutineDispatcher()) { limiter.acquire(Unit) }
            withTimeout(5.seconds) { while (limiter.snapshot().waiting != 1) delay(1) }

            // Block the waiter's thread so the handed-over permit is not picked up yet.
            waiterThread.execute { unblock.await() }
            val idle = async { limiter.awaitIdle(500.milliseconds) }
            delay(50)
            limiter.release(first)
            delay(100)
            assertFalse(idle.isCompleted, "awaitIdle returned while a waiter was being handed the permit")
            unblock.countDown()

            val second = assertNotNull(waiter.await())
            assertFalse(idle.await(), "the waiter now holds the permit, so the limiter is not idle")
            limiter.release(second)
            assertTrue(limiter.awaitIdle(1.seconds))
        } finally {
            unblock.countDown()
            waiterThread.shutdown()
        }
    }

    @Test
    fun `waiting calls count as busy until they are rejected`() = runBlocking {
        val limiter = limiter(limit = 1, maxWaitTime = 300.milliseconds)
        val first = assertNotNull(limiter.acquire(Unit))
        val waiter = async { limiter.acquire(Unit) }
        withTimeout(5.seconds) { while (limiter.snapshot().waiting != 1) delay(1) }

        assertNull(waiter.await())
        assertEquals(0, limiter.snapshot().waiting)
        assertEquals(1L, limiter.snapshot().rejected)
        limiter.release(first)
        assertTrue(limiter.awaitIdle(1.seconds))
    }
}
