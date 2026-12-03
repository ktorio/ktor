/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.websocket

import io.ktor.client.plugins.websocket.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.server.websocket.*
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

private const val FRAMES_COUNT = 100

private const val MAX_FRAMES_TO_OVERFLOW = 100_000

abstract class WebSocketBackpressureTest {

    abstract fun Route.createSession(url: String, handler: suspend WebSocketServerSession.() -> Unit)

    private fun assertChannelOverflow(cause: Throwable?) {
        assertTrue(
            cause is ChannelOverflowException || cause?.cause is ChannelOverflowException,
            "Expected ChannelOverflowException, but got: $cause"
        )
    }

    @Test
    fun testSessionBackpressure() = testApplication {
        install(WebSockets) {
            channels {
                incoming = bounded(capacity = 1, onOverflow = ChannelOverflow.SUSPEND)
                outgoing = bounded(capacity = 1, onOverflow = ChannelOverflow.SUSPEND)
            }
        }
        routing {
            createSession("/echo") {
                for (frame in incoming) {
                    if (frame is Frame.Close) break
                    send(frame.copy())
                }
            }
        }

        createClient { install(ClientWebSockets) }.use { client ->
            client.webSocket("/echo") {
                launch {
                    repeat(FRAMES_COUNT) { send("message $it") }
                }
                val received = List(FRAMES_COUNT) { (incoming.receive() as Frame.Text).readText() }
                assertEquals(List(FRAMES_COUNT) { "message $it" }, received)
            }
        }
    }

    @Test
    fun testSessionOutgoingOverflow() = testApplication {
        install(WebSockets) {
            channels {
                outgoing = bounded(capacity = 1, onOverflow = ChannelOverflow.CLOSE)
            }
        }
        val sendFailure = CompletableDeferred<Throwable?>()
        routing {
            createSession("/send-all") {
                // When the overflow happens depends on timing, so send until it does.
                val result = runCatching {
                    repeat(MAX_FRAMES_TO_OVERFLOW) { send("message $it") }
                }
                sendFailure.complete(result.exceptionOrNull())
            }
        }

        createClient { install(ClientWebSockets) }.use { client ->
            client.webSocket("/send-all") {
                sendFailure.await()
            }
        }
        assertChannelOverflow(sendFailure.await())
    }

    @Test
    fun testSessionIncomingOverflow() = testApplication {
        install(WebSockets) {
            channels {
                incoming = bounded(capacity = 1, onOverflow = ChannelOverflow.CLOSE)
            }
        }
        val incomingClosed = CompletableDeferred<Throwable?>()
        routing {
            createSession("/receive-none") {
                // Nothing reads the channel. The cast lets the test wait for it to close.
                (incoming as Channel<*>).invokeOnClose { incomingClosed.complete(it) }
                incomingClosed.await()
            }
        }

        createClient { install(ClientWebSockets) }.use { client ->
            client.webSocket("/receive-none") {
                repeat(2) { send("message $it") }
                incomingClosed.await()
            }
        }
        assertChannelOverflow(incomingClosed.await())
    }
}

class DefaultWebSocketSessionBackpressureTest : WebSocketBackpressureTest() {
    override fun Route.createSession(url: String, handler: suspend WebSocketServerSession.() -> Unit) {
        webSocket(path = url, handler = handler)
    }
}

class RawWebSocketSessionBackpressureTest : WebSocketBackpressureTest() {
    override fun Route.createSession(url: String, handler: suspend WebSocketServerSession.() -> Unit) {
        webSocketRaw(path = url, handler = handler)
    }
}
