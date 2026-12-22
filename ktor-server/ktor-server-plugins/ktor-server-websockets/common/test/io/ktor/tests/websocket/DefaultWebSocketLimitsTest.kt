/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.websocket

import io.ktor.server.websocket.*
import io.ktor.test.dispatcher.*
import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.*
import kotlin.coroutines.CoroutineContext
import kotlin.test.*

@OptIn(InternalAPI::class)
class DefaultWebSocketLimitsTest {
    private val parent = Job()

    @AfterTest
    fun cleanup() {
        parent.cancel()
    }

    @Test
    fun `server frame channels are bounded and suspend by default`() {
        val channelsConfig = WebSockets.WebSocketOptions().channelsConfig

        assertEquals(64, channelsConfig.incoming.capacity)
        assertEquals(ChannelOverflow.SUSPEND, channelsConfig.incoming.onOverflow)
        assertEquals(64, channelsConfig.outgoing.capacity)
        assertEquals(ChannelOverflow.SUSPEND, channelsConfig.outgoing.onOverflow)
    }

    @Test
    fun `fragments beyond the shared budget close the session and return the reserved bytes`() = runTestWithRealTime {
        val budget = WebSocketFragmentBudget(limitBytes = 10_000)
        val raw = ChannelWebSocketSession(parent, outgoingCapacity = Channel.UNLIMITED)
        val session = startSession(raw, budget)

        repeat(3) { raw.incomingFrames.send(Frame.Text(false, ByteArray(4_000))) }

        assertFailsWith<FrameTooBigException> { session.incoming.receive() }
        val close = withTimeout(5_000) { raw.outgoingFrames.receive() as Frame.Close }
        assertEquals(CloseReason.Codes.TRY_AGAIN_LATER.code, close.readReason()?.code)
        withTimeout(5_000) { while (budget.reservedBytes != 0L) delay(10) }
    }

    @Test
    fun `completed fragmented messages return their bytes to the budget`() = runTestWithRealTime {
        val budget = WebSocketFragmentBudget(limitBytes = 10_000)
        val raw = ChannelWebSocketSession(parent, outgoingCapacity = Channel.UNLIMITED)
        val session = startSession(raw, budget)

        repeat(3) {
            raw.incomingFrames.send(Frame.Text(false, ByteArray(4_000)))
            raw.incomingFrames.send(Frame.Text(true, ByteArray(4_000)))

            val message = session.incoming.receive()
            assertEquals(8_000, message.data.size)
            assertEquals(0, budget.reservedBytes)
        }
    }

    @Test
    fun `pings flooded faster than pongs drain fail the session`() = runTestWithRealTime {
        val raw = ChannelWebSocketSession(parent, outgoingCapacity = Channel.RENDEZVOUS)
        val session = startSession(raw, WebSocketFragmentBudget(limitBytes = 10_000))

        val ping = Frame.Ping(byteArrayOf(1, 2, 3, 4))
        withTimeout(5_000) {
            while (!session.incoming.isClosedForReceive && raw.incomingFrames.trySend(ping).isSuccess) yield()
        }

        assertFailsWith<ProtocolViolationException> { session.incoming.receive() }
    }

    @Test
    fun `pings whose pongs are read keep the session open`() = runTestWithRealTime {
        val raw = ChannelWebSocketSession(parent, outgoingCapacity = Channel.UNLIMITED)
        val session = startSession(raw, WebSocketFragmentBudget(limitBytes = 10_000))

        repeat(1_000) {
            raw.incomingFrames.send(Frame.Ping(byteArrayOf(it.toByte())))
            assertIs<Frame.Pong>(withTimeout(5_000) { raw.outgoingFrames.receive() })
        }

        assertFalse(session.incoming.isClosedForReceive)
    }

    private fun startSession(raw: WebSocketSession, budget: WebSocketFragmentBudget): DefaultWebSocketSession {
        val channelsConfig = WebSocketChannelsConfig().apply {
            incoming = bounded(capacity = 64)
            outgoing = bounded(capacity = 64)
        }
        val session = DefaultWebSocketSession(raw, PINGER_DISABLED, 15_000, channelsConfig, budget)
        session.start()
        return session
    }

    private class ChannelWebSocketSession(parent: Job, outgoingCapacity: Int) : WebSocketSession {
        val incomingFrames = Channel<Frame>(capacity = 8)
        val outgoingFrames = Channel<Frame>(outgoingCapacity)

        override val coroutineContext: CoroutineContext = Job(parent) + Dispatchers.Default
        override var masking: Boolean = false
        override var maxFrameSize: Long = Long.MAX_VALUE
        override val incoming: ReceiveChannel<Frame> get() = incomingFrames
        override val outgoing: SendChannel<Frame> get() = outgoingFrames
        override val extensions: List<WebSocketExtension<*>> get() = emptyList()

        override suspend fun flush() {}

        @Deprecated(
            "Use cancel() instead.",
            ReplaceWith("cancel()", "kotlinx.coroutines.cancel"),
            level = DeprecationLevel.ERROR
        )
        override fun terminate() {
            coroutineContext.cancel()
        }
    }
}
