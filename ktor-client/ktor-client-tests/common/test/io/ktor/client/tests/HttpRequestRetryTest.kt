/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.tests

import io.ktor.client.call.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.api.*
import io.ktor.client.plugins.compression.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.test.base.*
import io.ktor.http.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class HttpRequestRetryTest {

    @Test
    fun test3RetriesWithExponentialDelayByDefault() = testWithEngine(MockEngine) {
        val delays = mutableListOf<Long>()
        config {
            engine {
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                delay { delays.add(it) }
            }
        }

        test { client ->
            client.get { }

            val expectedDelays = listOf(1000L, 2000L, 4000L)
            assertEquals(expectedDelays.size, delays.size)

            expectedDelays.zip(delays).forEach { (expected, actual) ->
                assertTrue { actual in expected..expected + 1000 }
            }
        }
    }

    @Test
    fun testRetryOnNonSuccess() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnServerErrors(3)
                delay { }
            }
        }

        test { client ->
            val response = client.get { }
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    @Test
    fun testModifyRequest() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler {
                    assertEquals(null, it.headers["X-RETRY-COUNT"])
                    respondError(HttpStatusCode.InternalServerError)
                }
                addHandler {
                    assertEquals("1", it.headers["X-RETRY-COUNT"])
                    respondError(HttpStatusCode.InternalServerError)
                }
                addHandler {
                    assertEquals("2", it.headers["X-RETRY-COUNT"])
                    respondError(HttpStatusCode.ServiceUnavailable)
                }
                addHandler {
                    assertEquals("3", it.headers["X-RETRY-COUNT"])
                    respondOk()
                }
            }
            install(HttpRequestRetry) {
                modifyRequest { it.headers.append("X-RETRY-COUNT", retryCount.toString()) }
                delay { }
            }
        }

        test { client ->
            val response = client.get { }
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    @Test
    fun testExponentialDelayDefaults() = testWithEngine(MockEngine) {
        val delays = mutableListOf<Long>()
        config {
            engine {
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnServerErrors(3)
                exponentialDelay(randomizationMs = 0)
                delay { delays.add(it) }
            }
        }

        test { client ->
            client.get { }
            assertEquals(listOf(1000L, 2000L, 4000L), delays)
        }
    }

    @Test
    fun testExponentialDelayExplicitBaseDelay() = testWithEngine(MockEngine) {
        val delays = mutableListOf<Long>()
        config {
            engine {
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnServerErrors(3)
                exponentialDelay(randomizationMs = 0, baseDelayMs = 200)
                delay { delays.add(it) }
            }
        }

        test { client ->
            client.get { }
            assertEquals(listOf(200L, 400L, 800L), delays)
        }
    }

    @Test
    fun testExponentialDelayExplicitBase() = testWithEngine(MockEngine) {
        val delays = mutableListOf<Long>()
        config {
            engine {
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnServerErrors(3)
                exponentialDelay(randomizationMs = 0, base = 1.1)
                delay { delays.add(it) }
            }
        }

        test { client ->
            client.get { }
            assertEquals(listOf(1000L, 1100L, 1210L), delays)
        }
    }

    @Test
    fun testConstantDelay() = testWithEngine(MockEngine) {
        val delays = mutableListOf<Long>()
        config {
            engine {
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnServerErrors(3)
                constantDelay(millis = 123, randomizationMs = 0)
                delay { delays.add(it) }
            }
        }

        test { client ->
            client.get { }
            assertEquals(listOf(123L, 123L, 123L), delays)
        }
    }

    @Test
    fun testRetryAfterHeader() = testWithEngine(MockEngine) {
        val delays = mutableListOf<Long>()
        config {
            engine {
                addHandler {
                    respondError(
                        HttpStatusCode.InternalServerError,
                        headers = headersOf(HttpHeaders.RetryAfter, "2")
                    )
                }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler {
                    respondError(
                        HttpStatusCode.InternalServerError,
                        // smaller than a client delay, should be ignored
                        headers = headersOf(HttpHeaders.RetryAfter, "1")
                    )
                }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                delayMillis { 1234 }
                delay { delays.add(it) }
            }
        }

        test { client ->
            client.get { }
            assertEquals(listOf(2000L, 1234L, 1234L), delays)
        }
    }

    @Test
    fun testRetryAfterHeaderFalse() = testWithEngine(MockEngine) {
        val delays = mutableListOf<Long>()
        config {
            engine {
                addHandler {
                    respondError(
                        HttpStatusCode.InternalServerError,
                        headers = headersOf(HttpHeaders.RetryAfter, "1234")
                    )
                }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler {
                    respondError(
                        HttpStatusCode.InternalServerError,
                        headers = headersOf(HttpHeaders.RetryAfter, "2345")
                    )
                }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                delayMillis(false) { 123 }
                delay { delays.add(it) }
            }
        }

        test { client ->
            client.get { }
            assertEquals(listOf(123L, 123L, 123L), delays)
        }
    }

    @Test
    fun testMaxRetries() = testWithEngine(MockEngine) {
        config {
            expectSuccess = true
            engine {
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnServerErrors(2)
                delay { }
            }
        }

        test { client ->
            assertFailsWith<ServerResponseException> {
                client.get { }
            }
        }
    }

    @Test
    fun testRetryOnException() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { throw IOException("Network error") }
                addHandler { throw IOException("Network error") }
                addHandler { throw IOException("Network error") }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnException(3)
                delay { }
            }
        }

        test { client ->
            val response = client.get { }
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    @Test
    fun testRetryOnExceptionOrServerError() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { throw IOException("Network error") }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { throw IOException("Another error") }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnExceptionOrServerErrors(3)
                delay { }
            }
        }

        test { client ->
            val response = client.get { }
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun testRetryCanCancel() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { throw IOException("Network error") }
                addHandler { throw IOException("Network error") }
                addHandler { throw IOException("Network error") }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnExceptionOrServerErrors(3)
            }
        }

        test { client ->
            val request = HttpRequestBuilder()
            val context = request.executionContext
            GlobalScope.launch {
                context.cancel()
            }
            assertFailsWith<CancellationException> { client.get(request) }
        }
    }

    @Test
    fun testRetryPerRequestConfig() = testWithEngine(MockEngine) {
        val delays = mutableListOf<Long>()
        config {
            engine {
                addHandler { throw IOException("Network error") }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { throw IOException("Network error") }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                noRetry()
                exponentialDelay()
                delay { delays.add(it) }
            }
        }

        test { client ->
            val response = client.get {
                retry {
                    constantDelay(millis = 123, randomizationMs = 0)
                    retryOnExceptionOrServerErrors(4)
                }
            }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(listOf(123L, 123L, 123L, 123L), delays)
        }
    }

    @Test
    fun testRetryEvent() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { throw IOException("Network error") }
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnExceptionOrServerErrors(3)
                delay { }
            }
        }

        test { client ->
            val events = mutableListOf<HttpRetryEventData>()
            client.monitor.subscribe(HttpRequestRetryEvent) { events.add(it) }

            client.get {}

            assertEquals(2, events.size)

            assertEquals("Network error", events[0].cause?.message)
            assertEquals(1, events[0].retryCount)
            assertEquals(null, events[0].response)

            assertEquals(null, events[1].cause)
            assertEquals(2, events[1].retryCount)
            assertEquals(HttpStatusCode.InternalServerError, events[1].response?.status)
        }
    }

    @Test
    fun testRetryOnExceptionDoesntRetryTimeoutByDefault() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler {
                    delay(5.seconds)
                    fail("Should not be called")
                }
            }
            install(HttpRequestRetry) {
                retryOnException(3)
                delay { }
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 1000
            }
        }

        test { client ->
            assertFailsWith<HttpRequestTimeoutException> {
                client.get {}
            }
        }
    }

    @Test
    fun testRetryOnExceptionRetriesTimeoutIfSet() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler {
                    delay(5.seconds)
                    fail("Should not be called")
                }
                addHandler {
                    respondOk()
                }
            }
            install(HttpRequestRetry) {
                retryOnException(3, retryOnTimeout = true)
                delay { }
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 1000
            }
        }

        test { client ->
            val response = client.get {}
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    @Test
    fun testResponseBodyCheckIgnoresEmpty() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { respondError(HttpStatusCode.Unauthorized, "") }
            }
            install(HttpRequestRetry) {
                retryOnExceptionIf(1) { _, e ->
                    e.printStackTrace()
                    true
                }
            }
        }

        test { client ->
            try {
                val response = client.get { }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
                assertEquals("", response.body())
            } catch (cause: Throwable) {
                fail("No exception should be thrown", cause)
            }
        }
    }

    // KTOR-8820
    @Test
    fun testRetryWithLargeEncodedBody() = testWithEngine(MockEngine, timeout = 10.seconds) {
        config {
            engine {
                addHandler {
                    // Compressed body size should be larger than DEFAULT_BUFFER_SIZE to reproduce the bug
                    val bytes = ByteArray(2 * 1024 * 1024) { it.toByte() }
                    respond(
                        GZipEncoder.encode(ByteReadChannel(bytes)),
                        headers = headersOf(HttpHeaders.ContentEncoding, "gzip"),
                    )
                }
            }

            install(HttpRequestRetry) {
                noRetry()
            }
            install(ContentEncoding) {
                gzip()
            }
        }

        test { client ->
            val response = client.get { }
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    @Test
    fun testRetryHasPriorityOverHttpSend() = testWithEngine(MockEngine) {
        val maxRetriesCount = 5
        var counter = 1
        config {
            engine {
                addHandler {
                    if (counter < maxRetriesCount) {
                        counter++
                        respondError(HttpStatusCode.InternalServerError)
                    } else {
                        respondOk()
                    }
                }
            }

            install(HttpRequestRetry) {
                retryOnServerErrors(maxRetriesCount)
                delayMillis { 0L }
            }
            install(HttpSend) {
                maxSendCount = 1
            }
        }

        test { client ->
            assertEquals(HttpStatusCode.OK, client.get("/").status)
            assertEquals(maxRetriesCount, counter)
        }
    }

    @Test
    fun testMaxSendCountGreaterThanMaxRetries() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { request ->
                    if (request.url.toString().endsWith("/ok")) {
                        respondOk()
                    } else {
                        respondRedirect("/ok")
                    }
                }
            }

            install(HttpRequestRetry) {
                retryOnServerErrors(maxRetries = 0)
                delayMillis { 0L }
            }
        }

        test { client ->
            assertEquals(HttpStatusCode.OK, client.get("/").status)
        }
    }

    @Test
    fun testMaxSendCountEqualToMaxRetries() = testWithEngine(MockEngine) {
        var counter = 0
        config {
            engine {
                addHandler {
                    if (counter < 2) {
                        counter++
                        respondError(HttpStatusCode.InternalServerError)
                    } else {
                        respondOk()
                    }
                }
            }

            install(HttpRequestRetry) {
                retryOnServerErrors(maxRetries = 2)
                delayMillis { 0L }
            }
            install(HttpSend) {
                maxSendCount = 2
            }
        }

        test { client ->
            assertEquals(HttpStatusCode.OK, client.get("/").status)
            assertEquals(2, counter)
        }
    }

    @Test
    fun testRetryWithMaxValueDoesNotFailAllRequests() = testWithEngine(MockEngine) {
        val maxRetriesCount = Int.MAX_VALUE
        config {
            engine { addHandler { respondOk() } }

            install(HttpRequestRetry) {
                retryOnExceptionIf(maxRetriesCount) { _, _ ->
                    // request shouldn't fail and shouldn't retry
                    false
                }
            }
        }

        /*
         * This is testing for a bug specific to using Int.MAX_VALUE as the
         * maxRetriesCount value.
         * No need to actually test retry behavior, as the bug happens
         * immediately, without any retries.
         */
        test { client ->
            assertEquals(HttpStatusCode.OK, client.get("/").status)
        }
    }

    @Test
    fun `retryIf is combined with retryOnServerErrors`() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondError(HttpStatusCode.TooManyRequests) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnServerErrors(maxRetries = 3)
                retryIf { _, response -> response.status == HttpStatusCode.TooManyRequests }
                delay { }
            }
        }

        test { client ->
            val response = client.get { }
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    @Test
    fun `multiple retryIf conditions are combined`() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { respondError(HttpStatusCode.TooManyRequests) }
                addHandler { respondError(HttpStatusCode.Conflict) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryIf(maxRetries = 3) { _, response -> response.status == HttpStatusCode.TooManyRequests }
                retryIf { _, response -> response.status == HttpStatusCode.Conflict }
                delay { }
            }
        }

        test { client ->
            val response = client.get { }
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    @Test
    fun `retryIf replaces the default retry condition`() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryIf { _, response -> response.status == HttpStatusCode.TooManyRequests }
                delay { }
            }
        }

        test { client ->
            val response = client.get { }
            assertEquals(HttpStatusCode.InternalServerError, response.status)
        }
    }

    @Test
    fun `retryOnExceptionIf is combined with retryOnException`() = testWithEngine(MockEngine) {
        config {
            engine {
                addHandler { throw IOException("network error") }
                addHandler { throw IllegalStateException("custom error") }
                addHandler { respondOk() }
            }
            install(HttpRequestRetry) {
                retryOnException(maxRetries = 3)
                retryOnExceptionIf { _, cause -> cause is IllegalStateException }
                delay { }
            }
        }

        test { client ->
            val response = client.get { }
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    @Test
    fun `request job tracks attempt until response body is consumed`() = testWithEngine(MockEngine) {
        lateinit var requestJob: Job
        config {
            engine { addHandler { respond(ByteChannel(), HttpStatusCode.OK) } }
            install(RequestJobListener) { onRequestJob = { requestJob = it } }
            install(HttpRequestRetry) { noRetry() }
        }

        test { client ->
            client.prepareGet("/").execute { response ->
                assertTrue(requestJob.isActive, "Request job should wait for the response body")

                requestJob.cancel()
                assertTrue(response.coroutineContext.job.isCancelled, "Request cancellation should reach the call")
            }
        }
    }

    @Test
    fun `request job completes after retried request`() = testWithEngine(MockEngine) {
        lateinit var requestJob: Job
        config {
            engine {
                addHandler { respondError(HttpStatusCode.InternalServerError) }
                addHandler { respondOk("OK") }
            }
            install(RequestJobListener) { onRequestJob = { requestJob = it } }
            install(HttpRequestRetry) {
                retryOnServerErrors(maxRetries = 1)
                delayMillis { 0 }
            }
        }

        test { client ->
            client.prepareGet("/").execute { it.bodyAsText() }
            withTimeout(1.seconds) { requestJob.join() }
        }
    }

    @Test
    fun `does not retry when request job is cancelled`() = testWithEngine(MockEngine) {
        val request = HttpRequestBuilder()
        var retryChecks = 0
        config {
            engine {
                addHandler {
                    request.executionContext.cancel()
                    awaitCancellation()
                }
            }
            install(HttpRequestRetry) {
                retryOnExceptionIf(maxRetries = 3) { _, _ ->
                    retryChecks++
                    true
                }
                delayMillis { 0 }
            }
        }

        test { client ->
            assertFailsWith<CancellationException> { client.get(request) }
            assertEquals(0, retryChecks)
        }
    }

    @Test
    fun `does not retry when request job is cancelled while attempt fails`() = testWithEngine(MockEngine) {
        val request = HttpRequestBuilder()
        var retryChecks = 0
        config {
            engine {
                addHandler {
                    request.executionContext.cancel()
                    throw IOException("Network error")
                }
            }
            install(HttpRequestRetry) {
                retryOnExceptionIf(maxRetries = 3) { _, _ ->
                    retryChecks++
                    true
                }
                delayMillis { 0 }
            }
        }

        test { client ->
            assertFailsWith<CancellationException> { client.get(request) }
            assertEquals(0, retryChecks)
        }
    }

    @Test
    fun `does not retry when caller is cancelled`() = testWithEngine(MockEngine) {
        val requestStarted = CompletableDeferred<Unit>()
        var retryChecks = 0
        config {
            engine {
                addHandler {
                    requestStarted.complete(Unit)
                    awaitCancellation()
                }
            }
            install(HttpRequestRetry) {
                retryOnExceptionIf(maxRetries = 3) { _, _ ->
                    retryChecks++
                    true
                }
                delayMillis { 0 }
            }
        }

        test { client ->
            coroutineScope {
                val requestJob = launch { client.get("/") }
                requestStarted.await()
                requestJob.cancelAndJoin()
            }
            assertEquals(0, retryChecks)
        }
    }
}

private val RequestJobListener = createClientPlugin("RequestJobListener", { RequestJobListenerConfig() }) {
    on(Send) { request ->
        pluginConfig.onRequestJob(request.executionContext)
        proceed(request)
    }
}

private class RequestJobListenerConfig {
    var onRequestJob: (Job) -> Unit = {}
}
