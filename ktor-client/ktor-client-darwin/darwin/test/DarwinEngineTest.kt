/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.darwin

import io.ktor.client.*
import io.ktor.client.engine.darwin.internal.*
import io.ktor.client.engine.darwin.utils.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.test.base.*
import io.ktor.http.*
import io.ktor.test.*
import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.coroutines.*
import platform.Foundation.NSHTTPCookieStorage.Companion.sharedHTTPCookieStorage
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.setValue
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class DarwinEngineTest : ClientEngineTest<DarwinClientEngineConfig>(Darwin) {

    @Test
    fun testRequestInRunBlockingDispatchersDefault() = runBlocking(Dispatchers.Default) {
        val client = HttpClient(Darwin)

        try {
            withTimeout(30.seconds) {
                val response = client.get(TEST_SERVER)
                assertEquals("Hello, world!", response.bodyAsText())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun testRequestInRunBlockingDispatchersUnconfined() = runBlocking(Dispatchers.Unconfined) {
        val client = HttpClient(Darwin)

        try {
            withTimeout(30.seconds) {
                val response = client.get(TEST_SERVER)
                assertEquals("Hello, world!", response.bodyAsText())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun testRequestInRunBlockingDispatchersNone() = runBlocking {
        val client = HttpClient(Darwin)

        try {
            withTimeout(30.seconds) {
                val response = client.get(TEST_SERVER)
                assertEquals("Hello, world!", response.bodyAsText())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun testQueryWithCyrillic() = testClient(timeout = 1.seconds) {
        test { client ->
            val response = client.get("$TEST_SERVER/echo_query?привет")
            assertEquals("привет=[]", response.bodyAsText())
        }
    }

    @Test
    fun testQueryWithMultipleParams() = testClient(timeout = 1.seconds) {
        test { client ->
            val response = client.get("$TEST_SERVER/echo_query?asd=qwe&asd=123&qwe&zxc=vbn")
            assertEquals("asd=[qwe, 123], qwe=[], zxc=[vbn]", response.bodyAsText())
        }
    }

    @Test
    fun testNSUrlSanitize() {
        assertEquals(
            "http://127.0.0.1/echo_query?%D0%BF%D1%80%D0%B8%D0%B2%D0%B5%D1%82",
            stringToNSUrlString("http://127.0.0.1/echo_query?привет")
        )

        val possibleResults = setOf(
            "http://%D0%BF%D1%80%D0%B8%D0%B2%D0%B5%D1%82.%D0%BF%D1%80%D0%B8%D0%B2%D0%B5%D1%82/",
            "http://xn--b1agh1afp.xn--b1agh1afp/",
        )
        assertTrue(
            stringToNSUrlString("http://привет.привет/") in possibleResults
        )
        assertEquals(
            "https://example.com/path;param=my%3Bvalue/segment",
            stringToNSUrlString("https://example.com/path;param=my%3Bvalue/segment")
        )
    }

    @Test
    fun testCookieIsNotPersistedByDefault() = testClient {
        test { client ->
            client.get("$TEST_SERVER/cookies")
            val result = client.get("$TEST_SERVER/cookies/dump")
                .bodyAsText()

            assertEquals("Cookies: ", result)
        }
    }

    @Test
    fun testCookiePersistedWithSessionStore() = testClient {
        config {
            engine {
                configureSession {
                    setHTTPCookieStorage(sharedHTTPCookieStorage)
                }
            }
        }

        test { client ->
            client.get("$TEST_SERVER/cookies")
            val result = client.get("$TEST_SERVER/cookies/dump")
                .bodyAsText()

            assertEquals("Cookies: hello-cookie=my-awesome-value", result)
        }
    }

    @Test
    fun testOverrideDefaultSession(): Unit = testClient {
        config {
            val delegate = KtorNSURLSessionDelegate()
            val session = NSURLSession.sessionWithConfiguration(
                NSURLSessionConfiguration.defaultSessionConfiguration(),
                delegate,
                delegateQueue = NSOperationQueue()
            )
            engine {
                usePreconfiguredSession(session, delegate)
            }
        }

        test { client ->
            val response = client.get(TEST_SERVER)
            assertEquals("Hello, world!", response.bodyAsText())
        }
    }

    @Test
    fun testOverrideDefaultSessionWithWebSockets(): Unit = testClient {
        config {
            val delegate = KtorNSURLSessionDelegate()
            val session = NSURLSession.sessionWithConfiguration(
                NSURLSessionConfiguration.defaultSessionConfiguration(),
                delegate,
                delegateQueue = NSOperationQueue()
            )
            engine {
                usePreconfiguredSession(session, delegate)
            }
            install(WebSockets)
        }

        test { client ->
            val session = client.webSocketSession("$TEST_WEBSOCKET_SERVER/websockets/echo")
            session.send("test")
            val response = session.incoming.receive() as Frame.Text
            assertEquals("test", response.readText())
            session.close()
        }
    }

    // Issue: KTOR-7355
    @Test
    fun testOverrideDefaultSessionWithoutDelegate() {
        val result = runCatching {
            HttpClient(Darwin) {
                engine {
                    usePreconfiguredSession(
                        session = NSURLSession.sessionWithConfiguration(
                            NSURLSessionConfiguration.defaultSessionConfiguration()
                        ),
                        delegate = KtorNSURLSessionDelegate(),
                    )
                }
            }
        }

        assertFailsWith<IllegalArgumentException> {
            result.getOrThrow()
        }
    }

    @Test
    fun testConfigureRequest(): Unit = testClient {
        config {
            engine {
                configureRequest {
                    setValue("my header value", forHTTPHeaderField = "XCustomHeader")
                }
            }
        }

        test { client ->
            val response = client.get("$TEST_SERVER/headers/echo?headerName=XCustomHeader")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("my header value", response.bodyAsText())
        }
    }

    @OptIn(UnsafeNumber::class, ExperimentalForeignApi::class)
    @Test
    fun testConfigureWebsocketRequest(): Unit = testClient {
        var customChallengeCalled = false
        config {
            engine {
                handleChallenge { _, _, challenge, completionHandler ->
                    customChallengeCalled = true
                    trustAnyCertificate(challenge, completionHandler)
                }
            }

            install(WebSockets)
        }

        test { client ->
            val session = client.webSocketSession("wss://127.0.0.1:8089/websockets/echo")
            session.send("test")
            val response = session.incoming.receive() as Frame.Text
            assertEquals("test", response.readText())
            assertTrue(customChallengeCalled)
            session.close()
        }
    }

    @Test
    fun testWebSocketPingInterval() = testClient {
        config {
            install(WebSockets) {
                pingInterval = 1.seconds
            }
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                val closedBeforeTimeout = withTimeoutOrNull(5.seconds) {
                    for (frame in incoming) {
                    }
                    true
                }
                assertNull(closedBeforeTimeout, "The session must stay open until the timeout")
            }
        }
    }

    @OptIn(UnsafeNumber::class, ExperimentalForeignApi::class)
    @Test
    fun `Proxy-Authorization is not sent over HTTPS`() = testClient {
        config {
            engine {
                handleChallenge { _, _, challenge, completionHandler ->
                    trustAnyCertificate(challenge, completionHandler)
                }
            }
        }

        test { client ->
            for (name in listOf(HttpHeaders.ProxyAuthorization, "proxy-authorization")) {
                val response = client.get("https://localhost:8089/echo/headers") {
                    header(name, "Basic secret")
                }
                assertEquals(HttpStatusCode.OK, response.status)
                val headers = response.bodyAsText()

                assertFalse("proxy-authorization" in headers, "$name was sent to the origin server:\n$headers")
            }
        }
    }

    @OptIn(UnsafeNumber::class)
    @Test
    fun testRethrowExceptionThrownDuringCustomChallenge() = runBlocking {
        val challengeException = Exception("Challenge failed")

        val client = HttpClient(Darwin) {
            engine {
                handleChallenge { _, _, _, _ -> throw challengeException }
            }
        }

        val thrownException = assertFails { client.get(TEST_SERVER_TLS) }
        assertSame(thrownException, challengeException, "Expected exception to be rethrown")
    }

    @Test
    fun testExecuteAfterSessionClose() = runTest {
        val config = DarwinClientEngineConfig()
        val session = DarwinSession(config, null)

        session.close()
        launch {
            val request = request { url(TEST_SERVER) }.build()
            session.execute(request, coroutineContext)
            fail("Execution expected to be cancelled")
        }
    }

    @OptIn(InternalAPI::class)
    @Test
    fun testWebSocketExecuteAfterSessionClose() = runTest {
        val config = DarwinClientEngineConfig()
        val session = DarwinSession(config, null)

        session.close()
        launch {
            val request = request {
                url(TEST_WEBSOCKET_SERVER)
                body = object : ClientUpgradeContent() {
                    override fun verify(headers: Headers) = Unit
                }
            }.build()
            session.execute(request, coroutineContext)
            fail("Execution expected to be cancelled")
        }
    }

    private fun stringToNSUrlString(value: String): String {
        return Url(value).toNSUrl().absoluteString!!
    }
}
