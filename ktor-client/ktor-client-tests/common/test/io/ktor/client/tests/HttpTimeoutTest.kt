/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.tests

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.network.sockets.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.test.base.*
import io.ktor.client.tests.utils.*
import io.ktor.http.*
import io.ktor.test.*
import io.ktor.utils.io.*
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TEST_URL = "$TEST_SERVER/timeout"

// TODO: KTOR-8570 Investigate request timeout behavior in Android engine
private val ENGINES_WITHOUT_REQUEST_TIMEOUT = listOf("Android")
private val ENGINES_WITHOUT_SOCKET_TIMEOUT = listOf("Java", "Curl", "Js")

class HttpTimeoutTest : ClientLoader(timeout = 30.seconds) {
    @Test
    fun testGet() = clientTests {
        config {
            install(HttpTimeout) { requestTimeoutMillis = 1000 }
        }

        test { client ->
            val response = client.get("$TEST_URL/with-delay") {
                parameter("delay", 20)
            }.body<String>()
            assertEquals("Text", response)
        }
    }

    @Test
    fun testGetWithExceptionAndTryAgain() = clientTests {
        config {
            expectSuccess = true
        }
        test { client ->
            val requestBuilder = HttpRequestBuilder().apply {
                method = HttpMethod.Get
                url("$TEST_URL/404")
                parameter("delay", 20)
            }

            val job = requestBuilder.executionContext
            assertTrue { job.isActive }

            assertFails { client.request(requestBuilder).body<String>() }
            assertTrue { job.isActive }

            requestBuilder.url("$TEST_URL/with-delay")

            val response = client.request(requestBuilder).body<String>()

            assertEquals("Text", response)
            assertTrue { job.isActive }
        }
    }

    @Test
    fun testWithExternalTimeout() = clientTests(except(ENGINES_WITHOUT_REQUEST_TIMEOUT)) {
        config {
            install(HttpTimeout)
        }

        test { client ->
            val requestBuilder = HttpRequestBuilder().apply {
                method = HttpMethod.Get
                url("$TEST_URL/with-delay")
                parameter("delay", 60000)
            }

            assertFailsWith<TimeoutCancellationException> {
                withTimeout(500.milliseconds) {
                    client.request(requestBuilder).body<String>()
                }
            }

            assertTrue { requestBuilder.executionContext.getActiveChildren().none() }
        }
    }

    @Test
    fun testHead() = clientTests {
        config {
            install(HttpTimeout)
        }

        test { client ->
            val response = client.head("$TEST_URL/with-delay?delay=10")
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    @Test
    fun testHeadWithTimeout() = clientTests(except(ENGINES_WITHOUT_REQUEST_TIMEOUT)) {
        config {
            install(HttpTimeout) {
                requestTimeoutMillis = 500
            }
        }

        test { client ->
            assertFailsWith<HttpRequestTimeoutException> {
                client.head("$TEST_URL/with-delay?delay=2000")
            }
        }
    }

    @Test
    fun testGetWithCancellation() = clientTests(except(ENGINES_WITHOUT_REQUEST_TIMEOUT)) {
        config {
            install(HttpTimeout) {
                requestTimeoutMillis = 1000
            }
        }

        test { client ->
            val requestBuilder = request {
                method = HttpMethod.Get
                url("$TEST_URL/with-stream")
                parameter("delay", 2000)
            }

            client.prepareRequest(requestBuilder).body<ByteReadChannel>().cancel()

            waitForCondition("all children to be cancelled", timeout = 500.milliseconds) {
                requestBuilder.executionContext.getActiveChildren().none()
            }
        }
    }

    @Test
    fun testGetRequestTimeout() = clientTests(except(ENGINES_WITHOUT_REQUEST_TIMEOUT)) {
        config {
            install(HttpTimeout) { requestTimeoutMillis = 10 }
        }

        test { client ->
            assertFails {
                client.get("$TEST_URL/with-delay") {
                    parameter("delay", 5000)
                }.body<String>()
            }
        }
    }

    @Test
    fun testGetRequestTimeoutPerRequestAttributes() = clientTests(except(ENGINES_WITHOUT_REQUEST_TIMEOUT)) {
        config {
            install(HttpTimeout)
        }

        test { client ->
            assertFails {
                client.get("$TEST_URL/with-delay") {
                    parameter("delay", 5000)

                    timeout { requestTimeoutMillis = 10 }
                }.body<String>()
            }
        }
    }

    @Test
    fun testGetWithSeparateReceive() = clientTests {
        config {
            install(HttpTimeout) { requestTimeoutMillis = 1000 }
        }

        test { client ->
            val response = client.request("$TEST_URL/with-delay") {
                method = HttpMethod.Get
                parameter("delay", 10)
            }
            val result: String = response.body()

            assertEquals("Text", result)
        }
    }

    @Test
    fun testGetWithSeparateReceivePerRequestAttributes() = clientTests {
        config {
            install(HttpTimeout)
        }

        test { client ->
            val response = client.request("$TEST_URL/with-delay") {
                method = HttpMethod.Get
                parameter("delay", 10)

                timeout { requestTimeoutMillis = 1000 }
            }
            val result: String = response.body()

            assertEquals("Text", result)
        }
    }

    @Test
    fun testGetRequestTimeoutWithSeparateReceive() = clientTests(except("Js", "Android")) {
        config {
            install(HttpTimeout) { requestTimeoutMillis = 1000 }
        }

        test { client -> assertStreamRequestTimedOut(client) }
    }

    @Flaky("KTOR-8570")
    @Test
    fun testGetRequestTimeoutWithSeparateReceiveOnAndroid() = clientTests(only("Android")) {
        config {
            install(HttpTimeout) { requestTimeoutMillis = 1000 }
        }

        test { client -> assertStreamRequestTimedOut(client) }
    }

    private suspend fun assertStreamRequestTimedOut(client: HttpClient) {
        assertRequestTimedOut {
            client.prepareRequest("$TEST_URL/with-stream") {
                method = HttpMethod.Get
                parameter("delay", 5000)
            }.body<ByteReadChannel>().readLine()
        }
    }

    @Test
    fun testGetRequestTimeoutWithSeparateReceivePerRequestAttributes() = clientTests(
        except(ENGINES_WITHOUT_REQUEST_TIMEOUT, "Js", "Darwin", "DarwinLegacy"),
    ) {
        config {
            install(HttpTimeout)
        }

        test { client ->
            assertRequestTimedOut {
                client.prepareRequest("$TEST_URL/with-stream") {
                    method = HttpMethod.Get
                    parameter("delay", 10000)

                    timeout { requestTimeoutMillis = 1000 }
                }.body<ByteReadChannel>().readLine()
            }
        }
    }

    @Test
    fun testGetAfterTimeout() = clientTests(
        except(ENGINES_WITHOUT_REQUEST_TIMEOUT, "Js", "Darwin", "DarwinLegacy", "Curl")
    ) {
        config {
            install(HttpTimeout)
        }

        test { client ->
            assertFailsWith<HttpRequestTimeoutException> {
                client.get("$TEST_URL/with-stream?delay=10000") {
                    timeout { requestTimeoutMillis = 1000 }
                }.bodyAsText()
            }
            val result = client.get("$TEST_URL/with-delay?delay=1") {
                timeout { requestTimeoutMillis = 1000 }
            }.bodyAsText()
            assertEquals("Text", result)
        }
    }

    @Test
    fun testGetStream() = clientTests(except("Curl")) {
        config {
            install(HttpTimeout) { requestTimeoutMillis = 2000 }
        }

        test { client ->
            val responseBody: String = client.get("$TEST_URL/with-stream") {
                parameter("delay", 10)
            }.body()

            assertEquals("TextTextText", responseBody)
        }
    }

    @Test
    fun testGetStreamRequestTimeout() = clientTests(except(ENGINES_WITHOUT_REQUEST_TIMEOUT, "Curl")) {
        config {
            install(HttpTimeout) { requestTimeoutMillis = 1000 }
        }

        test { client ->
            assertFailsWith<IOException> {
                client.get("$TEST_URL/with-stream") {
                    parameter("delay", 4000)
                }.body<ByteArray>()
            }
        }
    }

    @Test
    fun testGetStreamRequestTimeoutPerRequestAttributes() = clientTests {
        config {
            install(HttpTimeout)
        }

        test { client ->
            assertFailsWith<IOException> {
                client.get("$TEST_URL/with-stream") {
                    parameter("delay", 400)

                    timeout { requestTimeoutMillis = 1000 }
                }.body<ByteArray>()
            }
        }
    }

    // Js can't configure test timeout in browser
    @Test
    fun testRedirect() = clientTests(except("Js", "Curl"), retries = 5) {
        config {
            install(HttpTimeout) { requestTimeoutMillis = 1000 }
        }

        test { client ->
            val response = client.get("$TEST_URL/with-redirect") {
                parameter("delay", 20)
                parameter("count", 2)
            }.body<String>()

            assertEquals("Text", response)
        }
    }

    // Js can't configure test timeout in browser
    @Test
    fun testRedirectPerRequestAttributes() = clientTests(except("Js")) {
        config {
            install(HttpTimeout)
        }

        test { client ->
            val response = client.get("$TEST_URL/with-redirect") {
                parameter("delay", 20)
                parameter("count", 2)

                timeout { requestTimeoutMillis = 10000 }
            }.body<String>()
            assertEquals("Text", response)
        }
    }

    @Test
    fun testRedirectRequestTimeoutOnFirstStep() = clientTests(except(ENGINES_WITHOUT_REQUEST_TIMEOUT)) {
        config {
            install(HttpTimeout) { requestTimeoutMillis = 20 }
        }

        test { client ->
            assertFailsWith<HttpRequestTimeoutException> {
                client.get("$TEST_URL/with-redirect") {
                    parameter("delay", 2000)
                    parameter("count", 5)
                }.body<String>()
            }
        }
    }

    @Test
    fun testRedirectRequestTimeoutOnFirstStepPerRequestAttributes() = clientTests(
        except(ENGINES_WITHOUT_REQUEST_TIMEOUT)
    ) {
        config {
            install(HttpTimeout)
        }

        test { client ->
            assertFailsWith<HttpRequestTimeoutException> {
                client.get("$TEST_URL/with-redirect") {
                    parameter("delay", 2000)
                    parameter("count", 5)

                    timeout { requestTimeoutMillis = 20 }
                }.body<String>()
            }
        }
    }

    @Test
    fun testRedirectRequestTimeoutOnSecondStep() = clientTests(except(ENGINES_WITHOUT_REQUEST_TIMEOUT)) {
        config {
            install(HttpTimeout) { requestTimeoutMillis = 400 }
        }

        test { client ->
            assertFailsWith<HttpRequestTimeoutException> {
                client.get("$TEST_URL/with-redirect") {
                    parameter("delay", 500)
                    parameter("count", 5)
                }.body<String>()
            }
        }
    }

    @Test
    fun testRedirectRequestTimeoutOnSecondStepPerRequestAttributes() = clientTests(
        except(ENGINES_WITHOUT_REQUEST_TIMEOUT)
    ) {
        config {
            install(HttpTimeout)
        }

        test { client ->
            assertFailsWith<HttpRequestTimeoutException> {
                client.get("$TEST_URL/with-redirect") {
                    parameter("delay", 500)
                    parameter("count", 5)

                    timeout { requestTimeoutMillis = 400 }
                }.body<String>()
            }
        }
    }

    @Test
    fun testConnectionRefusedException() = clientTests(except("Js", "native:*", "jvm/win:*")) {
        config {
            install(HttpTimeout) { connectTimeoutMillis = 5000 }
        }

        test { client ->
            val cause = assertFailsWith<IOException> {
                client.get("http://localhost:11").body<String>()
            }
            assertFalse(
                cause is ConnectTimeoutException,
                "Expected a connection refused error, but the connect attempt timed out: $cause",
            )
        }
    }

    @Test
    fun testSocketTimeoutRead() = clientTests(except(ENGINES_WITHOUT_SOCKET_TIMEOUT, "native:CIO"), retries = 5) {
        config {
            install(HttpTimeout) { socketTimeoutMillis = 1000 }
        }

        test { client ->
            assertFailsWith<IOException> {
                client.get("$TEST_URL/with-stream") {
                    parameter("delay", 5000)
                }.body<String>()
            }
        }
    }

    @Test
    fun testSocketTimeoutReadPerRequestAttributes() = clientTests(
        except(ENGINES_WITHOUT_SOCKET_TIMEOUT, "native:CIO")
    ) {
        config {
            install(HttpTimeout)
        }

        test { client ->
            assertFailsWith<IOException> {
                client.get("$TEST_URL/with-stream") {
                    parameter("delay", 5000)

                    timeout { socketTimeoutMillis = 1000 }
                }.body<String>()
            }
        }
    }

    @Test
    fun `socket timeout does not leak into another client sharing the engine`() = clientTests(
        except(ENGINES_WITHOUT_SOCKET_TIMEOUT, "native:CIO"),
        retries = 5,
    ) {
        test { client ->
            HttpClient(client.engine) {
                install(HttpTimeout) { socketTimeoutMillis = 500 }
            }.use { clientWithTimeout ->
                clientWithTimeout.get("$TEST_URL/with-delay") { parameter("delay", 0) }

                val response = client.get("$TEST_URL/with-delay") { parameter("delay", 1000) }.body<String>()
                assertEquals("Text", response)
            }
        }
    }

    @Test
    fun `socket timeout is applied when another client sharing the engine made the first request`() = clientTests(
        except(ENGINES_WITHOUT_SOCKET_TIMEOUT, "native:CIO"),
        retries = 5,
    ) {
        test { client ->
            client.get("$TEST_URL/with-delay") { parameter("delay", 0) }

            HttpClient(client.engine) {
                install(HttpTimeout) { socketTimeoutMillis = 500 }
            }.use { clientWithTimeout ->
                assertFailsWith<IOException> {
                    clientWithTimeout.get("$TEST_URL/with-stream") { parameter("delay", 5000) }.body<String>()
                }
            }
        }
    }

    @Test
    fun testSocketTimeoutWriteFailOnWrite() = clientTests(
        except(ENGINES_WITHOUT_SOCKET_TIMEOUT, "Android", "native:CIO", "web:CIO", "WinHttp", "DarwinLegacy"),
        retries = 5,
    ) {
        config {
            install(HttpTimeout) { socketTimeoutMillis = 1000 }
        }

        test { client ->
            assertFailsWith<SocketTimeoutException> {
                client.post("$TEST_URL/slow-read") { setBody(makeString(4 * 1024 * 1024)) }
            }
        }
    }

    @Test
    fun testSocketTimeoutWriteFailOnWritePerRequestAttributes() = clientTests(
        except(ENGINES_WITHOUT_SOCKET_TIMEOUT, "Android", "native:CIO", "web:CIO", "WinHttp")
    ) {
        config {
            install(HttpTimeout)
        }

        test { client ->
            assertFailsWith<SocketTimeoutException> {
                client.post("$TEST_URL/slow-read") {
                    setBody(makeString(4 * 1024 * 1024))
                    timeout { socketTimeoutMillis = 500 }
                }
            }
        }
    }

    @Test
    fun testNonPositiveTimeout() {
        assertFailsWith<IllegalArgumentException> {
            HttpTimeoutConfig(
                requestTimeoutMillis = -1
            )
        }
        assertFailsWith<IllegalArgumentException> {
            HttpTimeoutConfig(
                requestTimeoutMillis = 0
            )
        }

        assertFailsWith<IllegalArgumentException> {
            HttpTimeoutConfig(
                socketTimeoutMillis = -1
            )
        }
        assertFailsWith<IllegalArgumentException> {
            HttpTimeoutConfig(
                socketTimeoutMillis = 0
            )
        }

        assertFailsWith<IllegalArgumentException> {
            HttpTimeoutConfig(
                connectTimeoutMillis = -1
            )
        }
        assertFailsWith<IllegalArgumentException> {
            HttpTimeoutConfig(
                connectTimeoutMillis = 0
            )
        }
    }
}

/**
 * Asserts that [block] fails because the request timeout expired.
 *
 * `/timeout/with-stream` sends the head and the first byte immediately and applies its delay
 * *between* bytes, so a must-timeout test that receives the body separately has two suspension points
 * the timeout can hit: the call that produces the channel, and the read that follows. Which one wins
 * depends on how long the head takes to arrive, which on a loaded agent is not bounded by the
 * timeout under test. On top of that, the timeout cancels the request's execution context with an
 * [HttpRequestTimeoutException] as the cause, so the caller sees either the cancellation or the
 * cause depending on where it lands.
 *
 * All four combinations mean the same thing — the timeout fired — so [block] should cover the whole
 * call and accept any of them.
 */
private suspend fun assertRequestTimedOut(block: suspend () -> Unit) {
    val cause = assertFails { block() }
    assertTrue(
        cause is CancellationException || cause is HttpRequestTimeoutException,
        "Expected the request timeout to surface, but got: $cause",
    )
}
