/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.cache.tests

import io.ktor.client.call.*
import io.ktor.client.plugins.cache.*
import io.ktor.client.statement.*
import io.ktor.client.utils.*
import io.ktor.http.*
import io.ktor.util.date.*
import io.ktor.utils.io.*
import kotlin.coroutines.*
import kotlin.test.*

class CacheExpiresTest {
    @Test
    fun testValidExpirationDate() {
        val dateText = "Tue, 27 Oct 2020 15:21:07 GMT"
        val parsed = dateText.fromHttpToGmtDate()

        val response = response {
            append(HttpHeaders.Expires, dateText)
        }

        val result = response.cacheExpires(false)
        assertEquals(parsed, result)
    }

    @Test
    fun testInvalidExpirationDate() {
        val dateText = "A1231242323532452345"
        val expected = GMTDate.START

        val response = response {
            append(HttpHeaders.Expires, dateText)
        }

        val result = response.cacheExpires(false) { expected }
        assertEquals(expected, result)
    }

    @Test
    fun testInvalidExpirationDateZero() {
        val dateText = "0"
        val expected = GMTDate.START

        val response = response {
            append(HttpHeaders.Expires, dateText)
        }

        val result = response.cacheExpires(false) { expected }
        assertEquals(expected, result)
    }

    @Test
    fun testInvalidExpirationDateEmpty() {
        val dateText = ""
        val expected = GMTDate.START

        val response = response {
            append(HttpHeaders.Expires, dateText)
        }

        val result = response.cacheExpires(false) { expected }
        assertEquals(expected, result)
    }

    @Test
    fun testInvalidExpirationDateBlank() {
        val dateText = " "
        val expected = GMTDate.START

        val response = response {
            append(HttpHeaders.Expires, dateText)
        }

        val result = response.cacheExpires(false) { expected }
        assertEquals(expected, result)
    }

    @Test
    fun testMaxAgePrivate() {
        val now = GMTDate(10)
        val response = response(now) {
            append(HttpHeaders.CacheControl, "s-maxage=5, max-age=15")
        }

        val result = response.cacheExpires(false)
        assertEquals(GMTDate(now.timestamp + 15 * 1000), result)
    }

    @Test
    fun testMaxAgeShared() {
        val now = GMTDate(10)
        val response = response(now) {
            append(HttpHeaders.CacheControl, "s-maxage=5, max-age=15")
        }

        val result = response.cacheExpires(true)
        assertEquals(GMTDate(now.timestamp + 5 * 1000), result)
    }

    @Test
    fun testMaxAgeSharedNoSMaxAge() {
        val now = GMTDate(10)
        val response = response(now) {
            append(HttpHeaders.CacheControl, "max-age=15")
        }

        val result = response.cacheExpires(true)
        assertEquals(GMTDate(now.timestamp + 15 * 1000), result)
    }

    // RFC 9111 4.2.3: age_value from the Age header must be subtracted from the freshness
    // lifetime, since the response was already aged (e.g. by an upstream cache) before we got it.
    @Test
    fun testMaxAgeWithAgeHeader() {
        val requestTime = GMTDate(1_000)
        val responseTime = requestTime
        val response = response(requestTime, responseTime) {
            append(HttpHeaders.CacheControl, "max-age=15")
            append(HttpHeaders.Age, "5")
        }

        val result = response.cacheExpires(false)
        // 15s freshness - 5s already elapsed at the origin/upstream = 10s left from responseTime.
        assertEquals(GMTDate(responseTime.timestamp + 10 * 1000), result)
    }

    // A negative/malformed Age header must not make the response *more* fresh than it is.
    @Test
    fun testMaxAgeWithInvalidAgeHeaderIsIgnored() {
        val now = GMTDate(1_000)
        val response = response(now) {
            append(HttpHeaders.CacheControl, "max-age=15")
            append(HttpHeaders.Age, "-5")
        }

        val result = response.cacheExpires(false)
        assertEquals(GMTDate(now.timestamp + 15 * 1000), result)
    }

    // RFC 9111 4.2.3: corrected_age_value accounts for the network delay between sending the
    // request and fully receiving the response; that time must count against the freshness
    // lifetime, and the result must be anchored to responseTime (when the age was measured), not
    // requestTime.
    @Test
    fun testMaxAgeWithResponseDelay() {
        val requestTime = GMTDate(1_000)
        val responseTime = GMTDate(4_000) // 3s to receive the response
        val response = response(requestTime, responseTime) {
            append(HttpHeaders.CacheControl, "max-age=15")
        }

        val result = response.cacheExpires(false)
        assertEquals(GMTDate(responseTime.timestamp + 15 * 1000 - 3 * 1000), result)
    }

    // RFC 9111 4.2.3: corrected_initial_age = max(apparent_age, corrected_age_value).
    // apparent_age is derived from the Date header and must be used even when there is no (or a
    // too-small) Age header, otherwise a response that was already stale when it arrived (e.g.
    // served from a downstream cache/CDN that doesn't set Age) would incorrectly be treated as
    // fresh for the full max-age window - the exact bug this fix targets.
    @Test
    fun testMaxAgeUsesApparentAgeFromDateHeaderWhenNoAgeHeader() {
        val responseTime = GMTDate(60_000)
        val dateValue = GMTDate(50_000) // response's Date header says it was generated 10s earlier
        val response = response(responseTime, responseTime) {
            append(HttpHeaders.CacheControl, "max-age=15")
            append(HttpHeaders.Date, dateValue.toHttpDate())
        }

        val result = response.cacheExpires(false)
        // apparent_age = responseTime - dateValue = 10s, so only 5s of freshness remain.
        assertEquals(GMTDate(responseTime.timestamp + 15 * 1000 - 10 * 1000), result)
    }

    // corrected_initial_age takes the max of apparent_age and corrected_age_value: when the Age
    // header reports a larger age than the Date header implies, the Age header must win.
    @Test
    fun testMaxAgeUsesLargerOfApparentAgeAndAgeHeader() {
        val responseTime = GMTDate(60_000)
        val dateValue = GMTDate(58_000) // apparent_age = 2s
        val response = response(responseTime, responseTime) {
            append(HttpHeaders.CacheControl, "max-age=15")
            append(HttpHeaders.Age, "9") // corrected_age_value = 9s, larger than apparent_age
            append(HttpHeaders.Date, dateValue.toHttpDate())
        }

        val result = response.cacheExpires(false)
        assertEquals(GMTDate(responseTime.timestamp + 15 * 1000 - 9 * 1000), result)
    }

    // Regression test: an outlandish Age value must not push the computed expiry outside the
    // range every target's date construction can represent (e.g. gmtime_r()/_mkgmtime() on
    // native/mingw only reliably support 1970-3000, and ECMAScript's Date has its own limit).
    // Before clamping, this produced garbage (an out-of-bounds month on mingw) or threw
    // (JS/wasmJs), failing the whole request instead of just treating the response as stale.
    @Test
    fun testMaxAgeWithHugeAgeHeaderIsClampedToEpoch() {
        val now = GMTDate(1_700_000_000_000)
        val response = response(now) {
            append(HttpHeaders.CacheControl, "max-age=60")
            append(HttpHeaders.Age, "10000000000000") // 10^13 seconds
        }

        val result = response.cacheExpires(false)

        // The huge Age dwarfs max-age by many orders of magnitude, so the response is treated
        // as already stale - clamped at the epoch rather than some deep-past, unrepresentable
        // date.
        assertEquals(GMTDate.START, result)
    }

    // Same class of bug, but from an outlandish max-age (with no Age/Date correction) pushing
    // the expiry far into the future instead of far into the past.
    @Test
    fun testHugeMaxAgeIsClampedToYear3000() {
        val now = GMTDate(1_700_000_000_000)
        val response = response(now) {
            append(HttpHeaders.CacheControl, "max-age=999999999999999999")
        }

        val result = response.cacheExpires(false)

        assertEquals(GMTDate(32_503_680_000_000), result) // 3000-01-01T00:00:00Z
    }

    private fun response(
        requestTime: GMTDate = GMTDate(),
        responseTime: GMTDate = requestTime,
        builder: HeadersBuilder.() -> Unit
    ): HttpResponse {
        return Response(buildHeaders(builder), requestTime, responseTime)
    }

    private class Response(
        override val headers: Headers,
        override val requestTime: GMTDate = GMTDate(),
        override val responseTime: GMTDate = requestTime
    ) : HttpResponse() {
        override val call: HttpClientCall get() = error("Shouldn't be used")
        override val status: HttpStatusCode
            get() = error("Shouldn't be used")
        override val version: HttpProtocolVersion
            get() = error("Shouldn't be used")

        @OptIn(InternalAPI::class)
        override val rawContent: ByteReadChannel
            get() = error("Shouldn't be used")
        override val coroutineContext: CoroutineContext
            get() = error("Shouldn't be used")
    }
}
