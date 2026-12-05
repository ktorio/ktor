/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.websockets

import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

@OptIn(InternalAPI::class)
class RawWebSocketCommonTest {

    @Test
    fun testFragmentedTextMessageUsesContinuationOpcode() = runTest {
        val input = ByteChannel()
        val output = ByteChannel()
        input.close()

        val ws = RawWebSocketCommon(
            input = input,
            output = output,
            masking = false,
            coroutineContext = coroutineContext,
            channelsConfig = WebSocketChannelsConfig.UNLIMITED,
        )

        ws.send(Frame.Text(fin = false, data = "Hello, ".encodeToByteArray()))
        ws.send(Frame.Text(fin = true, data = "world!".encodeToByteArray()))
        ws.send(Frame.Close())
        ws.flush()

        val wireBytes = output.toByteArray()
        val expected = byteArrayOf(
            // Frame 1: FIN=0, opcode=TEXT (1), len=7
            0x01,
            0x07,
            *"Hello, ".encodeToByteArray(),
            // Frame 2: FIN=1, opcode=CONTINUATION (0), len=6
            0x80.toByte(),
            0x06,
            *"world!".encodeToByteArray(),
            // Frame 3: FIN=1, opcode=CLOSE (8), len=0
            0x88.toByte(),
            0x00,
        )
        assertContentEquals(expected, wireBytes)
    }

    @Test
    fun testFragmentedTextRoundTripWithDefragmentingSession() = runTest {
        val clientToServer = ByteChannel()
        val serverToClient = ByteChannel()

        val sender = RawWebSocketCommon(
            input = serverToClient,
            output = clientToServer,
            masking = false,
            coroutineContext = coroutineContext,
            channelsConfig = WebSocketChannelsConfig.UNLIMITED,
        )
        val receiverRaw = RawWebSocketCommon(
            input = clientToServer,
            output = serverToClient,
            masking = false,
            coroutineContext = coroutineContext,
            channelsConfig = WebSocketChannelsConfig.UNLIMITED,
        )
        val receiver = DefaultWebSocketSession(receiverRaw, pingIntervalMillis = -1, timeoutMillis = 15_000)
        receiver.start()

        sender.send(Frame.Text(fin = false, data = "Hello, ".encodeToByteArray()))
        sender.send(Frame.Text(fin = true, data = "world!".encodeToByteArray()))
        sender.send(Frame.Close())
        sender.flush()

        val frame = assertIs<Frame.Text>(receiver.incoming.receive())
        assertEquals("Hello, world!", frame.readText())

        receiver.close()
        receiver.cancel()
        sender.cancel()
    }

    @Test
    fun testMultiFragmentBinaryMessageResetsStateAfterFin() = runTest {
        val input = ByteChannel()
        val output = ByteChannel()
        input.close()

        val ws = RawWebSocketCommon(
            input = input,
            output = output,
            masking = false,
            coroutineContext = coroutineContext,
            channelsConfig = WebSocketChannelsConfig.UNLIMITED,
        )

        ws.send(Frame.Binary(fin = false, data = byteArrayOf(1, 2)))
        ws.send(Frame.Binary(fin = false, data = byteArrayOf(3, 4)))
        ws.send(Frame.Binary(fin = true, data = byteArrayOf(5, 6)))
        ws.send(Frame.Binary(fin = true, data = byteArrayOf(7)))
        ws.send(Frame.Close())
        ws.flush()

        val wireBytes = output.toByteArray()
        val expected = byteArrayOf(
            // Fragment 1: FIN=0, opcode=BINARY (2)
            0x02, 0x02, 1, 2,
            // Fragment 2: FIN=0, opcode=CONTINUATION (0)
            0x00, 0x02, 3, 4,
            // Fragment 3: FIN=1, opcode=CONTINUATION (0)
            0x80.toByte(), 0x02, 5, 6,
            // Next unfragmented message: FIN=1, opcode=BINARY (2)
            0x82.toByte(), 0x01, 7,
            // Close: FIN=1, opcode=CLOSE (8)
            0x88.toByte(), 0x00,
        )
        assertContentEquals(expected, wireBytes)
    }

    @Test
    fun testInterleavedControlFramesPreserveContinuationState() = runTest {
        val clientToServer = ByteChannel()
        val serverToClient = ByteChannel()
        serverToClient.close()

        val sender = RawWebSocketCommon(
            input = serverToClient,
            output = clientToServer,
            masking = false,
            coroutineContext = coroutineContext,
            channelsConfig = WebSocketChannelsConfig.UNLIMITED,
        )

        sender.send(Frame.Text(fin = false, data = "Hello, ".encodeToByteArray()))
        sender.send(Frame.Ping("ping".encodeToByteArray()))
        sender.send(Frame.Pong("pong".encodeToByteArray()))
        sender.send(Frame.Text(fin = true, data = "world!".encodeToByteArray()))
        sender.send(Frame.Close())
        sender.flush()

        val wireBytes = clientToServer.toByteArray()
        val expected = byteArrayOf(
            // Fragment 1: FIN=0, opcode=TEXT (1)
            0x01, 0x07, *"Hello, ".encodeToByteArray(),
            // Interleaved Ping: FIN=1, opcode=PING (9)
            0x89.toByte(), 0x04, *"ping".encodeToByteArray(),
            // Interleaved Pong: FIN=1, opcode=PONG (10)
            0x8A.toByte(), 0x04, *"pong".encodeToByteArray(),
            // Final continuation: FIN=1, opcode=CONTINUATION (0)
            0x80.toByte(), 0x06, *"world!".encodeToByteArray(),
            // Close: FIN=1, opcode=CLOSE (8)
            0x88.toByte(), 0x00,
        )
        assertContentEquals(expected, wireBytes)

        // Verify the wire stream decodes cleanly through RawWebSocketCommon's reader.
        val readChannel = ByteReadChannel(wireBytes)
        val dummyOut = ByteChannel()
        val receiver = RawWebSocketCommon(
            input = readChannel,
            output = dummyOut,
            masking = false,
            coroutineContext = coroutineContext,
            channelsConfig = WebSocketChannelsConfig.UNLIMITED,
        )

        val f1 = assertIs<Frame.Text>(receiver.incoming.receive())
        assertEquals(false, f1.fin)
        assertEquals("Hello, ", f1.data.decodeToString())

        val ping = assertIs<Frame.Ping>(receiver.incoming.receive())
        assertEquals("ping", ping.data.decodeToString())

        val pong = assertIs<Frame.Pong>(receiver.incoming.receive())
        assertEquals("pong", pong.data.decodeToString())

        val f2 = assertIs<Frame.Text>(receiver.incoming.receive())
        assertEquals(true, f2.fin)
        assertEquals("world!", f2.data.decodeToString())

        assertIs<Frame.Close>(receiver.incoming.receive())
        receiver.cancel()
        dummyOut.close()
    }

    @Test
    fun testIntermixedDataFrameTypesFail() = runTest {
        val input = ByteChannel()
        val output = ByteChannel()
        input.close()

        val ws = RawWebSocketCommon(
            input = input,
            output = output,
            masking = false,
            coroutineContext = coroutineContext,
            channelsConfig = WebSocketChannelsConfig.UNLIMITED,
        )

        ws.send(Frame.Text(fin = false, data = "Hello".encodeToByteArray()))
        ws.send(Frame.Binary(fin = true, data = byteArrayOf(1, 2)))

        // Writer closes output after rejecting the intermixed data frame; only the first frame was written.
        val wireBytes = output.toByteArray()
        val expectedFirstFrame = byteArrayOf(0x01, 0x05, *"Hello".encodeToByteArray())
        assertContentEquals(expectedFirstFrame, wireBytes)

        val error = assertFailsWith<IllegalStateException> {
            ws.send(Frame.Text("after"))
        }
        assertEquals("Can't continue with different data frame opcode", error.message)
    }

    @Test
    fun testUnfragmentedFramesAndRsvBitsArePreserved() = runTest {
        val input = ByteChannel()
        val output = ByteChannel()
        input.close()

        val ws = RawWebSocketCommon(
            input = input,
            output = output,
            masking = false,
            coroutineContext = coroutineContext,
            channelsConfig = WebSocketChannelsConfig.UNLIMITED,
        )

        ws.send(Frame.Text(fin = true, data = "hi".encodeToByteArray(), rsv1 = true, rsv2 = false, rsv3 = false))
        ws.send(Frame.Binary(fin = true, data = byteArrayOf(9), rsv1 = false, rsv2 = true, rsv3 = false))
        ws.send(Frame.Ping("p".encodeToByteArray()))
        ws.send(Frame.Pong("q".encodeToByteArray()))
        ws.send(Frame.Close())
        ws.flush()

        val wireBytes = output.toByteArray()
        val expected = byteArrayOf(
            // FIN=1, RSV1=1, opcode=TEXT (1) -> 0xC1
            0xC1.toByte(), 0x02, *"hi".encodeToByteArray(),
            // FIN=1, RSV2=1, opcode=BINARY (2) -> 0xA2
            0xA2.toByte(), 0x01, 9,
            // FIN=1, opcode=PING (9) -> 0x89
            0x89.toByte(), 0x01, *"p".encodeToByteArray(),
            // FIN=1, opcode=PONG (10) -> 0x8A
            0x8A.toByte(), 0x01, *"q".encodeToByteArray(),
            // FIN=1, opcode=CLOSE (8) -> 0x88
            0x88.toByte(), 0x00,
        )
        assertContentEquals(expected, wireBytes)
    }

    @Test
    fun testDirectWriteFrameKeepsFrameTypeOpcode() = runTest {
        val channel = ByteChannel()
        channel.writeFrame(Frame.Text(fin = false, data = "a".encodeToByteArray()), masking = false)
        channel.writeFrame(Frame.Text(fin = true, data = "b".encodeToByteArray()), masking = false)
        channel.flushAndClose()

        val expected = byteArrayOf(
            0x01,
            0x01,
            'a'.code.toByte(),
            0x81.toByte(),
            0x01,
            'b'.code.toByte(),
        )
        assertContentEquals(expected, channel.toByteArray())
    }
}
