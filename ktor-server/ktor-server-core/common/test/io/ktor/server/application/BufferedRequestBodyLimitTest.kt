/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.application

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalKtorApi::class, InternalAPI::class)
class BufferedRequestBodyLimitTest {
    @Test
    fun `buffered receives wait while every permit is held`() = testApplication {
        environment {
            config = MapApplicationConfig("ktor.deployment.maxConcurrentBufferedReceives" to "1")
        }
        val permitHeld = CompletableDeferred<Unit>()
        val releasePermit = CompletableDeferred<Unit>()
        routing {
            post("/hold") {
                call.withBufferedReceivePermit {
                    permitHeld.complete(Unit)
                    releasePermit.await()
                }
                call.respondText("released")
            }
            post("/receive") {
                call.respondText(call.receive<String>())
            }
        }

        coroutineScope {
            val holder = async { client.post("/hold") }
            permitHeld.await()
            val waiting = async { client.post("/receive") { setBody("body") } }
            delay(200.milliseconds)
            assertFalse(waiting.isCompleted)

            releasePermit.complete(Unit)

            assertEquals("body", waiting.await().bodyAsText())
            assertEquals("released", holder.await().bodyAsText())
        }
    }

    @Test
    fun `zero disables the concurrent buffered receive limit`() = testApplication {
        environment {
            config = MapApplicationConfig("ktor.deployment.maxConcurrentBufferedReceives" to "0")
        }
        val permitHeld = CompletableDeferred<Unit>()
        val releasePermit = CompletableDeferred<Unit>()
        routing {
            post("/hold") {
                call.withBufferedReceivePermit {
                    permitHeld.complete(Unit)
                    releasePermit.await()
                }
                call.respondText("released")
            }
            post("/receive") {
                call.respondText(call.receive<String>())
            }
        }

        coroutineScope {
            val holder = async { client.post("/hold") }
            permitHeld.await()
            val response = withTimeout(10.seconds) { client.post("/receive") { setBody("body") } }
            releasePermit.complete(Unit)

            assertEquals("body", response.bodyAsText())
            assertEquals("released", holder.await().bodyAsText())
        }
    }

    @Test
    fun `byte array receive rejects bodies above the configured limit`() = testApplication {
        routing {
            post("/") {
                call.maxBufferedRequestBodySize = 4
                call.respondText(call.receive<ByteArray>().decodeToString())
            }
        }

        val response = client.post("/") {
            setBody("12345")
        }

        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun `string receive rejects bodies above the configured limit`() = testApplication {
        routing {
            post("/") {
                call.maxBufferedRequestBodySize = 4
                call.respondText(call.receive<String>())
            }
        }

        val response = client.post("/") {
            setBody("12345")
        }

        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun `form parameters reject bodies above the configured limit`() = testApplication {
        routing {
            post("/") {
                call.maxBufferedRequestBodySize = 4
                call.respondText(call.receiveParameters().toString())
            }
        }

        val response = client.post("/") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("name=value")
        }

        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun `declared content length above the limit is rejected before the body is read`() = testApplication {
        routing {
            post("/") {
                call.maxBufferedRequestBodySize = 4
                call.respondText(call.receive<ByteArray>().decodeToString())
            }
        }

        val response = withTimeout(10.seconds) {
            client.post("/") {
                setBody(NeverEndingBody(contentLength = 1024 * 1024))
            }
        }

        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun `streaming receive remains unlimited`() = testApplication {
        routing {
            post("/") {
                call.maxBufferedRequestBodySize = 4
                val requestBody = call.receiveChannel().toByteArray()
                call.respondText(requestBody.decodeToString())
            }
        }

        val response = client.post("/") {
            setBody("12345")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("12345", response.bodyAsText())
    }

    @Test
    fun `multipart receive rejects part counts above the configured limit`() = testApplication {
        val boundary = "request-boundary"
        val body = multipartBody(boundary, partCount = 2)
        environment {
            config = MapApplicationConfig("ktor.deployment.maxPartCount" to "1")
        }
        routing {
            post("/") {
                call.receiveMultipart().forEachPart { it.release() }
                call.respondText("accepted")
            }
        }

        val response = client.post("/") {
            contentType(ContentType.MultiPart.FormData.withParameter("boundary", boundary))
            setBody(body)
        }

        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun `zero disables the multipart part count limit`() = testApplication {
        val boundary = "request-boundary"
        val body = multipartBody(boundary, partCount = 2)
        environment {
            config = MapApplicationConfig("ktor.deployment.maxPartCount" to "0")
        }
        routing {
            post("/") {
                call.receiveMultipart().forEachPart { it.release() }
                call.respondText("accepted")
            }
        }

        val response = client.post("/") {
            contentType(ContentType.MultiPart.FormData.withParameter("boundary", boundary))
            setBody(body)
        }

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `default multipart part count limit rejects two thousand parts`() = testApplication {
        val boundary = "request-boundary"
        val body = multipartBody(boundary, partCount = 2_000)
        routing {
            post("/") {
                call.receiveMultipart().forEachPart { it.release() }
                call.respondText("accepted")
            }
        }

        val response = client.post("/") {
            contentType(ContentType.MultiPart.FormData.withParameter("boundary", boundary))
            setBody(body)
        }

        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun `zero disables the buffered body limit`() = testApplication {
        routing {
            post("/") {
                call.maxBufferedRequestBodySize = 0
                call.respondText(call.receive<ByteArray>().decodeToString())
            }
        }

        val response = client.post("/") {
            setBody("12345")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("12345", response.bodyAsText())
    }

    @Test
    fun `default buffered body limit is fifty mebibytes`() = testApplication {
        routing {
            get("/") {
                call.respondText(call.maxBufferedRequestBodySize.toString())
            }
        }

        val response = client.get("/")

        assertEquals("52428800", response.bodyAsText())
    }

    private class NeverEndingBody(override val contentLength: Long) : OutgoingContent.ReadChannelContent() {
        override fun readFrom(): ByteReadChannel = ByteChannel()
    }

    private fun multipartBody(boundary: String, partCount: Int): String = buildString {
        repeat(partCount) { index ->
            append("--$boundary\r\n")
            append("Content-Disposition: form-data; name=\"field$index\"\r\n\r\n")
            append("value$index\r\n")
        }
        append("--$boundary--\r\n")
    }
}
