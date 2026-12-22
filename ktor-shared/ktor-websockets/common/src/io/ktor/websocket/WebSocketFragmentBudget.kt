/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.websocket

import io.ktor.utils.io.*
import kotlinx.atomicfu.atomic
import kotlin.coroutines.CoroutineContext

/**
 * A byte budget shared by several WebSocket sessions for buffering partially received frames and fragmented messages.
 *
 * A per-session [WebSocketSession.maxFrameSize] does not bound memory when many sessions receive large messages at
 * the same time; this budget caps the total. A session that cannot reserve bytes for the next payload bytes is
 * closed with [CloseReason.Codes.TRY_AGAIN_LATER]. The budget is thread-safe.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.websocket.WebSocketFragmentBudget)
 *
 * @property limitBytes the maximum number of bytes all sessions may hold together.
 */
@InternalAPI
public class WebSocketFragmentBudget(public val limitBytes: Long) {
    private val reserved = atomic(0L)

    init {
        require(limitBytes > 0) { "limitBytes must be positive, but was $limitBytes" }
    }

    /**
     * The number of bytes currently reserved by all sessions.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.websocket.WebSocketFragmentBudget.reservedBytes)
     */
    public val reservedBytes: Long get() = reserved.value

    /**
     * Reserves [bytes] and returns `true`, or returns `false` without reserving anything if the reservation would
     * exceed [limitBytes].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.websocket.WebSocketFragmentBudget.tryReserve)
     */
    public fun tryReserve(bytes: Long): Boolean {
        while (true) {
            val current = reserved.value
            val updated = current + bytes
            if (updated > limitBytes || updated < current) return false
            if (reserved.compareAndSet(current, updated)) return true
        }
    }

    /**
     * Returns [bytes] previously reserved with [tryReserve] to the budget.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.websocket.WebSocketFragmentBudget.release)
     */
    public fun release(bytes: Long) {
        reserved.addAndGet(-bytes)
    }

    /**
     * Returns a coroutine context element that makes WebSocket frame readers started in that context reserve the
     * payload of frames they are still receiving from this budget.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.websocket.WebSocketFragmentBudget.asCoroutineContext)
     */
    public fun asCoroutineContext(): CoroutineContext = FragmentBudgetElement(this)
}

@OptIn(InternalAPI::class)
internal class FragmentBudgetElement(val budget: WebSocketFragmentBudget) : CoroutineContext.Element {
    override val key: CoroutineContext.Key<*> get() = Key

    companion object Key : CoroutineContext.Key<FragmentBudgetElement>
}
