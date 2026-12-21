/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.testing.suites

import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.test.base.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Engine-agnostic tests for HTTP/1.1 request smuggling vectors (RFC 9112 §5.1, §6.1, §7, §7.1, §7.1.1).
 *
 * Each test sends a malformed request over a raw socket. The engine must either answer with an error
 * status (400, or 501 for unsupported transfer codings) or close the connection without a response.
 * Treating the request as valid (a 2xx response), or hanging, is a failure.
 */
abstract class RequestSmugglingTestSuite<TEngine : ApplicationEngine, TConfiguration : ApplicationEngine.Configuration>(
    hostFactory: ApplicationEngineFactory<TEngine, TConfiguration>
) : EngineTestBase<TEngine, TConfiguration>(hostFactory) {

    private sealed interface Outcome {
        data class Response(val status: Int, val raw: String) : Outcome
        data object Closed : Outcome
        data object TimedOut : Outcome
    }

    private fun Route.smugglingRouting() {
        post("/") {
            call.respondText("received:" + call.receiveText())
        }
        get("/") {
            call.respondText("ok")
        }
    }

    private fun send(payload: String): Outcome {
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.soTimeout = 5_000
            socket.connect(InetSocketAddress("127.0.0.1", port))
            try {
                socket.getOutputStream().apply {
                    write(payload.toByteArray(Charsets.ISO_8859_1))
                    flush()
                }
            } catch (_: IOException) {
                return Outcome.Closed
            }

            val received = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            try {
                while (true) {
                    val read = socket.getInputStream().read(buffer)
                    if (read == -1) break
                    received.write(buffer, 0, read)
                    // The first response is enough; the connection is expected to stay or go afterwards.
                    if (String(received.toByteArray(), Charsets.ISO_8859_1).contains("\r\n\r\n")) break
                }
            } catch (_: SocketTimeoutException) {
                if (received.size() == 0) return Outcome.TimedOut
            } catch (_: IOException) {
                // connection reset
            }

            if (received.size() == 0) return Outcome.Closed
            val raw = String(received.toByteArray(), Charsets.ISO_8859_1)
            val status = raw.lineSequence().first().split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            return Outcome.Response(status, raw)
        }
    }

    private fun request(headers: String, body: String = "", method: String = "POST"): String =
        "$method / HTTP/1.1\r\nHost: localhost\r\n$headers" + "Connection: close\r\n\r\n$body"

    private fun chunked(body: String): String =
        request("Transfer-Encoding: chunked\r\n", body)

    private fun assertRejected(payload: String, allowedStatuses: Set<Int> = setOf(400, 501)) {
        when (val outcome = send(payload)) {
            Outcome.Closed -> Unit

            Outcome.TimedOut -> fail("Request was neither rejected nor closed (timed out)")

            is Outcome.Response -> assertTrue(
                outcome.status in allowedStatuses,
                "Expected one of $allowedStatuses or a closed connection, got ${outcome.status}: ${outcome.raw}"
            )
        }
    }

    @Test
    fun testValidRequestsStillAccepted() = runTest {
        createAndStartServer { smugglingRouting() }

        val chunkedOutcome = send(chunked("5;ext=value\r\nhello\r\n0\r\n\r\n"))
        assertEquals(200, (chunkedOutcome as Outcome.Response).status, chunkedOutcome.raw)
        assertTrue(chunkedOutcome.raw.endsWith("received:hello"), chunkedOutcome.raw)

        val lengthOutcome = send(request("Content-Length: 5\r\n", "hello"))
        assertEquals(200, (lengthOutcome as Outcome.Response).status, lengthOutcome.raw)

        val hexOutcome = send(chunked("A\r\n0123456789\r\n0\r\n\r\n"))
        assertEquals(200, (hexOutcome as Outcome.Response).status, hexOutcome.raw)
    }

    // RFC 9112 §6.1 / §7: Transfer-Encoding handling

    // SMUG-TE-XCHUNKED
    @Test
    fun testTransferEncodingXChunked() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(request("Transfer-Encoding: xchunked\r\nContent-Length: 5\r\n", "hello"))
    }

    // SMUG-TE-EMPTY-VALUE
    @Test
    fun testTransferEncodingEmptyValue() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(request("Transfer-Encoding: \r\nContent-Length: 5\r\n", "hello"))
    }

    // SMUG-TE-IDENTITY
    @Test
    fun testTransferEncodingIdentityWithContentLength() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(request("Transfer-Encoding: identity\r\nContent-Length: 5\r\n", "hello"))
    }

    // COMP-UNKNOWN-TE-501
    @Test
    fun testUnknownTransferEncodingWithoutContentLength() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(request("Transfer-Encoding: foobar\r\n", "hello"))
    }

    // RFC 9112 §7.1: chunk size and chunk data

    // SMUG-CHUNK-INVALID-SIZE-DESYNC
    @Test
    fun testChunkInvalidSizeDesync() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("+0\r\n\r\nG"))
    }

    // SMUG-CHUNK-SIZE-PLUS
    @Test
    fun testChunkSizeWithPlusSign() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("+5\r\nhello\r\n0\r\n\r\n"))
    }

    // SMUG-CHUNK-NEGATIVE
    @Test
    fun testChunkNegativeSize() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("-5\r\nhello\r\n0\r\n\r\n"))
    }

    // SMUG-CHUNK-HEX-PREFIX
    @Test
    fun testChunkSizeHexPrefix() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("0x5\r\nhello\r\n0\r\n\r\n"))
    }

    // SMUG-CHUNK-UNDERSCORE
    @Test
    fun testChunkSizeUnderscore() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("1_0\r\n0123456789abcdef\r\n0\r\n\r\n"))
    }

    // SMUG-CHUNK-SIZE-TRAILING-OWS
    @Test
    fun testChunkSizeTrailingWhitespace() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("5 \r\nhello\r\n0\r\n\r\n"))
    }

    // SMUG-CHUNK-LEADING-SP
    @Test
    fun testChunkSizeLeadingSpace() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked(" 5\r\nhello\r\n0\r\n\r\n"))
    }

    // SMUG-CHUNK-MISSING-TRAILING-CRLF
    @Test
    fun testChunkDataMissingTrailingCrlf() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("5\r\nhello0\r\n\r\n"))
    }

    // SMUG-CHUNK-SPILL
    @Test
    fun testChunkSpill() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("5\r\nhello12\r\n0\r\n\r\n"))
    }

    // MAL-CHUNK-SIZE-OVERFLOW
    @Test
    fun testChunkSizeOverflow() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("FFFFFFFFFFFFFFFFF\r\nhello\r\n0\r\n\r\n"))
    }

    // RFC 9112 §7.1.1: chunk extensions

    // SMUG-CHUNK-BARE-SEMICOLON
    @Test
    fun testChunkExtensionBareSemicolon() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("5;\r\nhello\r\n0\r\n\r\n"))
    }

    // SMUG-CHUNK-EXT-INVALID-TOKEN
    @Test
    fun testChunkExtensionInvalidToken() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("5;a@b=c\r\nhello\r\n0\r\n\r\n"))
    }

    // SMUG-CHUNK-EXT-CTRL
    @Test
    fun testChunkExtensionControlCharacter() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("5;a\u0000b=c\r\nhello\r\n0\r\n\r\n"))
    }

    // SMUG-CHUNK-EXT-CR
    @Test
    fun testChunkExtensionBareCr() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(chunked("5;a\rb=c\r\nhello\r\n0\r\n\r\n"))
    }

    // RFC 9112 §5.1: obsolete line folding

    // RFC9112-5.1-OBS-FOLD
    @Test
    fun testObsoleteLineFolding() = runTest {
        createAndStartServer { smugglingRouting() }
        assertRejected(request("X-Folded: first\r\n second\r\n", method = "GET"), allowedStatuses = setOf(400))
    }
}
