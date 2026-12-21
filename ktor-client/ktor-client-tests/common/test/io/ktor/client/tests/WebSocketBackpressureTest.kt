/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.tests

import io.ktor.client.plugins.websocket.*
import io.ktor.client.test.base.*
import io.ktor.client.test.base.EngineSelectionRule.Companion.except
import io.ktor.websocket.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

private const val FRAMES_COUNT = 100

private const val MAX_FRAMES_TO_OVERFLOW = 100_000

private val NON_CALLBACK_BASED_WS_CLIENTS = listOf("CIO", "Darwin", "Java", "WinHttp")
private val CALLBACK_BASED_WS_CLIENTS = listOf("OkHttp", "JS", "Curl")

class WebSocketBackpressureTest : ClientLoader(except(ENGINES_WITHOUT_WS)) {

    val Throwable?.isChannelOverflow: Boolean
        get() = this is ChannelOverflowException || this?.cause is ChannelOverflowException

    @Test
    fun `test IO frame channels suspension`() = clientTests(except(CALLBACK_BASED_WS_CLIENTS)) {
        config {
            install(WebSockets) {
                channels {
                    incoming = bounded(capacity = 1, onOverflow = ChannelOverflow.SUSPEND)
                    outgoing = bounded(capacity = 1, onOverflow = ChannelOverflow.SUSPEND)
                }
            }
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                launch {
                    repeat(FRAMES_COUNT) { send("message $it") }
                }
                val received = List(FRAMES_COUNT) {
                    (incoming.receive() as Frame.Text).readText()
                }
                assertEquals(List(FRAMES_COUNT) { "message $it" }, received)
            }
        }
    }

    @Test
    fun `test IO frame channels suspension unsupported`() = clientTests(except(NON_CALLBACK_BASED_WS_CLIENTS)) {
        config {
            install(WebSockets) {
                channels {
                    incoming = bounded(capacity = 1, onOverflow = ChannelOverflow.SUSPEND)
                }
            }
        }
        test { client ->
            assertFailsWith<IllegalArgumentException> {
                client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                    fail("Unreachable")
                }
            }
        }
    }

    @Test
    fun `test incoming frame channel overflow`() = clientTests {
        config {
            install(WebSockets) {
                channels {
                    incoming = bounded(capacity = 1, onOverflow = ChannelOverflow.CLOSE)
                }
            }
        }

        test { client ->
            try {
                client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/receive-backpressure") {
                    // Nothing reads the channel. The cast lets the test wait for it to close.
                    val incomingClosed = CompletableDeferred<Throwable?>()
                    (incoming as Channel<*>).invokeOnClose { incomingClosed.complete(it) }
                    val cause = withTimeout(30.seconds) { incomingClosed.await() }
                    assertTrue(cause.isChannelOverflow, "Unexpected exception: $cause")
                    close()
                }
            } catch (e: Exception) {
                // may be thrown if propagated from ws
                coroutineContext.ensureActive()
                assertTrue(e.isChannelOverflow, "Unexpected exception: $e")
            }
        }
    }

    @Test
    fun `test outgoing frame channel overflow`() = clientTests {
        config {
            install(WebSockets) {
                channels {
                    outgoing = bounded(capacity = 1, onOverflow = ChannelOverflow.CLOSE)
                }
            }
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                // When the overflow happens depends on timing, so send until it does.
                val result = runCatching {
                    repeat(MAX_FRAMES_TO_OVERFLOW) { send("message $it") }
                }
                currentCoroutineContext().ensureActive()
                val cause = result.exceptionOrNull()
                assertTrue(cause.isChannelOverflow, "Unexpected exception: $cause")
            }
        }
    }

    @Test
    fun `send after server close fails instead of hanging`() = clientTests {
        config {
            install(WebSockets) {
                channels {
                    outgoing = bounded(capacity = 0)
                }
            }
        }

        test { client ->
            val session = client.webSocketSession("$TEST_WEBSOCKET_SERVER/websockets/close")
            session.send("End")
            assertEquals(CloseReason(CloseReason.Codes.NORMAL, "End"), session.closeReason.await())

            val failure = withTimeout(5.seconds) {
                try {
                    session.send("late")
                    null
                } catch (cause: TimeoutCancellationException) {
                    throw cause
                } catch (cause: Throwable) {
                    coroutineContext.ensureActive()
                    cause
                }
            }
            assertNotNull(failure, "send() accepted a frame after the server closed the session")
        }
    }
}
