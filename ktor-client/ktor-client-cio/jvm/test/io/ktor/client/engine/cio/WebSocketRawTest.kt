/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.cio

import io.ktor.client.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.plugins.websocket.cio.*
import io.ktor.client.test.base.*
import io.ktor.http.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import java.net.ServerSocket
import kotlin.test.*

class WebSocketRawTest : ClientEngineTest<CIOEngineConfig>(CIO) {

    @Test
    fun `webSocketRaw waits for child coroutines of the block`() = testClient {
        config {
            install(WebSockets)
        }

        test { client ->
            val url = Url(TEST_WEBSOCKET_SERVER)
            var echo: String? = null
            client.webSocketRaw(host = url.host, port = url.port, path = "/websockets/echo") {
                launch {
                    send(Frame.Text("Hello"))
                    echo = (incoming.receive() as Frame.Text).readText()
                }
            }
            assertEquals("Hello", echo)
        }
    }

    @Test
    fun `cancelling webSocketRawSession caller during handshake closes connection`() {
        ServerSocket(0).use { server ->
            server.soTimeout = 5_000
            HttpClient(CIO) { install(WebSockets) }.use { client ->
                runBlocking {
                    val caller = launch(Dispatchers.IO) {
                        client.webSocketRawSession(host = "localhost", port = server.localPort)
                    }

                    withContext(Dispatchers.IO) {
                        // Never respond to the handshake
                        server.accept().use { socket ->
                            socket.soTimeout = 5_000
                            caller.cancelAndJoin()

                            // Throws SocketTimeoutException if the client keeps the connection open
                            socket.getInputStream().readBytes()
                        }
                    }
                }
            }
        }
    }
}
