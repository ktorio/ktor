/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.cio

import io.ktor.client.*
import io.ktor.client.plugins.websocket.*
import io.ktor.http.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.io.IOException
import java.net.ServerSocket
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class WebSocketCloseTimeoutTest {

    @Test
    fun `close timeout does not cancel block`() = withSilentPeer { url ->
        HttpClient(CIO) { install(WebSockets) { pingIntervalMillis = 10_000 } }.use { client ->
            withTimeout(10.seconds) {
                client.webSocket(url) {
                    timeoutMillis = 300
                    close()
                    assertFailsWith<IOException> { incoming.receive() }
                    assertTrue(isActive, "The block was cancelled")
                }
            }
        }
    }

    @Test
    fun `webSocket returns after ping timeout`() = withSilentPeer { url ->
        HttpClient(CIO) { install(WebSockets) { pingIntervalMillis = 200 } }.use { client ->
            withTimeout(10.seconds) {
                client.webSocket(url) {
                    val failure = assertFailsWith<IOException> { incoming.receive() }
                    assertEquals("Ping timeout", failure.message)
                }
            }
        }
    }

    /**
     * Runs [test] against a peer that accepts the WebSocket handshake and then never sends or closes anything.
     */
    private fun withSilentPeer(test: suspend (url: String) -> Unit) {
        ServerSocket(0).use { server ->
            server.soTimeout = 10_000
            runBlocking(Dispatchers.IO) {
                val accepted = async {
                    server.accept().also { socket ->
                        val request = socket.getInputStream().bufferedReader().lineSequence()
                        val key = request.takeWhile { it.isNotEmpty() }
                            .first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                            .substringAfter(":").trim()
                        socket.getOutputStream().write(
                            (
                                "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                                    "Sec-WebSocket-Accept: ${websocketServerAccept(key)}\r\n\r\n"
                                ).toByteArray()
                        )
                    }
                }
                test("ws://localhost:${server.localPort}/")
                accepted.await().close()
            }
        }
    }
}
