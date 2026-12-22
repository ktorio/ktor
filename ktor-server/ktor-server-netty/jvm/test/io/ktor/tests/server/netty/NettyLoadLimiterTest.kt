/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.server.netty.*
import io.netty.util.concurrent.ImmediateEventExecutor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NettyLoadLimiterTest {
    @Test
    fun `connection and call permits are capped and released`() {
        val limiter = NettyLoadLimiter(maxConnections = 1, maxCalls = 1, maxHandshakes = 1)

        assertTrue(limiter.tryAcquireConnection())
        assertFalse(limiter.tryAcquireConnection())
        limiter.releaseConnection()
        assertTrue(limiter.tryAcquireConnection())
        limiter.releaseConnection()

        assertTrue(limiter.tryAcquireCall())
        assertFalse(limiter.tryAcquireCall())
        limiter.releaseCall()
        assertTrue(limiter.tryAcquireCall())
        limiter.releaseCall()

        assertTrue(limiter.tryAcquireHandshake())
        assertFalse(limiter.tryAcquireHandshake())
        limiter.releaseHandshake()
        assertTrue(limiter.tryAcquireHandshake())
        limiter.releaseHandshake()
    }

    @Test
    fun `released call reserves a permit for a queued waiter`() {
        val limiter = NettyLoadLimiter(maxConnections = 1, maxCalls = 1, maxHandshakes = 1)
        val isAvailable = AtomicBoolean()
        assertTrue(limiter.tryAcquireCall())

        val waiter = limiter.awaitCall(
            ImmediateEventExecutor.INSTANCE,
            Runnable { isAvailable.set(true) }
        )

        assertNotNull(waiter)
        assertFalse(isAvailable.get())
        limiter.releaseCall()

        assertTrue(isAvailable.get())
        assertFalse(limiter.tryAcquireCall())
        limiter.releaseCall()
    }

    @Test
    fun `waiter queue remains bounded and canceled waiters do not block admission`() {
        val limiter = NettyLoadLimiter(maxConnections = 1, maxCalls = 1, maxHandshakes = 1)
        assertTrue(limiter.tryAcquireCall())

        val waiter = limiter.awaitCall(ImmediateEventExecutor.INSTANCE, Runnable {})

        assertNotNull(waiter)
        assertNull(limiter.awaitCall(ImmediateEventExecutor.INSTANCE, Runnable {}))
        limiter.cancelCallWaiter(waiter)
        limiter.releaseCall()
        assertTrue(limiter.tryAcquireCall())
        limiter.releaseCall()
    }

    @Test
    fun `zero disables connection and call limits`() {
        val limiter = NettyLoadLimiter(maxConnections = 0, maxCalls = 0, maxHandshakes = 0)

        assertTrue(limiter.tryAcquireConnection())
        assertTrue(limiter.tryAcquireConnection())
        assertTrue(limiter.tryAcquireCall())
        assertTrue(limiter.tryAcquireCall())

        limiter.releaseConnection()
        limiter.releaseConnection()
        limiter.releaseCall()
        limiter.releaseCall()
    }
}
