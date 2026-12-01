/*
 * Copyright 2014-2019 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.plugins

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.autohead.*
import io.ktor.server.plugins.methodoverride.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import kotlin.test.*

class AutoHeadResponseTest {

    @Test
    fun testSimple() = testHeadApplication {
        routing {
            get("/") {
                call.response.header("M", "1")
                call.respond("Hello")
            }
        }

        client.get("/").let { call ->
            assertEquals(HttpStatusCode.OK, call.status)
            assertEquals("Hello", call.bodyAsText())
            assertEquals("1", call.headers["M"])
        }

        client.head("/").let { call ->
            assertEquals(HttpStatusCode.OK, call.status)
            assertEquals("", call.bodyAsText())
            assertEquals("1", call.headers["M"])
        }
    }

    @Test
    fun testTextContent() = testHeadApplication {
        routing {
            get("/") {
                call.respondText("Hello")
            }
        }

        client.get("/").let { call ->
            assertEquals(HttpStatusCode.OK, call.status)
            assertEquals("Hello", call.bodyAsText())
            assertEquals("text/plain; charset=UTF-8", call.headers[HttpHeaders.ContentType])
        }

        client.head("/").let { call ->
            assertEquals(HttpStatusCode.OK, call.status)
            assertEquals("", call.bodyAsText())
            assertEquals("text/plain; charset=UTF-8", call.headers[HttpHeaders.ContentType])
        }
    }

    @Test
    fun testCustomOutgoingContent() = testHeadApplication {
        routing {
            get("/") {
                call.respond(
                    object : OutgoingContent.ReadChannelContent() {
                        override fun readFrom() = ByteReadChannel("Hello".toByteArray())

                        override val headers: Headers
                            get() = Headers.build {
                                append("M", "2")
                            }
                    }
                )
            }
        }

        client.get("/").let { call ->
            assertEquals(HttpStatusCode.OK, call.status)
            assertEquals("Hello", call.bodyAsText())
            assertEquals("2", call.headers["M"])
            assertEquals("2", call.headers["m"])
        }

        client.head("/").let { call ->
            assertEquals(HttpStatusCode.OK, call.status)
            assertEquals("", call.bodyAsText())
            assertEquals("2", call.headers["M"])
            assertEquals("2", call.headers["m"])
        }
    }

    @Test
    fun testWithStatusPages() = testHeadApplication {
        install(StatusPages) {
            exception<IllegalStateException> { call, code ->
                call.respondText("ISE: ${code.message}", status = HttpStatusCode.InternalServerError)
            }
            status(HttpStatusCode.NotFound) { call, _ ->
                call.respondText(
                    "Not found",
                    status = HttpStatusCode.NotFound
                )
            }
        }

        routing {
            get("/page1") {
                call.respondText("page1 OK")
            }
            get("/page2") {
                throw IllegalStateException("page2 failed")
            }
        }

        // ensure with GET
        client.get("/page1").let { call ->
            assertEquals("page1 OK", call.bodyAsText())
        }

        client.get("/page2").let { call ->
            assertEquals(500, call.status.value)
            assertEquals("ISE: page2 failed", call.bodyAsText())
        }

        client.get("/page3").let { call ->
            assertEquals(404, call.status.value)
            assertEquals("Not found", call.bodyAsText())
        }

        // test HEAD itself
        client.head("/page1").let { call ->
            assertEquals("page1 OK".length.toString(), call.headers[HttpHeaders.ContentLength])
            assertEquals("", call.bodyAsText())
        }

        client.head("/page2").let { call ->
            assertEquals(500, call.status.value)
            assertEquals("ISE: page2 failed".length.toString(), call.headers[HttpHeaders.ContentLength])
            assertEquals("", call.bodyAsText())
        }

        client.head("/page3").let { call ->
            assertEquals(404, call.status.value)
            assertEquals("Not found".length.toString(), call.headers[HttpHeaders.ContentLength])
            assertEquals("", call.bodyAsText())
        }
    }

    @Test
    fun testDisposesContent() = testApplication {
        val channel = ByteChannel()

        install(AutoHeadResponse)
        routing {
            get("/test") {
                call.respond(channel)
            }
        }
        val response = client.head("test")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(channel.isClosedForRead)
        assertTrue(channel.isClosedForWrite)
    }

    @Test
    fun `explicit head route is used when AutoHeadResponse is installed`() = testHeadApplication {
        routing {
            route("/api") {
                head("/v1") {
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        client.head("/api/v1").let { response ->
            assertEquals(HttpStatusCode.NoContent, response.status)
        }
    }

    @Test
    fun `explicit head route takes precedence over get route`() = testHeadApplication {
        routing {
            get("/") {
                call.response.header("X-Handler", "get")
                call.respondText("Hello")
            }
            head("/") {
                call.response.header("X-Handler", "head")
                call.respond(HttpStatusCode.OK)
            }
            get("/only-get") {
                call.response.header("X-Handler", "get")
                call.respondText("Hello")
            }
        }

        client.head("/").let { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("head", response.headers["X-Handler"])
        }
        client.get("/").let { response ->
            assertEquals("get", response.headers["X-Handler"])
            assertEquals("Hello", response.bodyAsText())
        }
        client.head("/only-get").let { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("get", response.headers["X-Handler"])
            assertEquals("", response.bodyAsText())
        }
    }

    @Test
    fun `explicit head route takes precedence over get route on a static path`() = testHeadApplication {
        routing {
            get("/resource") {
                call.response.header("X-Handler", "get")
                call.respondText("Hello")
            }
            head("/resource") {
                call.response.header("X-Handler", "head")
                call.respond(HttpStatusCode.OK)
            }
        }

        client.head("/resource").let { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("head", response.headers["X-Handler"])
        }
        client.get("/resource").let { response ->
            assertEquals("get", response.headers["X-Handler"])
        }
    }

    @Test
    fun `head request keeps get route priority over method-agnostic routes`() = testHeadApplication {
        routing {
            method(HttpMethod.Get) {
                route("/resource") {
                    handle {
                        call.response.header("X-Handler", "get")
                        call.respondText("Hello")
                    }
                }
            }
            route("/resource") {
                handle {
                    call.response.header("X-Handler", "fallback")
                    call.respondText("Fallback")
                }
            }
        }

        client.get("/resource").let { response ->
            assertEquals("get", response.headers["X-Handler"])
        }
        client.head("/resource").let { response ->
            assertEquals("get", response.headers["X-Handler"])
        }
    }

    @Test
    fun `explicit head route selects nested routes as for a plain head request`() = testHeadApplication {
        routing {
            route("/resource", HttpMethod.Head) {
                handle {
                    call.response.header("X-Handler", "default")
                    call.respond(HttpStatusCode.OK)
                }
                param("mode") {
                    handle {
                        call.response.header("X-Handler", "mode")
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }
        }

        client.head("/resource?mode=x").let { response ->
            assertEquals("mode", response.headers["X-Handler"])
        }
        client.head("/resource").let { response ->
            assertEquals("default", response.headers["X-Handler"])
        }
    }

    @Test
    fun `head request falls back to get route when explicit head route does not match`() = testHeadApplication {
        routing {
            route("/resource", HttpMethod.Head) {
                param("id") {
                    handle {
                        call.response.header("X-Handler", "head")
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }
            get("/resource") {
                call.response.header("X-Handler", "get")
                call.respondText("Hello")
            }
        }

        client.head("/resource?id=1").let { response ->
            assertEquals("head", response.headers["X-Handler"])
        }
        client.head("/resource").let { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("get", response.headers["X-Handler"])
        }
    }

    @Test
    fun `head request without explicit head routes fails as get request`() = testHeadApplication {
        routing {
            route("/resource") {
                contentType(ContentType.Application.Json) {
                    get {
                        call.respondText("Hello")
                    }
                }
            }
            route("/resource") {
                param("a") {
                    param("b") {
                        handle {
                            call.respondText("Generic")
                        }
                    }
                }
            }
        }

        val getStatus = client.get("/resource?a=1") {
            contentType(ContentType.Text.Plain)
        }.status
        val headStatus = client.head("/resource?a=1") {
            contentType(ContentType.Text.Plain)
        }.status
        assertTrue(!getStatus.isSuccess())
        assertEquals(getStatus, headStatus)
    }

    @Test
    fun `explicit method override is respected`() = testHeadApplication {
        install(XHttpMethodOverride)
        routing {
            get("/resource") {
                call.response.header("X-Handler", "get")
                call.respondText("Hello")
            }
            head("/resource") {
                call.response.header("X-Handler", "head")
                call.respond(HttpStatusCode.OK)
            }
        }

        client.head("/resource") {
            header(HttpHeaders.XHttpMethodOverride, "GET")
        }.let { response ->
            assertEquals("get", response.headers["X-Handler"])
        }
    }

    @Test
    fun `explicit head route is resolved after other plugins prepare the call`() = testHeadApplication {
        install(IgnoreTrailingSlash)
        routing {
            get("/resource") {
                call.response.header("X-Handler", "get")
                call.respondText("Hello")
            }
            head("/resource") {
                call.response.header("X-Handler", "head")
                call.respond(HttpStatusCode.OK)
            }
            head("/head-only") {
                call.respond(HttpStatusCode.NoContent)
            }
        }

        client.head("/resource/").let { response ->
            assertEquals("head", response.headers["X-Handler"])
        }
        client.head("/head-only/").let { response ->
            assertEquals(HttpStatusCode.NoContent, response.status)
        }
    }

    @Test
    fun `method changes made by plugins installed later are preserved`() = testHeadApplication {
        install(
            createApplicationPlugin("RewriteToPost") {
                onCall { call ->
                    if (call.request.headers["X-Rewrite"] != null) {
                        call.mutableOriginConnectionPoint.method = HttpMethod.Post
                    }
                }
            }
        )
        routing {
            post("/resource") {
                call.response.header("X-Handler", "post")
                call.respond(HttpStatusCode.OK)
            }
            head("/other") {
                call.respond(HttpStatusCode.OK)
            }
        }

        client.head("/resource") {
            header("X-Rewrite", "true")
        }.let { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("post", response.headers["X-Handler"])
        }
    }

    private fun testHeadApplication(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        install(AutoHeadResponse)
        block()
    }
}
