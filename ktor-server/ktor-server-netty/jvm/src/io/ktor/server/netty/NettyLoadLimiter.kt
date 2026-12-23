/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty

import io.netty.util.concurrent.EventExecutor
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class NettyLoadLimiter(
    private val maxConnections: Int,
    private val maxCalls: Int,
    private val maxHandshakes: Int
) {
    private val connections = AtomicInteger()
    private val calls = AtomicInteger()
    private val handshakes = AtomicInteger()
    private val callWaiters = ConcurrentLinkedQueue<CallWaiter>()
    private val waitingCallCount = AtomicInteger()
    private val maxCallWaiters = maxConnections.takeIf(::isEnabledLimit) ?: DEFAULT_MAX_CALL_WAITERS

    init {
        require(maxConnections >= 0)
        require(maxCalls >= 0)
        require(maxHandshakes >= 0)
    }

    internal fun tryAcquireConnection(): Boolean = tryAcquire(connections, maxConnections)

    internal fun releaseConnection() {
        release(connections, maxConnections)
    }

    internal fun tryAcquireCall(): Boolean {
        if (waitingCallCount.get() > 0) return false
        return tryAcquire(calls, maxCalls)
    }

    internal fun forceAcquireCall() {
        if (!isEnabledLimit(maxCalls)) return
        calls.incrementAndGet()
    }

    internal fun releaseCall() {
        if (!isEnabledLimit(maxCalls)) return
        release(calls, maxCalls)
        wakeCallWaiter()
    }

    internal fun awaitCall(executor: EventExecutor, onAvailable: Runnable): CallWaiter? {
        if (!isEnabledLimit(maxCalls)) return null
        while (true) {
            val waitingCount = waitingCallCount.get()
            if (waitingCount >= maxCallWaiters) return null
            if (waitingCallCount.compareAndSet(waitingCount, waitingCount + 1)) break
        }

        val waiter = CallWaiter(executor, onAvailable)
        callWaiters.add(waiter)
        wakeCallWaiter()
        return waiter
    }

    internal fun cancelCallWaiter(waiter: CallWaiter) {
        if (!waiter.cancel()) return
        callWaiters.remove(waiter)
        waitingCallCount.decrementAndGet()
        wakeCallWaiter()
    }

    internal fun tryAcquireHandshake(): Boolean = tryAcquire(handshakes, maxHandshakes)

    internal fun releaseHandshake() {
        release(handshakes, maxHandshakes)
    }

    private fun wakeCallWaiter() {
        if (!isEnabledLimit(maxCalls) || waitingCallCount.get() == 0) return
        while (true) {
            val currentCount = calls.get()
            if (currentCount >= maxCalls) return
            if (!calls.compareAndSet(currentCount, currentCount + 1)) continue

            val waiter = callWaiters.poll()
            if (waiter == null) {
                calls.decrementAndGet()
                return
            }
            if (!waiter.claim()) {
                calls.decrementAndGet()
                continue
            }

            waitingCallCount.decrementAndGet()
            try {
                waiter.executor.execute(waiter.onAvailable)
            } catch (_: RejectedExecutionException) {
                releaseCall()
            }
            return
        }
    }

    private fun tryAcquire(counter: AtomicInteger, limit: Int): Boolean {
        if (!isEnabledLimit(limit)) return true
        while (true) {
            val currentCount = counter.get()
            if (currentCount >= limit) return false
            if (counter.compareAndSet(currentCount, currentCount + 1)) return true
        }
    }

    private fun release(counter: AtomicInteger, limit: Int) {
        if (!isEnabledLimit(limit)) return
        while (true) {
            val currentCount = counter.get()
            check(currentCount > 0) { "A Netty load permit was released without being acquired" }
            if (counter.compareAndSet(currentCount, currentCount - 1)) return
        }
    }

    private fun isEnabledLimit(limit: Int): Boolean = limit > 0 && limit < Int.MAX_VALUE

    internal class CallWaiter(
        internal val executor: EventExecutor,
        internal val onAvailable: Runnable
    ) {
        private val isPending = AtomicBoolean(true)

        internal fun claim(): Boolean = isPending.compareAndSet(true, false)

        internal fun cancel(): Boolean = isPending.compareAndSet(true, false)
    }

    private companion object {
        private const val DEFAULT_MAX_CALL_WAITERS = 65_536
    }
}
