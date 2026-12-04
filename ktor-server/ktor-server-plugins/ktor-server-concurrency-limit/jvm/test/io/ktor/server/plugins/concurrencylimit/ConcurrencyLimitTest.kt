/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.concurrencylimit

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.engine.*
import io.ktor.server.http.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.io.readByteArray
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * These tests run real concurrent calls against a running Netty server.
 */
class ConcurrencyLimitTest {

    private val ingest = ConcurrencyLimitName("ingest")

    private class TestServer(val server: EmbeddedServer<*, *>, val port: Int) {
        val client = HttpClient(CIO) {
            expectSuccess = false
            engine { maxConnectionsCount = 1000 }
        }
        val application: Application get() = server.application
        fun url(path: String) = "http://localhost:$port$path"

        fun stop() {
            client.close()
            server.stop(0, 1000)
        }
    }

    private fun withServer(module: Application.() -> Unit, block: suspend CoroutineScope.(TestServer) -> Unit) {
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1", module = module).start(wait = false)
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        val testServer = TestServer(server, port)
        try {
            runBlocking { withTimeout(30.seconds) { block(testServer) } }
        } finally {
            testServer.stop()
        }
    }

    private suspend fun ConcurrencyLimiter.awaitInUse(expected: Int) {
        withTimeout(10.seconds) {
            while (snapshot().inUse != expected) delay(5)
        }
    }

    private fun Application.ingestModule(
        maxConcurrent: Int,
        configure: ConcurrencyLimitProviderConfig.() -> Unit = {},
        routes: Route.() -> Unit,
    ) {
        install(ConcurrencyLimit) {
            register(ingest) {
                this.maxConcurrent = maxConcurrent
                configure()
            }
        }
        routing {
            get("/health") { call.respondText("UP") }
            concurrencyLimit(ingest) { routes() }
        }
    }

    @Test
    fun `cap holds under concurrent load`() {
        val gate = CompletableDeferred<Unit>()
        val current = AtomicInteger()
        val observedMax = AtomicInteger()
        withServer({
            ingestModule(maxConcurrent = 5) {
                post("/webhook") {
                    observedMax.accumulateAndGet(current.incrementAndGet(), ::maxOf)
                    gate.await()
                    current.decrementAndGet()
                    call.respondText("OK")
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            val calls = List(100) { async { server.client.post(server.url("/webhook")) } }
            withTimeout(10.seconds) {
                while (limiter.snapshot().inUse + limiter.snapshot().rejected.toInt() < 100) delay(5)
            }
            gate.complete(Unit)
            val statuses = calls.awaitAll().map { it.status }

            assertEquals(5, observedMax.get())
            assertEquals(5, statuses.count { it == HttpStatusCode.OK })
            assertEquals(95, statuses.count { it == HttpStatusCode.ServiceUnavailable })
            assertEquals(95L, limiter.snapshot().rejected)
            assertEquals(5, limiter.snapshot().limit)
            assertEquals("ingest", limiter.name.name)
            assertTrue(limiter.awaitIdle(5.seconds))
        }
    }

    @Test
    fun `request over the cap gets 503 with Retry-After`() {
        val gate = CompletableDeferred<Unit>()
        withServer({
            ingestModule(maxConcurrent = 1, configure = { retryAfter = 2500.milliseconds }) {
                post("/webhook") {
                    gate.await()
                    call.respondText("OK")
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            val first = async { server.client.post(server.url("/webhook")) }
            limiter.awaitInUse(1)

            val rejected = server.client.post(server.url("/webhook"))
            assertEquals(HttpStatusCode.ServiceUnavailable, rejected.status)
            assertEquals("3", rejected.headers[HttpHeaders.RetryAfter])

            gate.complete(Unit)
            assertEquals(HttpStatusCode.OK, first.await().status)
        }
    }

    @Test
    fun `rejection response is configurable`() {
        val gate = CompletableDeferred<Unit>()
        withServer({
            ingestModule(
                maxConcurrent = 1,
                configure = {
                    onRejected { call, limiter ->
                        call.response.header("X-In-Flight", limiter.snapshot().inUse.toString())
                        call.respondText("busy", status = HttpStatusCode.TooManyRequests)
                    }
                }
            ) {
                post("/webhook") {
                    gate.await()
                    call.respondText("OK")
                }
            }
        }) { server ->
            val first = async { server.client.post(server.url("/webhook")) }
            server.application.getConcurrencyLimiter(ingest).awaitInUse(1)

            val rejected = server.client.post(server.url("/webhook"))
            assertEquals(HttpStatusCode.TooManyRequests, rejected.status)
            assertEquals("1", rejected.headers["X-In-Flight"])
            assertEquals("busy", rejected.bodyAsText())
            assertNull(rejected.headers[HttpHeaders.RetryAfter])

            gate.complete(Unit)
            first.await()
        }
    }

    @Test
    fun `permits are released on success and on exceptions`() {
        withServer({
            ingestModule(maxConcurrent = 1) {
                post("/ok") { call.respondText("OK") }
                post("/fail") { error("boom") }
            }
        }) { server ->
            repeat(200) { i ->
                val path = if (i % 2 == 0) "/ok" else "/fail"
                val expected = if (i % 2 == 0) HttpStatusCode.OK else HttpStatusCode.InternalServerError
                assertEquals(expected, server.client.post(server.url(path)).status, "call $i")
            }
            val limiter = server.application.getConcurrencyLimiter(ingest)
            assertEquals(0, limiter.snapshot().inUse)
            assertEquals(0L, limiter.snapshot().rejected)
        }
    }

    @Test
    fun `permits are released when the client disconnects and the call is cancelled`() {
        val started = AtomicInteger()
        val cancelled = AtomicInteger()
        withServer({
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
            ingestModule(maxConcurrent = 10) {
                post("/webhook") {
                    started.incrementAndGet()
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.incrementAndGet()
                    }
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            repeat(50) { round ->
                val sockets = List(10) { sendRawRequest(server.port, "/webhook") }
                limiter.awaitInUse(10)
                // Disconnect only once every handler runs, so each call is cancelled inside the handler.
                withTimeout(10.seconds) { while (started.get() < (round + 1) * 10) delay(5) }
                sockets.forEach { it.close() }
                limiter.awaitInUse(0)
                assertEquals((round + 1) * 10, started.get())
            }
            assertEquals(500, cancelled.get())
            assertEquals(0L, limiter.snapshot().rejected)
            assertTrue(limiter.awaitIdle(1.seconds))
        }
    }

    @Test
    fun `a cancelled call keeps its permit until its structured children finish`() {
        val childStarted = CompletableDeferred<Unit>()
        val childCleanupDone = CompletableDeferred<Unit>()
        withServer({
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
            ingestModule(maxConcurrent = 1) {
                post("/webhook") {
                    coroutineScope {
                        launch {
                            try {
                                childStarted.complete(Unit)
                                awaitCancellation()
                            } finally {
                                withContext(NonCancellable) { delay(500) }
                                childCleanupDone.complete(Unit)
                            }
                        }
                    }
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            val socket = sendRawRequest(server.port, "/webhook")
            // Disconnect only once the child runs; an earlier disconnect cancels the call before the child starts.
            childStarted.await()
            socket.close()
            delay(200)
            assertFalse(childCleanupDone.isCompleted)
            assertEquals(1, limiter.snapshot().inUse, "the permit must be held while the child is still cleaning up")

            childCleanupDone.await()
            limiter.awaitInUse(0)
        }
    }

    @Test
    fun `without call cancellation the permit is held until the handler finishes after a disconnect`() {
        val gate = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        withServer({
            ingestModule(maxConcurrent = 1) {
                post("/webhook") {
                    gate.await()
                    try {
                        call.respondText("OK")
                    } finally {
                        finished.complete(Unit)
                    }
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            sendRawRequest(server.port, "/webhook").close()
            limiter.awaitInUse(1)
            delay(200)
            assertEquals(1, limiter.snapshot().inUse, "the handler still runs, so its permit must still be held")
            assertEquals(HttpStatusCode.ServiceUnavailable, server.client.post(server.url("/webhook")).status)

            gate.complete(Unit)
            finished.await()
            assertTrue(limiter.awaitIdle(5.seconds))
        }
    }

    @Test
    fun `unlimited routes are unaffected while limited routes are saturated`() {
        val gate = CompletableDeferred<Unit>()
        val other = ConcurrencyLimitName("other")
        withServer({
            install(ConcurrencyLimit) {
                register(ingest) { maxConcurrent = 2 }
                register(other) { maxConcurrent = 1 }
            }
            routing {
                get("/health") { call.respondText("UP") }
                concurrencyLimit(ingest) {
                    post("/webhook") {
                        gate.await()
                        call.respondText("OK")
                    }
                }
                concurrencyLimit(other) {
                    post("/other") {
                        gate.await()
                        call.respondText("OK")
                    }
                }
            }
        }) { server ->
            val inFlight = List(2) { async { server.client.post(server.url("/webhook")) } } +
                async { server.client.post(server.url("/other")) }
            server.application.getConcurrencyLimiter(ingest).awaitInUse(2)
            server.application.getConcurrencyLimiter(other).awaitInUse(1)
            assertEquals(HttpStatusCode.ServiceUnavailable, server.client.post(server.url("/webhook")).status)
            assertEquals(HttpStatusCode.ServiceUnavailable, server.client.post(server.url("/other")).status)

            val health = List(200) { async { server.client.get(server.url("/health")) } }.awaitAll()
            assertTrue(health.all { it.status == HttpStatusCode.OK && it.bodyAsText() == "UP" })

            gate.complete(Unit)
            inFlight.awaitAll()
        }
    }

    @Test
    fun `an enclosing limit is acquired before authentication of a nested limited route`() {
        val gate = CompletableDeferred<Unit>()
        val inner = ConcurrencyLimitName("inner")
        val authentications = AtomicInteger()
        withServer({
            install(ConcurrencyLimit) {
                register(ingest) { maxConcurrent = 1 }
                register(inner) { maxConcurrent = 10 }
            }
            install(Authentication) {
                basic {
                    validate { credentials ->
                        authentications.incrementAndGet()
                        UserIdPrincipal(credentials.name)
                    }
                }
            }
            routing {
                concurrencyLimit(ingest) {
                    authenticate {
                        concurrencyLimit(inner) {
                            post("/webhook") {
                                gate.await()
                                call.respondText("OK")
                            }
                        }
                    }
                }
            }
        }) { server ->
            val first = async { server.client.post(server.url("/webhook")) { basicAuth("user", "pass") } }
            server.application.getConcurrencyLimiter(inner).awaitInUse(1)
            assertEquals(1, server.application.getConcurrencyLimiter(ingest).snapshot().inUse)

            val rejected = server.client.post(server.url("/webhook")) { basicAuth("user", "pass") }
            assertEquals(HttpStatusCode.ServiceUnavailable, rejected.status)
            assertEquals(1, authentications.get(), "a call rejected by the enclosing limit must not be authenticated")

            gate.complete(Unit)
            assertEquals(HttpStatusCode.OK, first.await().status)
        }
    }

    @Test
    fun `nesting a route inside the same limit acquires it once`() {
        val gate = CompletableDeferred<Unit>()
        withServer({
            ingestModule(maxConcurrent = 1) {
                concurrencyLimit(ingest) {
                    post("/webhook") {
                        gate.await()
                        call.respondText("OK")
                    }
                }
            }
        }) { server ->
            val first = async { server.client.post(server.url("/webhook")) }
            server.application.getConcurrencyLimiter(ingest).awaitInUse(1)
            assertEquals(HttpStatusCode.ServiceUnavailable, server.client.post(server.url("/webhook")).status)
            gate.complete(Unit)
            assertEquals(HttpStatusCode.OK, first.await().status)
        }
    }

    @Test
    fun `streamed responses hold their permit until the body is fully written`() {
        val gate = CompletableDeferred<Unit>()
        withServer({
            ingestModule(maxConcurrent = 1) {
                get("/stream") {
                    call.respondBytesWriter(ContentType.Text.Plain) {
                        writeStringUtf8("first,")
                        flush()
                        gate.await()
                        writeStringUtf8("second")
                    }
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            val firstChunk = CompletableDeferred<String>()
            val body = async {
                server.client.prepareGet(server.url("/stream")).execute { response ->
                    val channel = response.bodyAsChannel()
                    val first = channel.readByteArray(6).decodeToString()
                    firstChunk.complete(first)
                    first + channel.readRemaining().readText()
                }
            }
            assertEquals("first,", firstChunk.await())
            assertEquals(
                1,
                limiter.snapshot().inUse,
                "the headers and first chunk are sent, the permit must still be held"
            )
            assertEquals(HttpStatusCode.ServiceUnavailable, server.client.get(server.url("/stream")).status)

            gate.complete(Unit)
            assertEquals("first,second", body.await())
            assertTrue(limiter.awaitIdle(5.seconds))
        }
    }

    @Test
    fun `streamed request bodies hold the permit while the body is still being received`() {
        val firstChunkReceived = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        withServer({
            ingestModule(maxConcurrent = 1) {
                post("/upload") {
                    val body = call.receiveChannel()
                    var total = body.readByteArray(6).size
                    firstChunkReceived.complete(Unit)
                    total += body.readRemaining().readByteArray().size
                    call.respondText("received $total bytes")
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            val upload = async {
                server.client.post(server.url("/upload")) {
                    setBody(object : OutgoingContent.WriteChannelContent() {
                        override suspend fun writeTo(channel: ByteWriteChannel) {
                            channel.writeStringUtf8("first,")
                            channel.flush()
                            gate.await()
                            channel.writeStringUtf8("second")
                        }
                    })
                }
            }
            firstChunkReceived.await()
            assertEquals(1, limiter.snapshot().inUse, "the upload is still streaming, the permit must be held")
            assertEquals(HttpStatusCode.ServiceUnavailable, server.client.post(server.url("/upload")).status)

            gate.complete(Unit)
            val response = upload.await()
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("received 12 bytes", response.bodyAsText())
            assertTrue(limiter.awaitIdle(5.seconds))
        }
    }

    @Test
    fun `a call rejected while its request body is still streaming gets 503 without waiting for the body`() {
        val gate = CompletableDeferred<Unit>()
        withServer({
            ingestModule(maxConcurrent = 1) {
                post("/upload") {
                    gate.await()
                    call.receiveChannel().discard()
                    call.respondText("OK")
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            val first = async { server.client.post(server.url("/upload")) { setBody("x") } }
            limiter.awaitInUse(1)

            // A chunked upload that sends one chunk and then stalls: the 503 must not wait for the rest.
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 5_000
                socket.getOutputStream().apply {
                    write(
                        (
                            "POST /upload HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n" +
                                "6\r\nfirst,\r\n"
                            ).toByteArray()
                    )
                    flush()
                }
                val statusLine = socket.getInputStream().bufferedReader().readLine()
                assertEquals("HTTP/1.1 503 Service Unavailable", statusLine)
            }
            assertEquals(1L, limiter.snapshot().rejected)

            gate.complete(Unit)
            assertEquals(HttpStatusCode.OK, first.await().status)
            assertTrue(limiter.awaitIdle(5.seconds))
        }
    }

    @Test
    fun `a streamed response abandoned by the client releases its permit`() {
        val chunksWritten = AtomicInteger()
        withServer({
            ingestModule(maxConcurrent = 1) {
                get("/stream") {
                    call.respondBytesWriter(ContentType.Text.Plain) {
                        while (true) {
                            writeStringUtf8("chunk ${chunksWritten.incrementAndGet()}\n")
                            flush()
                            delay(10)
                        }
                    }
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            Socket("127.0.0.1", server.port).use { socket ->
                socket.getOutputStream().apply {
                    write("GET /stream HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                    flush()
                }
                socket.getInputStream().read(ByteArray(64))
                assertEquals(1, limiter.snapshot().inUse)
            }
            // The next write fails once the client is gone, which ends the call and frees the permit.
            limiter.awaitInUse(0)
            assertEquals(HttpStatusCode.OK, server.client.get(server.url("/health")).status)
        }
    }

    @Test
    fun `awaitIdle returns once in-flight calls finish and times out when they do not`() {
        val gate = CompletableDeferred<Unit>()
        withServer({
            ingestModule(maxConcurrent = 10) {
                post("/webhook") {
                    gate.await()
                    call.respondText("OK")
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            assertTrue(limiter.awaitIdle(100.milliseconds), "an unused limiter is idle")

            val calls = List(3) { async { server.client.post(server.url("/webhook")) } }
            limiter.awaitInUse(3)
            assertFalse(limiter.awaitIdle(300.milliseconds))

            val idle = async { limiter.awaitIdle(10.seconds) }
            delay(100)
            assertFalse(idle.isCompleted)
            gate.complete(Unit)
            assertTrue(idle.await())
            assertTrue(calls.awaitAll().all { it.status == HttpStatusCode.OK })
        }
    }

    @Test
    fun `request key keeps a separate limit per caller`() {
        val gate = CompletableDeferred<Unit>()
        withServer({
            val byTenant: ConcurrencyLimitProviderConfig.() -> Unit = {
                requestKey { it.request.headers["X-Tenant"].orEmpty() }
            }
            ingestModule(maxConcurrent = 1, configure = byTenant) {
                post("/webhook") {
                    gate.await()
                    call.respondText("OK")
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            fun post(
                tenant: String
            ) = async { server.client.post(server.url("/webhook")) { header("X-Tenant", tenant) } }
            val a = post("a")
            val b = post("b")
            limiter.awaitInUse(2)
            assertEquals(HttpStatusCode.ServiceUnavailable, post("a").await().status)
            assertEquals(HttpStatusCode.ServiceUnavailable, post("b").await().status)

            gate.complete(Unit)
            assertEquals(HttpStatusCode.OK, a.await().status)
            assertEquals(HttpStatusCode.OK, b.await().status)
            assertTrue(limiter.awaitIdle(5.seconds))
        }
    }

    @Test
    fun `bounded wait admits a call when a permit frees up in time and rejects it otherwise`() {
        val tickets = Channel<Unit>(Channel.UNLIMITED)
        withServer({
            ingestModule(maxConcurrent = 1, configure = { maxWaitTime = 2.seconds }) {
                post("/webhook") {
                    tickets.receive()
                    call.respondText("OK")
                }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ingest)
            val first = async { server.client.post(server.url("/webhook")) }
            limiter.awaitInUse(1)
            val waiter = async { server.client.post(server.url("/webhook")) }
            withTimeout(5.seconds) { while (limiter.snapshot().waiting != 1) delay(5) }

            tickets.send(Unit)
            assertEquals(HttpStatusCode.OK, first.await().status)
            withTimeout(5.seconds) { while (limiter.snapshot().waiting != 0) delay(5) }
            assertEquals(1, limiter.snapshot().inUse, "the waiting call must now hold the permit")

            // The waiting call now holds the permit and is blocked; a third call waits 2s, then is rejected.
            val started = System.nanoTime()
            val third = server.client.post(server.url("/webhook"))
            val waitedMillis = (System.nanoTime() - started) / 1_000_000
            assertEquals(HttpStatusCode.ServiceUnavailable, third.status)
            assertTrue(waitedMillis >= 1900, "waited only $waitedMillis ms")
            assertEquals(1L, limiter.snapshot().rejected)

            tickets.send(Unit)
            assertEquals(HttpStatusCode.OK, waiter.await().status)
            assertTrue(limiter.awaitIdle(5.seconds))
        }
    }

    @Test
    fun `global limit applies to every route`() {
        val gate = CompletableDeferred<Unit>()
        withServer({
            install(ConcurrencyLimit) { global { maxConcurrent = 1 } }
            routing {
                get("/a") {
                    gate.await()
                    call.respondText("OK")
                }
                get("/b") { call.respondText("OK") }
            }
        }) { server ->
            val limiter = server.application.getConcurrencyLimiter(ConcurrencyLimitName.global)
            val first = async { server.client.get(server.url("/a")) }
            limiter.awaitInUse(1)
            assertEquals(HttpStatusCode.ServiceUnavailable, server.client.get(server.url("/b")).status)
            gate.complete(Unit)
            assertEquals(HttpStatusCode.OK, first.await().status)
        }
    }

    @Test
    fun `using an unregistered limit fails at configuration time`() {
        val failure = assertFailsWith<IllegalStateException> {
            embeddedServer(Netty, port = 0) {
                install(ConcurrencyLimit) { register(ingest) { maxConcurrent = 1 } }
                routing { concurrencyLimit(ConcurrencyLimitName("missing")) { get("/") { } } }
            }.start(wait = false).stop(0, 0)
        }
        assertContains(failure.message.orEmpty(), "is not configured")
    }

    @Test
    fun `the global limit cannot be applied to a route`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            embeddedServer(Netty, port = 0) {
                install(ConcurrencyLimit) { global { maxConcurrent = 1 } }
                routing { concurrencyLimit(ConcurrencyLimitName.global) { get("/") { } } }
            }.start(wait = false).stop(0, 0)
        }
        assertContains(failure.message.orEmpty(), "global concurrency limit")
    }

    @Test
    fun `maxConcurrent must be set`() {
        assertFailsWith<IllegalStateException> {
            ConcurrencyLimitProvider(ConcurrencyLimitProviderConfig(ingest))
        }
        assertFailsWith<IllegalArgumentException> {
            ConcurrencyLimitProviderConfig(ingest).maxConcurrent = 0
        }
    }

    /** Sends a request over a raw socket so that the test controls exactly when the connection closes. */
    private fun sendRawRequest(port: Int, path: String): Socket {
        val socket = Socket("127.0.0.1", port)
        socket.getOutputStream().apply {
            write("POST $path HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n".toByteArray())
            flush()
        }
        return socket
    }
}
