/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.jetty.jakarta

import io.ktor.utils.io.*
import io.ktor.utils.io.pool.ObjectPool
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.io.IOException
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.util.Callback
import org.eclipse.jetty.util.thread.Invocable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun CoroutineScope.bodyWriter(
    response: Response,
    pool: ObjectPool<ByteBuffer> = bufferPool
): ReaderJob =
    reader(CoroutineName("jetty-response-writer")) {
        var count = 0
        val responseBuffer = ResponseWriteBuffer(pool)
        val buffer = responseBuffer.buffer
        var continuation: Continuation<Unit>? = null
        val callback = object : Callback {
            override fun succeeded() {
                responseBuffer.writeFinished()
                continuation?.resume(Unit)
            }
            override fun failed(x: Throwable?) {
                responseBuffer.writeFinished()
                val cause = x ?: IOException("Failed to write body")
                channel.cancel(cause)
                // Resume the writer coroutine exceptionally, otherwise it stays suspended
                // forever when the client aborts mid-write: the reader job never completes,
                // and structured concurrency then retains the handler job, the application
                // call, the Jetty exchange and the borrowed buffer for every aborted response.
                continuation?.resumeWithException(cause)
            }
            override fun getInvocationType(): Invocable.InvocationType =
                Invocable.InvocationType.NON_BLOCKING
        }
        try {
            while (true) {
                when (val current = channel.readAvailable(buffer)) {
                    -1 -> break
                    0 -> continue
                    else -> count += current
                }
                suspendCancellableCoroutine { cont ->
                    continuation = cont
                    responseBuffer.writeStarted()
                    try {
                        response.write(channel.isClosedForRead, buffer.flip(), callback)
                    } catch (cause: Throwable) {
                        responseBuffer.writeFinished()
                        throw cause
                    }
                }
                buffer.compact()
            }
        } catch (cause: Throwable) {
            channel.cancel(cause)
        } finally {
            responseBuffer.writerFinished()
            runCatching {
                if (!response.isCommitted) {
                    response.write(true, emptyBuffer, Callback.NOOP)
                }
            }
        }
    }

/** The writer may finish on cancellation before Jetty returns the buffer through the write callback. */
private class ResponseWriteBuffer(private val pool: ObjectPool<ByteBuffer>) {
    val buffer: ByteBuffer = pool.borrow()
    private val owners = AtomicInteger(WRITER)

    fun writeStarted() {
        owners.getAndUpdate { it or JETTY }
    }

    fun writeFinished() {
        if (owners.getAndUpdate { it and WRITER } == JETTY) {
            pool.recycle(buffer)
        }
    }

    fun writerFinished() {
        if (owners.getAndUpdate { it and JETTY } == WRITER) {
            pool.recycle(buffer)
        }
    }

    private companion object {
        const val WRITER = 1
        const val JETTY = 2
    }
}
