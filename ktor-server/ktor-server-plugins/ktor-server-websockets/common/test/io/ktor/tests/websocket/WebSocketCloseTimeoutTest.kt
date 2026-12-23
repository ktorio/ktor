/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.websocket

import io.ktor.test.dispatcher.*
import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.io.IOException
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class WebSocketCloseTimeoutTest {
    private val parent = Job()
    private val peerToSession = ByteChannel()
    private val sessionToPeer = ByteChannel()

    private val raw: WebSocketSession = RawWebSocket(peerToSession, sessionToPeer, coroutineContext = parent)

    private val peer: WebSocketSession = RawWebSocket(sessionToPeer, peerToSession, coroutineContext = parent)

    @AfterTest
    fun cleanup() {
        parent.cancel()
        peerToSession.cancel()
        sessionToPeer.cancel()
    }

    @OptIn(InternalAPI::class)
    private fun startSession(
        useCloseTimeout: Boolean = true,
        channelsConfig: WebSocketChannelsConfig = WebSocketChannelsConfig.UNLIMITED,
    ): DefaultWebSocketSession = DefaultWebSocketSession(
        session = raw,
        pingIntervalMillis = if (useCloseTimeout) 10_000L else 0L, // 10s is intentionally too long for a ping
        timeoutMillis = 300L,
        channelsConfig = channelsConfig
    ).apply {
        start()
    }

    @Test
    fun `incoming delivers buffered frames before close timeout failure`() = runTestWithRealTime {
        val session = startSession()

        for (text in listOf("1", "2", "3")) peer.send(Frame.Text(text))
        session.close()
        assertIs<Frame.Close>(peer.incoming.receive())
        withTimeout(5.seconds) { raw.coroutineContext.job.join() }
        assertTrue(raw.coroutineContext.job.isCancelled)

        val received = List(3) { (session.incoming.receive() as Frame.Text).readText() }
        assertEquals(listOf("1", "2", "3"), received)
        val failure = assertFailsWith<IOException> { session.incoming.receive() }
        assertContains(failure.message.orEmpty(), "close handshake")
    }

    @Test
    fun `frames from peer restart close timeout`() = runTestWithRealTime {
        val session = startSession()
        launch {
            repeat(4) {
                delay(150.milliseconds)
                peer.send(Frame.Text("$it"))
            }
        }

        session.close()
        val received = mutableListOf<String>()
        assertFailsWith<IOException> {
            withTimeout(5.seconds) {
                for (frame in session.incoming) received += (frame as Frame.Text).readText()
            }
        }
        assertEquals(List(4) { "$it" }, received)
    }

    @OptIn(InternalAPI::class)
    @Test
    fun `close timeout pauses while incoming is full`() = runTestWithRealTime {
        val channelsConfig = WebSocketChannelsConfig().apply { incoming = bounded(capacity = 1) }
        val session = startSession(channelsConfig = channelsConfig)

        peer.send(Frame.Text("1")) // session.incoming becomes full
        peer.send(Frame.Text("2")) // session's incoming processor becomes blocked sending this to session.incoming

        session.close()
        assertIs<Frame.Close>(peer.incoming.receive())

        peer.close() // close reply stays unread because incoming processor is blocked

        delay(500.milliseconds) // longer than the timeout

        val received = List(2) { (session.incoming.receive() as Frame.Text).readText() }
        assertEquals(listOf("1", "2"), received)
        val result = withTimeout(5.seconds) { session.incoming.receiveCatching() }
        assertTrue(result.isClosed)
        assertNull(result.exceptionOrNull()) // closed normally
    }

    @Test
    fun `no close timeout when pinger is disabled`() = runTestWithRealTime {
        val session = startSession(useCloseTimeout = false)

        session.close()
        assertIs<Frame.Close>(peer.incoming.receive())

        assertNull(withTimeoutOrNull(500.milliseconds) { session.incoming.receiveCatching() })
    }
}
