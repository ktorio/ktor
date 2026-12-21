/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.tests

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.api.*
import io.ktor.client.plugins.auth.*
import io.ktor.client.plugins.auth.providers.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.test.base.*
import io.ktor.client.test.base.EngineSelectionRule.Companion.except
import io.ktor.http.*
import io.ktor.serialization.*
import io.ktor.test.*
import io.ktor.util.reflect.*
import io.ktor.utils.io.*
import io.ktor.utils.io.charsets.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal val ENGINES_WITHOUT_WS = listOf("Android", "Apache", "Apache5", "DarwinLegacy")
internal val ENGINES_NOT_SUPPORTING_MAX_FRAME_SIZE = listOf("OkHttp", "Js")
internal val ENGINES_NOT_SUPPORTING_MASKING_SWITCH = listOf("OkHttp", "Js", "Java", "WinHttp", "Darwin", "Curl")

// Engines that don't expose the response of a rejected WebSocket handshake.
private val ENGINES_WITHOUT_HANDSHAKE_RESPONSE = listOf("Js")

// Engines that don't expose the response body of a rejected WebSocket handshake.
private val ENGINES_WITHOUT_HANDSHAKE_RESPONSE_BODY = listOf("Curl", "Darwin") +
    ENGINES_WITHOUT_HANDSHAKE_RESPONSE +
    PLATFORM_ENGINES_WITHOUT_HANDSHAKE_RESPONSE_BODY

// Engines that don't expose the response body of a rejected WebSocket handshake on the current platform and runtime.
internal expect val PLATFORM_ENGINES_WITHOUT_HANDSHAKE_RESPONSE_BODY: List<String>

private const val TEST_SIZE: Int = 100

class WebSocketTest : ClientLoader(except(ENGINES_WITHOUT_WS)) {

    data class Data(val stringValue: String)

    private val customContentConverter = object : WebsocketContentConverter {
        override suspend fun serialize(
            charset: Charset,
            typeInfo: TypeInfo,
            value: Any?
        ): Frame {
            if (value !is Data) return Frame.Text("")
            return Frame.Text("[${value.stringValue}]")
        }

        override suspend fun deserialize(charset: Charset, typeInfo: TypeInfo, content: Frame): Any {
            if (typeInfo.type != Data::class) {
                return Data("")
            }
            if (content !is Frame.Text) {
                return Data("")
            }
            return Data(content.readText().removeSurrounding("[", "]"))
        }

        override fun isApplicable(frame: Frame): Boolean {
            return frame is Frame.Text
        }
    }

    @Test
    fun testExceptionIfWebsocketIsNotInstalled() = runTest {
        val client = HttpClient()
        assertFailsWith<IllegalStateException> {
            client.webSocketSession()
        }.let {
            assertContains(it.message!!, WebSockets.key.name)
        }
        assertFailsWith<IllegalStateException> {
            client.webSocket {}
        }.let {
            assertContains(it.message!!, WebSockets.key.name)
        }
    }

    @Test
    fun testWebsocketSession() = clientTests {
        config {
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

    @Test
    fun testParallelWebsocketSessions() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            coroutineScope {
                launch {
                    val session = client.webSocketSession("$TEST_WEBSOCKET_SERVER/websockets/echo")
                    repeat(100) {
                        session.send("test 1 $it")
                        val response = session.incoming.receive() as Frame.Text
                        assertEquals("test 1 $it", response.readText())
                    }
                    session.close()
                }
                launch {
                    val session = client.webSocketSession("$TEST_WEBSOCKET_SERVER/websockets/echo")
                    repeat(100) {
                        session.send("test 2 $it")
                        val response = session.incoming.receive() as Frame.Text
                        assertEquals("test 2 $it", response.readText())
                    }
                    session.close()
                }
            }
        }
    }

    @Test
    fun testWebsocketWithDefaultRequest() = clientTests(except("Js")) {
        config {
            install(WebSockets)
            defaultRequest {
                val url = Url(TEST_WEBSOCKET_SERVER)
                host = url.host
                port = url.port
            }
        }

        test { client ->
            client.webSocket("/websockets/echo") {
                send("test")
                val response = incoming.receive() as Frame.Text
                assertEquals("test", response.readText())
            }
        }
    }

    @Test
    fun testWebsocketSessionWithError() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            assertFails { client.webSocketSession("wss://testabcde.com/ws") }
        }
    }

    @Test
    fun testExceptionWss() = clientTests(except("Js")) {
        config {
            install(WebSockets)
        }

        test { client ->
            assertFailsWith<IllegalStateException> {
                client.wss("$TEST_WEBSOCKET_SERVER/websockets/echo") { error("THIS IS AN ERROR !!!!") }
            }.let {
                assertEquals("THIS IS AN ERROR !!!!", it.message)
            }
        }
    }

    @Test
    fun testWebSocketSerialization() = clientTests {
        config {
            WebSockets {
                contentConverter = customContentConverter
            }
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                repeat(TEST_SIZE) {
                    val originalData = Data("hello")
                    sendSerialized(originalData)
                    val actual = receiveDeserialized<Data>()
                    assertTrue { actual == originalData }
                }
            }
        }
    }

    @Test
    fun testWebSocketSerializationWithExplicitTypeInfo() = clientTests {
        config {
            WebSockets {
                contentConverter = customContentConverter
            }
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                repeat(TEST_SIZE) {
                    val originalData = Data("hello")
                    sendSerialized(originalData, typeInfo<Data>())
                    val actual = receiveDeserialized<Data>(typeInfo<Data>())
                    assertTrue { actual == originalData }
                }
            }
        }
    }

    @Test
    fun testSerializationWithNoConverter() = clientTests {
        config {
            WebSockets {
            }
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                assertFailsWith<WebsocketConverterNotFoundException>("No converter was found for websocket") {
                    sendSerialized(Data("hello"))
                }

                outgoing.send(Frame.Text("[hello]"))

                assertFailsWith<WebsocketConverterNotFoundException>("No converter was found for websocket") {
                    receiveDeserialized<Data>()
                }
            }
        }
    }

    @Test
    fun testSendFrameLargerThanSocketSendBuffer() = clientTests(except("Js")) {
        config {
            install(WebSockets)
        }

        test { client ->
            val payload = ByteArray(8 * 1024 * 1024) { it.toByte() }
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/size") {
                send(Frame.Binary(true, payload))
                val reply = withTimeoutOrNull(10.seconds) {
                    (incoming.receive() as Frame.Text).readText()
                }
                assertEquals("${payload.size}", reply)
            }
        }
    }

    @Test
    fun testSendLargeFragmentedMessage() = clientTests(only("Curl")) {
        config {
            install(WebSockets)
        }

        test { client ->
            val fragment = ByteArray(1024 * 1024) { it.toByte() }
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/size") {
                send(Frame.Binary(false, fragment))
                send(Frame.Binary(true, fragment))
                val reply = withTimeoutOrNull(10_000.milliseconds) {
                    (incoming.receive() as Frame.Text).readText()
                }
                assertEquals("${fragment.size * 2}", reply)
            }
        }
    }

    @Test
    fun testTimeoutCapabilityIsSetIgnoringRequestTimeout() = clientTests {
        var requestTimeouts: HttpTimeoutConfig? = null
        val timeoutsInterceptor = createClientPlugin("TimeoutsInterceptor") {
            on(Send) { request ->
                requestTimeouts = request.getCapabilityOrNull(HttpTimeoutCapability)
                proceed(request)
            }
        }

        config {
            install(WebSockets)

            install(HttpTimeout) {
                requestTimeoutMillis = 10
                connectTimeoutMillis = 1001
                socketTimeoutMillis = 1002
            }

            install(timeoutsInterceptor)
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                delay(20.milliseconds)

                send("test")
                val result = incoming.receive() as Frame.Text
                assertEquals("test", result.readText())
            }

            val timeouts = assertNotNull(requestTimeouts, "Timeouts capability should be installed")
            assertNull(timeouts.requestTimeoutMillis, "Request timeout should be ignored")
            assertEquals(1001, timeouts.connectTimeoutMillis, "Connect timeout should be set")
            assertEquals(1002, timeouts.socketTimeoutMillis, "Socket timeout should be set")
        }
    }

    @Test
    fun testCountPong() = clientTests(except("Js")) {
        config {
            install(WebSockets)
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/count-pong") {
                delay(100.milliseconds)
                send("count pong")
                val countOfPongFrame = incoming.receive() as Frame.Text
                assertEquals("1", countOfPongFrame.readText())
            }
        }
    }

    @Test
    fun testWebSocketClosesAfterChildJobsComplete() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            var echo: String? = null
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                launch {
                    delay(100.milliseconds)
                    send(Frame.Text("from child"))
                    echo = (incoming.receive() as Frame.Text).readText()
                }
            }
            assertEquals("from child", echo)
        }
    }

    @Test
    fun testWebSocketCancelFromBlockClosesSessionNormally() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            lateinit var closeReason: Deferred<CloseReason?>
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                closeReason = this.closeReason
                cancel()
                awaitCancellation()
            }
            assertEquals(CloseReason.Codes.NORMAL, withTimeout(10.seconds) { closeReason.await() }?.knownReason)
        }
    }

    @Test
    fun testWebSocketExceptionFromBlockIsPropagated() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            val cause = assertFailsWith<IllegalStateException> {
                client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                    error("Block failed")
                }
            }
            assertEquals("Block failed", cause.message)
        }
    }

    @Test
    fun testCancellingScope() = clientTests(except("Curl")) {
        config {
            install(WebSockets)
        }

        test { client ->
            val session = client.webSocketSession("$TEST_WEBSOCKET_SERVER/websockets/echo")
            session.send("test")
            val result = session.incoming.receive() as Frame.Text
            assertEquals("test", result.readText())

            client.coroutineContext[Job]!!.cancel("test", IllegalStateException("test"))
            assertNotNull(session.closeReason.await())
        }
    }

    @Test
    fun testWebsocketRequiringSubProtocolWithSubProtocol() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            client.webSocket(
                "$TEST_WEBSOCKET_SERVER/websockets/sub-protocol",
                request = {
                    header(HttpHeaders.SecWebSocketProtocol, "test-protocol")
                }
            ) {
                send(Frame.Text("test"))
                val result = incoming.receive() as Frame.Text
                assertEquals("test", result.readText())
            }
        }
    }

    @Test
    fun testWebsocketRequiringSubProtocolWithoutSubProtocol() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            assertFailsWith<Exception> {
                client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/sub-protocol") {
                    send(Frame.Text("test"))
                }
            }
        }
    }

    @Test
    fun testResponseContainsSecWebsocketProtocolHeader() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            val session = client.webSocketSession("$TEST_WEBSOCKET_SERVER/websockets/sub-protocol") {
                header(HttpHeaders.SecWebSocketProtocol, "test-protocol")
            }

            try {
                assertEquals("test-protocol", session.call.response.headers[HttpHeaders.SecWebSocketProtocol])
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun testIncomingOverflow() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                repeat(1000) {
                    send("test")
                }
            }
        }
    }

    @Test
    @Ignore // TODO KTOR-7088
    fun testImmediateReceiveAfterConnect() = clientTests(except("Darwin", "WinHttp")) {
        config {
            install(WebSockets)
        }

        test { client ->
            coroutineScope {
                val defs = (1..100).map {
                    async {
                        client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/headers") {
                            val frame = withTimeoutOrNull(1.seconds) { incoming.receive() }
                            assertNotNull(frame)
                            assertIs<Frame.Text>(frame)
                        }
                    }
                }
                defs.awaitAll()
            }
        }
    }

    @Test
    fun testAuthenticationWithValidRefreshToken() = clientTests(except("Js")) {
        config {
            install(WebSockets)

            install(Auth) {
                bearer {
                    loadTokens { BearerTokens("invalid", "invalid") }
                    refreshTokens { BearerTokens("valid", "valid") }
                }
            }
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/auth/websocket") {
                val frame = incoming.receive() as Frame.Text
                assertEquals("Hello from server", frame.readText())
            }
            client.close()
        }
    }

    @Test
    fun testAuthenticationWithValidInitialToken() = clientTests(except("Js", "Darwin")) {
        config {
            install(WebSockets)

            install(Auth) {
                bearer {
                    loadTokens { BearerTokens("valid", "valid") }
                }
            }
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/auth/websocket") {
                val frame = incoming.receive() as Frame.Text
                assertEquals("Hello from server", frame.readText())
            }
            client.close()
        }
    }

    @Test
    fun testAuthenticationWithInvalidToken() = clientTests(except("Js")) {
        config {
            install(WebSockets)

            install(Auth) {
                bearer {
                    loadTokens { BearerTokens("invalid", "invalid") }
                    refreshTokens { BearerTokens("invalid", "invalid") }
                }
            }
        }

        test { client ->
            assertFailsWith<WebSocketException> {
                client.webSocket("$TEST_WEBSOCKET_SERVER/auth/websocket") {}
            }
            client.close()
        }
    }

    @Test
    fun testParallelSessions() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            val websocketInitialized = Job()

            launch {
                client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                    websocketInitialized.complete()
                    delay(20.milliseconds)
                }
            }

            websocketInitialized.join()

            val response = client.get(TEST_SERVER)
            assertEquals(200, response.status.value)
        }
    }

    @Test
    fun testHttpDuringWebSocketConnection() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                val response = client.get("$TEST_SERVER/content/hello")
                send(response.bodyAsText())

                val frame = incoming.receive() as Frame.Text
                assertEquals("hello", frame.readText())
            }
        }
    }

    @Test
    fun testEmptyFrame() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                send(Frame.Text(""))

                val actual = incoming.receive()

                assertTrue(actual is Frame.Text)
                assertEquals("", actual.readText())
            }
        }
    }

    @Test
    fun testReceiveLargeFrame() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            val payloadSize = 24000
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/text?size=$payloadSize") {
                val frame = incoming.receive()

                assertTrue(frame is Frame.Text, "Expected Frame.Text but got ${frame.frameType}")
                assertTrue(frame.fin, "Expected fin=true but got fin=false")

                val text = frame.readText()
                assertEquals(payloadSize, text.length, "Unexpected payload size")
            }
        }
    }

    @Test
    fun testMaxFrameSizeSupported() = clientTests(except(ENGINES_NOT_SUPPORTING_MAX_FRAME_SIZE)) {
        config {
            install(WebSockets) {
                maxFrameSize = 100
            }
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/uncompressed-binary?size=100") {
                assertEquals(100, incoming.receive().data.size)
            }
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/uncompressed-binary?size=101") {
                assertFailsWith<FrameTooBigException> { incoming.receive() }
            }
        }
    }

    @Test
    fun testMaxFrameSizeEndlessMessage() = clientTests(
        except(ENGINES_NOT_SUPPORTING_MAX_FRAME_SIZE),
        timeout = 10.seconds,
    ) {
        config {
            install(WebSockets) {
                maxFrameSize = 10
            }
        }

        // The message never ends, so a client buffering it before checking the size would never fail
        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/endless-message") {
                assertFailsWith<FrameTooBigException> { incoming.receive() }
            }
        }
    }

    @Test
    fun testMaxFrameSizeExceededBeforeSessionIsConsumed() = clientTests(
        except(ENGINES_NOT_SUPPORTING_MAX_FRAME_SIZE),
        retries = 0,
    ) {
        test { delegateClient ->
            // The oversized frame arrives while the engine is still returning the handshake response
            @OptIn(InternalAPI::class)
            val delayingEngine = object : HttpClientEngine by delegateClient.engine {
                override suspend fun execute(data: HttpRequestData): HttpResponseData =
                    delegateClient.engine.execute(data).also { delay(10.milliseconds) }

                // The default implementation calls `execute` on the engine it's installed on,
                // so it must not be delegated
                override fun install(client: HttpClient) = super.install(client)
            }

            val delayingClient = HttpClient(delayingEngine) {
                install(WebSockets) {
                    maxFrameSize = 10
                }
            }

            delayingClient.use {
                it.webSocket("$TEST_WEBSOCKET_SERVER/websockets/uncompressed-binary?size=1024") {
                    assertFailsWith<FrameTooBigException> { incoming.receive() }
                }
            }
        }
    }

    @Test
    fun testMaxFrameSizeNotSupported() = clientTests(only(ENGINES_NOT_SUPPORTING_MAX_FRAME_SIZE)) {
        config {
            install(WebSockets) {
                maxFrameSize = 10
            }
        }

        test { client ->
            val exception = assertFailsWith<WebSocketException> {
                client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                    fail("Unreachable")
                }
            }
            assertContains(exception.message!!, "Max frame size switch is not supported")
        }
    }

    @Test
    fun testMaskingSwitchSupported() = clientTests(except(ENGINES_NOT_SUPPORTING_MASKING_SWITCH)) {
        config {
            install(WebSockets)
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                masking = false
                assertFalse(masking)

                send("abc")
                assertEquals("abc", (incoming.receive() as Frame.Text).readText())
            }
        }
    }

    @Test
    fun testMaskingSwitchNotSupported() = clientTests(only(ENGINES_NOT_SUPPORTING_MASKING_SWITCH)) {
        config {
            install(WebSockets)
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                val exception = assertFailsWith<WebSocketException> {
                    masking = false
                }
                assertContains(exception.message!!, "Masking switch is not supported")
                assertTrue(masking)

                masking = true
            }
        }
    }

    @Test
    fun testFailedHandshakeExposesResponseBody() = clientTests(except(ENGINES_WITHOUT_HANDSHAKE_RESPONSE_BODY)) {
        testWebSocketHandshakeError(checkBody = true)
    }

    @Test
    fun testFailedHandshakeExposesResponse() = clientTests(except(ENGINES_WITHOUT_HANDSHAKE_RESPONSE)) {
        testWebSocketHandshakeError(checkBody = false)
    }

    private fun TestClientBuilder<*>.testWebSocketHandshakeError(checkBody: Boolean) {
        config {
            install(WebSockets)
        }

        test { client ->
            val exception = assertFailsWith<WebSocketHandshakeException> {
                client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/handshake-403") {
                    fail("Unreachable")
                }
            }

            val response = assertNotNull(exception.response)
            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("forbidden", response.headers["X-Handshake-Reason"])
            if (checkBody) {
                assertEquals("handshake forbidden", response.bodyAsText())
            }
        }
    }

    @Test
    fun testWebSocketHeaders() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/headers") {
                val actual = incoming.receive()

                assertTrue(actual is Frame.Text)

                val headersString = actual.readText()
                val headers = Json.decodeFromString<Map<String, List<String>>>(headersString)

                assertEquals(listOf("Upgrade"), headers["Connection"])
                assertEquals(listOf("websocket"), headers["Upgrade"])
                assertEquals(listOf("13"), headers["Sec-WebSocket-Version"])
                val webSocketKey = assertNotNull(headers["Sec-WebSocket-Key"])
                assertTrue(webSocketKey.single().isNotEmpty())
            }
        }
    }

    @Test
    fun testHttpRequestAfterWebSocketClose() = clientTests {
        config {
            install(WebSockets)
        }

        test { client ->
            client.webSocket("$TEST_WEBSOCKET_SERVER/websockets/echo") {
                send(Frame.Text("Hello"))
                incoming.receive()
            }

            val response = client.get(TEST_SERVER)
            assertEquals(200, response.status.value)
        }
    }
}
