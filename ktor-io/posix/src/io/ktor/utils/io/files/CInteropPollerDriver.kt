/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.files

import io.ktor.io.interop.filepoller.ktor_file_poller_create
import io.ktor.io.interop.filepoller.ktor_file_poller_destroy
import io.ktor.io.interop.filepoller.ktor_file_poller_drain
import io.ktor.io.interop.filepoller.ktor_file_poller_register_event_fd
import io.ktor.io.interop.filepoller.ktor_file_poller_submit_cancel
import io.ktor.io.interop.filepoller.ktor_file_poller_submit_close
import io.ktor.io.interop.filepoller.ktor_file_poller_submit_open
import io.ktor.io.interop.filepoller.ktor_file_poller_submit_read
import io.ktor.io.interop.filepoller.ktor_file_poller_submit_wake
import io.ktor.io.interop.filepoller.ktor_file_poller_wait
import io.ktor.utils.io.core.writeFully
import kotlinx.cinterop.*
import kotlinx.io.Buffer
import kotlinx.io.IOException

@OptIn(ExperimentalForeignApi::class)
internal object CInteropPollerDriver : IoUringDriver {
    override fun createRing(entries: Int): Long {
        val ring = ktor_file_poller_create(entries.toUInt())
        if (ring <= 0L) throw IOException("Failed to create file poller: errno=${-ring}")
        return ring
    }

    override fun destroyRing(ring: Long) {
        ktor_file_poller_destroy(ring.toULong())
    }

    override fun submitOpen(ring: Long, path: String, slot: Int): Int =
        ktor_file_poller_submit_open(ring.toULong(), path, slot)

    override fun submitRead(ring: Long, fd: Int, address: Long, length: Int, offset: Long, slot: Int): Int =
        ktor_file_poller_submit_read(ring.toULong(), fd, address.toULong(), length, offset.toULong(), slot)

    override fun submitClose(ring: Long, fd: Int, slot: Int): Int =
        ktor_file_poller_submit_close(ring.toULong(), fd, slot)

    override fun submitCancel(ring: Long, slot: Int): Int = ktor_file_poller_submit_cancel(ring.toULong(), slot)

    override fun submitWake(ring: Long): Int = ktor_file_poller_submit_wake(ring.toULong())

    override fun waitCompletions(ring: Long, slots: IntArray, results: IntArray): Int = memScoped {
        if (slots.isEmpty() || results.isEmpty()) return 0
        val slot = alloc<IntVar>()
        val result = alloc<IntVar>()
        val status = ktor_file_poller_wait(ring.toULong(), slot.ptr, result.ptr)
        if (status < 0) {
            status
        } else {
            slots[0] = slot.value
            results[0] = result.value
            1
        }
    }

    override fun registerEventFd(ring: Long): Int = ktor_file_poller_register_event_fd(ring.toULong())

    override fun drainCompletions(ring: Long, slots: IntArray, results: IntArray): Int {
        if (slots.isEmpty() || results.isEmpty()) return 0
        val capacity = minOf(slots.size, results.size)
        return slots.usePinned { slotPin ->
            results.usePinned { resultPin ->
                ktor_file_poller_drain(
                    ring.toULong(),
                    slotPin.addressOf(0),
                    resultPin.addressOf(0),
                    capacity,
                )
            }
        }
    }

    override fun allocate(size: Int): Long = nativeHeap.allocArray<ByteVar>(size).rawValue.toLong()

    override fun free(address: Long) {
        if (address != 0L) nativeHeap.free(address.toCPointer<ByteVar>()!!.rawValue)
    }

    override fun copyToBuffer(address: Long, length: Int, sink: Buffer) {
        sink.writeFully(address.toCPointer<ByteVar>()!!, 0L, length.toLong())
    }
}
