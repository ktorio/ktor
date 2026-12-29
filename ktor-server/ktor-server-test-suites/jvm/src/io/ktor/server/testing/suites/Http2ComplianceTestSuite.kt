/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.testing.suites

import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.test.base.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedChannelException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Runs HTTP/2 protocol compliance tests against an engine using prior-knowledge h2c.
 */
abstract class Http2ComplianceTestSuite<TEngine : ApplicationEngine, TConfiguration : ApplicationEngine.Configuration>(
    hostFactory: ApplicationEngineFactory<TEngine, TConfiguration>
) : EngineTestBase<TEngine, TConfiguration>(hostFactory) {

    @Test
    open fun `POST with trailers responds`() = runTest {
        val handledCalls = AtomicInteger()
        val requestBody = CompletableDeferred<String?>()
        withHttp2Connection(
            routeConfigurer = {
                handle {
                    handledCalls.incrementAndGet()
                    val body = withTimeoutOrNull(2.seconds) { call.receiveText() }
                    requestBody.complete(body)
                    call.respondText("ok")
                }
            }
        ) { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(
                    method = "POST",
                    endStream = false,
                    headers = listOf("trailer" to "x-test")
                ),
                connection.dataFrame(streamId = 1, endStream = false, "test".encodeToByteArray()),
                connection.headersFrame(
                    streamId = 1,
                    headers = listOf("x-test" to "ok"),
                    endStream = true
                )
            )

            connection.assertHeadersFrame(streamId = 1)
            assertEquals("test", requestBody.await(), "The request body did not complete with its trailers")
            assertEquals(1, handledCalls.get(), "The request was handled more than once")
        }
    }

    @Test
    open fun `client reset during upload completes request body`() = runTest {
        val requestBodyFailed = CompletableDeferred<Boolean>()
        withHttp2Connection(
            routeConfigurer = {
                handle {
                    try {
                        call.receiveText()
                        requestBodyFailed.complete(false)
                    } catch (exception: ClosedChannelException) {
                        requestBodyFailed.complete(true)
                    }
                    call.respondText("ok")
                }
            }
        ) { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(method = "POST", endStream = false),
                connection.dataFrame(streamId = 1, endStream = false, "upload".encodeToByteArray()),
                connection.resetStreamFrame(streamId = 1, errorCode = CANCEL)
            )

            val bodyFailed = withTimeoutOrNull(2.seconds) { requestBodyFailed.await() }
            assertEquals(true, bodyFailed, "The request body remained open after the client reset the stream")
        }
    }

    @Test
    open fun `DATA on half closed remote stream returns STREAM_CLOSED`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(endStream = true),
                connection.dataFrame(streamId = 1, endStream = true, "test".encodeToByteArray())
            )

            connection.assertStreamError(streamId = 1, STREAM_CLOSED)
        }
    }

    @Test
    open fun `HEADERS on half closed remote stream returns STREAM_CLOSED`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(endStream = true),
                connection.requestHeadersFrame(endStream = true)
            )

            connection.assertStreamError(streamId = 1, STREAM_CLOSED)
        }
    }

    @Test
    open fun `HEADERS on closed stream returns STREAM_CLOSED`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrame(connection.requestHeadersFrame(endStream = true))
            connection.awaitStreamClose(streamId = 1)
            connection.writeFrame(connection.requestHeadersFrame(endStream = true))

            connection.assertConnectionError(STREAM_CLOSED)
        }
    }

    @Test
    open fun `stream identifier smaller than previous returns PROTOCOL_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(streamId = 3, endStream = true),
                connection.requestHeadersFrame(streamId = 1, endStream = true)
            )

            connection.assertConnectionError(PROTOCOL_ERROR)
        }
    }

    @Test
    open fun `DATA on a stream not open returns STREAM_CLOSED`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(method = "POST", endStream = true),
                connection.dataFrame(streamId = 1, endStream = true, "test".encodeToByteArray())
            )

            connection.assertStreamError(streamId = 1, STREAM_CLOSED)
        }
    }

    @Test
    open fun `PRIORITY frame with invalid length returns FRAME_SIZE_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(endStream = true),
                Http2Frame(type = PRIORITY, flags = 0, streamId = 1, payload = ByteArray(4))
            )

            connection.assertStreamError(streamId = 1, FRAME_SIZE_ERROR)
        }
    }

    @Test
    open fun `WINDOW_UPDATE with zero increment returns PROTOCOL_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(endStream = false),
                connection.windowUpdateFrame(streamId = 1, increment = 0)
            )

            connection.assertStreamError(streamId = 1, PROTOCOL_ERROR)
        }
    }

    @Test
    open fun `WINDOW_UPDATE overflow returns FLOW_CONTROL_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(endStream = false),
                connection.windowUpdateFrame(streamId = 1, increment = MAX_WINDOW_SIZE),
                connection.windowUpdateFrame(streamId = 1, increment = MAX_WINDOW_SIZE)
            )

            connection.assertRstStream(streamId = 1, FLOW_CONTROL_ERROR)
        }
    }

    @Test
    open fun `second HEADERS without END_STREAM returns PROTOCOL_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(method = "POST", endStream = false),
                connection.headersFrame(
                    streamId = 1,
                    headers = listOf("x-trailer" to "value"),
                    endStream = false
                )
            )

            connection.assertStreamError(streamId = 1, PROTOCOL_ERROR)
        }
    }

    @Test
    open fun `pseudo header in trailers returns PROTOCOL_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(method = "POST", endStream = false),
                connection.headersFrame(
                    streamId = 1,
                    headers = listOf(":path" to "/"),
                    endStream = true
                )
            )

            connection.assertStreamError(streamId = 1, PROTOCOL_ERROR)
        }
    }

    @Test
    open fun `missing method returns PROTOCOL_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrame(
                connection.headersFrame(
                    streamId = 1,
                    headers = listOf(
                        ":scheme" to "http",
                        ":path" to "/",
                        ":authority" to "localhost"
                    ),
                    endStream = true
                )
            )

            connection.assertStreamError(streamId = 1, PROTOCOL_ERROR)
        }
    }

    @Test
    open fun `missing scheme returns PROTOCOL_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrame(
                connection.headersFrame(
                    streamId = 1,
                    headers = listOf(
                        ":method" to "GET",
                        ":path" to "/",
                        ":authority" to "localhost"
                    ),
                    endStream = true
                )
            )

            connection.assertStreamError(streamId = 1, PROTOCOL_ERROR)
        }
    }

    @Test
    open fun `missing path returns PROTOCOL_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrame(
                connection.headersFrame(
                    streamId = 1,
                    headers = listOf(
                        ":method" to "GET",
                        ":scheme" to "http",
                        ":authority" to "localhost"
                    ),
                    endStream = true
                )
            )

            connection.assertStreamError(streamId = 1, PROTOCOL_ERROR)
        }
    }

    @Test
    open fun `content length differs from DATA length returns PROTOCOL_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(
                    method = "POST",
                    endStream = false,
                    headers = listOf("content-length" to "1")
                ),
                connection.dataFrame(streamId = 1, endStream = true, "test".encodeToByteArray())
            )

            connection.assertStreamError(streamId = 1, PROTOCOL_ERROR)
        }
    }

    @Test
    open fun `content length differs from multiple DATA lengths returns PROTOCOL_ERROR`() = runTest {
        withHttp2Connection { connection ->
            connection.writeFrames(
                connection.requestHeadersFrame(
                    method = "POST",
                    endStream = false,
                    headers = listOf("content-length" to "1")
                ),
                connection.dataFrame(streamId = 1, endStream = false, "test".encodeToByteArray()),
                connection.dataFrame(streamId = 1, endStream = true, "test".encodeToByteArray())
            )

            connection.assertStreamError(streamId = 1, PROTOCOL_ERROR)
        }
    }

    /**
     * Opens a connected socket to the HTTP/2 test server.
     *
     * @throws java.io.IOException if the connection cannot be established.
     */
    protected open fun openHttp2Socket(): Socket {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.soTimeout = SOCKET_TIMEOUT_MILLIS
        socket.connect(InetSocketAddress("127.0.0.1", port), SOCKET_TIMEOUT_MILLIS)
        return socket
    }

    private suspend fun withHttp2Connection(
        routeConfigurer: Route.() -> Unit = {
            handle {
                call.respondText("ok")
            }
        },
        block: suspend (Http2TestConnection) -> Unit
    ) {
        createAndStartServer { routeConfigurer(this) }
        openHttp2Socket().use { socket ->
            Http2TestConnection(socket).use { connection ->
                connection.handshake()
                block(connection)
            }
        }
    }

    private companion object {
        const val SOCKET_TIMEOUT_MILLIS = 3_000
        const val STREAM_CLOSED = 0x5
        const val PROTOCOL_ERROR = 0x1
        const val FRAME_SIZE_ERROR = 0x6
        const val FLOW_CONTROL_ERROR = 0x3
        const val CANCEL = 0x8
        const val MAX_WINDOW_SIZE = 0x7fffffff
        const val PRIORITY = 0x2
    }
}

private class Http2TestConnection(private val socket: Socket) : Closeable {
    private val input = DataInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()

    fun handshake() {
        output.write(CLIENT_PREFACE.encodeToByteArray())
        output.write(encodeFrame(Http2Frame(type = SETTINGS, flags = 0, streamId = 0, payload = ByteArray(0))))
        output.flush()

        var receivedSettings = false
        while (!receivedSettings) {
            val frame = readFrameForExpected("server SETTINGS")
            receivedSettings = frame.type == SETTINGS && frame.flags and ACK_FLAG == 0
        }

        writeFrame(Http2Frame(type = SETTINGS, flags = ACK_FLAG, streamId = 0, payload = ByteArray(0)))

        var receivedAcknowledgement = false
        while (!receivedAcknowledgement) {
            val frame = readFrameForExpected("server SETTINGS acknowledgement")
            receivedAcknowledgement = frame.type == SETTINGS && frame.flags and ACK_FLAG != 0
        }
    }

    fun requestHeadersFrame(
        streamId: Int = 1,
        method: String = "GET",
        endStream: Boolean,
        headers: List<Pair<String, String>> = emptyList()
    ): Http2Frame {
        val requestHeaders = buildList {
            add(":method" to method)
            add(":scheme" to "http")
            add(":path" to "/")
            add(":authority" to "localhost")
            addAll(headers)
        }
        return headersFrame(streamId, requestHeaders, endStream)
    }

    fun headersFrame(streamId: Int, headers: List<Pair<String, String>>, endStream: Boolean): Http2Frame {
        val flags = END_HEADERS_FLAG or if (endStream) END_STREAM_FLAG else 0
        val payload = encodeHeaderBlock(headers)
        return Http2Frame(type = HEADERS, flags = flags, streamId = streamId, payload = payload)
    }

    fun dataFrame(streamId: Int, endStream: Boolean, payload: ByteArray): Http2Frame {
        val flags = if (endStream) END_STREAM_FLAG else 0
        return Http2Frame(type = DATA, flags = flags, streamId = streamId, payload = payload)
    }

    fun windowUpdateFrame(streamId: Int, increment: Int): Http2Frame {
        val payload = byteArrayOf(
            (increment shr 24).toByte(),
            (increment shr 16).toByte(),
            (increment shr 8).toByte(),
            increment.toByte()
        )
        return Http2Frame(type = WINDOW_UPDATE, flags = 0, streamId = streamId, payload = payload)
    }

    fun resetStreamFrame(streamId: Int, errorCode: Int): Http2Frame {
        val payload = byteArrayOf(
            (errorCode shr 24).toByte(),
            (errorCode shr 16).toByte(),
            (errorCode shr 8).toByte(),
            errorCode.toByte()
        )
        return Http2Frame(type = RST_STREAM, flags = 0, streamId = streamId, payload = payload)
    }

    fun writeFrame(frame: Http2Frame) {
        writeFrames(frame)
    }

    fun writeFrames(vararg frames: Http2Frame) {
        val encodedFrames = ByteArrayOutputStream()
        frames.forEach { frame -> encodedFrames.write(encodeFrame(frame)) }
        output.write(encodedFrames.toByteArray())
        output.flush()
    }

    fun assertHeadersFrame(streamId: Int) {
        var lastFrame: Http2Frame? = null
        while (true) {
            val frame = readFrameForExpected("HEADERS frame on stream $streamId", lastFrame)
            if (frame.type == HEADERS && frame.streamId == streamId) return
            lastFrame = frame
        }
    }

    fun awaitStreamClose(streamId: Int) {
        var lastFrame: Http2Frame? = null
        while (true) {
            val frame = readFrameForExpected("stream $streamId to close", lastFrame)
            if (frame.streamId == streamId && frame.type == RST_STREAM) return
            if (frame.streamId == streamId && frame.type in setOf(HEADERS, DATA) &&
                frame.flags and END_STREAM_FLAG != 0
            ) {
                return
            }
            lastFrame = frame
        }
    }

    fun assertConnectionError(vararg expectedCodes: Int) {
        var lastFrame: Http2Frame? = null
        while (true) {
            val expectation = "GOAWAY with error ${expectedCodes.contentToString()}"
            val frame = readFrameForExpected(expectation, lastFrame)
            if (frame.type == GO_AWAY) {
                assertTrue(
                    expectedCodes.contains(frame.errorCode()),
                    "Expected GOAWAY error ${expectedCodes.contentToString()}, got $frame"
                )
                return
            }
            lastFrame = frame
        }
    }

    fun assertStreamError(streamId: Int, vararg expectedCodes: Int) {
        var lastFrame: Http2Frame? = null
        while (true) {
            val expectation = "GOAWAY or RST_STREAM on stream $streamId with error ${expectedCodes.contentToString()}"
            val frame = readFrameForExpected(expectation, lastFrame)
            if (frame.type == GO_AWAY) {
                assertTrue(
                    expectedCodes.contains(frame.errorCode()),
                    "Expected GOAWAY error ${expectedCodes.contentToString()}, got $frame"
                )
                return
            }
            if (frame.type == RST_STREAM && frame.streamId == streamId) {
                assertTrue(
                    expectedCodes.contains(frame.errorCode()),
                    "Expected RST_STREAM error ${expectedCodes.contentToString()}, got $frame"
                )
                return
            }
            lastFrame = frame
        }
    }

    fun assertRstStream(streamId: Int, expectedCode: Int) {
        var lastFrame: Http2Frame? = null
        while (true) {
            val frame = readFrameForExpected("RST_STREAM with error $expectedCode on stream $streamId", lastFrame)
            if (frame.type == RST_STREAM && frame.streamId == streamId) {
                assertEquals(expectedCode, frame.errorCode(), "Unexpected RST_STREAM error code in $frame")
                return
            }
            lastFrame = frame
        }
    }

    private fun readFrameForExpected(expectation: String, lastFrame: Http2Frame? = null): Http2Frame = try {
        readFrame()
    } catch (exception: SocketTimeoutException) {
        fail("Timed out waiting for $expectation; last frame: $lastFrame")
    } catch (exception: EOFException) {
        fail("Connection closed while waiting for $expectation; last frame: $lastFrame")
    } catch (exception: SocketException) {
        fail("Connection reset while waiting for $expectation; last frame: $lastFrame")
    }

    private fun readFrame(): Http2Frame {
        val header = ByteArray(FRAME_HEADER_LENGTH)
        input.readFully(header)
        val payloadLength = ((header[0].toInt() and 0xff) shl 16) or
            ((header[1].toInt() and 0xff) shl 8) or
            (header[2].toInt() and 0xff)
        val type = header[3].toInt() and 0xff
        val flags = header[4].toInt() and 0xff
        val streamId = ((header[5].toInt() and 0x7f) shl 24) or
            ((header[6].toInt() and 0xff) shl 16) or
            ((header[7].toInt() and 0xff) shl 8) or
            (header[8].toInt() and 0xff)
        val payload = ByteArray(payloadLength)
        input.readFully(payload)
        return Http2Frame(type, flags, streamId, payload)
    }

    private fun encodeHeaderBlock(headers: List<Pair<String, String>>): ByteArray {
        val output = ByteArrayOutputStream()
        headers.forEach { (name, value) ->
            val indexedField = when (name to value) {
                ":method" to "GET" -> 2
                ":method" to "POST" -> 3
                ":path" to "/" -> 4
                ":scheme" to "http" -> 6
                else -> null
            }
            if (indexedField != null) {
                output.write(0x80 or indexedField)
            } else {
                val indexedName = if (name == ":authority") 1 else 0
                output.write(indexedName)
                if (indexedName == 0) output.writeHpackString(name)
                output.writeHpackString(value)
            }
        }
        return output.toByteArray()
    }

    private fun ByteArrayOutputStream.writeHpackString(value: String) {
        val bytes = value.encodeToByteArray()
        check(bytes.size < 0x7f)
        write(bytes.size)
        write(bytes)
    }

    private fun encodeFrame(frame: Http2Frame): ByteArray {
        val output = ByteArrayOutputStream(FRAME_HEADER_LENGTH + frame.payload.size)
        output.write(frame.payload.size shr 16)
        output.write(frame.payload.size shr 8)
        output.write(frame.payload.size)
        output.write(frame.type)
        output.write(frame.flags)
        output.write(frame.streamId shr 24)
        output.write(frame.streamId shr 16)
        output.write(frame.streamId shr 8)
        output.write(frame.streamId)
        output.write(frame.payload)
        return output.toByteArray()
    }

    override fun close() {
        socket.close()
    }

    private companion object {
        const val CLIENT_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"
        const val FRAME_HEADER_LENGTH = 9
        const val SETTINGS = 0x4
        const val ACK_FLAG = 0x1
        const val END_STREAM_FLAG = 0x1
        const val END_HEADERS_FLAG = 0x4
        const val DATA = 0x0
        const val HEADERS = 0x1
        const val RST_STREAM = 0x3
        const val PRIORITY = 0x2
        const val WINDOW_UPDATE = 0x8
        const val GO_AWAY = 0x7
    }
}

private class Http2Frame(
    val type: Int,
    val flags: Int,
    val streamId: Int,
    val payload: ByteArray
) {
    fun errorCode(): Int = when (type) {
        0x3 -> readInt(payload, 0)
        0x7 -> readInt(payload, 4)
        else -> error("Frame type $type has no error code")
    }

    override fun toString(): String {
        val errorCode = if (type == 0x3 || type == 0x7) errorCode() else null
        return "HTTP/2 frame(type=$type, flags=$flags, streamId=$streamId, length=${payload.size}, " +
            "errorCode=$errorCode)"
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or
            ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or
            (bytes[offset + 3].toInt() and 0xff)
}
