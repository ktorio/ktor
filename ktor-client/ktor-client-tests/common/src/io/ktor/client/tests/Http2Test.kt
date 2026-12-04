/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.tests

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.network.sockets.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.test.base.*
import io.ktor.http.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.test.*

abstract class Http2Test<T : HttpClientEngineConfig>(
    factory: HttpClientEngineFactory<T>,
    private val useH2c: Boolean = true,
) : ClientEngineTest<T>(factory) {

    private val testHost = if (useH2c) "http://localhost:8084" else "https://localhost:8089"

    protected open fun T.enableHttp2() {}

    /** Should be overridden in case [useH2c] is set to `false`. */
    protected open fun T.disableCertificateValidation() {
        TODO()
    }

    @Test
    open fun `test protocol version is HTTP 2`() = testClient {
        configureClient()

        test { client ->
            val response = client.get("/")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(HttpProtocolVersion.HTTP_2_0, response.version)
        }
    }

    @Test
    open fun `test pseudo headers are ignored`() = testClient {
        configureClient()

        test { client ->
            val pseudoHeaders = client.get("/").headers.names().filter { it.startsWith(":") }
            assertTrue(pseudoHeaders.isEmpty(), "Expected no pseudo headers, but found: $pseudoHeaders")
        }
    }

    @Test
    open fun `socket timeout is enforced`() = testClient {
        configureClient {
            install(HttpTimeout) { socketTimeoutMillis = 500 }
        }

        test { client ->
            assertSocketTimeout {
                client.get("/timeout/with-stream?delay=2000").bodyAsText()
            }
        }
    }

    @Test
    open fun `per-request socket timeout overrides client socket timeout`() = testClient {
        configureClient {
            install(HttpTimeout) { socketTimeoutMillis = 500 }
        }

        test { client ->
            val response = client.get("/timeout/with-delay?delay=1500") {
                timeout { socketTimeoutMillis = 5_000 }
            }
            assertEquals("Text", response.bodyAsText())
        }
    }

    @Test
    open fun `socket timeout does not fail other streams`() = testClient {
        configureClient {
            install(HttpTimeout)
        }

        test { client ->
            // Open the connection first, so engines that multiplex streams reuse it for both requests below.
            client.get("/timeout/with-delay?delay=0").bodyAsText()

            coroutineScope {
                val slow = async {
                    client.get("/timeout/with-delay?delay=1500") {
                        timeout { socketTimeoutMillis = 5_000 }
                    }.bodyAsText()
                }
                assertSocketTimeout {
                    client.get("/timeout/with-stream?delay=2000") {
                        timeout { socketTimeoutMillis = 500 }
                    }.bodyAsText()
                }
                assertEquals("Text", slow.await())
            }
        }
    }

    protected suspend fun assertSocketTimeout(block: suspend () -> Unit) {
        val cause = assertFails { block() }
        currentCoroutineContext().ensureActive()
        val timeout = generateSequence(cause) { it.cause }.firstOrNull { it is SocketTimeoutException }
        assertNotNull(timeout, "Expected SocketTimeoutException in the cause chain, but got: $cause")
    }

    protected fun TestClientBuilder<T>.configureClient(configure: HttpClientConfig<T>.() -> Unit = {}) {
        config {
            engine {
                enableHttp2()
                if (!useH2c) disableCertificateValidation()
            }
            defaultRequest { url(testHost) }
            configure()
        }
    }
}
