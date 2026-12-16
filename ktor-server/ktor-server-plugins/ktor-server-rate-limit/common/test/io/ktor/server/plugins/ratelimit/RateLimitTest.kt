/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.ratelimit

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.util.date.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.TestTimeSource
import io.ktor.ratelimit.RateLimitName as SharedRateLimitName

class RateLimitTest {

    @Test
    fun `provider shares quota across its routes and quota lookup`() = testApplication {
        application {
            val reports = rateLimit {
                rateLimiter(limit = 2, refillPeriod = 60.seconds)
            }
            val downloads = rateLimit(name = "downloads") {
                rateLimiter(limit = 1, refillPeriod = 60.seconds)
            }
            assertEquals(SharedRateLimitName("downloads"), downloads.name)
            assertFailsWith<IllegalArgumentException> {
                rateLimit(name = "downloads") { rateLimiter(limit = 1, refillPeriod = 60.seconds) }
            }

            routing {
                get("/quota") {
                    call.respondText(reports.getRateLimiter().snapshot().remainingTokens.toString())
                }
                route("/admin") {
                    reports("/reports") {
                        reports {
                            get { call.respondText("Reports") }
                        }
                    }
                    reports("/reports") {
                        post { call.respond(HttpStatusCode.OK) }
                    }
                }
                reports {
                    get("/exports") { call.respondText("Exports") }
                }
                downloads("/download") {
                    get { call.respondText("Download") }
                }
            }
        }

        assertEquals("2", client.get("/quota").bodyAsText())
        client.get("/admin/reports").assertOk()
        assertEquals("1", client.get("/quota").bodyAsText())
        client.get("/exports").assertOk()
        client.post("/admin/reports").assertTooManyRequests()
        client.get("/exports").assertTooManyRequests()
        client.get("/download").assertOk()
    }

    @Test
    fun `an empty install allows providers created later`() = testApplication {
        application {
            install(RateLimit)
            val reports = rateLimit {
                rateLimiter(limit = 1, refillPeriod = 60.seconds, timeSource = TestTimeSource())
            }
            routing {
                reports("/reports") { get { call.respondText("Reports") } }
                get("/open") { call.respondText("Open") }
            }
        }

        client.get("/reports").assertOk()
        client.get("/reports").assertTooManyRequests()
        client.get("/open").assertOk()
    }

    @Test
    fun `provider handles and legacy named providers have distinct event labels`() = testApplication {
        val labels = mutableListOf<SharedRateLimitName>()
        val registered = RateLimitName("server-rate-limit-1")

        application {
            val reports = rateLimit { rateLimiter(limit = 1, refillPeriod = 60.seconds) }
            assertEquals(SharedRateLimitName(registered.name), reports.name)
            routing {
                reports("/reports") { get { call.respondText(reports.name.name) } }
            }

            install(RateLimit) {
                register(registered) { rateLimiter(limit = 1, refillPeriod = 60.seconds) }
            }
            routing {
                rateLimit(registered) { get("/legacy") { call.respondText("Legacy") } }
            }
            monitor.subscribe(RateLimitEvent) { labels.add(it.limiter.providerName) }
        }

        val reports = client.get("/reports")
        reports.assertOk()
        client.get("/legacy").assertOk()
        assertEquals(SharedRateLimitName(reports.bodyAsText()), labels.first())
        assertEquals(SharedRateLimitName(registered.name), labels.last())
        assertEquals(2, labels.toSet().size)
    }

    @Test
    fun testLimitsAmountOfRequests() = testApplication {
        install(RateLimit) {
            register {
                rateLimiter(limit = 10, refillPeriod = 5.seconds)
            }
        }
        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        repeat(10) {
            client.get("/").assertOk()
        }

        client.get("/").assertTooManyRequests()
    }

    @Test
    fun testDefaultLimiterLimitsAmountOfRequestsWithoutRouteScopedInstall() = testApplication {
        val timeSource = TestTimeSource()
        install(RateLimit) {
            global { rateLimiter(limit = 10, refillPeriod = 5.seconds, timeSource = timeSource) }
        }
        routing {
            get("/") {
                val limiter = call.application.getGlobalRateLimiter()
                call.respondText(limiter.snapshot().remainingTokens.toString())
            }
        }

        repeat(10) { index ->
            val response = client.get("/")
            response.assertOk()
            assertEquals((9 - index).toString(), response.bodyAsText())
        }

        client.get("/").assertTooManyRequests()
    }

    @Test
    fun `global quota lookup uses the requested key`() = testApplication {
        val timeSource = TestTimeSource()
        install(RateLimit) {
            global {
                rateLimiter(limit = 2, refillPeriod = 5.seconds, timeSource = timeSource)
                requestKey { call -> requireNotNull(call.request.headers["X-Account"]) }
            }
        }
        routing {
            get("/") {
                val alice = call.application.getGlobalRateLimiter("alice").snapshot()
                val bob = call.application.getGlobalRateLimiter("bob").snapshot()
                call.respondText("${alice.remainingTokens},${bob.remainingTokens}")
            }
        }

        assertEquals("1,2", client.get("/") { header("X-Account", "alice") }.bodyAsText())
        assertEquals("1,1", client.get("/") { header("X-Account", "bob") }.bodyAsText())
    }

    @Test
    fun testLimitsAmountOfRequestsByName() = testApplication {
        install(RateLimit) {
            register(RateLimitName("limit1")) {
                rateLimiter(limit = 10, refillPeriod = 5.seconds)
            }
            register(RateLimitName("limit2")) {
                rateLimiter(limit = 5, refillPeriod = 5.seconds)
            }
            register {
                rateLimiter(limit = 3, refillPeriod = 5.seconds)
            }
        }
        routing {
            rateLimit(RateLimitName("limit1")) {
                get("/a") {
                    call.respond("OK")
                }
            }
            rateLimit(RateLimitName("limit2")) {
                get("/b") {
                    call.respond("OK")
                }
            }
            rateLimit {
                get("/c") {
                    call.respond("OK")
                }
            }
        }

        repeat(10) {
            client.get("/a").assertOk()
        }
        client.get("/a").assertTooManyRequests()

        repeat(5) {
            client.get("/b").assertOk()
        }
        client.get("/b").assertTooManyRequests()

        repeat(3) {
            client.get("/c").assertOk()
        }
        client.get("/c").assertTooManyRequests()
    }

    @Test
    fun testDefaultAndCustomLimiters() = testApplication {
        var time = getTimeMillis()
        install(RateLimit) {
            global {
                rateLimiter(limit = 6, refillPeriod = 6.seconds) { time }
            }
            register {
                rateLimiter(limit = 5, refillPeriod = 10.seconds) { time }
            }
        }
        routing {
            get("/default") {
                call.respond("OK")
            }
            route("/custom") {
                rateLimit {
                    get {
                        call.respond("OK")
                    }
                }
            }
        }

        repeat(6) {
            client.get("/default").assertOk()
        }
        client.get("/default").assertTooManyRequests()
        client.get("/custom").assertTooManyRequests()

        time += 7000
        repeat(5) {
            client.get("/custom").assertOk()
        }
        client.get("/custom").assertTooManyRequests()
    }

    @Test
    fun testNestedRateLimits() = testApplication {
        var time = getTimeMillis()
        install(RateLimit) {
            register(RateLimitName("limit1")) {
                rateLimiter(limit = 10, refillPeriod = 10.seconds) { time }
            }
            register(RateLimitName("limit2")) {
                rateLimiter(limit = 5, refillPeriod = 6.seconds) { time }
            }
        }
        routing {
            rateLimit(RateLimitName("limit1")) {
                rateLimit(RateLimitName("limit2")) {
                    get("/a") {
                        call.respond("OK")
                    }
                }
            }
        }

        repeat(5) {
            client.get("/a").assertOk()
        }
        client.get("/a").assertTooManyRequests()

        time += 7000
        repeat(4) {
            client.get("/a").assertOk()
        }
        client.get("/a").assertTooManyRequests()
    }

    @Test
    fun testNestedRateLimitsWithSameName() = testApplication {
        var time = getTimeMillis()
        install(RateLimit) {
            register(RateLimitName("limit1")) {
                rateLimiter(limit = 10, refillPeriod = 5.seconds) { time }
            }
        }
        routing {
            rateLimit(RateLimitName("limit1")) {
                rateLimit(RateLimitName("limit1")) {
                    get("/a") {
                        call.respond("OK")
                    }
                }
            }
        }

        repeat(10) {
            client.get("/a").assertOk()
        }
        client.get("/a").assertTooManyRequests()

        time += 5000
        repeat(10) {
            client.get("/a").assertOk()
        }
        client.get("/a").assertTooManyRequests()
    }

    @Test
    fun testNestedRateLimitsWithSameNameAndTimeSource() = testApplication {
        val timeSource = TestTimeSource()
        install(RateLimit) {
            register(RateLimitName("limit1")) {
                rateLimiter(limit = 10, refillPeriod = 5.seconds, timeSource = timeSource)
            }
        }
        routing {
            rateLimit(RateLimitName("limit1")) {
                rateLimit(RateLimitName("limit1")) {
                    get("/a") {
                        call.respond("OK")
                    }
                }
            }
        }

        repeat(10) {
            client.get("/a").assertOk()
        }
        client.get("/a").assertTooManyRequests()

        timeSource += 5.seconds
        repeat(10) {
            client.get("/a").assertOk()
        }
        client.get("/a").assertTooManyRequests()
    }

    @Test
    fun testRefreshLimitsAfterPeriodPassed() = testApplication {
        var time = getTimeMillis()
        install(RateLimit) {
            register {
                rateLimiter(limit = 10, refillPeriod = 5.seconds) { time }
            }
        }
        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        repeat(10) {
            client.get("/").assertOk()
        }
        client.get("/").assertTooManyRequests()

        time += 5.seconds.inWholeMilliseconds

        repeat(10) {
            client.get("/").assertOk()
        }
        client.get("/").assertTooManyRequests()
    }

    @Test
    fun testCanSetPreconfiguredLimiter() = testApplication {
        var limiterCalled = false
        val limiter = object : RateLimiter {
            override suspend fun tryConsume(tokens: Int): RateLimiter.State {
                limiterCalled = true
                return RateLimiter.State.Available(10, 10, 10)
            }
        }
        install(RateLimit) {
            register {
                rateLimiter { _, _ -> limiter }
            }
        }
        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        client.get("/")
        assertTrue(limiterCalled)
    }

    @Test
    fun testCanConfigureWeightOfRequest() = testApplication {
        install(RateLimit) {
            register {
                rateLimiter(limit = 10, refillPeriod = 5.seconds)
                requestWeight { call, _ -> call.request.queryParameters["price"]!!.toInt() }
            }
        }
        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        repeat(2) {
            client.get("/?price=4").assertOk()
        }
        client.get("/?price=3").assertTooManyRequests()
        client.get("/?price=2").assertOk()
    }

    @Test
    fun testSeparateLimitsForDifferentRequestKeys() = testApplication {
        install(RateLimit) {
            register {
                rateLimiter(limit = 10, refillPeriod = 5.seconds)
                requestKey { it.request.queryParameters["key"]!! }
            }
        }
        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        repeat(10) {
            client.get("/?key=1").assertOk()
        }
        repeat(10) {
            client.get("/?key=2").assertOk()
        }
        client.get("/?key=1").assertTooManyRequests()
        client.get("/?key=2").assertTooManyRequests()
    }

    @Test
    fun testCanCreateSeparateLimitersBasedOnRequestKeys() = testApplication {
        install(RateLimit) {
            register {
                rateLimiter { _, key ->
                    RateLimiter.default(if (key == "key1") 10 else 5, 5.seconds)
                }
                requestKey { it.request.queryParameters["key"]!! }
            }
        }
        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        repeat(10) {
            client.get("/?key=key1").assertOk()
        }
        repeat(5) {
            client.get("/?key=key2").assertOk()
        }
        client.get("/?key=key1").assertTooManyRequests()
        client.get("/?key=key2").assertTooManyRequests()
    }

    @Test
    fun testLimitersSharedForSubRoutesForOneRequestKey() = testApplication {
        install(RateLimit) {
            register {
                rateLimiterFactory {
                    io.ktor.ratelimit.RateLimiter.default(limit = 10, refillPeriod = 5.seconds)
                }
                rateLimiter { _, _ -> RateLimiter.default(limit = 10, refillPeriod = 5.seconds) }
            }
        }
        routing {
            route("a") {
                rateLimit {
                    get {
                        call.respond("OK")
                    }
                }
            }
            route("b") {
                rateLimit {
                    get {
                        call.respond("OK")
                    }
                }
            }
        }

        repeat(5) {
            client.get("/a").assertOk()
        }
        repeat(5) {
            client.get("/b").assertOk()
        }
        client.get("/a").assertTooManyRequests()
        client.get("/b").assertTooManyRequests()
    }

    @Test
    fun testAddsAdditionalHeadersToResponse() = testApplication {
        val refillPeriod = 5.seconds
        var time = getTimeMillis()
        val expectedRateLimitReset = (time + 999) / 1000 + refillPeriod.inWholeSeconds

        install(RateLimit) {
            register {
                rateLimiter(limit = 10, refillPeriod) { time }
                requestWeight { call, _ -> call.request.queryParameters["price"]!!.toInt() }
            }
        }
        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        client.get("/?price=8").let {
            assertEquals(HttpStatusCode.OK, it.status)
            assertEquals("2", it.headers["X-RateLimit-Remaining"])
            assertEquals("10", it.headers["X-RateLimit-Limit"])
            assertEquals(expectedRateLimitReset, it.headers["X-RateLimit-Reset"]!!.toLong())
        }
        time += 2000
        client.get("/?price=1").let {
            assertEquals(HttpStatusCode.OK, it.status)
            assertEquals("1", it.headers["X-RateLimit-Remaining"])
            assertEquals("10", it.headers["X-RateLimit-Limit"])
            assertEquals(expectedRateLimitReset, it.headers["X-RateLimit-Reset"]!!.toLong())
        }
        client.get("/?price=8").let {
            assertEquals(HttpStatusCode.TooManyRequests, it.status)
            assertEquals("3", it.headers[HttpHeaders.RetryAfter])
        }
    }

    @Test
    fun testUnlimited() = testApplication {
        install(RateLimit) {
            global {
                rateLimiter { _, _ -> RateLimiter.Unlimited }
            }
        }
        routing {
            get("/") {
                call.respond("OK")
            }
        }

        client.get("/").let {
            assertEquals(HttpStatusCode.OK, it.status)
            assertEquals(Int.MAX_VALUE.toString(), it.headers["X-RateLimit-Remaining"])
            assertEquals(Int.MAX_VALUE.toString(), it.headers["X-RateLimit-Limit"])
        }
    }

    @Test
    fun `an empty install starts without providers`() = testApplication {
        install(RateLimit)
        startApplication()
    }

    @Test
    fun testThrowsOnInvalidName() = testApplication {
        install(RateLimit) {
            register(RateLimitName("name")) {
                rateLimiter { _, _ -> RateLimiter.default(limit = 10, refillPeriod = 5.seconds) }
            }
        }
        routing {
            rateLimit(RateLimitName("other_name")) {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        val error = assertFailsWith<IllegalStateException> {
            startApplication()
        }
        assertEquals(
            "Rate limit provider with name RateLimitName(name=other_name) is not configured. " +
                "Make sure that you install RateLimit plugin before you use it in Routing",
            error.message
        )
    }

    @Test
    fun testThrowsOnMissingDefaultName() = testApplication {
        install(RateLimit) {
            register(RateLimitName("name")) {
                rateLimiter { _, _ -> RateLimiter.default(limit = 10, refillPeriod = 5.seconds) }
            }
        }
        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        val error = assertFailsWith<IllegalStateException> {
            startApplication()
        }
        assertEquals(
            "Rate limit provider with name RateLimitName(name=KTOR_NO_NAME_RATE_LIMITER) is not configured. " +
                "Make sure that you install RateLimit plugin before you use it in Routing",
            error.message
        )
    }

    @Test
    fun testThrowsOnOnlyDefaultName() = testApplication {
        install(RateLimit) {
            register {
                rateLimiter { _, _ -> RateLimiter.default(limit = 10, refillPeriod = 5.seconds) }
            }
        }
        routing {
            rateLimit(RateLimitName("name")) {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        val error = assertFailsWith<IllegalStateException> {
            startApplication()
        }
        assertEquals(
            "Rate limit provider with name RateLimitName(name=name) is not configured. " +
                "Make sure that you install RateLimit plugin before you use it in Routing",
            error.message
        )
    }

    @Test
    fun testThrowsOnRegisteringProviderWithSameName() = testApplication {
        install(RateLimit) {
            register(RateLimitName("name")) {
                rateLimiter { _, _ -> RateLimiter.default(limit = 10, refillPeriod = 5.seconds) }
            }
            register(RateLimitName("name")) {
                rateLimiter { _, _ -> RateLimiter.default(limit = 10, refillPeriod = 5.seconds) }
            }
        }

        val error = assertFailsWith<IllegalStateException> {
            startApplication()
        }
        assertEquals("Rate limit provider with name RateLimitName(name=name) is already configured", error.message)
    }

    @Test
    fun testKeepsExistingRateLimiterAfterRefill() = testApplication {
        var createCount = 0
        val timeSource = TestTimeSource()
        install(RateLimit) {
            register {
                rateLimiterFactory {
                    createCount++
                    io.ktor.ratelimit.RateLimiter.default(
                        limit = 3,
                        refillPeriod = 500.milliseconds,
                        timeSource = timeSource
                    )
                }
            }
        }
        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        repeat(3) {
            client.get("/").assertOk()
        }
        client.get("/").assertTooManyRequests()

        timeSource += 500.milliseconds
        client.get("/").assertOk()
        assertEquals(1, createCount)
    }

    @Test
    fun testCanAccessRateLimitersForCall() = testApplication {
        install(RateLimit) {
            register(RateLimitName("limit1")) {
                rateLimiter(limit = 10, refillPeriod = 10.seconds)
            }
            register(RateLimitName("limit2")) {
                rateLimiter(limit = 5, refillPeriod = 6.seconds)
            }
        }
        routing {
            rateLimit(RateLimitName("limit1")) {
                rateLimit(RateLimitName("limit2")) {
                    get("/a") {
                        val rateLimiters = call.attributes[RateLimitersForCallKey]
                        call.respond(rateLimiters.joinToString { it.first.toString() })
                    }
                }
            }
        }

        val response = client.get("/a")
        assertEquals("RateLimitName(name=limit1), RateLimitName(name=limit2)", response.bodyAsText())
    }

    @Test
    fun testRefillAtTimeMillisHeaderUsesCeiling() = testApplication {
        var time = 1000L // Start at 1 second
        install(RateLimit) {
            register {
                rateLimiter(limit = 1, refillPeriod = 1500.milliseconds) { time }
            }
        }

        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        // The first request succeeds, refill time is at ${time} + 1500ms = 2500ms
        client.get("/").let {
            assertEquals(HttpStatusCode.OK, it.status)
            assertEquals("3", it.headers["X-RateLimit-Reset"])
        }

        // Test with different time that produces exact seconds (no fractional part)
        time = 2500L
        client.get("/").let {
            assertEquals(HttpStatusCode.OK, it.status)
            assertEquals("4", it.headers["X-RateLimit-Reset"])
        }
    }

    @Test
    fun testRetryAfterHeaderUsesCeiling() = testApplication {
        var time = getTimeMillis()
        install(RateLimit) {
            register {
                rateLimiter(limit = 10, refillPeriod = 5.seconds) { time }
                requestWeight { call, _ -> call.request.queryParameters["price"]!!.toInt() }
            }
        }
        routing {
            rateLimit {
                get("/") {
                    call.respond("OK")
                }
            }
        }

        client.get("/?price=10").let {
            assertEquals(HttpStatusCode.OK, it.status)
            assertEquals("0", it.headers["X-RateLimit-Remaining"])
        }

        // Try to consume more - should be rate limited with 5 seconds
        client.get("/?price=1").let {
            assertEquals(HttpStatusCode.TooManyRequests, it.status)
            assertEquals("5", it.headers[HttpHeaders.RetryAfter])
        }

        // Advance time by 1ms, so 4999ms remaining until refill
        time += 1
        client.get("/?price=1").let {
            assertEquals(HttpStatusCode.TooManyRequests, it.status)
            assertEquals("5", it.headers[HttpHeaders.RetryAfter])
        }

        // Advance to 2500ms elapsed (2500ms remaining until refill)
        time += 2499
        client.get("/?price=1").let {
            assertEquals(HttpStatusCode.TooManyRequests, it.status)
            assertEquals("3", it.headers[HttpHeaders.RetryAfter])
        }
    }
}

private fun HttpResponse.assertOk(): HttpResponse = assertStatus(HttpStatusCode.OK)
private fun HttpResponse.assertTooManyRequests(): HttpResponse = assertStatus(HttpStatusCode.TooManyRequests)
private fun HttpResponse.assertStatus(expected: HttpStatusCode): HttpResponse = apply { assertEquals(expected, status) }
