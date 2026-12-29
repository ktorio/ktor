/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins

import com.github.luben.zstd.ZstdInputStream
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.statement.*
import io.ktor.encoding.zstd.Zstd
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.http.*
import io.ktor.server.http.content.*
import io.ktor.server.plugins.cachingheaders.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.compression.zstd.zstd
import io.ktor.server.plugins.compression.zstd.zstdStandard
import io.ktor.server.plugins.conditionalheaders.*
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sse.*
import io.ktor.server.testing.*
import io.ktor.util.*
import io.ktor.utils.io.*
import io.ktor.utils.io.jvm.javaio.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import java.io.InputStream
import java.io.SequenceInputStream
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.coroutines.CoroutineContext
import kotlin.test.*

class CompressionTest {
    private val textToCompress = "text to be compressed\n".repeat(100)
    private val textToCompressAsBytes = textToCompress.encodeToByteArray()

    @Test
    fun testVaryHeaderPresent() = testApplication {
        install(Compression)

        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "gzip", "gzip", textToCompress, HttpHeaders.AcceptEncoding)
    }

    @Test
    fun testCompressionNotSpecified() = testApplication {
        install(Compression)
        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", null, null, textToCompress)
    }

    @Test
    fun testCompressionUnknownAcceptedEncodings() = testApplication {
        install(Compression)
        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "a,b,c", null, textToCompress)
    }

    @Test
    fun testCompressionDefaultDeflate() = testApplication {
        install(Compression)
        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "deflate", "deflate", textToCompress)
    }

    @Test
    fun testCompressionDefaultGzip() = testApplication {
        install(Compression)
        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "gzip,deflate", "gzip", textToCompress)
    }

    @Test
    fun testSmallByteArrayResponseUsesConfiguredGzipLevelAndContentLength() = testApplication {
        install(Compression) {
            gzip(level = 9)
        }

        routing {
            get("/") {
                call.respondBytes(textToCompressAsBytes, ContentType.Text.Plain)
            }
        }

        val response = client.get("/") {
            header(HttpHeaders.AcceptEncoding, "gzip")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("gzip", response.headers[HttpHeaders.ContentEncoding])
        assertNotNull(response.headers[HttpHeaders.ContentLength])
        assertEquals(textToCompress, response.readGzip())
    }

    @Test
    fun testCompressionDefaultZstd() = testApplication {
        install(Compression) {
            zstdStandard()
        }
        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "zstd,gzip,deflate", "zstd", textToCompress)
    }

    @Test
    fun testAcceptStarContentEncodingGzip() = testApplication {
        install(Compression) {
            gzip()
        }

        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "*", "gzip", textToCompress)
    }

    @Test
    fun testShouldNotCompressVideoByDefault() = testApplication {
        install(Compression)

        routing {
            get("/") {
                call.respondText(textToCompress, ContentType.Video.MP4)
            }
        }

        handleAndAssert("/", "*", null, textToCompress)
    }

    @Test
    fun testGzipShouldNotCompressVideoByDefault() = testApplication {
        install(Compression) {
            gzip()
        }

        routing {
            get("/") {
                call.respondText(textToCompress, ContentType.Video.MP4)
            }
        }

        handleAndAssert("/", "*", null, textToCompress)
    }

    @Test
    fun testAcceptStarContentEncodingDeflate() = testApplication {
        install(Compression) {
            deflate()
        }

        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "*", "deflate", textToCompress)
    }

    @Test
    fun testAcceptStarContentEncodingZstd() = testApplication {
        install(Compression) {
            zstd()
        }

        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "*", "zstd", textToCompress)
    }

    @Test
    fun testUnknownEncodingListedEncoding() = testApplication {
        install(Compression)
        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "special,gzip,deflate", "gzip", textToCompress)
    }

    @Test
    fun testCustomEncoding() = testApplication {
        install(Compression) {
            default()
            encoder(
                object : ContentEncoder {
                    override val name: String = "special"

                    override fun encode(
                        source: ByteReadChannel,
                        coroutineContext: CoroutineContext
                    ) = source

                    override fun encode(
                        source: ByteWriteChannel,
                        coroutineContext: CoroutineContext
                    ) = source

                    override fun decode(
                        source: ByteReadChannel,
                        coroutineContext: CoroutineContext
                    ): ByteReadChannel = source
                }
            )
        }
        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        val response = client.get("/") {
            header(HttpHeaders.AcceptEncoding, "special")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("special", response.headers[HttpHeaders.ContentEncoding])
        assertEquals(textToCompress, response.bodyAsBytes().toString(Charsets.UTF_8))
    }

    @Test
    fun testStatusCode() = testApplication {
        install(Compression)
        routing {
            get("/") {
                call.respondText(textToCompress, status = HttpStatusCode.Found)
            }
        }

        val response = client.config { followRedirects = false }.get("/") {
            header(HttpHeaders.AcceptEncoding, "*")
        }
        assertEquals(HttpStatusCode.Found, response.status)
    }

    @Test
    fun testMinSize() = testApplication {
        install(Compression) {
            minimumSize(10)
        }

        routing {
            get("/small") {
                call.respondText("0123")
            }
            get("/big") {
                call.respondText("01234567890123456789")
            }
            get("/stream") {
                call.respondText("stream content")
            }
        }

        handleAndAssert("/big", "gzip,deflate", "gzip", "01234567890123456789")
        handleAndAssert("/small", "gzip,deflate", null, "0123")
        handleAndAssert("/stream", "gzip,deflate", "gzip", "stream content")
    }

    @Test
    fun testMinSizeGzip() = testApplication {
        install(Compression) {
            gzip()
            minimumSize(10)
        }

        routing {
            get("/small") {
                call.respondText("0123")
            }
            get("/big") {
                call.respondText("01234567890123456789")
            }
            get("/stream") {
                call.respondText("stream content")
            }
        }

        handleAndAssert("/big", "gzip,deflate", "gzip", "01234567890123456789")
        handleAndAssert("/small", "gzip,deflate", null, "0123")
        handleAndAssert("/stream", "gzip,deflate", "gzip", "stream content")
    }

    @Test
    fun testMinSizeZstd() = testApplication {
        install(Compression) {
            zstd()
            minimumSize(10)
        }

        routing {
            get("/small") {
                call.respondText("0123")
            }
            get("/big") {
                call.respondText("01234567890123456789")
            }
            get("/stream") {
                call.respondText("stream content")
            }
        }

        handleAndAssert("/big", "zstd,gzip,deflate", "zstd", "01234567890123456789")
        handleAndAssert("/small", "zstd,gzip,deflate", null, "0123")
        handleAndAssert("/stream", "gzip,zstd,deflate", "zstd", "stream content")
    }

    @Test
    fun testMimeTypes() = testApplication {
        install(Compression) {
            default()
            matchContentType(ContentType.Text.Any)
            excludeContentType(ContentType.Text.VCard)
        }

        routing {
            get("/") {
                call.respondText(textToCompress, ContentType.parse(call.parameters["t"]!!))
            }
        }

        handleAndAssert("/?t=text/plain", "gzip,deflate", "gzip", textToCompress)
        handleAndAssert("/?t=text/vcard", "gzip,deflate", null, textToCompress)
        handleAndAssert("/?t=some/other", "gzip,deflate", null, textToCompress)
    }

    @Test
    fun testEncoderLevelCondition() = testApplication {
        install(Compression) {
            gzip {
                condition {
                    parameters["e"] == "1"
                }
            }
            deflate()
        }

        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/?e=1", "gzip", "gzip", textToCompress)
        handleAndAssert("/?e", "gzip", null, textToCompress)
        handleAndAssert("/?e", "gzip,deflate", "deflate", textToCompress)
    }

    @Test
    fun testCompressionLevelZstd() = testApplication {
        install(Compression) {
            zstd(level = 20)
        }

        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "zstd", "zstd", textToCompress)
    }

    @Test
    fun testEncoderPriority1() = testApplication {
        install(Compression) {
            gzip {
                priority = 10.0
            }
            deflate {
                priority = 1.0
            }
        }

        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "gzip", "gzip", textToCompress)
        handleAndAssert("/", "deflate", "deflate", textToCompress)
        handleAndAssert("/", "gzip,deflate", "gzip", textToCompress)
    }

    @Test
    fun testEncoderPriority2() = testApplication {
        install(Compression) {
            gzip {
                priority = 1.0
            }
            deflate {
                priority = 10.0
            }
        }

        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "gzip", "gzip", textToCompress)
        handleAndAssert("/", "deflate", "deflate", textToCompress)
        handleAndAssert("/", "gzip,deflate", "deflate", textToCompress)
    }

    @Test
    fun testEncoderQuality() = testApplication {
        install(Compression) {
            gzip()
            deflate()
            zstd()
        }

        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "gzip", "gzip", textToCompress)
        handleAndAssert("/", "deflate", "deflate", textToCompress)
        handleAndAssert("/", "zstd", "zstd", textToCompress)
        handleAndAssert("/", "gzip;q=1,zstd;q=0.5,deflate;q=0.1", "gzip", textToCompress)
        handleAndAssert("/", "gzip;q=0.1,zstd;q=0.5,deflate;q=1", "deflate", textToCompress)
        handleAndAssert("/", "gzip;q=0.1,zstd;q=1,deflate;q=0.2", "zstd", textToCompress)
    }

    @Test
    fun testCustomCondition() = testApplication {
        install(Compression) {
            default()
            condition {
                parameters["compress"] == "true"
            }
        }

        routing {
            get("/") {
                call.respondText(textToCompress)
            }
        }

        handleAndAssert("/", "gzip,deflate", null, textToCompress)
        handleAndAssert("/?compress=true", "gzip,deflate", "gzip", textToCompress)
    }

    @Test
    fun testWithConditionalHeaders() = testApplication {
        val dateTime = ZonedDateTime.now(ZoneId.of("GMT"))

        install(ConditionalHeaders)
        install(CachingHeaders)
        install(Compression)

        routing {
            get("/") {
                call.respond(
                    object : OutgoingContent.ReadChannelContent() {
                        init {
                            versions += LastModifiedVersion(dateTime)
                            caching = CachingOptions(
                                cacheControl = CacheControl.NoCache(CacheControl.Visibility.Public),
                                expires = dateTime
                            )
                        }

                        override val contentType = ContentType.Text.Plain
                        override val contentLength = textToCompressAsBytes.size.toLong()
                        override fun readFrom() = ByteReadChannel(textToCompressAsBytes)
                    }
                )
            }
        }

        handleAndAssert("/", "gzip", "gzip", textToCompress, expectCompressedContentLength = false).let { response ->
            assertEquals("text/plain", response.headers[HttpHeaders.ContentType])
            assertEquals(dateTime.toHttpDateString(), response.headers[HttpHeaders.Expires])
            assertEquals("no-cache, public", response.headers[HttpHeaders.CacheControl])
            assertFalse { HttpHeaders.ContentLength in response.headers }
            assertEquals(dateTime.toHttpDateString(), response.headers[HttpHeaders.LastModified])
        }

        client.get("/") {
            header(HttpHeaders.IfModifiedSince, dateTime.toHttpDateString())
        }.let { response ->
            assertEquals(HttpStatusCode.NotModified, response.status)
        }

        client.get("/") {
            header(HttpHeaders.AcceptEncoding, "gzip")
            header(HttpHeaders.IfModifiedSince, dateTime.toHttpDateString())
        }.let { response ->
            assertEquals(HttpStatusCode.NotModified, response.status)
        }

        client.get("/") {
            header(HttpHeaders.AcceptEncoding, "gzip")
            header(HttpHeaders.IfModifiedSince, dateTime.minusHours(1).toHttpDateString())
        }.let { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("gzip", response.headers[HttpHeaders.ContentEncoding])
        }

        client.get("/") {
            header(HttpHeaders.IfModifiedSince, dateTime.minusHours(1).toHttpDateString())
        }.let { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            assertNull(response.headers[HttpHeaders.ContentEncoding])
        }
    }

    @Test
    fun testLargeContent() = testApplication {
        val content = buildString {
            for (i in 1..16384) {
                append("test$i\n".padStart(10, ' '))
            }
        }

        install(Compression) {
            zstdStandard()
        }
        routing {
            get("/") {
                call.respondText(content)
            }
        }

        handleAndAssert("/", "deflate", "deflate", content)
        handleAndAssert("/", "gzip", "gzip", content)
        handleAndAssert("/", "zstd", "zstd", content)
    }

    @Test
    fun testRespondWrite() = testApplication {
        install(Compression)
        routing {
            get("/") {
                call.respondTextWriter {
                    write("test ")
                    write("me")
                }
            }
        }

        handleAndAssert("/", "gzip", "gzip", "test me", expectCompressedContentLength = false)
    }

    @Test
    fun testCompressionRespondBytes() = testApplication {
        install(Compression)

        routing {
            get("/") {
                call.respond(
                    object : OutgoingContent.WriteChannelContent() {
                        override suspend fun writeTo(channel: ByteWriteChannel) {
                            channel.writeStringUtf8("Hello!")
                        }
                    }
                )
            }
        }

        handleAndAssert("/", "gzip", "gzip", "Hello!", expectCompressedContentLength = false)
    }

    @Test
    fun testIdentityRequested() = testApplication {
        install(Compression)

        routing {
            get("/text") {
                call.respondText(textToCompress)
            }
            get("/bytes") {
                call.respondBytes(textToCompressAsBytes, ContentType.Application.OctetStream)
            }
        }

        handleAndAssert("/text", "identity", "identity", textToCompress)
        handleAndAssert("/bytes", "identity", "identity", textToCompress)
    }

    @Test
    fun testCompressionRespondObjectWithIdentity() = testApplication {
        install(Compression)

        routing {
            get("/") {
                call.respond(
                    object : OutgoingContent.ByteArrayContent() {
                        override val headers: Headers
                            get() = Headers.build {
                                appendAll(super.headers)
                                append(HttpHeaders.ContentEncoding, "identity")
                            }

                        override fun bytes(): ByteArray = "Hello!".toByteArray()

                        override val contentLength: Long
                            get() = 6
                    }
                )
            }
        }

        handleAndAssert("/", "gzip", "identity", "Hello!")
    }

    @Test
    fun testCompressionUpgradeShouldNotBeCompressed() = testApplication {
        install(Compression)

        routing {
            get("/") {
                call.respond(
                    object : OutgoingContent.ProtocolUpgrade() {
                        override suspend fun upgrade(
                            input: ByteReadChannel,
                            output: ByteWriteChannel,
                            engineContext: CoroutineContext,
                            userContext: CoroutineContext
                        ): Job {
                            return coroutineScope {
                                launch { output.flushAndClose() }
                            }
                        }
                    }
                )
            }
        }

        client.get("/").let { response ->
            assertEquals(101, response.status.value)
            assertNull(response.headers[HttpHeaders.ContentEncoding])
        }
    }

    @Test
    fun testCompressionContentTypesShouldNotBeCompressed() = testApplication {
        install(Compression)

        routing {
            get("/event-stream") {
                call.respondText("events", ContentType.Text.EventStream)
            }
            get("/video") {
                call.respondBytes("video".toByteArray(), ContentType.Video.MPEG)
            }
            get("/multipart") {
                call.respondBytes(
                    ">>>\r\nContent-Disposition: form-data; name=\"title\"\r\n>>>--".toByteArray(),
                    ContentType.MultiPart.FormData.withParameter("boundary", ">>>")
                )
            }
        }

        client.get("/event-stream").let { response ->
            assertEquals(200, response.status.value)
            assertNull(response.headers[HttpHeaders.ContentEncoding])
            assertEquals("events", response.bodyAsText())
            assertEquals(ContentType.Text.EventStream, response.contentType()?.withoutParameters())
        }
        client.get("/video").let { response ->
            assertEquals(200, response.status.value)
            assertNull(response.headers[HttpHeaders.ContentEncoding])
            assertEquals("video", response.bodyAsText())
            assertEquals(ContentType.Video.MPEG, response.contentType())
        }
        client.get("/multipart").let { response ->
            assertEquals(200, response.status.value)
            assertNull(response.headers[HttpHeaders.ContentEncoding])
            assertEquals(ContentType.MultiPart.FormData, response.contentType()?.withoutParameters())
        }
    }

    @Test
    fun testSubrouteInstall() = testApplication {
        routing {
            route("1") {
                install(Compression) {
                    deflate()
                }
                get { call.respond(textToCompress) }
            }
            get("2") { call.respond(textToCompress) }
        }

        handleAndAssert("/1", "*", "deflate", textToCompress)
        handleAndAssert("/2", "*", null, textToCompress)
    }

    @Test
    fun testResponseShouldBeSentAfterCompression() = testApplication {
        install(Compression)
        routing {
            get("/isSent") {
                call.respond(textToCompress)
                assertTrue(call.response.isSent)
            }
        }

        client.get("/isSent") {
            headers {
                append(HttpHeaders.AcceptEncoding, "gzip")
            }
        }
    }

    @Test
    fun basicZstdEncodeDecodeTest() = testApplication {
        Zstd(compressionLevel = 3).let { defaultCompressionLevelZstd ->
            val compressed = defaultCompressionLevelZstd.encode(ByteReadChannel(textToCompressAsBytes))
            val decompressed = defaultCompressionLevelZstd.decode(compressed)

            assertEquals(textToCompress, String(decompressed.toByteArray()))
        }

        Zstd(compressionLevel = 10).let { customCompressionLevelZstd ->
            val compressed = customCompressionLevelZstd.encode(ByteReadChannel(textToCompressAsBytes))
            val decompressed = customCompressionLevelZstd.decode(compressed)

            assertEquals(textToCompress, String(decompressed.toByteArray()))
        }
    }

    @Test
    fun testDecoding() = testApplication {
        install(Compression) {
            zstdStandard()
            maxEncodingChainLength = 5
        }
        routing {
            post("/identity") {
                val message = call.receiveText()
                assertNull(call.request.headers[HttpHeaders.ContentEncoding])
                assertEquals(listOf("identity"), call.request.appliedDecoders)

                call.respond(message)
            }
            post("/gzip") {
                val message = call.receiveText()

                assertNull(call.request.headers[HttpHeaders.ContentEncoding])
                assertEquals(listOf("gzip"), call.request.appliedDecoders)

                call.respond(message)
            }
            post("/deflate") {
                val message = call.receiveText()
                assertNull(call.request.headers[HttpHeaders.ContentEncoding])
                assertEquals(listOf("deflate"), call.request.appliedDecoders)
                call.respond(message)
            }
            post("/zstd") {
                val message = call.receiveText()
                assertNull(call.request.headers[HttpHeaders.ContentEncoding])
                assertEquals(listOf("zstd"), call.request.appliedDecoders)
                call.respond(message)
            }
            post("/multiple") {
                val message = call.receiveText()
                assertNull(call.request.headers[HttpHeaders.ContentEncoding])
                assertEquals(listOf("identity", "deflate", "gzip", "zstd"), call.request.appliedDecoders)
                call.respond(message)
            }
            post("/unknown") {
                assertEquals("unknown", call.request.headers[HttpHeaders.ContentEncoding])
                assertEquals(emptyList(), call.request.appliedDecoders)
                call.respond(call.receiveText())
            }
        }

        val responseIdentity = client.post("/identity") {
            setBody(Identity.encode(ByteReadChannel(textToCompressAsBytes)))
            header(HttpHeaders.ContentEncoding, "identity")
        }
        assertEquals(textToCompress, responseIdentity.bodyAsText())

        val responseGzip = client.post("/gzip") {
            setBody(GZip.encode(ByteReadChannel(textToCompressAsBytes)))
            header(HttpHeaders.ContentEncoding, "gzip")
        }
        assertEquals(textToCompress, responseGzip.bodyAsText())

        val responseDeflate = client.post("/deflate") {
            setBody(Deflate.encode(ByteReadChannel(textToCompressAsBytes)))
            header(HttpHeaders.ContentEncoding, "deflate")
        }
        assertEquals(textToCompress, responseDeflate.bodyAsText())

        val responseZstd = client.post("/zstd") {
            setBody(Zstd(compressionLevel = 3).encode(ByteReadChannel(textToCompressAsBytes)))
            header(HttpHeaders.ContentEncoding, "zstd")
        }
        assertEquals(textToCompress, responseZstd.bodyAsText())

        val responseMultiple = client.post("/multiple") {
            setBody(
                Identity.encode(
                    Deflate.encode(
                        GZip.encode(
                            Zstd(compressionLevel = 3).encode(
                                ByteReadChannel(
                                    textToCompressAsBytes
                                )
                            )
                        )
                    )
                )
            )
            header(HttpHeaders.ContentEncoding, "identity,deflate,gzip,zstd")
        }
        assertEquals(textToCompress, responseMultiple.bodyAsText())

        val responseUnknown = client.post("/unknown") {
            setBody("unknown")
            header(HttpHeaders.ContentEncoding, "unknown")
        }
        assertEquals("unknown", responseUnknown.bodyAsText())
    }

    @Test
    fun testSkipCompressionForSSEResponse() = testApplication {
        install(Compression) {
            deflate {
                minimumSize(1024)
            }
        }
        install(SSE)

        routing {
            sse {
                send("Hello")
            }
        }

        client.get {
            header(HttpHeaders.AcceptEncoding, "*")
        }.apply {
            assertNull(headers[HttpHeaders.ContentEncoding], "SSE response shouldn't be compressed")
        }
    }

    @Test
    fun testDisableDecoding() = testApplication {
        val compressed = GZip.encode(ByteReadChannel(textToCompressAsBytes)).readBuffer().readByteArray()

        install(Compression) {
            mode = CompressionConfig.Mode.CompressResponse
        }
        routing {
            post("/gzip") {
                assertEquals("gzip", call.request.headers[HttpHeaders.ContentEncoding])
                val body = call.receive<ByteArray>()
                assertContentEquals(compressed, body)
                call.respond(textToCompress)
            }
        }

        val response = client.post("/gzip") {
            setBody(compressed)
            header(HttpHeaders.ContentEncoding, "gzip")
            header(HttpHeaders.AcceptEncoding, "gzip")
        }
        assertContentEquals(compressed, response.body<ByteArray>())
    }

    @Test
    fun testDisableEncoding() = testApplication {
        val compressed = GZip.encode(ByteReadChannel(textToCompressAsBytes)).readBuffer().readByteArray()

        install(Compression) {
            mode = CompressionConfig.Mode.DecompressRequest
        }
        routing {
            post("/gzip") {
                val body = call.receive<ByteArray>()

                assertNull(call.request.headers[HttpHeaders.ContentEncoding])
                assertContentEquals(textToCompressAsBytes, body)

                call.respond(textToCompressAsBytes)
            }
        }

        val response = client.post("/gzip") {
            setBody(compressed)
            header(HttpHeaders.ContentEncoding, "gzip")
            header(HttpHeaders.AcceptEncoding, "gzip")
        }
        assertContentEquals(textToCompressAsBytes, response.body<ByteArray>())
    }

    @Test
    fun testDisableCallEncoding() = testApplication {
        val compressed = GZip.encode(ByteReadChannel(textToCompressAsBytes)).readBuffer().readByteArray()
        install(Compression)

        routing {
            post("/gzip") {
                call.suppressCompression()

                val body = call.receive<ByteArray>()

                assertEquals("gzip", call.request.appliedDecoders.first())
                assertNull(call.request.headers[HttpHeaders.ContentEncoding])
                assertContentEquals(textToCompressAsBytes, body)

                call.respond(textToCompressAsBytes)
            }
        }

        val response = client.post("/gzip") {
            setBody(compressed)
            header(HttpHeaders.ContentEncoding, "gzip")
            header(HttpHeaders.AcceptEncoding, "gzip")
        }
        assertContentEquals(textToCompressAsBytes, response.body<ByteArray>())
    }

    @Test
    fun testDisableCallDecoding() = testApplication {
        val compressed = GZip.encode(ByteReadChannel(textToCompressAsBytes)).readBuffer().readByteArray()

        install(Compression)
        routing {
            post("/gzip") {
                call.suppressDecompression()
                assertEquals("gzip", call.request.headers[HttpHeaders.ContentEncoding])
                val body = call.receive<ByteArray>()
                assertContentEquals(compressed, body)
                call.respond(textToCompress)
            }
        }

        val response = client.post("/gzip") {
            setBody(compressed)
            header(HttpHeaders.ContentEncoding, "gzip")
            header(HttpHeaders.AcceptEncoding, "gzip")
        }
        assertContentEquals(compressed, response.body<ByteArray>())
    }

    @Test
    fun `body should be decompressed by compression plugin before receiving as ByteArray`() = testApplication {
        application {
            install(Compression) {
                mode = CompressionConfig.Mode.DecompressRequest
                gzip()
            }

            routing {
                post("/") {
                    val body = call.receive<ByteArray>()
                    call.respond(body)
                }
            }
        }

        val expectedBody = "deadbeef".hexToByteArray()

        val responseBytes = client.post("/") {
            val compressedBody = GZip.encode(ByteReadChannel(expectedBody)).readBuffer().readByteArray()
            setBody(compressedBody)
            header(HttpHeaders.ContentEncoding, "gzip")
        }.bodyAsBytes()

        assertEquals(expectedBody.toHexString(), responseBytes.toHexString())
    }

    @Test
    fun `body should be decompressed by compression plugin before receiving as multipart`() = testApplication {
        application {
            install(Compression) {
                mode = CompressionConfig.Mode.DecompressRequest
                gzip()
            }

            routing {
                post("/multipart") {
                    call.respondText(
                        buildString {
                            appendLine("START")
                            call.receiveMultipart().forEachPart { partData ->
                                if (partData is PartData.FormItem) {
                                    appendLine("${partData.name}=${partData.value}")
                                }
                                partData.dispose()
                            }
                            appendLine("END")
                        }
                    )
                }
            }
        }
        val multipart = MultiPartFormDataContent(
            formData {
                append("test", "test")
            }
        )
        val channel = ByteChannel()

        val multipartBytes = coroutineScope {
            launch {
                multipart.writeTo(channel)
            }
            channel.toByteArray()
        }
        val responseText = client.post("/multipart") {
            val compressedBody = GZip.encode(ByteReadChannel(multipartBytes)).readBuffer().readByteArray()
            setBody(compressedBody)
            header(
                HttpHeaders.ContentType,
                ContentType.MultiPart.FormData.withParameter("boundary", multipart.boundary)
            )
            header(HttpHeaders.ContentEncoding, "gzip")
        }.bodyAsText()

        assertEquals("START\ntest=test\nEND\n", responseText)
    }

    @Test
    fun `body should be decompressed by compression plugin before receiving with content negotiation`() {
        testApplication {
            @Serializable
            data class JsonBody(val test: String)

            application {
                install(ContentNegotiation) {
                    json()
                }

                install(Compression) {
                    mode = CompressionConfig.Mode.DecompressRequest
                    gzip()
                }

                routing {
                    post("/json") {
                        val body = call.receive<JsonBody>()
                        call.respondText(body.test)
                    }
                }
            }
            val expectedText = "This is a test"
            val responseText = client.post("/json") {
                val compressedBody = GZip.encode(
                    ByteReadChannel("""{"test": "$expectedText"}""".toByteArray())
                ).readBuffer().readByteArray()
                setBody(compressedBody)
                header(HttpHeaders.ContentType, ContentType.Application.Json)
                header(HttpHeaders.ContentEncoding, "gzip")
            }.bodyAsText()
            assertEquals(expectedText, responseText)
        }
    }

    @Test
    fun testRejectTooLongContentEncodingChain() = testApplication {
        val compressed = GZip.encode(ByteReadChannel(textToCompressAsBytes)).readBuffer().readByteArray()

        install(Compression) {
            mode = CompressionConfig.Mode.DecompressRequest
            gzip()
            maxEncodingChainLength = 2
        }
        routing {
            post("/gzip") {
                call.respond(call.receive<ByteArray>())
            }
        }

        val response = client.post("/gzip") {
            setBody(compressed)
            // 6 encodings > limit of 2
            header(HttpHeaders.ContentEncoding, "gzip,gzip,gzip,gzip,gzip,gzip")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `corrupt compressed request body is a bad request`() = testApplication {
        install(ContentNegotiation) { json() }
        install(Compression) {
            mode = CompressionConfig.Mode.DecompressRequest
            zstdStandard()
        }
        routing {
            post("/text") { call.respondText(call.receiveText()) }
            post("/bytes") { call.respond(call.receive<ByteArray>()) }
            post("/channel") { call.respond(call.receiveChannel().toByteArray()) }
            post("/json") { call.respondText(call.receive<Map<String, String>>().toString()) }
        }

        val plain = """{"key":"${"value".repeat(100)}"}""".encodeToByteArray()
        val gzip = GZip.encode(ByteReadChannel(plain)).toByteArray()
        val corruptBodies = listOf(
            "gzip" to plain,
            "gzip" to gzip.copyOf(gzip.size / 2),
            "gzip" to gzip.copyOf().also { it[it.size - 8]++ }, // checksum
            "deflate" to plain,
            "zstd" to plain,
        )
        for (path in listOf("/text", "/bytes", "/channel", "/json")) {
            for ((index, body) in corruptBodies.withIndex()) {
                val response = client.post(path) {
                    setBody(body.second)
                    header(HttpHeaders.ContentType, ContentType.Application.Json)
                    header(HttpHeaders.ContentEncoding, body.first)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, "$path, body $index (${body.first})")
            }
        }
    }

    @Test
    fun `corrupt request body is a bad request when decoded size is limited`() = testApplication {
        install(Compression) {
            mode = CompressionConfig.Mode.DecompressRequest
            gzip()
            maxDecodedContentLength = 1024
        }
        routing {
            post("/") { call.respond(call.receive<ByteArray>()) }
        }

        suspend fun send(body: ByteArray) = client.post("/") {
            setBody(body)
            header(HttpHeaders.ContentEncoding, "gzip")
        }.status

        assertEquals(HttpStatusCode.BadRequest, send(textToCompressAsBytes))
        val tooLarge = GZip.encode(ByteReadChannel(textToCompressAsBytes)).toByteArray()
        assertEquals(HttpStatusCode.PayloadTooLarge, send(tooLarge))
    }

    @Test
    fun `failure of the encoded request body is not a bad request`() = testApplication {
        application {
            receivePipeline.intercept(ApplicationReceivePipeline.Before) {
                proceedWith(ByteChannel().apply { close(IOException("Connection reset")) })
            }
        }
        install(Compression) {
            mode = CompressionConfig.Mode.DecompressRequest
            gzip()
        }
        routing {
            post("/") { call.respond(call.receive<ByteArray>()) }
        }

        val response = client.post("/") {
            setBody(textToCompressAsBytes)
            header(HttpHeaders.ContentEncoding, "gzip")
        }
        assertEquals(HttpStatusCode.InternalServerError, response.status)
    }

    @Test
    fun `failure to read the encoded request body from a stream is not a bad request`() = testApplication {
        val failingStream = object : InputStream() {
            override fun read(): Int = throw IOException("Connection reset")
        }
        val gzip = GZip.encode(ByteReadChannel(textToCompressAsBytes)).toByteArray()
        application {
            receivePipeline.intercept(ApplicationReceivePipeline.Before) {
                val received = gzip.copyOf(context.request.headers["Received"]!!.toInt())
                proceedWith(SequenceInputStream(received.inputStream(), failingStream).toByteReadChannel())
            }
        }
        install(Compression) {
            mode = CompressionConfig.Mode.DecompressRequest
            gzip()
        }
        routing {
            post("/bytes") { call.respond(call.receive<ByteArray>()) }
            post("/channel") { call.respond(call.receiveChannel().toByteArray()) }
        }

        for (path in listOf("/bytes", "/channel")) {
            for (received in listOf(0, gzip.size / 2)) {
                val response = client.post(path) {
                    setBody(gzip)
                    header("Received", received)
                    header(HttpHeaders.ContentEncoding, "gzip")
                }
                assertEquals(HttpStatusCode.InternalServerError, response.status, "$path, $received bytes received")
            }
        }
    }

    @Test
    fun testRejectDecompressionBomb() = testApplication {
        // Build a small payload that decompresses to a much larger one ("zip bomb"-like).
        val bombPlain = ByteArray(1024 * 1024) // 1 MiB of zeros
        val bombCompressed = GZip.encode(ByteReadChannel(bombPlain)).readBuffer().readByteArray()

        install(Compression) {
            mode = CompressionConfig.Mode.DecompressRequest
            gzip()
            maxDecodedContentLength = 16 * 1024 // 16 KiB cap, far below 1 MiB
        }
        routing {
            post("/gzip") {
                runCatching { call.receive<ByteArray>() }
                    .onSuccess { call.respond(HttpStatusCode.OK) }
                    .onFailure { call.respond(HttpStatusCode.PayloadTooLarge) }
            }
        }

        val response = client.post("/gzip") {
            setBody(bombCompressed)
            header(HttpHeaders.ContentEncoding, "gzip")
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun testAllowDecodedContentBelowLimit() = testApplication {
        val compressed = GZip.encode(ByteReadChannel(textToCompressAsBytes)).readBuffer().readByteArray()

        install(Compression) {
            mode = CompressionConfig.Mode.DecompressRequest
            gzip()
            maxDecodedContentLength = textToCompressAsBytes.size.toLong() + 100
        }
        routing {
            post("/gzip") {
                val body = call.receive<ByteArray>()
                assertContentEquals(textToCompressAsBytes, body)
                call.respond(body)
            }
        }

        val response = client.post("/gzip") {
            setBody(compressed)
            header(HttpHeaders.ContentEncoding, "gzip")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertContentEquals(textToCompressAsBytes, response.body<ByteArray>())
    }

    private suspend fun ApplicationTestBuilder.handleAndAssert(
        url: String,
        acceptHeader: String?,
        expectedEncoding: String?,
        expectedContent: String,
        expectedVary: String? = null,
        expectCompressedContentLength: Boolean = true,
    ): HttpResponse {
        val response = client.get(url) {
            if (acceptHeader != null) {
                header(HttpHeaders.AcceptEncoding, acceptHeader)
            }
        }

        assertEquals(HttpStatusCode.OK, response.status)
        if (expectedEncoding != null) {
            assertEquals(expectedEncoding, response.headers[HttpHeaders.ContentEncoding])
            when (expectedEncoding) {
                "gzip" -> {
                    assertEquals(expectedContent, response.readGzip())
                    if (expectCompressedContentLength) {
                        assertNotNull(response.headers[HttpHeaders.ContentLength])
                    } else {
                        assertNull(response.headers[HttpHeaders.ContentLength])
                    }
                }

                "deflate" -> {
                    assertEquals(expectedContent, response.readDeflate())
                    if (expectCompressedContentLength) {
                        assertNotNull(response.headers[HttpHeaders.ContentLength])
                    } else {
                        assertNull(response.headers[HttpHeaders.ContentLength])
                    }
                }

                "zstd" -> {
                    assertEquals(expectedContent, response.readZstd())
                    if (expectCompressedContentLength) {
                        assertNotNull(response.headers[HttpHeaders.ContentLength])
                    } else {
                        assertNull(response.headers[HttpHeaders.ContentLength])
                    }
                }

                "identity" -> {
                    assertEquals(expectedContent, response.readIdentity())
                    assertNotNull(response.headers[HttpHeaders.ContentLength])
                }

                else -> fail("unknown encoding $expectedEncoding")
            }
        } else {
            assertNull(response.headers[HttpHeaders.ContentEncoding], "content shouldn't be compressed")
            assertEquals(expectedContent, response.bodyAsText())
            assertNotNull(response.headers[HttpHeaders.ContentLength])
        }

        expectedVary?.let {
            assertEquals(response.headers[HttpHeaders.Vary], expectedVary)
        }

        return response
    }

    private suspend fun HttpResponse.readIdentity() = bodyAsChannel().toInputStream().reader().readText()
    private suspend fun HttpResponse.readDeflate() =
        InflaterInputStream(bodyAsChannel().toInputStream(), Inflater(true)).reader().readText()

    private suspend fun HttpResponse.readGzip() = GZIPInputStream(bodyAsChannel().toInputStream()).reader().readText()
    private suspend fun HttpResponse.readZstd() = ZstdInputStream(bodyAsChannel().toInputStream()).reader().readText()
}
