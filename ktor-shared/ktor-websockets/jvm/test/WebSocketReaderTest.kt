/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.websocket

import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import io.ktor.websocket.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.ByteBuffer
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class WebSocketReaderTest {
    private suspend fun writeFrame(channel: ByteWriteChannel, frame: Frame) {
        val serializer = Serializer()
        serializer.enqueue(frame)

        while (serializer.hasOutstandingBytes) {
            channel.write { buffer: ByteBuffer ->
                serializer.serialize(buffer)
            }
        }
    }

    @Test
    fun testFailFragmentedControl() {
        val channel = ByteChannel(true)
        runBlockingWithTimeout {
            val reader = WebSocketReader(channel, coroutineContext, 1000)
            channel.write { buffer: ByteBuffer ->
                buffer.put(0x89.toByte())
                buffer.put(0x7E.toByte())
            }
            channel.flush()
            assertFailsWith<ProtocolViolationException> {
                reader.incoming.receive()
            }
        }
    }

    @Test
    fun testInterruptedContinuation() {
        val channel = ByteChannel(true)
        runBlockingWithTimeout {
            val reader = WebSocketReader(channel, coroutineContext, 1000)
            writeFrame(channel, Frame.Text(false, "Foo".toByteArray()))
            writeFrame(channel, Frame.Ping("Ping!".toByteArray()))
            writeFrame(channel, Frame.Text(true, "Foo".toByteArray()))
            assertIs<Frame.Text>(reader.incoming.receive())
            assertIs<Frame.Ping>(reader.incoming.receive())

            assertFailsWith<ProtocolViolationException> {
                // serializer will re-send the opcode
                reader.incoming.receive()
            }
        }
    }

    @Test
    fun `frame with a disallowed reserved bit is rejected before its body arrives`() = runBlockingWithTimeout {
        val channel = ByteChannel(true)
        val reader = WebSocketReader(channel, coroutineContext, Long.MAX_VALUE)
        reader.restrictReservedBits(isRsv1Allowed = false, isRsv2Allowed = false, isRsv3Allowed = false)
        val finRsv1Binary = 0xC2.toByte()
        val header = ByteBuffer.allocate(10).put(finRsv1Binary).put(0x7F).putLong(1024 * 1024L)
        channel.writeFully(header.array())
        channel.flush()

        assertFailsWith<ProtocolViolationException> { reader.incoming.receive() }
    }

    @OptIn(InternalAPI::class)
    @Test
    fun `frame larger than the shared budget is rejected and its reservation released`() = runBlockingWithTimeout {
        val budget = WebSocketFragmentBudget(limitBytes = 1024)
        val channel = ByteChannel(true)
        val reader = WebSocketReader(channel, coroutineContext + budget.asCoroutineContext(), Long.MAX_VALUE)
        launch { writeFrame(channel, Frame.Binary(true, ByteArray(4096))) }

        assertFailsWith<FrameTooBigException> { reader.incoming.receive() }
        channel.close()
        assertEquals(0, budget.reservedBytes)
    }

    @OptIn(InternalAPI::class)
    @Test
    fun `frame within the shared budget is delivered and its reservation released`() = runBlockingWithTimeout {
        val budget = WebSocketFragmentBudget(limitBytes = 1024)
        val channel = ByteChannel(true)
        val reader = WebSocketReader(channel, coroutineContext + budget.asCoroutineContext(), Long.MAX_VALUE)
        writeFrame(channel, Frame.Binary(true, ByteArray(1000)))
        channel.flush()

        assertEquals(1000, assertIs<Frame.Binary>(reader.incoming.receive()).data.size)
        assertEquals(0, budget.reservedBytes)
        channel.close()
    }

    @Test
    fun `large frame received over several reads is reassembled`() = runBlockingWithTimeout {
        val payload = Random(42).nextBytes(1024 * 1024 + 17)
        val channel = ByteChannel(true)
        val reader = WebSocketReader(channel, coroutineContext, Long.MAX_VALUE)
        launch { writeFrame(channel, Frame.Binary(true, payload)) }

        assertContentEquals(payload, assertIs<Frame.Binary>(reader.incoming.receive()).data)
        channel.close()
    }

    @Test
    fun `declared frame size is rejected before the body is available`() = runBlockingWithTimeout {
        val maxFrameSize = 16 * 1024 * 1024L
        val declaredFrameSize = maxFrameSize + 1
        val header = ByteBuffer.allocate(10)
            .put(0x82.toByte())
            .put(0x7f.toByte())
            .putLong(declaredFrameSize)
            .array()
        val channel = ByteChannel(true)
        val reader = WebSocketReader(channel, coroutineContext, maxFrameSize)
        channel.writeFully(header)
        channel.flush()

        val exception = assertFailsWith<FrameTooBigException> {
            reader.incoming.receive()
        }

        assertEquals(declaredFrameSize, exception.frameSize)
        channel.close()
    }

    @Test
    fun `empty frame followed by another frame is received`() = runBlockingWithTimeout {
        val channel = ByteChannel(true)
        val reader = WebSocketReader(channel, coroutineContext, Long.MAX_VALUE)
        writeFrame(channel, Frame.Binary(true, ByteArray(0)))
        writeFrame(channel, Frame.Text("Foo"))

        assertEquals(0, assertIs<Frame.Binary>(reader.incoming.receive()).data.size)
        assertEquals("Foo", assertIs<Frame.Text>(reader.incoming.receive()).readText())
        channel.close()
    }

    /** Runs [block] with a timeout, so that a reader that never ends fails the test instead of blocking it. */
    private fun runBlockingWithTimeout(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(10.seconds, block)
    }
}
