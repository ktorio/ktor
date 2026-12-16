/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.ratelimit

import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.ratelimit.RateLimitName
import io.ktor.ratelimit.RateLimitRejectedException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class RateLimitTest {
    @Test
    fun `requests select a provider and override its wait time`() = runTest {
        val client = HttpClient(MockEngine) {
            install(RateLimit)
            engine {
                addHandler { respondOk() }
            }
        }

        client.use {
            val reports = client.rateLimit(name = "reports") { rateLimiter(limit = 1, refillPeriod = 1.minutes) }
            val downloads = client.rateLimit { rateLimiter(limit = 1, refillPeriod = 1.minutes) }
            assertEquals(RateLimitName("reports"), reports.name)
            assertEquals(RateLimitName("client-rate-limit-1"), downloads.name)
            assertFailsWith<IllegalArgumentException> {
                client.rateLimit(name = "reports") { rateLimiter(limit = 1, refillPeriod = 1.minutes) }
            }

            assertEquals(HttpStatusCode.OK, client.get("https://example.com/reports") { reports {} }.status)
            val failure = assertFailsWith<RateLimitRejectedException> {
                client.get("https://example.com/exports") {
                    reports { maxWaitTime = Duration.ZERO }
                    reports {}
                }
            }
            assertEquals(Duration.ZERO, failure.maxWaitTime)
            assertEquals(reports.name, failure.providerName)
            assertEquals(HttpStatusCode.OK, client.get("https://example.com/downloads") { downloads {} }.status)
        }
    }

    @Test
    fun `a request can override the global provider wait time`() = runTest {
        val timeSource = TestTimeSource()
        val defaultWait = 1.seconds
        HttpClient(MockEngine) {
            install(RateLimit) {
                global {
                    rateLimiter(limit = 1, refillPeriod = 1.minutes, timeSource = timeSource)
                    maxWaitTime = defaultWait
                }
            }
            engine {
                addHandler { respondOk() }
            }
        }.use { client ->
            val url = "https://example.com/reports"
            val first = client.get(url) { global { maxWaitTime = Duration.ZERO } }
            assertEquals(HttpStatusCode.OK, first.status)

            val overridden = assertFailsWith<RateLimitRejectedException> {
                client.get(url) {
                    global { maxWaitTime = Duration.ZERO }
                    global {}
                }
            }
            assertEquals(Duration.ZERO, overridden.maxWaitTime)
            assertEquals(RateLimitName.global, overridden.providerName)

            val withoutOverride = assertFailsWith<RateLimitRejectedException> { client.get(url) }
            assertEquals(defaultWait, withoutOverride.maxWaitTime)

            val reset = assertFailsWith<RateLimitRejectedException> {
                client.get(url) {
                    global { maxWaitTime = Duration.ZERO }
                    global { maxWaitTime = null }
                }
            }
            assertEquals(defaultWait, reset.maxWaitTime)
        }
    }

    @Test
    fun `creating or using a provider requires the rate limit plugin`() = runTest {
        var requestsSent = 0
        HttpClient(MockEngine) {
            engine {
                addHandler {
                    requestsSent++
                    respondOk()
                }
            }
        }.use { client ->
            val url = "https://example.com/reports"
            val creationError = assertFailsWith<IllegalStateException> {
                client.rateLimit { rateLimiter(limit = 1, refillPeriod = 1.minutes) }
            }

            client.config { install(RateLimit) }.use { owner ->
                val reports = owner.rateLimit { rateLimiter(limit = 1, refillPeriod = 1.minutes) }
                val sendError = assertFailsWith<IllegalStateException> {
                    client.get(url) { reports {} }
                }
                assertEquals(creationError.message, sendError.message)
                assertEquals(0, requestsSent)
            }

            assertEquals(HttpStatusCode.OK, client.get(url).status)
        }
    }

    @Test
    fun `a provider can only be used by the client that created it`() = runTest {
        HttpClient(MockEngine) {
            install(RateLimit)
            engine {
                addHandler { respondOk() }
            }
        }.use { client ->
            val reports = client.rateLimit { rateLimiter(limit = 1, refillPeriod = 1.minutes) }

            client.config {}.use { other ->
                assertFailsWith<IllegalArgumentException> {
                    other.get("https://example.com/reports") { reports {} }
                }
            }
        }
    }
}
