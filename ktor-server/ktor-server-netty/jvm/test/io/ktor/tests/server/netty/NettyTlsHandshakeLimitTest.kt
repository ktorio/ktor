/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.client.statement.bodyAsText
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.test.base.*
import io.ktor.utils.io.ExperimentalKtorApi
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalKtorApi::class)
class NettyTlsHandshakeLimitTest :
    EngineTestBase<NettyApplicationEngine, NettyApplicationEngine.Configuration>(Netty) {
    private var configuredTlsHandshakeTimeout = 2.seconds
    init {
        enableSsl = true
    }

    override fun configure(configuration: NettyApplicationEngine.Configuration) {
        configuration.maxConcurrentTlsHandshakes = 1
        configuration.tlsHandshakeTimeout = configuredTlsHandshakeTimeout
    }

    @Test
    fun `handshake beyond the concurrency cap is closed immediately`() = runTest {
        configuredTlsHandshakeTimeout = 10.seconds
        val server = createServer {
            routing {
                get("/") {
                    call.respondText("ok")
                }
            }
        }
        server.start(wait = false)

        try {
            Socket().use { stalledSocket ->
                stalledSocket.connect(InetSocketAddress(TEST_SERVER_HOST, sslPort), 1_000)
                stalledSocket.getOutputStream().write(createClientHello())
                stalledSocket.getOutputStream().flush()
                Socket().use { rejectedSocket ->
                    rejectedSocket.soTimeout = 5_000
                    rejectedSocket.connect(InetSocketAddress(TEST_SERVER_HOST, sslPort), 1_000)

                    assertEquals(-1, rejectedSocket.getInputStream().read())
                }
            }
        } finally {
            server.stop()
            configuredTlsHandshakeTimeout = 2.seconds
        }
    }

    @Test
    fun `stalled handshake closes after the configured timeout`() = runTest {
        configuredTlsHandshakeTimeout = 1.seconds
        val server = createServer {
            routing {
                get("/") {
                    call.respondText("ok")
                }
            }
        }
        server.start(wait = false)

        try {
            Socket().use { socket ->
                socket.soTimeout = 4_000
                socket.connect(InetSocketAddress(TEST_SERVER_HOST, sslPort), 1_000)

                assertEquals(-1, socket.getInputStream().read())
            }
        } finally {
            server.stop()
            configuredTlsHandshakeTimeout = 2.seconds
        }
    }

    @Test
    fun `normal https request succeeds with handshake limits enabled`() = runTest {
        val server = createAndStartServer {
            get("/") {
                call.respondText("ok")
            }
        }

        try {
            withUrl("/") {
                assertEquals("ok", bodyAsText())
            }
        } finally {
            server.stop()
        }
    }

    private companion object {
        private const val TEST_SERVER_HOST = "127.0.0.1"
    }

    private fun createClientHello(): ByteArray {
        val clientEngine = SSLContext.getDefault().createSSLEngine(TEST_SERVER_HOST, sslPort).apply {
            useClientMode = true
            beginHandshake()
        }
        val networkBuffer = ByteBuffer.allocate(clientEngine.session.packetBufferSize)
        clientEngine.wrap(ByteBuffer.allocate(0), networkBuffer)
        return networkBuffer.array().copyOf(networkBuffer.position())
    }
}
