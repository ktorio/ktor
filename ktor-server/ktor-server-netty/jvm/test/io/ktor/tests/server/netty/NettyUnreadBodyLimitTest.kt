/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.network.selector.*
import io.ktor.network.sockets.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.test.base.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class NettyUnreadBodyLimitTest :
    EngineTestBase<NettyApplicationEngine, NettyApplicationEngine.Configuration>(Netty) {
    @Test
    fun `request body left unread is bounded before the connection closes`() = runTest {
        val server = embeddedServer(
            Netty,
            module = {
                routing {
                    post("/") {
                        delay(2_000.milliseconds)
                        call.respondText("")
                    }
                }
            },
            configure = {
                connector {
                    port = this@NettyUnreadBodyLimitTest.port
                    host = TEST_SERVER_HOST
                }
            }
        )
        server.start(wait = false)

        try {
            SelectorManager().use { selector ->
                aSocket(selector).tcp().connect(TEST_SERVER_HOST, port).use { socket ->
                    val writer = socket.openWriteChannel()
                    writer.writeStringUtf8(
                        "POST / HTTP/1.1\r\nHost: $TEST_SERVER_HOST\r\nContent-Length: 524288\r\n\r\n"
                    )
                    repeat(32) {
                        writer.writeFully(ByteArray(16_384))
                        writer.flush()
                        delay(10.milliseconds)
                    }
                    writer.flush()

                    withTimeout(5.seconds) {
                        socket.openReadChannel().discard()
                    }
                }
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `streamed request bodies can exceed the unread body limit`() = runTest {
        val server = embeddedServer(
            Netty,
            module = {
                routing {
                    post("/") {
                        val requestBodySize = call.receiveChannel().toByteArray().size
                        call.respondText(requestBodySize.toString())
                    }
                }
            },
            configure = {
                connector {
                    port = this@NettyUnreadBodyLimitTest.port
                    host = TEST_SERVER_HOST
                }
            }
        )
        server.start(wait = false)

        try {
            SelectorManager().use { selector ->
                aSocket(selector).tcp().connect(TEST_SERVER_HOST, port).use { socket ->
                    val writer = socket.openWriteChannel()
                    writer.writeStringUtf8(
                        "POST / HTTP/1.1\r\nHost: $TEST_SERVER_HOST\r\nContent-Length: 70000\r\n\r\n"
                    )
                    writer.flush()
                    delay(50.milliseconds)
                    repeat(8) {
                        writer.writeFully(ByteArray(8_192))
                        writer.flush()
                        delay(10.milliseconds)
                    }
                    writer.writeFully(ByteArray(4_464))
                    writer.flush()

                    val status = withTimeout(5.seconds) { socket.openReadChannel().readLine() }

                    assertTrue(status.orEmpty().contains("200"), "Expected 200 response, got: $status")
                }
            }
        } finally {
            server.stop()
        }
    }

    private companion object {
        private const val TEST_SERVER_HOST = "127.0.0.1"
    }
}
