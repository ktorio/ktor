/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.jetty.jakarta

import io.ktor.server.application.*
import io.ktor.server.http.*
import io.ktor.server.jetty.jakarta.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.test.base.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import org.eclipse.jetty.http.HttpFields
import org.eclipse.jetty.http.HttpURI
import org.eclipse.jetty.http.HttpVersion
import org.eclipse.jetty.http.MetaData
import org.eclipse.jetty.http2.ErrorCode
import org.eclipse.jetty.http2.api.Session
import org.eclipse.jetty.http2.api.Stream
import org.eclipse.jetty.http2.client.HTTP2Client
import org.eclipse.jetty.http2.frames.HeadersFrame
import org.eclipse.jetty.http2.frames.ResetFrame
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class JettyClientDisconnectTest :
    EngineTestBase<JettyApplicationEngine, JettyApplicationEngineBase.Configuration>(Jetty) {

    init {
        enableSsl = false
    }

    // Outlasts every bound below, so only a disconnect can cancel a held handler.
    override fun configure(configuration: JettyApplicationEngineBase.Configuration) {
        super.configure(configuration)
        configuration.idleTimeout = 30.seconds
    }

    private val handlerStarted = CompletableDeferred<Unit>()
    private val handlerCancelled = CompletableDeferred<Throwable>()
    private val release = CompletableDeferred<Unit>()

    private suspend fun startServer(cancelCallOnClose: Boolean = true) {
        createAndStartServer {
            install(HttpRequestLifecycle) {
                this.cancelCallOnClose = cancelCallOnClose
            }
            get("/hold") {
                awaitClose()
            }
            post("/hold") {
                call.receiveText()
                awaitClose()
            }
            get("/release") {
                handlerStarted.complete(Unit)
                release.await()
                call.respondText("released")
            }
            get("/ok") {
                call.respondText("ok")
            }
        }
    }

    private suspend fun RoutingContext.awaitClose() {
        handlerStarted.complete(Unit)
        try {
            awaitCancellation()
        } catch (cause: CancellationException) {
            handlerCancelled.complete(cause)
        }
    }

    private suspend fun assertCancelledByClose() {
        val cause = withTimeout(3.seconds) { handlerCancelled.await() }
        @OptIn(InternalAPI::class)
        assertTrue(cause.rootCause is ConnectionClosedException, "Unexpected cancellation cause: $cause")
    }

    private fun Socket.send(request: String) {
        getOutputStream().apply {
            write(request.toByteArray())
            flush()
        }
    }

    private fun get(path: String, vararg headers: String) =
        "GET $path HTTP/1.1\r\nHost: localhost\r\n" + headers.joinToString("") { "$it\r\n" } + "\r\n"

    @Test
    fun `closing an HTTP-1 connection cancels a suspended handler`() = runTest {
        startServer()

        Socket("localhost", port).use { socket ->
            socket.send(get("/hold"))
            withTimeout(5.seconds) { handlerStarted.await() }
        }

        assertCancelledByClose()
    }

    @Test
    fun `closing an HTTP-1 connection after the request body cancels a suspended handler`() = runTest {
        startServer()

        Socket("localhost", port).use { socket ->
            val body = "payload"
            socket.send("POST /hold HTTP/1.1\r\nHost: localhost\r\nContent-Length: ${body.length}\r\n\r\n$body")
            withTimeout(5.seconds) { handlerStarted.await() }
        }

        assertCancelledByClose()
    }

    @Test
    fun `resetting an HTTP-2 stream cancels its handler and leaves the connection usable`() = runTest {
        startServer()

        val client = HTTP2Client()
        client.start()
        try {
            val session = client.connect(InetSocketAddress("localhost", port), object : Session.Listener {})
                .await()

            val held = session.newStream(headers("/hold"), object : Stream.Listener {}).await()
            withTimeout(5.seconds) { handlerStarted.await() }
            held.reset(ResetFrame(held.id, ErrorCode.CANCEL_STREAM_ERROR.code)).await()

            assertCancelledByClose()

            val status = CompletableDeferred<Int>()
            session.newStream(
                headers("/ok"),
                object : Stream.Listener {
                    override fun onHeaders(stream: Stream, frame: HeadersFrame) {
                        status.complete((frame.metaData as MetaData.Response).status)
                    }
                }
            ).await()
            assertEquals(200, withTimeout(5.seconds) { status.await() })
        } finally {
            client.stop()
        }
    }

    @Test
    fun `completed calls keep the HTTP-1 connection alive`() = runTest {
        startServer()

        Socket("localhost", port).use { socket ->
            val input = socket.getInputStream().bufferedReader()
            repeat(3) {
                socket.send(get("/ok"))
                assertEquals("HTTP/1.1 200 OK", input.readLine())
                val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                val contentLength = headers.first { it.startsWith("Content-Length:", ignoreCase = true) }
                    .substringAfter(':').trim().toInt()
                assertEquals("ok", CharArray(contentLength).also { input.read(it) }.concatToString())
            }
        }
    }

    @Test
    fun `a request pipelined behind a suspended call is served after it`() = runTest {
        startServer()

        Socket("localhost", port).use { socket ->
            socket.send(get("/release"))
            withTimeout(5.seconds) { handlerStarted.await() }
            socket.send(get("/ok", "Connection: close"))
            // Lets the watch read the first byte of the pipelined request before the held call completes.
            delay(200.milliseconds)
            release.complete(Unit)

            val responses = socket.getInputStream().bufferedReader().readText()
            assertEquals(2, Regex("HTTP/1.1 200 OK").findAll(responses).count(), responses)
            assertTrue(responses.contains("released") && responses.endsWith("ok"), responses)
        }
        assertTrue(!handlerCancelled.isCompleted)
    }

    @Test
    fun `without cancelCallOnClose a closed connection leaves the handler running`() = runTest {
        startServer(cancelCallOnClose = false)

        Socket("localhost", port).use { socket ->
            socket.send(get("/hold"))
            withTimeout(5.seconds) { handlerStarted.await() }
        }

        delay(500.milliseconds)
        assertTrue(!handlerCancelled.isCompleted)
    }

    private fun headers(path: String) = HeadersFrame(
        MetaData.Request("GET", HttpURI.from("http://localhost:$port$path"), HttpVersion.HTTP_2, HttpFields.EMPTY),
        null,
        true
    )
}
