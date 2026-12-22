/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.test.base.*
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NettyBodyFloodTest : EngineTestBase<NettyApplicationEngine, NettyApplicationEngine.Configuration>(Netty) {
    private val staticFile: File = File.createTempFile("netty-file-region", ".bin")
    private val staticBytes = Random(42).nextBytes(512 * 1024)
    private var nettyServer: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

    @BeforeTest
    fun writeStaticFile() {
        staticFile.writeBytes(staticBytes)
    }

    private fun startNettyServer(isH2cEnabled: Boolean = false) {
        nettyServer = embeddedServer(
            Netty,
            module = {
                routing {
                    get("/") { call.respondText("ok") }
                    get("/file") { call.respond(LocalFileContent(staticFile)) }
                    post("/echo") { call.respondText(call.receive<ByteArray>().size.toString()) }
                }
            },
            configure = {
                enableH2c = isH2cEnabled
                connector {
                    port = this@NettyBodyFloodTest.port
                    host = HOST
                }
            }
        ).also { it.start(wait = false) }
    }

    @AfterTest
    fun stopNettyServer() {
        nettyServer?.stop()
        staticFile.delete()
    }

    @Test
    fun `flood of one byte chunks is rejected and the connection is closed`() {
        startNettyServer()
        assertRejectedAndClosed(chunkedRequest(chunkCount = 20_000, chunkSize = 1))
    }

    @Test
    fun `flood of one byte chunks is rejected when h2c is enabled`() {
        startNettyServer(isH2cEnabled = true)
        assertRejectedAndClosed(chunkedRequest(chunkCount = 20_000, chunkSize = 1))
    }

    @Test
    fun `chunk lines padded with extensions are rejected`() {
        startNettyServer(isH2cEnabled = true)
        assertRejectedAndClosed(chunkedRequest(chunkCount = 1_000, chunkSize = 1, extension = ";x=${"y".repeat(200)}"))
    }

    @Test
    fun `h2c prior knowledge connections still reach the HTTP 2 codec`() {
        startNettyServer(isH2cEnabled = true)
        openSocket().use { socket ->
            val emptySettingsFrame = byteArrayOf(0, 0, 0, SETTINGS_FRAME_TYPE, 0, 0, 0, 0, 0)
            socket.getOutputStream().write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().write(emptySettingsFrame)

            val frameHeader = ByteArray(9).also { DataInputStream(socket.getInputStream()).readFully(it) }
            assertEquals(SETTINGS_FRAME_TYPE, frameHeader[3])
        }
    }

    @Test
    fun `chunked body with small chunks is accepted`() {
        startNettyServer()
        openSocket().use { socket ->
            socket.getOutputStream().write(chunkedRequest(chunkCount = 20_000, chunkSize = 32))
            val response = BufferedInputStream(socket.getInputStream()).readResponse()
            assertEquals(200, response.status)
            assertEquals("${20_000 * 32}", response.body.decodeToString())
        }
    }

    @Test
    fun `chunked body with a few one byte chunks is accepted`() {
        startNettyServer(isH2cEnabled = true)
        openSocket().use { socket ->
            socket.getOutputStream().write(chunkedRequest(chunkCount = 1_000, chunkSize = 1))
            val response = BufferedInputStream(socket.getInputStream()).readResponse()
            assertEquals(200, response.status)
            assertEquals("1000", response.body.decodeToString())
        }
    }

    @Test
    fun `file responses keep the connection usable for pipelined requests`() {
        startNettyServer()
        openSocket().use { socket ->
            val requests = "GET /file HTTP/1.1\r\nHost: $HOST\r\n\r\n".repeat(2) +
                "GET / HTTP/1.1\r\nHost: $HOST\r\n\r\n"
            socket.getOutputStream().write(requests.toByteArray(Charsets.US_ASCII))
            val input = BufferedInputStream(socket.getInputStream())
            repeat(2) {
                val fileResponse = input.readResponse()
                assertEquals(200, fileResponse.status)
                assertContentEquals(staticBytes, fileResponse.body)
            }
            val textResponse = input.readResponse()
            assertEquals(200, textResponse.status)
            assertEquals("ok", textResponse.body.decodeToString())
        }
    }

    private fun assertRejectedAndClosed(request: ByteArray) {
        openSocket().use { socket ->
            try {
                socket.getOutputStream().write(request)
            } catch (_: IOException) {
                // the server may stop reading and close before the whole request is written
            }
            val input = BufferedInputStream(socket.getInputStream())
            val status = try {
                input.readResponse().status
            } catch (_: IOException) {
                null
            } catch (_: IllegalStateException) {
                null
            }
            assertTrue(status == null || status == 400, "Expected 400 or a closed connection, got $status")
            assertTrue(input.isClosedByPeer(), "Expected the server to close the connection")
        }
    }

    private fun InputStream.isClosedByPeer(): Boolean = try {
        read() == -1
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    private fun openSocket(): Socket {
        val socket = Socket()
        socket.connect(InetSocketAddress(HOST, port), 2000)
        socket.soTimeout = 10_000
        return socket
    }

    private fun chunkedRequest(chunkCount: Int, chunkSize: Int, extension: String = ""): ByteArray {
        val output = ByteArrayOutputStream()
        val head = "POST /echo HTTP/1.1\r\nHost: $HOST\r\nTransfer-Encoding: chunked\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        val chunkLine = "${chunkSize.toString(16)}$extension"
        val chunk = "$chunkLine\r\n${"A".repeat(chunkSize)}\r\n".toByteArray(Charsets.US_ASCII)
        repeat(chunkCount) { output.write(chunk) }
        output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        return output.toByteArray()
    }

    private class Response(val status: Int, val body: ByteArray)

    private fun InputStream.readResponse(): Response {
        val statusLine = readLine()
        val status = statusLine.split(' ')[1].toInt()
        val headers = generateSequence { readLine().takeIf { it.isNotEmpty() } }
            .associate { line -> line.substringBefore(':').lowercase() to line.substringAfter(':').trim() }
        val contentLength = headers["content-length"]?.toInt() ?: 0
        val body = ByteArray(contentLength).also { DataInputStream(this).readFully(it) }
        return Response(status, body)
    }

    private fun InputStream.readLine(): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val byte = read()
            check(byte >= 0) { "Connection closed while reading a response line" }
            if (byte == '\n'.code) break
            if (byte != '\r'.code) line.write(byte)
        }
        return String(line.toByteArray(), Charsets.US_ASCII)
    }

    private companion object {
        private const val HOST = "127.0.0.1"
        private const val SETTINGS_FRAME_TYPE: Byte = 4
    }
}
