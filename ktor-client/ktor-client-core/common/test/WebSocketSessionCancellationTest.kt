/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.websocket.*
import io.ktor.test.dispatcher.*
import kotlinx.coroutines.*
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class WebSocketSessionCancellationTest {

    @Test
    fun `cancelling webSocketSession caller during handshake cancels the request`() = runTestWithRealTime {
        val requestStarted = CompletableDeferred<Unit>()
        val requestCancelled = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine) {
            install(WebSockets)
            engine {
                addHandler {
                    requestStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        requestCancelled.complete(Unit)
                    }
                }
            }
        }

        val caller = launch { client.webSocketSession("ws://localhost/ws") }
        withTimeout(10.seconds) { requestStarted.await() }
        caller.cancelAndJoin()

        withTimeout(10.seconds) { requestCancelled.await() }
        client.close()
    }
}
