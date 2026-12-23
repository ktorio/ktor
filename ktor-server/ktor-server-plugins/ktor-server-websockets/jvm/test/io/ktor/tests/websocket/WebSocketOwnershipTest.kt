/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.websocket

import io.ktor.client.plugins.websocket.*
import io.ktor.server.testing.*
import io.ktor.server.websocket.*
import io.ktor.server.websocket.WebSockets
import kotlinx.coroutines.*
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
}
