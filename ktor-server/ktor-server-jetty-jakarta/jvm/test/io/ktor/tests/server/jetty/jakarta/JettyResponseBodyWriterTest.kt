/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.jetty.jakarta

import io.ktor.server.jetty.jakarta.bodyWriter
import io.ktor.utils.io.pool.NoPoolImpl
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.util.Callback
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class JettyResponseBodyWriterTest {
    @Test
    fun `failed write completes body writer job`() = runTest {
        val callback = CompletableDeferred<Callback>()
        val response = responseProxy { buffer, writeCallback ->
            if (buffer.hasRemaining()) {
                callback.complete(writeCallback)
            } else {
                writeCallback.succeeded()
            }
        }
        val writer = bodyWriter(response)

        writer.channel.writeByteArray(byteArrayOf(1))
        writer.channel.flush()

        callback.await().failed(Exception("client aborted write"))

        withTimeout(5.seconds) {
            writer.job.join()
        }
        assertTrue(writer.job.isCompleted)
    }

    @Test
    fun `cancelled writer finishes while Jetty still owns the pending buffer`() = runTest {
        val callback = CompletableDeferred<Callback>()
        val recycled = CompletableDeferred<ByteBuffer>()
        val pool = object : NoPoolImpl<ByteBuffer>() {
            override fun borrow(): ByteBuffer = ByteBuffer.allocate(32)

            override fun recycle(instance: ByteBuffer) {
                assertTrue(recycled.complete(instance), "Buffer recycled twice")
            }
        }
        val bufferWritten = CompletableDeferred<ByteBuffer>()
        val writer = bodyWriter(
            responseProxy { buffer, writeCallback ->
                bufferWritten.complete(buffer)
                callback.complete(writeCallback)
            },
            pool
        )

        writer.channel.writeByteArray(byteArrayOf(1))
        writer.channel.flush()

        val pendingWrite = callback.await()
        writer.job.cancel()
        try {
            withTimeout(5.seconds) { writer.job.join() }
            assertFalse(recycled.isCompleted)
        } finally {
            pendingWrite.succeeded()
        }

        assertSame(bufferWritten.await(), withTimeout(5.seconds) { recycled.await() })
    }
}

private fun responseProxy(write: (ByteBuffer, Callback) -> Unit): Response =
    Proxy.newProxyInstance(
        Response::class.java.classLoader,
        arrayOf(Response::class.java)
    ) { _, method, arguments ->
        when (method.name) {
            "write" -> write(arguments!![1] as ByteBuffer, arguments[2] as Callback)
            "isCommitted" -> true
            else -> error("Unexpected Response.${method.name} call")
        }
    } as Response
