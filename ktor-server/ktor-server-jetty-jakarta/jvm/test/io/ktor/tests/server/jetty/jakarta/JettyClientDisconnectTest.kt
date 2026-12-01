/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.jetty.jakarta

import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.http.*
import io.ktor.server.jetty.jakarta.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sse.*
import io.ktor.server.test.base.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import org.eclipse.jetty.http.HttpException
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
import org.eclipse.jetty.io.Content
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.util.Callback
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        configuration.httpConfiguration = {
            addCustomizer { request, _ -> customizeRequest(request) }
        }
    }

    private var customizeRequest: (Request) -> Request = { it }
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
                call.receiveChannel()
                awaitClose()
            }
            route("/release") {
                handle {
                    handlerStarted.complete(Unit)
                    release.await()
                    call.respondText("released")
                }
            }
            get("/ok") {
                call.respondText("ok")
            }
            get("/write") {
                call.respondBytesWriter {
                    writeByte(1)
                    flush()
                    awaitClose()
                }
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
    fun `an HTTP-1 client can half-close and receive the response`() = runTest {
        startServer()

        Socket("localhost", port).use { socket ->
            socket.soTimeout = 5000
            socket.send(get("/release", "Connection: close"))
            withTimeout(5.seconds) { handlerStarted.await() }
            socket.shutdownOutput()
            delay(200.milliseconds)
            release.complete(Unit)

            val response = socket.getInputStream().bufferedReader().readText()
            assertTrue(response.startsWith("HTTP/1.1 200 OK") && response.endsWith("released"), response)
        }
    }

    @Test
    fun `an HTTP-1 client closing during a pending request body read cancels the call`() = runTest {
        assertHttp1BodyReadDisconnectCancels(reset = false)
    }

    @Test
    fun `an HTTP-1 client resetting during a pending request body read cancels the call`() = runTest {
        assertHttp1BodyReadDisconnectCancels(reset = true)
    }

    // Jetty reports this as an early EOF, the same exception it uses for a malformed body.
    private suspend fun assertHttp1BodyReadDisconnectCancels(reset: Boolean) {
        startServer()

        Socket("localhost", port).use { socket ->
            socket.send("POST /hold HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n\r\npart")
            withTimeout(5.seconds) { handlerStarted.await() }
            if (reset) socket.setSoLinger(true, 0)
        }

        assertCancelledByClose()
    }

    @Test
    @OptIn(InternalAPI::class)
    fun `a malformed request body reaches the handler as a protocol error`() = runTest {
        val reading = CompletableDeferred<Unit>()
        val recovered = CompletableDeferred<Throwable>()
        createAndStartServer {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
            post("/malformed") {
                reading.complete(Unit)
                try {
                    call.receiveText()
                } catch (cause: Exception) {
                    yield()
                    recovered.complete(cause)
                }
            }
        }

        Socket("localhost", port).use { socket ->
            socket.send("POST /malformed HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n")
            withTimeout(5.seconds) { reading.await() }
            socket.send("invalid\r\n")
            val cause = withTimeout(5.seconds) { recovered.await() }.rootCause
            assertTrue(cause is HttpException && cause.code == 400, "Unexpected request error: $cause")
        }
    }

    @Test
    @OptIn(InternalAPI::class)
    fun `a response length error leaves the handler free to suspend and recover`() = runTest {
        val recovered = CompletableDeferred<Throwable>()
        createAndStartServer {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
            get("/bad-length") {
                try {
                    call.respond(object : OutgoingContent.ByteArrayContent() {
                        override val contentLength: Long = 10
                        override fun bytes(): ByteArray = byteArrayOf(1)
                    })
                } catch (cause: Exception) {
                    yield()
                    recovered.complete(cause)
                }
            }
        }

        Socket("localhost", port).use { socket ->
            socket.send(get("/bad-length"))
            val cause = withTimeout(5.seconds) { recovered.await() }.rootCause
            assertTrue(cause is IOException && cause.message.orEmpty().contains("content-length"), "$cause")
        }
    }

    @Test
    fun `an HTTP-2 reset during a pending request body read cancels the call`() = runTest {
        val demandRegistered = CompletableDeferred<Unit>()
        customizeRequest = { request ->
            object : Request.Wrapper(request) {
                override fun demand(demandCallback: Runnable) {
                    super.demand(demandCallback)
                    demandRegistered.complete(Unit)
                }
            }
        }
        startServer()

        withHttp2Session { session ->
            val held = session.newStream(
                headers("/hold", method = "POST", endStream = false),
                object : Stream.Listener {}
            ).await()
            withTimeout(5.seconds) {
                handlerStarted.await()
                demandRegistered.await()
            }
            held.reset(ResetFrame(held.id, ErrorCode.CANCEL_STREAM_ERROR.code)).await()

            assertCancelledByClose()
        }
    }

    @Test
    fun `an HTTP-2 reset during a pending response write cancels the call`() = runTest {
        startServer()

        // Headers are sent immediately, but the client window keeps the body write pending.
        withHttp2Session(initialStreamWindow = 0) { session ->
            val responseStarted = CompletableDeferred<Unit>()
            val held = session.newStream(
                headers("/write"),
                object : Stream.Listener {
                    override fun onHeaders(stream: Stream, frame: HeadersFrame) {
                        responseStarted.complete(Unit)
                    }
                }
            ).await()
            withTimeout(5.seconds) {
                handlerStarted.await()
                responseStarted.await()
            }
            held.reset(ResetFrame(held.id, ErrorCode.CANCEL_STREAM_ERROR.code)).await()

            assertCancelledByClose()
        }
    }

    @Test
    fun `cancelling a backpressured HTTP-2 SSE call aborts its stream`() = runTest {
        val callJob = CompletableDeferred<Job>()
        createAndStartServer {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
            get("/events") {
                callJob.complete(call.coroutineContext.job)
                call.respond(
                    SSEServerContent(call) {
                        send(data = "event")
                        awaitCancellation()
                    }
                )
            }
        }

        withHttp2Session(initialStreamWindow = 0) { session ->
            val responseStarted = CompletableDeferred<Unit>()
            val resetReceived = CompletableDeferred<Unit>()
            session.newStream(
                headers("/events"),
                object : Stream.Listener {
                    override fun onHeaders(stream: Stream, frame: HeadersFrame) {
                        responseStarted.complete(Unit)
                    }

                    override fun onReset(stream: Stream, frame: ResetFrame, callback: Callback) {
                        callback.succeeded()
                        resetReceived.complete(Unit)
                    }
                }
            ).await()

            withTimeout(5.seconds) {
                responseStarted.await()
                val job = callJob.await()
                job.cancel()
                job.join()
                resetReceived.await()
            }
        }
    }

    @Test
    fun `an HTTP-2 reset releases a request chunk blocked by backpressure`() = runTest {
        val chunkRead = CompletableDeferred<Unit>()
        val chunkReleased = CompletableDeferred<Unit>()
        customizeRequest = { request ->
            object : Request.Wrapper(request) {
                override fun read(): Content.Chunk? {
                    if (!chunkRead.complete(Unit)) return super.read()
                    // The handler never reads the body, and the chunk exceeds the channel's 1 MiB capacity,
                    // so the reader stays suspended while holding the chunk until the call is cancelled.
                    val release = Runnable { chunkReleased.complete(Unit) }
                    return Content.Chunk.from(ByteBuffer.allocate(2 * 1024 * 1024), false, release)
                }
            }
        }
        startServer()

        withHttp2Session { session ->
            val held = session.newStream(
                headers("/hold", method = "POST", endStream = false),
                object : Stream.Listener {}
            ).await()
            withTimeout(5.seconds) {
                handlerStarted.await()
                chunkRead.await()
            }
            assertFalse(chunkReleased.isCompleted)
            held.reset(ResetFrame(held.id, ErrorCode.CANCEL_STREAM_ERROR.code)).await()

            assertCancelledByClose()
            withTimeout(5.seconds) { chunkReleased.await() }
        }
    }

    @Test
    fun `resetting an HTTP-2 stream cancels its handler and leaves the connection usable`() = runTest {
        startServer()

        withHttp2Session { session ->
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
        }
    }

    @Test
    fun `without cancelCallOnClose an HTTP-2 reset leaves the handler running`() = runTest {
        startServer(cancelCallOnClose = false)

        withHttp2Session { session ->
            val held = session.newStream(headers("/hold"), object : Stream.Listener {}).await()
            withTimeout(5.seconds) { handlerStarted.await() }
            held.reset(ResetFrame(held.id, ErrorCode.CANCEL_STREAM_ERROR.code)).await()
            delay(500.milliseconds)
            assertFalse(handlerCancelled.isCompleted)
        }
    }

    private suspend fun withHttp2Session(initialStreamWindow: Int? = null, block: suspend (Session) -> Unit) {
        val client = HTTP2Client()
        if (initialStreamWindow != null) client.initialStreamRecvWindow = initialStreamWindow
        client.start()
        try {
            val session = client.connect(InetSocketAddress("localhost", port), object : Session.Listener {}).await()
            block(session)
        } finally {
            client.stop()
        }
    }

    private fun headers(path: String, method: String = "GET", endStream: Boolean = true) = HeadersFrame(
        MetaData.Request(method, HttpURI.from("http://localhost:$port$path"), HttpVersion.HTTP_2, HttpFields.EMPTY),
        null,
        endStream
    )
}
