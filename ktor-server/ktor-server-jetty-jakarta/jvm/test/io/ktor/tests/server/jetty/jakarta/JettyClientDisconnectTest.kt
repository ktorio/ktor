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
import org.eclipse.jetty.http2.HTTP2Session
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    fun `an HTTP-1 client can half-close with an unread request body`() = runTest {
        startServer()

        Socket("localhost", port).use { socket ->
            socket.soTimeout = 5000
            socket.send(
                "POST /release HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Length: 7\r\n\r\npayload"
            )
            withTimeout(5.seconds) { handlerStarted.await() }
            socket.shutdownOutput()
            release.complete(Unit)

            val response = socket.getInputStream().bufferedReader().readText()
            assertTrue(response.startsWith("HTTP/1.1 200 OK") && response.endsWith("released"), response)
        }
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
    fun `the Jetty failure listener keeps a call active after a protocol error`() = runTest {
        val jettyRequest = CompletableDeferred<Request>()
        customizeRequest = { request ->
            jettyRequest.complete(request)
            request
        }
        val callJob = CompletableDeferred<Job>()
        createAndStartServer {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
            get("/hold") {
                callJob.complete(call.coroutineContext.job)
                awaitClose()
            }
        }

        withHttp2Session { session ->
            session.newStream(headers("/hold"), object : Stream.Listener {}).await()
            val job = withTimeout(5.seconds) { callJob.await() }
            val request = withTimeout(5.seconds) { jettyRequest.await() }
            val listenerCalled = CompletableDeferred<Unit>()
            request.addFailureListener { listenerCalled.complete(Unit) }
            request.fail(HttpException.RuntimeException(400, "Malformed request"))
            withTimeout(5.seconds) { listenerCalled.await() }

            assertTrue(job.isActive)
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
    fun `an HTTP-2 reset before listener registration cancels the call`() = runTest {
        assertCancelledBeforeListenerRegistration { _, stream ->
            stream.reset(ResetFrame(stream.id, ErrorCode.CANCEL_STREAM_ERROR.code)).await()
        }
    }

    @Test
    fun `an HTTP-2 connection loss before listener registration cancels the call`() = runTest {
        assertCancelledBeforeListenerRegistration { session, _ ->
            (session as HTTP2Session).endPoint.close()
        }
    }

    @OptIn(InternalAPI::class)
    private suspend fun assertCancelledBeforeListenerRegistration(disconnect: suspend (Session, Stream) -> Unit) {
        val customizing = CompletableDeferred<Unit>()
        val failed = CountDownLatch(1)
        val callSetup = CountDownLatch(1)
        customizeRequest = { request ->
            // Keep Jetty's failure dispatch in flight until Ktor has checked the stream.
            request.addFailureListener {
                failed.countDown()
                check(callSetup.await(5, TimeUnit.SECONDS)) { "Ktor did not start call setup" }
            }
            customizing.complete(Unit)
            check(failed.await(5, TimeUnit.SECONDS)) { "Jetty did not report the disconnect" }
            request
        }
        val callCompletion = CompletableDeferred<Throwable?>()
        startServer(
            createServer {
                intercept(ApplicationCallPipeline.Setup) {
                    call.coroutineContext.job.invokeOnCompletion { callCompletion.complete(it) }
                    callSetup.countDown()
                }
                routing {
                    install(HttpRequestLifecycle) { cancelCallOnClose = true }
                    get("/hold") {
                        awaitClose()
                    }
                }
            }
        )

        withHttp2Session { session ->
            val held = session.newStream(headers("/hold"), object : Stream.Listener {}).await()
            withTimeout(5.seconds) { customizing.await() }
            disconnect(session, held)

            val cause = withTimeout(5.seconds) { callCompletion.await() }
            assertTrue(cause?.rootCause is ConnectionClosedException, "Unexpected cancellation cause: $cause")
            assertFalse(handlerStarted.isCompleted)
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
    @OptIn(InternalAPI::class)
    fun `an HTTP-2 reset releases a request chunk blocked by backpressure`() = runTest {
        val chunkReleased = CompletableDeferred<Unit>()
        val requestBody = CompletableDeferred<ByteChannel>()
        customizeRequest = { request ->
            object : Request.Wrapper(request) {
                private var firstRead = true

                override fun read(): Content.Chunk? {
                    if (!firstRead) return super.read()
                    firstRead = false
                    // Use one chunk larger than the Ktor channel's capacity to force a suspended flush.
                    return Content.Chunk.from(
                        ByteBuffer.allocate(2 * 1024 * 1024),
                        false,
                        Runnable {
                            chunkReleased.complete(Unit)
                        }
                    )
                }
            }
        }
        createAndStartServer {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
            post("/hold") {
                requestBody.complete(call.receiveChannel() as ByteChannel)
                awaitClose()
            }
        }

        withHttp2Session { session ->
            val held = session.newStream(
                headers("/hold", method = "POST", endStream = false),
                object : Stream.Listener {}
            ).await()
            withTimeout(5.seconds) {
                val body = requestBody.await()
                while (body.hasFreeSpace) delay(10.milliseconds)
            }
            assertFalse(chunkReleased.isCompleted)
            held.reset(ResetFrame(held.id, ErrorCode.CANCEL_STREAM_ERROR.code)).await()

            assertCancelledByClose()
            withTimeout(5.seconds) { chunkReleased.await() }
        }
    }

    @Test
    @OptIn(InternalAPI::class)
    fun `an HTTP-2 reset before lifecycle setup cancels the call`() = runTest {
        val closeSignal = CompletableDeferred<Deferred<Unit>>()
        val callCompletion = CompletableDeferred<Throwable?>()
        val routeStarted = CompletableDeferred<Unit>()
        startServer(
            createServer {
                intercept(ApplicationCallPipeline.Setup) {
                    call.coroutineContext.job.invokeOnCompletion { callCompletion.complete(it) }
                    closeSignal.complete(call.attributes[HttpRequestCloseSignalKey])
                    release.await()
                }
                routing {
                    install(HttpRequestLifecycle) { cancelCallOnClose = true }
                    get("/hold") {
                        routeStarted.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
        )

        withHttp2Session { session ->
            val held = session.newStream(headers("/hold"), object : Stream.Listener {}).await()
            val signal = withTimeout(5.seconds) { closeSignal.await() }
            held.reset(ResetFrame(held.id, ErrorCode.CANCEL_STREAM_ERROR.code)).await()
            withTimeout(5.seconds) { signal.await() }
            release.complete(Unit)

            val cause = withTimeout(5.seconds) { callCompletion.await() }
            assertTrue(cause?.rootCause is ConnectionClosedException, "Unexpected cancellation cause: $cause")
            assertFalse(routeStarted.isCompleted)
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
    fun `completed calls keep the HTTP-1 connection alive`() = runTest {
        startServer()

        Socket("localhost", port).use { socket ->
            socket.soTimeout = 5000
            val input = socket.getInputStream().bufferedReader()
            repeat(3) {
                socket.send(get("/ok"))
                assertEquals("HTTP/1.1 200 OK", input.readLine())
                val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                val contentLength = headers.first { it.startsWith("Content-Length:", ignoreCase = true) }
                    .substringAfter(':').trim().toInt()
                val body = buildString(contentLength) {
                    repeat(contentLength) {
                        val character = input.read()
                        assertTrue(character >= 0, "Unexpected end of response body")
                        append(character.toChar())
                    }
                }
                assertEquals("ok", body)
            }
        }
    }

    @Test
    fun `pipelined HTTP-1 requests still get responses after a half-close`() = runTest {
        startServer()

        Socket("localhost", port).use { socket ->
            socket.soTimeout = 5000
            socket.send(get("/release"))
            withTimeout(5.seconds) { handlerStarted.await() }
            socket.send(get("/ok", "Connection: close"))
            socket.shutdownOutput()
            release.complete(Unit)

            val responses = socket.getInputStream().bufferedReader().readText()
            assertEquals(2, Regex("HTTP/1.1 200 OK").findAll(responses).count(), responses)
            assertTrue(responses.contains("released") && responses.endsWith("ok"), responses)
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
