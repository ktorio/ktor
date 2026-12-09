/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.concurrencylimit

import io.ktor.utils.io.*
import io.ktor.utils.io.locks.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * The runtime state of one limit registered in the [ConcurrencyLimit] plugin.
 * Use it to export metrics and to wait for in-flight calls to finish during shutdown.
 *
 * When a request key is configured, the limit applies to each key separately,
 * while the counters in [snapshot] are totals over all keys.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimiter)
 *
 * @property name the name of the limit.
 */
@OptIn(InternalAPI::class)
public class ConcurrencyLimiter internal constructor(
    public val name: ConcurrencyLimitName,
    private val limit: Int,
    private val maxWaitTime: Duration,
) {
    internal class KeyPermits(val semaphore: Semaphore) {
        var references: Int = 0
    }

    internal class Permit(val key: Any, val permits: KeyPermits)

    private data class Counts(val inUse: Int, val waiting: Int)

    private val lock = SynchronizedObject()
    private val permitsByKey = HashMap<Any, KeyPermits>()
    private val counts = MutableStateFlow(Counts(inUse = 0, waiting = 0))
    private val rejectedCount = atomic(0L)

    /**
     * Returns the current state of this limiter without acquiring a permit.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimiter.snapshot)
     */
    public fun snapshot(): ConcurrencyLimiterSnapshot {
        val current = counts.value
        return ConcurrencyLimiterSnapshot(
            inUse = current.inUse,
            waiting = current.waiting,
            rejected = rejectedCount.value,
            limit = limit,
        )
    }

    /**
     * Suspends until no call holds or waits for a permit, or until [timeout] elapses.
     * Intended for graceful shutdown: stop accepting new traffic first (for example, by failing readiness),
     * then wait for in-flight calls to drain.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimiter.awaitIdle)
     *
     * @return `true` if the limiter became idle, `false` if [timeout] elapsed first.
     */
    public suspend fun awaitIdle(timeout: Duration): Boolean =
        withTimeoutOrNull(timeout) { counts.first { it.inUse == 0 && it.waiting == 0 } } != null

    /**
     * Returns a permit for [key], or `null` if the call must be rejected.
     */
    internal suspend fun acquire(key: Any): Permit? {
        val permits = synchronized(lock) {
            permitsByKey.getOrPut(key) { KeyPermits(Semaphore(limit)) }.also { it.references++ }
        }
        val acquired = try {
            if (permits.semaphore.tryAcquire()) {
                counts.update { it.copy(inUse = it.inUse + 1) }
                true
            } else {
                maxWaitTime.isPositive() && awaitPermit(permits.semaphore)
            }
        } catch (cause: Throwable) {
            unreference(key, permits)
            throw cause
        }
        if (!acquired) {
            unreference(key, permits)
            rejectedCount.incrementAndGet()
            return null
        }
        return Permit(key, permits)
    }

    internal fun release(permit: Permit) {
        permit.permits.semaphore.release()
        unreference(permit.key, permit.permits)
        counts.update { it.copy(inUse = it.inUse - 1) }
    }

    /**
     * Waits up to [maxWaitTime] for a permit. A waiter moves from `waiting` to `inUse` in one update,
     * so [awaitIdle] never observes an idle limiter while a permit is being handed over to a waiter.
     */
    private suspend fun awaitPermit(semaphore: Semaphore): Boolean {
        counts.update { it.copy(waiting = it.waiting + 1) }
        var acquired = false
        try {
            // The timeout can fire after acquire() has returned, so the flag, not the result, tells
            // whether this call owns a permit.
            withTimeoutOrNull(maxWaitTime) {
                semaphore.acquire()
                counts.update { Counts(inUse = it.inUse + 1, waiting = it.waiting - 1) }
                acquired = true
            }
        } catch (cause: Throwable) {
            if (acquired) {
                semaphore.release()
                counts.update { it.copy(inUse = it.inUse - 1) }
            } else {
                counts.update { it.copy(waiting = it.waiting - 1) }
            }
            throw cause
        }
        if (!acquired) counts.update { it.copy(waiting = it.waiting - 1) }
        return acquired
    }

    private fun unreference(key: Any, permits: KeyPermits) {
        synchronized(lock) {
            if (--permits.references == 0) permitsByKey.remove(key)
        }
    }

    override fun toString(): String = "ConcurrencyLimiter(${name.name}, ${snapshot()})"
}

/**
 * The state of a [ConcurrencyLimiter] at one point in time.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimiterSnapshot)
 *
 * @property inUse the number of calls holding a permit, over all request keys.
 * @property waiting the number of calls waiting for a permit; always `0` unless a maximum wait time is configured.
 * @property rejected the total number of calls rejected since the application started.
 * @property limit the maximum number of calls in flight per request key.
 */
public class ConcurrencyLimiterSnapshot(
    public val inUse: Int,
    public val waiting: Int,
    public val rejected: Long,
    public val limit: Int,
) {
    override fun toString(): String = "inUse=$inUse, waiting=$waiting, rejected=$rejected, limit=$limit"
}
