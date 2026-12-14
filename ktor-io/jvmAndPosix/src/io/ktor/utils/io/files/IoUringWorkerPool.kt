/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.files

import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.locks.SynchronizedObject
import io.ktor.utils.io.locks.synchronized
import kotlinx.atomicfu.atomic

@OptIn(InternalAPI::class)
internal object IoUringWorkerPool {
    private const val RING_ENTRIES = 256
    private const val MAX_WORKERS = 4

    private val nextWorker = atomic(0)
    private val lock = SynchronizedObject()
    private val ringPools = LinkedHashMap<IoUringDriver, List<IoUringRing>?>()

    val isAvailable: Boolean
        get() = ioUringDriverOrNull() != null

    fun next(): IoUringRing {
        return checkNotNull(nextOrNull()) { "Asynchronous file I/O is not available" }
    }

    fun nextOrNull(): IoUringRing? {
        val driver = ioUringDriverOrNull() ?: return null
        val workers = synchronized(lock) {
            if (ringPools.containsKey(driver)) {
                ringPools[driver]
            } else {
                createRings(driver).also { ringPools[driver] = it }
            }
        } ?: return null
        if (workers.isEmpty()) return null
        val index = (nextWorker.getAndIncrement() and Int.MAX_VALUE) % workers.size
        return workers[index]
    }

    private fun createRings(driver: IoUringDriver): List<IoUringRing>? {
        val workerCount = ioUringAvailableProcessors().coerceAtLeast(1).coerceAtMost(MAX_WORKERS)
        val created = ArrayList<IoUringRing>(workerCount)

        return try {
            repeat(workerCount) {
                val handle = driver.createRing(RING_ENTRIES)
                created += IoUringRing(driver, handle, RING_ENTRIES)
            }
            created
        } catch (_: Throwable) {
            created.forEach(IoUringRing::shutdown)
            null
        }
    }
}
