/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.jetty.jakarta

import io.ktor.utils.io.*
import io.ktor.utils.io.pool.ObjectPool
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.getAndUpdate
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.io.IOException
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.util.Callback
import org.eclipse.jetty.util.thread.Invocable
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun CoroutineScope.bodyWriter(
    response: Response,
    pool: ObjectPool<ByteBuffer> = bufferPool
): ReaderJob =
    reader(CoroutineName("jetty-response-writer")) {
        val writer = ResponseBufferWriter(response, pool)
        try {
            while (true) {
                when (channel.readAvailable(writer.buffer)) {
                    -1 -> break
                    0 -> continue
                }
                writer.write(last = channel.isClosedForRead)
                writer.buffer.compact()
            }
        } catch (cause: Throwable) {
            channel.cancel(cause)
        } finally {
            writer.close()
            runCatching {
                if (!response.isCommitted) {
                    response.write(true, emptyBuffer, Callback.NOOP)
                }
            }
        }
    }

/**
 * Writes a pooled [buffer] to a Jetty [response], one write at a time.
 *
 * The writer may finish on cancellation before Jetty completes a pending write,
 * so the buffer returns to the pool only once both the writer and Jetty have released it.
 */
private class ResponseBufferWriter(
    private val response: Response,
    private val pool: ObjectPool<ByteBuffer>,
) : Callback {
    val buffer: ByteBuffer = pool.borrow()
    private val owners = atomic(WRITER)

    @Volatile
    private var continuation: CancellableContinuation<Unit>? = null

    // A single expression keeps this a tail call, so no extra continuation is allocated per write.
    suspend fun write(last: Boolean): Unit = suspendCancellableCoroutine { cont ->
        continuation = cont
        owners.update { it or JETTY }
        try {
            response.write(last, buffer.flip(), this)
        } catch (cause: Throwable) {
            release(JETTY)
            throw cause
        }
    }

    fun close() = release(WRITER)

    override fun succeeded() {
        release(JETTY)
        continuation?.resume(Unit)
    }

    // Resuming on failure lets the writer job complete when the client aborts mid-write,
    // so it does not retain the handler job, the call, and the Jetty exchange.
    override fun failed(cause: Throwable?) {
        release(JETTY)
        continuation?.resumeWithException(cause ?: IOException("Failed to write body"))
    }

    override fun getInvocationType(): Invocable.InvocationType =
        Invocable.InvocationType.NON_BLOCKING

    private fun release(owner: Int) {
        if (owners.getAndUpdate { it and owner.inv() } == owner) pool.recycle(buffer)
    }

    private companion object {
        const val WRITER = 1
        const val JETTY = 2
    }
}
