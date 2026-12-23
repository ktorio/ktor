/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.websocket

import io.ktor.client.plugins.websocket.*
import io.ktor.client.plugins.websocket.cio.*
import io.ktor.server.testing.*
import io.ktor.server.websocket.*
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.io.IOException
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class WebSocketOwnershipTest {

    @Test
    fun `raw handler receiver has the handler job`() = testApplication {
        install(WebSockets)
        val sameJob = CompletableDeferred<Boolean>()
        routing {
            webSocketRaw("/ws") {
                sameJob.complete(coroutineContext.job === currentCoroutineContext().job)
            }
        }

        val client = createClient { install(io.ktor.client.plugins.websocket.WebSockets) }
        client.webSocket("/ws") {}
        assertTrue(withTimeout(10.seconds) { sameJob.await() }, "The receiver doesn't have the handler job")
    }

    @Test
    fun `close timeout does not cancel handler`() = testApplication {
        install(WebSockets) {
            // The close timer runs only when the pinger is enabled
            pingPeriodMillis = 10_000
            timeoutMillis = 300
        }
        val result = CompletableDeferred<Result<Unit>>()
        routing {
            webSocket("/ws") {
                result.complete(
                    runCatching {
                        close()
                        assertFailsWith<IOException> { incoming.receive() }
                        assertTrue(isActive, "The handler was cancelled")
                    }
                )
            }
        }

        val client = createClient { install(io.ktor.client.plugins.websocket.WebSockets) }
        client.webSocketRaw(path = "/ws") {
            // A raw session doesn't reply to the Close frame
            assertIs<Frame.Close>(incoming.receive())
            withTimeout(10.seconds) { result.await() }
        }
        result.await().getOrThrow()
    }
}
