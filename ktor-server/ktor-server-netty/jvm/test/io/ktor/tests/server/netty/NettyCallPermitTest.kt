/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.test.base.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalKtorApi::class)
class NettyCallPermitTest : EngineTestBase<NettyApplicationEngine, NettyApplicationEngine.Configuration>(Netty) {

    @Test
    fun `call permits are released after bad and aborted HTTP1 requests`() {
        assertPermitsReleased(isH2cEnabled = false)
    }

    @Test
    fun `call permits are released after bad and aborted requests with h2c enabled`() {
        assertPermitsReleased(isH2cEnabled = true)
    }

    @Test
    fun `requests still receiving their body do not hold call permits`() {
        val server = startServer(isH2cEnabled = false)
        val sockets = List(PERMIT_HOLDERS) { openSocket() }
        try {
            for (socket in sockets) {
                socket.writeAscii("POST /echo HTTP/1.1\r\nHost: $HOST\r\nContent-Length: 1000\r\n\r\nabc")
            }
            Thread.sleep(200)
            assertServesAfter("requests with pending bodies")
        } finally {
            sockets.forEach { it.close() }
            server.stop()
        }
    }

    @Test
    fun `upgraded connections do not hold call permits`() {
        val server = startServer(isH2cEnabled = false)
        val sockets = List(PERMIT_HOLDERS) { openSocket() }
        try {
            for (socket in sockets) {
                socket.writeAscii(
                    "GET /upgrade HTTP/1.1\r\nHost: $HOST\r\nConnection: Upgrade\r\nUpgrade: test\r\n\r\n"
                )
                val status = socket.getInputStream().bufferedReader().readLine()
                assertTrue(status.orEmpty().contains("101"), "Expected 101, got $status")
            }
            assertServesAfter("upgraded connections")
        } finally {
            sockets.forEach { it.close() }
            server.stop()
        }
    }

    @Test
    fun `requests with a received body keep their call permit`() {
        val server = startServer(isH2cEnabled = false)
        val sockets = List(PERMIT_HOLDERS) { openSocket() }
        try {
            for (socket in sockets) {
                socket.writeAscii("POST /hold HTTP/1.1\r\nHost: $HOST\r\nContent-Length: 3\r\n\r\nabc")
            }
            Thread.sleep(200)
            val status = openSocket().use { socket ->
                socket.writeAscii("GET / HTTP/1.1\r\nHost: $HOST\r\nConnection: close\r\n\r\n")
                socket.getInputStream().bufferedReader().readLine()
            }
            assertTrue(status.orEmpty().contains("503"), "Expected 503, got $status")
        } finally {
            releaseHeldCalls.complete(Unit)
            sockets.forEach { it.close() }
            server.stop()
        }
    }

    private val releaseHeldCalls = CompletableDeferred<Unit>()

    private fun openSocket(): Socket {
        val socket = Socket()
        socket.connect(InetSocketAddress(HOST, port), 2000)
        socket.soTimeout = 2000
        return socket
    }

    private fun assertPermitsReleased(isH2cEnabled: Boolean) {
        val server = startServer(isH2cEnabled)
        try {
            runScenario("header-bomb") {
                writeAscii("GET / HTTP/1.1\r\nHost: $HOST\r\nX-Pad: ${"a".repeat(64 * 1024)}\r\n\r\n")
                readUntilClosed()
            }
            runScenario("long-uri") {
                writeAscii("GET /${"%41".repeat(5000)} HTTP/1.1\r\nHost: $HOST\r\n\r\n")
                readUntilClosed()
            }
            runScenario("invalid-transfer-encoding") {
                writeAscii("POST /echo HTTP/1.1\r\nHost: $HOST\r\nTransfer-Encoding: gzip, chunked, gzip\r\n\r\n")
                readUntilClosed()
            }
            runScenario("bad-request-after-slow-request") {
                val badRequest = "GET / HTTP/1.1\r\nHost: $HOST\r\nX-Pad: ${"a".repeat(16 * 1024)}\r\n\r\n"
                writeAscii("GET /slow HTTP/1.1\r\nHost: $HOST\r\n\r\n$badRequest")
                readUntilClosed()
            }
            runScenario("reset-in-headers") {
                writeAscii("GET / HTTP/1.1\r\nHost: $HOST\r\nX-A")
                reset()
            }
            runScenario("half-close-in-headers") {
                writeAscii("GET / HTTP/1.1\r\nHost: $HOST\r\nX-A")
                shutdownOutput()
                readUntilClosed()
            }
            runScenario("reset-in-body") {
                writeAscii("POST /echo HTTP/1.1\r\nHost: $HOST\r\nContent-Length: 1048576\r\n\r\n")
                getOutputStream().write(ByteArray(64 * 1024))
                reset()
            }
            runScenario("reset-in-slow-call") {
                writeAscii("GET /slow HTTP/1.1\r\nHost: $HOST\r\n\r\n")
                Thread.sleep(5)
                reset()
            }
            runScenario("reset-in-response") {
                writeAscii("GET /big HTTP/1.1\r\nHost: $HOST\r\n\r\n")
                getInputStream().read(ByteArray(100))
                reset()
            }
            runScenario("half-close-then-reset-in-response") {
                writeAscii("GET /big HTTP/1.1\r\nHost: $HOST\r\n\r\n")
                shutdownOutput()
                getInputStream().read(ByteArray(100))
                reset()
            }
            runScenario("reset-in-pipelined-requests") {
                writeAscii("GET /slow HTTP/1.1\r\nHost: $HOST\r\n\r\n".repeat(256))
                getInputStream().read(ByteArray(100))
                reset()
            }
            if (isH2cEnabled) {
                runScenario("reset-with-open-h2c-streams") {
                    getOutputStream().write(h2cStreamsOpener(streamCount = 64))
                    getInputStream().read(ByteArray(100))
                    reset()
                }
            }
        } finally {
            server.stop()
        }
    }

    private fun startServer(isH2cEnabled: Boolean) = embeddedServer(
        Netty,
        module = {
            routing {
                get("/") { call.respondText("ok") }
                get("/slow") {
                    delay(300.milliseconds)
                    call.respondText("slow")
                }
                get("/big") { call.respondBytes(ByteArray(4 * 1024 * 1024)) }
                post("/echo") { call.respondText(call.receiveText()) }
                post("/hold") {
                    call.receiveText()
                    releaseHeldCalls.await()
                    call.respondText("released")
                }
                get("/upgrade") { call.respond(AwaitCloseUpgrade()) }
            }
        },
        configure = {
            maxConcurrentCalls = 4
            maxConnections = 64
            overloadQueueTimeout = 300.milliseconds
            enableHttp2 = isH2cEnabled
            enableH2c = isH2cEnabled
            shareWorkGroup = isH2cEnabled
            connector {
                port = this@NettyCallPermitTest.port
                host = HOST
            }
        }
    ).also { it.start(wait = false) }

    private fun runScenario(name: String, block: Socket.() -> Unit) {
        repeat(SCENARIO_CONNECTIONS) {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(HOST, port), 2000)
                socket.soTimeout = 2000
                try {
                    socket.block()
                } catch (_: IOException) {
                }
            }
        }
        assertServesAfter(name)
    }

    private fun assertServesAfter(scenario: String) {
        val deadline = System.nanoTime() + 3_000_000_000L
        var status: String? = null
        while (System.nanoTime() < deadline) {
            status = Socket().use { socket ->
                socket.connect(InetSocketAddress(HOST, port), 2000)
                socket.soTimeout = 2000
                socket.writeAscii("GET / HTTP/1.1\r\nHost: $HOST\r\nConnection: close\r\n\r\n")
                socket.getInputStream().bufferedReader().readLine()
            }
            if (status.orEmpty().contains("200")) return
            Thread.sleep(100)
        }
        assertTrue(false, "After $scenario: expected 200, got $status")
    }

    private fun Socket.writeAscii(text: String) {
        getOutputStream().write(text.toByteArray(Charsets.US_ASCII))
    }

    private fun Socket.reset() {
        setSoLinger(true, 0)
        close()
    }

    private fun Socket.readUntilClosed() {
        val buffer = ByteArray(8192)
        while (getInputStream().read(buffer) >= 0) Unit
    }

    private fun h2cStreamsOpener(streamCount: Int): ByteArray {
        val output = ByteArrayOutputStream()
        output.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.writeH2Frame(type = 0x4, flags = 0, streamId = 0, payload = ByteArray(0))
        val path = "/slow".toByteArray(Charsets.US_ASCII)
        val authority = HOST.toByteArray(Charsets.US_ASCII)
        val headerBlock = byteArrayOf(0x82.toByte(), 0x86.toByte(), 0x44, path.size.toByte()) + path +
            byteArrayOf(0x41, authority.size.toByte()) + authority
        for (index in 0 until streamCount) {
            output.writeH2Frame(type = 0x1, flags = 0x5, streamId = index * 2 + 1, payload = headerBlock)
        }
        return output.toByteArray()
    }

    private fun ByteArrayOutputStream.writeH2Frame(type: Int, flags: Int, streamId: Int, payload: ByteArray) {
        write(payload.size ushr 16)
        write(payload.size ushr 8)
        write(payload.size)
        write(type)
        write(flags)
        write(streamId ushr 24)
        write(streamId ushr 16)
        write(streamId ushr 8)
        write(streamId)
        write(payload)
    }

    private class AwaitCloseUpgrade : OutgoingContent.ProtocolUpgrade() {
        override val headers: Headers = headersOf(HttpHeaders.Upgrade, "test")

        override suspend fun upgrade(
            input: ByteReadChannel,
            output: ByteWriteChannel,
            engineContext: CoroutineContext,
            userContext: CoroutineContext
        ): Job = CoroutineScope(engineContext).launch {
            input.discard()
            output.flushAndClose()
        }
    }

    private companion object {
        private const val HOST = "127.0.0.1"
        private const val SCENARIO_CONNECTIONS = 40
        private const val PERMIT_HOLDERS = 6
    }
}
