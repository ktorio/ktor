/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.network.selector.*
import io.ktor.network.sockets.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.test.base.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalKtorApi::class)
class NettyHeaderCountTest : EngineTestBase<NettyApplicationEngine, NettyApplicationEngine.Configuration>(Netty) {
    @Test
    fun `request over the header count limit receives 431 before dispatch`() = runTest {
        val isRequestHandled = AtomicBoolean()
        val server = embeddedServer(
            Netty,
            module = {
                routing {
                    get("/") {
                        isRequestHandled.set(true)
                        call.respondText("ok")
                    }
                }
            },
            configure = {
                maxHeaderCount = 2
                connector {
                    port = this@NettyHeaderCountTest.port
                    host = TEST_SERVER_HOST
                }
            }
        )
        server.start(wait = false)

        try {
            SelectorManager().use { selector ->
                aSocket(selector).tcp().connect(TEST_SERVER_HOST, port).use { socket ->
                    socket.openWriteChannel().apply {
                        writeStringUtf8(
                            "GET / HTTP/1.1\r\nHost: $TEST_SERVER_HOST\r\nX-One: one\r\nX-Two: two\r\n\r\n"
                        )
                        flush()
                    }
                    val status = withTimeout(5.seconds) { socket.openReadChannel().readLine() }

                    assertTrue(status.orEmpty().contains("431"), "Expected 431 response, got: $status")
                    assertTrue(!isRequestHandled.get(), "Over-limit request reached the application")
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
