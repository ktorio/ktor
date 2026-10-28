/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.cio

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.network.selector.*
import io.ktor.network.sockets.*
import io.ktor.server.cio.*
import io.ktor.server.cio.backend.httpServer
import io.ktor.server.cio.internal.IOBridge
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.suites.*
import io.ktor.test.dispatcher.runTestWithRealTime
import io.ktor.util.PlatformUtils
import io.ktor.utils.io.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CIOHttpServerTest : HttpServerCommonTestSuite<CIOApplicationEngine, CIOApplicationEngine.Configuration>(CIO) {

    init {
        enableHttp2 = false
        enableSsl = false
    }

    @Test
    fun testGracefulShutdown() = runTest {
        val server = createAndStartServer {
            get("/") {
                delay(100)
                call.respond("OK")
            }
        }
        val body = CompletableDeferred<String?>()
        launch {
            withUrl("/") {
                body.complete(bodyAsText())
            }
        }
        launch {
            delay(20)
            server.stopSuspend(
                gracePeriodMillis = 10_000,
                timeoutMillis = 20_000,
            )
        }
        assertEquals("OK", body.await())
    }

    @Test
    fun `closing server socket stops server without failing parent scope`() = runTestWithRealTime {
        if (!PlatformUtils.IS_JVM && !PlatformUtils.IS_NATIVE) return@runTestWithRealTime

        // A plain Job is cancelled when any child fails, so it exposes an exceptional completion
        val parent = Job()
        val scope = CoroutineScope(Dispatchers.IOBridge + parent)

        try {
            val server = scope.httpServer(HttpServerSettings(host = "127.0.0.1", port = 0)) {}
            server.serverSocket.await().close()

            assertNotNull(
                withTimeoutOrNull(2.seconds) { server.rootServerJob.join() },
                "Server did not stop after the server socket was closed"
            )
            assertTrue(server.acceptJob.isCancelled, "Accept loop should stop when the server socket is closed")
            assertTrue(parent.isActive, "Closing the server socket should not fail the parent scope")
        } finally {
            parent.cancel()
        }
    }

    @Test
    fun testChunkedResponse() = runTest {
        createAndStartServer {
            get("/") {
                val byteStream = ByteChannel(autoFlush = true)
                byteStream.writeStringUtf8("test")
                byteStream.close(null)
                call.respond(object : OutgoingContent.ReadChannelContent() {
                    override val status: HttpStatusCode = HttpStatusCode.OK
                    override val headers: Headers = Headers.Empty
                    override fun readFrom() = byteStream
                })
            }
        }

        withUrl("/") {
            assertEquals("test", bodyAsText())
        }
    }

    @Test
    fun testExpectedContinue() = runTest {
        createAndStartServer {
            post("/") {
                val body = call.receiveText()
                call.respondText(body)
            }
        }

        withClientSocket {
            val writeChannel = openWriteChannel()
            val readChannel = openReadChannel()
            val body = "Hello world"

            writePostHeaders(writeChannel, body.length)
            val continueResponse = readChannel.readUTF8Line()
            assertEquals("HTTP/1.1 100 Continue", continueResponse)
            assertTrue { readChannel.readUTF8Line()?.isEmpty() ?: false }

            writePostBody(writeChannel, body)
            val response = readAvailable(readChannel)
            assertTrue(response.contains("HTTP/1.1 200 OK"))
            assertTrue(response.contains(body))
        }
    }

    @Test
    fun testExpectedContinueRespondBeforeReadingBody() = runTest {
        createAndStartServer {
            post("/") {
                val length = call.request.headers[HttpHeaders.ContentLength]?.toInt() ?: 0
                if (length > 5) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@post
                }
                val body = call.receiveText()
                call.respondText(body)
            }
        }

        withClientSocket {
            val writeChannel = openWriteChannel()
            val readChannel = openReadChannel()

            val longBody = "Hello world"
            writePostHeaders(writeChannel, longBody.length)
            val badRequestResponse = readAvailable(readChannel)
            assertTrue(badRequestResponse.contains("HTTP/1.1 400 Bad Request"))
        }
    }

    @Test
    fun testExpectedContinueExpectationFailed() = runTest {
        createAndStartServer {
            post("/") {
                val body = call.receiveText()
                call.respondText(body)
            }
        }

        withClientSocket {
            val writeChannel = openWriteChannel()
            val readChannel = openReadChannel()

            val longBody = "Hello world"
            writePostHeaders(writeChannel, longBody.length, expectedHeader = "invalid-100-continue")
            val expectationFailedResponse = readAvailable(readChannel)
            assertTrue(expectationFailedResponse.contains("HTTP/1.1 417 Expectation Failed"))
        }
    }

    @Test
    fun testExpectedContinueConnection() = runTest {
        createAndStartServer {
            post("/") {
                val body = call.receiveText()
                call.respond(body)
            }
            post("/check-length") {
                val length = call.request.headers[HttpHeaders.ContentLength]?.toInt() ?: 0
                if (length == 0) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@post
                }
                call.respondText("ok")
            }
        }

        withClientSocket {
            val writeChannel = openWriteChannel()
            val readChannel = openReadChannel()

            writePostHeaders(writeChannel, path = "/check-length")
            val response = readAvailable(readChannel)
            assertTrue(response.contains("Connection: close"))
        }

        withClientSocket {
            val writeChannel = openWriteChannel()
            val readChannel = openReadChannel()

            writePostHeaders(writeChannel, expectedHeader = "invalid")
            val response = readAvailable(readChannel)
            assertTrue(response.contains("Connection: close"))
        }
    }

    @Test
    fun testExpectedIgnoreHTTP1_0() = runTest {
        createAndStartServer {
            post("/") {
                val body = call.receiveText()
                call.respond(body)
            }
        }

        withClientSocket {
            val writeChannel = openWriteChannel()
            val readChannel = openReadChannel()

            val body = "Hello world"
            writePostHeaders(writeChannel, body.length, httpVersion = "HTTP/1.0")
            writePostBody(writeChannel, body)
            val response = readAvailable(readChannel)
            assertFalse(response.contains("100 Continue"))
        }
    }

    @Test
    fun testLotsOfHeaders() = runTest {
        val count = 500
        val implicitHeadersCount = 4

        createAndStartServer {
            get("/headers") {
                call.respond("${call.request.headers.entries().size} headers received")
            }
        }
        withUrl("/headers", {
            repeat(count) {
                header("HeaderName$it", "HeaderContent$it")
            }
        }) {
            assertEquals(HttpStatusCode.OK, status)
            assertEquals("${count + implicitHeadersCount} headers received", bodyAsText())
        }
    }

    private suspend fun readAvailable(channel: ByteReadChannel): String {
        val buffer = ByteArray(1024)
        val length = channel.readAvailable(buffer)
        return buffer.decodeToString(0, 0 + length)
    }

    private suspend fun withClientSocket(block: suspend Socket.() -> Unit) {
        SelectorManager().use {
            aSocket(it).tcp().connect(TEST_SERVER_HOST, port).use { socket ->
                block(socket)
            }
        }
    }

    private suspend fun writePostHeaders(
        channel: ByteWriteChannel,
        length: Int = 0,
        path: String = "/",
        expectedHeader: String = "100-continue",
        httpVersion: String = "HTTP/1.1"
    ) {
        channel.apply {
            writeStringUtf8("POST $path $httpVersion\r\n")
            writeStringUtf8("Host: $TEST_SERVER_HOST\r\n")
            writeStringUtf8("Content-Type: text/plain\r\n")
            writeStringUtf8("Content-Length: $length\r\n")
            writeStringUtf8("Expect: $expectedHeader\r\n")
            writeStringUtf8("Connection: close\r\n")
            writeStringUtf8("\r\n")
            flush()
        }
    }

    private suspend fun writePostBody(channel: ByteWriteChannel, body: String) {
        channel.apply {
            writeStringUtf8("$body\r\n")
            writeStringUtf8("\r\n")
            flush()
        }
    }

    companion object {
        private const val TEST_SERVER_HOST = "127.0.0.1"
    }
}
