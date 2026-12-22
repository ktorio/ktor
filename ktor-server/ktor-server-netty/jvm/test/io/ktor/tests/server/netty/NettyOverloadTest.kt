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
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalKtorApi::class)
class NettyOverloadTest : EngineTestBase<NettyApplicationEngine, NettyApplicationEngine.Configuration>(Netty) {
    @Test
    fun `waiting request proceeds after a global call permit is released`() = runTest {
        val firstRequestStarted = CompletableDeferred<Unit>()
        val secondRequestStarted = CompletableDeferred<Unit>()
        val releaseFirstResponse = CompletableDeferred<Unit>()
        val releaseSecondResponse = CompletableDeferred<Unit>()
        val server = embeddedServer(
            Netty,
            module = {
                routing {
                    get("/first") {
                        firstRequestStarted.complete(Unit)
                        releaseFirstResponse.await()
                        call.respondText("first")
                    }
                    get("/second") {
                        secondRequestStarted.complete(Unit)
                        releaseSecondResponse.await()
                        call.respondText("second")
                    }
                }
            },
            configure = {
                maxConcurrentCalls = 1
                overloadQueueTimeout = 5.seconds
                connector {
                    port = this@NettyOverloadTest.port
                    host = TEST_SERVER_HOST
                }
            }
        )
        server.start(wait = false)

        try {
            SelectorManager().use { selector ->
                aSocket(selector).tcp().connect(TEST_SERVER_HOST, port).use { firstSocket ->
                    aSocket(selector).tcp().connect(TEST_SERVER_HOST, port).use { secondSocket ->
                        firstSocket.openWriteChannel().apply {
                            writeStringUtf8(request("/first"))
                            flush()
                        }
                        withTimeout(5.seconds) { firstRequestStarted.await() }

                        secondSocket.openWriteChannel().apply {
                            writeStringUtf8(request("/second"))
                            flush()
                        }
                        delay(100.milliseconds)
                        assertFalse(secondRequestStarted.isCompleted)

                        releaseFirstResponse.complete(Unit)
                        withTimeout(5.seconds) { secondRequestStarted.await() }
                        releaseSecondResponse.complete(Unit)
                    }
                }
            }
        } finally {
            releaseFirstResponse.complete(Unit)
            releaseSecondResponse.complete(Unit)
            server.stop()
        }
    }

    @Test
    fun `waiting request receives service unavailable after the configured timeout`() = runTest {
        val firstRequestStarted = CompletableDeferred<Unit>()
        val releaseFirstResponse = CompletableDeferred<Unit>()
        val server = embeddedServer(
            Netty,
            module = {
                routing {
                    get("/first") {
                        firstRequestStarted.complete(Unit)
                        releaseFirstResponse.await()
                        call.respondText("first")
                    }
                    get("/second") {
                        call.respondText("second")
                    }
                }
            },
            configure = {
                maxConcurrentCalls = 1
                overloadQueueTimeout = 200.milliseconds
                connector {
                    port = this@NettyOverloadTest.port
                    host = TEST_SERVER_HOST
                }
            }
        )
        server.start(wait = false)

        try {
            SelectorManager().use { selector ->
                aSocket(selector).tcp().connect(TEST_SERVER_HOST, port).use { firstSocket ->
                    aSocket(selector).tcp().connect(TEST_SERVER_HOST, port).use { secondSocket ->
                        firstSocket.openWriteChannel().apply {
                            writeStringUtf8(request("/first"))
                            flush()
                        }
                        withTimeout(5.seconds) { firstRequestStarted.await() }
                        secondSocket.openWriteChannel().apply {
                            writeStringUtf8(request("/second"))
                            flush()
                        }

                        val status = withTimeout(5.seconds) { secondSocket.openReadChannel().readLine() }

                        assertTrue(status.orEmpty().contains("503"), "Expected 503 response, got: $status")
                    }
                }
            }
        } finally {
            releaseFirstResponse.complete(Unit)
            server.stop()
        }
    }

    @Test
    fun `connections over the configured cap are closed`() = runTest {
        val server = embeddedServer(
            Netty,
            module = {
                routing {
                    get("/") {
                        call.respondText("ok")
                    }
                }
            },
            configure = {
                maxConnections = 1
                connector {
                    port = this@NettyOverloadTest.port
                    host = TEST_SERVER_HOST
                }
            }
        )
        server.start(wait = false)

        try {
            SelectorManager().use { selector ->
                aSocket(selector).tcp().connect(TEST_SERVER_HOST, port).use {
                    aSocket(selector).tcp().connect(TEST_SERVER_HOST, port).use { rejectedSocket ->
                        rejectedSocket.openWriteChannel().apply {
                            writeStringUtf8(request("/"))
                            flush()
                        }
                        assertFailsWith<ClosedByteChannelException> {
                            withTimeout(5.seconds) { rejectedSocket.openReadChannel().readLine() }
                        }
                    }
                }
            }
        } finally {
            server.stop()
        }
    }

    private fun request(path: String): String =
        "GET $path HTTP/1.1\r\nHost: $TEST_SERVER_HOST\r\nConnection: keep-alive\r\n\r\n"

    private companion object {
        private const val TEST_SERVER_HOST = "127.0.0.1"
    }
}
