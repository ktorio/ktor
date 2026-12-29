/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package test.server.tests

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.plugins.cachingheaders.*
import io.ktor.server.plugins.conditionalheaders.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.*
import io.ktor.util.date.*
import io.ktor.utils.io.*
import java.util.concurrent.atomic.AtomicInteger

internal val counter = AtomicInteger(0)

/**
 * Registers test routes under `/cache` that exercise caching and conditional header behaviors.
 *
 * Installs the `CachingHeaders` and `ConditionalHeaders` plugins and declares endpoints used in tests:
 * handlers for various `Cache-Control` directives, `Expires`, `ETag`, `Last-Modified`, and `Vary`
 * header scenarios, including endpoints that return 304 Not Modified responses and case-sensitive
 * vary-header behaviors.
 */
internal fun Application.cacheTestServer() {
    routing {
        route("/cache") {
            install(CachingHeaders)
            install(ConditionalHeaders)

            get("/no-cache") {
                val value = counter.incrementAndGet()
                call.response.cacheControl(CacheControl.NoCache(null))
                call.respondText("$value")
            }
            get("/no-store") {
                val value = counter.incrementAndGet()
                call.response.cacheControl(CacheControl.NoStore(null))
                call.respondText("$value")
            }
            get("/max-age") {
                val value = counter.incrementAndGet()
                val maxAgeSeconds = call.request.queryParameters["max-age"]?.toIntOrNull() ?: 2
                call.response.cacheControl(CacheControl.MaxAge(maxAgeSeconds))
                call.respondText("$value")
            }
            get("/expires") {
                // note: we don't add X-Expires to Vary intentionally
                val value = counter.incrementAndGet()
                call.response.header(HttpHeaders.Expires, call.request.headers["X-Expires"] ?: "?")
                call.respondText("$value")
            }

            /**
             * Return same etag for the first 2 responses.
             */
            get("/etag") {
                val maxAge = call.request.queryParameters["max-age"]?.toIntOrNull()
                val current = counter.incrementAndGet()
                if (maxAge != null) call.response.cacheControl(CacheControl.MaxAge(maxAge))
                call.response.etag("0")
                call.respondText(current.toString())
            }

            get("/etag-304") {
                if (call.request.header("If-None-Match") == "My-ETAG") {
                    call.response.header("Etag", "My-ETAG")
                    call.response.header("Vary", "Origin, Accept-Encoding")
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }

                call.response.header("Etag", "My-ETAG")
                call.response.header("Vary", "Origin, Accept-Encoding")
                call.respondText(contentType = ContentType.Application.Json) { "{}" }
            }

            get("/gzip-etag-304") {
                call.response.header(HttpHeaders.ETag, "gzip-etag")
                call.response.header(HttpHeaders.ContentEncoding, "gzip")
                if (call.request.header(HttpHeaders.IfNoneMatch) == "gzip-etag") {
                    call.response.cacheControl(CacheControl.MaxAge(60))
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }

                call.response.cacheControl(CacheControl.MaxAge(0))
                call.respondBytes(GZipEncoder.encode(ByteReadChannel("Compressed response!")).toByteArray())
            }

            get("/last-modified") {
                val current = counter.incrementAndGet()
                val response = TextContent("$current", ContentType.Text.Plain)
                response.versions += LastModifiedVersion(GMTDate.START)

                call.respond(response)
            }

            get("/vary") {
                val current = counter.incrementAndGet()
                val response = TextContent("$current", ContentType.Text.Plain).apply {
                    caching = CachingOptions(CacheControl.MaxAge(60))
                }
                response.versions += LastModifiedVersion(GMTDate.START)

                call.response.header(HttpHeaders.Vary, HttpHeaders.ContentLanguage)
                call.respond(response)
            }

            get("/vary-stale") {
                val current = counter.incrementAndGet()
                val response = TextContent("$current", ContentType.Text.Plain).apply {
                    caching = CachingOptions(CacheControl.MaxAge(0))
                }
                response.versions += LastModifiedVersion(GMTDate.START)

                call.response.header(HttpHeaders.Vary, HttpHeaders.ContentLanguage)
                call.respond(response)
            }

            get("/public") {
                call.response.cacheControl(CacheControl.MaxAge(60))
                call.respondText("public")
            }
            get("/private") {
                call.response.cacheControl(CacheControl.MaxAge(60, visibility = CacheControl.Visibility.Private))
                call.respondText("private")
            }
            get("/cache_${"a".repeat(3000)}") {
                call.respondText { "abc" }
            }
            get("/set-max-age") {
                call.response.header(HttpHeaders.CacheControl, "max-age=${Long.MAX_VALUE}000")
                call.respond(HttpStatusCode.OK)
            }
            get("/invalid-max-age") {
                call.response.header(HttpHeaders.CacheControl, "max-age: 120")
                call.respond(HttpStatusCode.OK)
            }
            get("/different-vary") {
                if (call.request.headers.contains("200")) {
                    call.response.header("Vary", "X-Requested-With, Accept-Encoding")
                    call.respondText { "Ok" }
                } else {
                    call.response.header("Vary", "X-Requested-With")
                    call.respond(HttpStatusCode.NotModified)
                }
            }
            get("/vary-header") {
                call.response.header("Vary", "Accept")
                call.respondText { "OK" }
            }

            get("/vary-header-case-sensitive") {
                when (call.request.headers["Count"]?.toIntOrNull() ?: 0) {
                    1 -> {
                        call.response.header(HttpHeaders.CacheControl, "max-age=0")
                        call.response.header(HttpHeaders.Vary, "Accept-Language")
                        call.respond("1")
                    }

                    2 -> {
                        call.response.header(HttpHeaders.CacheControl, "max-age=0")
                        call.response.header(HttpHeaders.Vary, "accept-language")
                        call.respond("2")
                    }

                    else -> error("Should not be invoked")
                }
            }

            get("/vary-header-not-modified") {
                call.response.header(HttpHeaders.Vary, HttpHeaders.AcceptLanguage)
                call.respond(HttpStatusCode.NotModified)
            }
        }
    }
}