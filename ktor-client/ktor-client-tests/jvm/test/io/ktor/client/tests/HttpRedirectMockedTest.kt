/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.tests

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.cookies.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.test.base.*
import io.ktor.http.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail

class HttpRedirectMockedTest {
    @Test
    fun testRelativeRedirect() = testWithEngine(MockEngine) {
        config {
            server { "child" }
        }

        test { client ->
            client.get("http://localhost/path").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/child", response.request.url.fullPath)
            }

            client.get("http://localhost/path/").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/path/child", response.request.url.fullPath)
            }
        }
    }

    @Test
    fun `relative redirect removes dot segments`() = testWithEngine(MockEngine) {
        config {
            server { request ->
                when (request.url.fullPath) {
                    "/a/b/parent" -> "../child"
                    "/a/b/current" -> "./child"
                    else -> "../../../../child"
                }
            }
        }

        test { client ->
            client.get("http://localhost/a/b/parent").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/a/child", response.request.url.fullPath)
            }

            client.get("http://localhost/a/b/current").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/a/b/child", response.request.url.fullPath)
            }

            client.get("http://localhost/a/b/above-root").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/child", response.request.url.fullPath)
            }
        }
    }

    @Test
    fun `query-only redirect keeps the request path`() = testWithEngine(MockEngine) {
        config {
            server { "?child" }
        }

        test { client ->
            client.get("http://localhost/a/../b?old").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/a/../b?child", response.request.url.fullPath)
            }
        }
    }

    @Test
    fun `relative redirect removes dot segments from a path built with segments`() = testWithEngine(MockEngine) {
        config {
            server { "../child" }
        }

        test { client ->
            client.get {
                url {
                    protocol = URLProtocol.HTTP
                    host = "localhost"
                    path("a", "parent")
                }
            }.let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/child", response.request.url.fullPath)
            }
        }
    }

    @Test
    fun `relative redirect keeps empty segments after the root of a path built with segments`() =
        testWithEngine(MockEngine) {
            config {
                server { "..//child" }
            }

            test { client ->
                client.get {
                    url {
                        protocol = URLProtocol.HTTP
                        host = "localhost"
                        path("a", "parent")
                    }
                }.let { response ->
                    assertEquals("OK", response.bodyAsText())
                    assertEquals("//child", response.request.url.fullPath)
                }
            }
        }

    @Test
    fun testAbsoluteRedirect() = testWithEngine(MockEngine) {
        config {
            server { "/child" }
        }

        test { client ->
            client.get("http://localhost/path").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/child", response.request.url.fullPath)
            }

            client.get("http://localhost/path/").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/child", response.request.url.fullPath)
            }
        }
    }

    @Test
    fun testHostRedirect() = testWithEngine(MockEngine) {
        config {
            server { "http://localhost2/child" }
        }

        test { client ->
            client.get("http://localhost/path").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/child", response.request.url.fullPath)
                assertEquals("localhost2", response.request.url.host)
            }
        }
    }

    @Test
    fun testHttpsRedirect() = testWithEngine(MockEngine) {
        config {
            server { "https://localhost2/child" }
        }

        test { client ->
            client.get("http://localhost/path").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/child", response.request.url.fullPath)
                assertEquals("localhost2", response.request.url.host)
                assertEquals("https", response.request.url.protocol.name)
            }
        }
    }

    @Test
    fun testHttpsRedirectFromHttps() = testWithEngine(MockEngine) {
        config {
            server { "https://localhost2/child" }
        }

        test { client ->
            client.get("https://localhost/path").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/child", response.request.url.fullPath)
                assertEquals("localhost2", response.request.url.host)
                assertEquals("https", response.request.url.protocol.name)
            }
        }
    }

    @Test
    fun testHttpRedirectFromHttps() = testWithEngine(MockEngine) {
        config {
            expectSuccess = true
            server { "http://localhost2/child" }
        }

        test { client ->
            assertFailsWith<RedirectResponseException> {
                client.get("https://localhost/path").body<String>()
            }
        }
    }

    @Test
    fun testHttpRedirectFromHttpsDowngradeAllowed() = testWithEngine(MockEngine) {
        config {
            server { "http://localhost2/child" }
            install(HttpRedirect) {
                allowHttpsDowngrade = true
            }
        }

        test { client ->
            client.get("https://localhost/path").let { response ->
                assertEquals("OK", response.bodyAsText())
                assertEquals("/child", response.request.url.fullPath)
                assertEquals("localhost2", response.request.url.host)
                assertEquals("http", response.request.url.protocol.name)
            }
        }
    }

    @Test
    fun testAuthHeaderResend() = testWithEngine(MockEngine) {
        config {
            server {
                when (it.url.parameters["i"]) {
                    "1" -> "http://localhost/child"
                    "2" -> "http://localhost:80/child"
                    "3" -> "http://localhost:443/child"
                    "4" -> "https://localhost/child"
                    "5" -> "http://otherhost/child"
                    else -> fail()
                }
            }
        }

        test { client ->
            suspend fun run(url: String, block: suspend (HttpResponse) -> Unit) {
                block(
                    client.get(url) {
                        header(HttpHeaders.Authorization, "aab")
                        header(HttpHeaders.ProxyAuthorization, "aab")
                    }
                )
            }

            val results = HashMap<String, String>()
            val proxyResults = HashMap<String, String>()

            repeat(5) {
                val number = it + 1
                run("http://localhost/path?i=$number") { response ->
                    assertEquals("OK", response.bodyAsText())
                    results[number.toString()] = response.headers["_auth"]!!
                    proxyResults[number.toString()] = response.headers["_proxy_auth"]!!
                }
            }

            assertEquals("aab", results["1"])
            assertEquals("aab", results["2"])
            assertEquals("", results["3"])
            assertEquals("aab", results["4"])
            assertEquals("", results["5"])
            assertEquals(results, proxyResults)
        }
    }

    @Test
    fun `cookie header is removed on cross-authority redirect`() = testWithEngine(MockEngine) {
        config {
            server {
                when (it.url.parameters["i"]) {
                    "1" -> "http://localhost/child"
                    "2" -> "http://localhost:80/child"
                    "3" -> "http://localhost:443/child"
                    "4" -> "https://localhost/child"
                    "5" -> "http://otherhost/child"
                    else -> fail()
                }
            }
        }

        test { client ->
            val results = HashMap<String, String>()

            repeat(5) {
                val number = it + 1
                val response = client.get("http://localhost/path?i=$number") { cookie("session", "secret") }
                assertEquals("OK", response.bodyAsText())
                results[number.toString()] = response.headers["_cookie"]!!
            }

            assertEquals("session=secret", results["1"])
            assertEquals("session=secret", results["2"])
            assertEquals("", results["3"])
            assertEquals("session=secret", results["4"])
            assertEquals("", results["5"])
        }
    }

    @Test
    fun `credential headers are kept when a request without a host is redirected to the same origin`() =
        testWithEngine(MockEngine) {
            config {
                server {
                    when (it.url.parameters["i"]) {
                        "1" -> "/child"
                        "2" -> "http://localhost/child"
                        "3" -> "http://localhost:80/child"
                        "4" -> "//localhost/child"
                        "5" -> "http://localhost:8080/child"
                        "6" -> "http://otherhost/child"
                        else -> fail()
                    }
                }
            }

            test { client ->
                val results = List(6) { index ->
                    val response = client.get("/path?i=${index + 1}") {
                        header(HttpHeaders.Authorization, "aab")
                        header(HttpHeaders.ProxyAuthorization, "aab")
                        cookie("session", "secret")
                    }
                    assertEquals("OK", response.bodyAsText())
                    listOf("_auth", "_proxy_auth", "_cookie").map { response.headers[it] }
                }

                val kept = listOf("aab", "aab", "session=secret")
                val removed = listOf("", "", "")
                assertEquals(listOf(kept, kept, kept, kept, removed, removed), results)
            }
        }

    @Test
    fun `HttpCookies still sends stored cookies for the redirect target`() = testWithEngine(MockEngine) {
        config {
            server { "http://otherhost/child" }
            install(HttpCookies) {
                default {
                    addCookie("http://otherhost", Cookie("target", "ok"))
                }
            }
        }

        test { client ->
            val response = client.get("http://localhost/path") { cookie("session", "secret") }
            assertEquals("OK", response.bodyAsText())
            assertEquals("target=ok", response.headers["_cookie"])
        }
    }

    @Test
    fun testProhibitedRedirectHttpMethodCheck() = testWithEngine(MockEngine) {
        config {
            expectSuccess = true
            server {
                "http://localhost/child"
            }
        }

        test { client ->
            assertEquals("OK", client.get("http://localhost/path").bodyAsText())

            assertFailsWith<RedirectResponseException> {
                assertEquals("OK", client.post("http://localhost/path").bodyAsText())
            }
        }
    }

    @Test
    fun testAllowedRedirectHttpMethodCheck() = testWithEngine(MockEngine) {
        config {
            server {
                "http://localhost/child"
            }
            install(HttpRedirect) {
                checkHttpMethod = false
            }
        }

        test { client ->
            client.get("http://localhost/path").let { response ->
                assertEquals("OK", response.bodyAsText())
            }

            client.post("http://localhost/path").let { response ->
                assertEquals("OK", response.bodyAsText())
            }
        }
    }

    private fun HttpClientConfig<MockEngineConfig>.server(block: (HttpRequestData) -> String) {
        engine {
            addHandler { request ->
                if (request.url.fullPath.endsWith("child")) {
                    respond(
                        "OK",
                        HttpStatusCode.OK,
                        headers = Headers.build {
                            append("_auth", request.headers[HttpHeaders.Authorization] ?: "")
                            append("_proxy_auth", request.headers[HttpHeaders.ProxyAuthorization] ?: "")
                            append("_cookie", request.headers[HttpHeaders.Cookie] ?: "")
                        }
                    )
                } else {
                    respond(
                        "redirect",
                        HttpStatusCode.PermanentRedirect,
                        headers = Headers.build {
                            append(HttpHeaders.Location, block(request))
                            append("_auth", request.headers[HttpHeaders.Authorization] ?: "")
                        }
                    )
                }
            }
        }
    }
}
