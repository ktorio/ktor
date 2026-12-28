/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.winhttp.internal

import kotlinx.atomicfu.*

/** Tracks operations independently of the native callback context's deferred disposal. */
internal class WinHttpOperations {
    private val closed = atomic(false)
    private val pending = atomic<Set<WinHttpContinuation<*>>>(emptySet())

    val isClosed: Boolean get() = closed.value

    fun register(operation: WinHttpContinuation<*>) {
        pending.update { it + operation }
        // close() may race with registration, including cancellation before the native call starts.
        if (closed.value) {
            unregister(operation)
            operation.cancel()
        }
    }

    fun unregister(operation: WinHttpContinuation<*>) {
        pending.update { it - operation }
    }

    fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        // Ignoring native callbacks must not leave an independent reader suspended forever.
        pending.getAndSet(emptySet()).forEach { it.cancel() }
    }
}
