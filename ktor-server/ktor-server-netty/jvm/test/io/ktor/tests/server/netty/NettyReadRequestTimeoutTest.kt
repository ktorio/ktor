/*
 * Copyright 2014-2023 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.network.selector.*
import io.ktor.network.sockets.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.test.base.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import kotlinx.coroutines.*
import kotlinx.io.readByteArray
import kotlin.io.use
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

class NettyReadRequestTimeoutTest :
    EngineTestBase<NettyApplicationEngine, NettyApplicationEngine.Configuration>(Netty) {

    companion object {
        private const val TEST_SERVER_HOST = "127.0.0.1"
        private const val SUCCESS_RESPONSE = "HTTP/1.1 200 OK"
        private const val REQUEST_TIMEOUT_RESPONSE = "HTTP/1.1 408 Request Timeout"
        private const val BODY = "Hello world"
        private const val LARGE_BODY_SIZE = 32 * 1024 * 1024
    }

    private fun getServer(timeout: Int?, runningLimit: Int?) = embeddedServer(
        Netty,
        module = {
            routing {
                get("/echo") {
                    call.respondText(call.receiveText())
                }
                get("/large") {
                    call.respondBytes(ByteArray(LARGE_BODY_SIZE))
                }
                get("/large-stream") {
                    call.respondBytesWriter { writeFully(ByteArray(LARGE_BODY_SIZE)) }
                }
            }
        },
        configure = {
            connector {
                this.port = this@NettyReadRequestTimeoutTest.port
                this.host = TEST_SERVER_HOST
            }
            if (timeout != null) {
                requestReadTimeoutSeconds = timeout
            }
            if (runningLimit != null) {
                this.runningLimit = runningLimit
            }
        }
    )

    private fun requestTimeout(timeout: Int?) = requestTimeoutTest(timeout) { writer, reader ->
        performAndCheckSuccessRequest("/echo", writer, reader)
    }

    @Test
    fun `no request timeout`() = requestTimeout(timeout = null)

    @Test
    fun `big request timeout`() = requestTimeout(timeout = Int.MAX_VALUE)

    @Test
    fun `request with readTimeout`() = requestTimeoutTest(timeout = 1) { writer, reader ->
        performAndCheckRequestTimeoutRequest("/echo", timeout = 1000, writer, reader)
    }

    @Test
    fun `success request and readTimeout request`() = requestTimeoutTest(timeout = 1) { writer, reader ->
        performAndCheckSuccessRequest("/echo", writer, reader)

        performAndCheckRequestTimeoutRequest("/echo", timeout = 1000, writer, reader)
    }

    @Test
    fun `test with ktor HttpClient`() = requestTimeoutTest(timeout = 1) { _, _ ->
        val client = HttpClient()
        client.performAndCheckRequestWithTimeout()
    }

    @Test
    fun `parallel requests`() = requestTimeoutTest(timeout = 1) { _, _ ->
        val client = HttpClient()
        client.performAndCheckRequestWithTimeout()
        client.performAndCheckRequestWithoutTimeout()
    }

    @Test
    fun `parallel timeout requests`() = requestTimeoutTest(timeout = 1) { _, _ ->
        val client = HttpClient()
        client.performAndCheckRequestWithTimeout()
        client.performAndCheckRequestWithTimeout()
    }

    @Test
    fun `request timeout response is written before connection is closed`() =
        requestTimeoutTest(timeout = 1) { writer, reader ->
            writer.writeHeaders("/echo")

            val response = withTimeout(5000.milliseconds) {
                reader.readRemaining().readText()
            }

            assertTrue(
                response.contains(REQUEST_TIMEOUT_RESPONSE),
                "Expected 408 response, but got:\n$response"
            )
            assertTrue(
                response.contains("Content-Length: 0"),
                "Expected zero-length response, but got:\n$response"
            )
            assertTrue(
                response.contains("Connection: close"),
                "Expected connection close header, but got:\n$response"
            )
            assertTrue(reader.isClosedForRead)
        }

    @Test
    fun `connection is closed when request headers are incomplete`() =
        requestTimeoutTest(timeout = 1) { writer, reader ->
            writer.writeStringUtf8("GET /echo HTTP/1.1\r\nHost: $TEST_SERVER_HOST\r\n")
            writer.flush()

            assertClosedWithoutResponse(reader)
        }

    @Test
    fun `connection is closed when headers of the next request are incomplete`() =
        requestTimeoutTest(timeout = 1) { writer, reader ->
            performAndCheckSuccessRequest("/echo", writer, reader)

            writer.writeStringUtf8("GET /echo HTTP/1.1\r\n")
            writer.flush()

            assertClosedWithoutResponse(reader)
        }

    @Test
    fun `pending response is fully written before connection is closed`() =
        requestTimeoutTest(timeout = 1) { writer, reader ->
            writer.writeStringUtf8("GET /large HTTP/1.1\r\nHost: $TEST_SERVER_HOST\r\n\r\n")
            writer.flush()

            // Let the read timeout expire while the response is still being sent
            delay(2000.milliseconds)
            val received = withTimeout(10_000.milliseconds) { reader.discard() }
            assertTrue(received > LARGE_BODY_SIZE, "Response is truncated: received $received bytes")
        }

    @Test
    fun `request deferred by runningLimit is answered before connection is closed`() =
        requestTimeoutTest(timeout = 1, runningLimit = 1) { writer, reader ->
            writer.writeStringUtf8("GET /large-stream HTTP/1.1\r\nHost: $TEST_SERVER_HOST\r\n\r\n")
            writer.writeHeaders("/echo")
            writer.writeStringUtf8(BODY)
            writer.flush()

            // Let the read timeout expire while the first response is being sent and the second request is deferred
            delay(2000.milliseconds)
            val response = withTimeout(10_000.milliseconds) { reader.readRemaining().readByteArray() }
            assertTrue(response.size > LARGE_BODY_SIZE, "Response is truncated: received ${response.size} bytes")
            assertEquals(BODY, response.decodeToString(startIndex = response.size - BODY.length))
        }

    private suspend fun assertClosedWithoutResponse(reader: ByteReadChannel) {
        val response = withTimeout(5000.milliseconds) {
            reader.readRemaining().readText()
        }
        assertEquals("", response)
    }

    private suspend fun HttpClient.performAndCheckRequestWithTimeout() {
        get {
            url(host = TEST_SERVER_HOST, path = "/echo", port = this@NettyReadRequestTimeoutTest.port)
            setBody(object : OutgoingContent.WriteChannelContent() {
                override suspend fun writeTo(channel: ByteWriteChannel) {
                    delay(1100.milliseconds)
                    channel.writeFully("Hello world".toByteArray())
                }
            })
        }.apply {
            assertEquals(HttpStatusCode.RequestTimeout, status)
        }
    }

    private suspend fun HttpClient.performAndCheckRequestWithoutTimeout() {
        get {
            url(host = TEST_SERVER_HOST, path = "/echo", port = this@NettyReadRequestTimeoutTest.port)
            setBody("Hello world")
        }.apply {
            assertEquals(HttpStatusCode.OK, status)
        }
    }

    private suspend fun performAndCheckSuccessRequest(
        path: String,
        writeChannel: ByteWriteChannel,
        readChannel: ByteReadChannel
    ) {
        writeChannel.writeHeaders(path)
        writeChannel.writeBody()

        val response = readAvailable(readChannel)
        assertTrue(response.contains(SUCCESS_RESPONSE))
        assertTrue(response.contains(BODY))
        assertFalse(readChannel.isClosedForRead)
    }

    private suspend fun performAndCheckRequestTimeoutRequest(
        path: String,
        timeout: Long = 1000,
        writeChannel: ByteWriteChannel,
        readChannel: ByteReadChannel
    ) {
        writeChannel.writeHeaders(path)
        delay(timeout)

        val response = readAvailable(readChannel)
        assertTrue(response.contains(REQUEST_TIMEOUT_RESPONSE))
        // wait for channel to close
        delay(1000)
        assertTrue(readChannel.isClosedForRead)
    }

    private fun requestTimeoutTest(
        timeout: Int? = null,
        runningLimit: Int? = null,
        block: suspend (ByteWriteChannel, ByteReadChannel) -> Unit
    ) = runTest {
        val server = getServer(timeout, runningLimit)
        server.start(wait = false)

        SelectorManager().use {
            aSocket(it).tcp().connect(TEST_SERVER_HOST, port).use { socket ->
                val writeChannel = socket.openWriteChannel()
                val readChannel = socket.openReadChannel()
                block(writeChannel, readChannel)
            }
        }

        server.stop()
    }

    private suspend fun ByteWriteChannel.writeHeaders(path: String) {
        writeStringUtf8("GET $path HTTP/1.1\r\n")
        writeStringUtf8("Host: $TEST_SERVER_HOST\r\n")
        writeStringUtf8("Content-Type: text/plain\r\n")
        writeStringUtf8("Content-Length: ${BODY.length}\r\n")
        writeStringUtf8("\r\n")
        flush()
    }

    private suspend fun ByteWriteChannel.writeBody() {
        writeStringUtf8("$BODY\r\n")
        writeStringUtf8("\r\n")
        flush()
    }

    private suspend fun readAvailable(channel: ByteReadChannel): String {
        val buffer = ByteArray(1024)
        val length = channel.readAvailable(buffer)
        return buffer.decodeToString(0, 0 + length)
    }
}
