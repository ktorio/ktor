/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.files

import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.UnsafeIoApi
import kotlinx.io.unsafe.UnsafeBufferOperations
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

internal object JniPollerDriver : IoUringDriver {
    private val buffers = ConcurrentHashMap<Long, ByteBuffer>()

    override fun createRing(entries: Int): Long {
        val ring = FilePollerNative.ringCreate(entries)
        if (ring <= 0L) throw IOException("Failed to create file poller: errno=${-ring}")
        return ring
    }

    override fun destroyRing(ring: Long) {
        FilePollerNative.ringDestroy(ring)
    }

    override fun submitOpen(ring: Long, path: String, slot: Int): Int = FilePollerNative.submitOpen(ring, path, slot)

    override fun submitRead(ring: Long, fd: Int, address: Long, length: Int, offset: Long, slot: Int): Int =
        FilePollerNative.submitRead(ring, fd, address, length, offset, slot)

    override fun submitClose(ring: Long, fd: Int, slot: Int): Int = FilePollerNative.submitClose(ring, fd, slot)

    override fun submitCancel(ring: Long, slot: Int): Int = FilePollerNative.submitCancel(ring, slot)

    override fun submitWake(ring: Long): Int = FilePollerNative.submitWake(ring)

    override fun waitCompletions(ring: Long, slots: IntArray, results: IntArray): Int =
        FilePollerNative.waitCompletions(ring, slots, results)

    override fun registerEventFd(ring: Long): Int = FilePollerNative.registerEventFd(ring)

    override fun drainCompletions(ring: Long, slots: IntArray, results: IntArray): Int =
        FilePollerNative.drainCompletions(ring, slots, results)

    override fun allocate(size: Int): Long {
        val buffer = ByteBuffer.allocateDirect(size)
        val address = FilePollerNative.bufferAddress(buffer)
        if (address == 0L) throw OutOfMemoryError("Failed to allocate async file read buffer")
        if (buffers.putIfAbsent(address, buffer) != null) error("Duplicate async file read buffer address")
        return address
    }

    override fun free(address: Long) {
        buffers.remove(address)
    }

    override fun copyToBuffer(address: Long, length: Int, sink: Buffer) {
        val source = checkNotNull(buffers[address]) { "Unknown async file read buffer address" }.duplicate()
        source.clear()
        var remaining = length
        while (remaining > 0) {
            @OptIn(UnsafeIoApi::class)
            UnsafeBufferOperations.writeToTail(sink, 1) { bytes, startIndexInclusive, endIndexExclusive ->
                val count = minOf(endIndexExclusive - startIndexInclusive, remaining)
                source.get(bytes, startIndexInclusive, count)
                remaining -= count
                count
            }
        }
    }
}
