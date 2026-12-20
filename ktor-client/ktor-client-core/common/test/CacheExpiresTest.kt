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

    @Test
    fun `age and response delay reduce remaining freshness`() {
        val cases = listOf("20" to 140_000L, "58" to 102_000L, "59" to 101_000L)
        for ((age, expected) in cases) {
            val response = response(GMTDate(100_000), GMTDate(102_000)) {
                append(HttpHeaders.CacheControl, "max-age=60")
                append(HttpHeaders.Date, GMTDate(90_000).toHttpDate())
                append(HttpHeaders.Age, age)
            }

            assertEquals(expected, response.cacheExpires(false).timestamp, "Age: $age")
        }
    }

    @Test
    fun `response is stale when Date is older than max age without Age header`() {
        val response = response(GMTDate(100_000), GMTDate(102_000)) {
            append(HttpHeaders.CacheControl, "max-age=60")
            append(HttpHeaders.Date, GMTDate(40_000).toHttpDate())
        }

        assertEquals(100_000L, response.cacheExpires(false).timestamp)
    }

    @Test
    fun `Date takes precedence when it indicates an older response than Age plus response delay`() {
        val response = response(GMTDate(100_000), GMTDate(102_000)) {
            append(HttpHeaders.CacheControl, "max-age=60")
            append(HttpHeaders.Date, GMTDate(70_000).toHttpDate())
            append(HttpHeaders.Age, "10")
        }

        assertEquals(130_000L, response.cacheExpires(false).timestamp)
    }

    @Test
    fun `expires accounts for age when date is in the future`() {
        val response = response(GMTDate(100_000), GMTDate(102_000)) {
            append(HttpHeaders.Date, GMTDate(200_000).toHttpDate())
            append(HttpHeaders.Expires, GMTDate(260_000).toHttpDate())
            append(HttpHeaders.Age, "20")
        }

        assertEquals(140_000L, response.cacheExpires(false).timestamp)
    }

    @Test
    fun `invalid max age makes the response stale`() {
        for (directive in listOf("max-age=-1", "max-age=bad", "max-age=bad, max-age=60", "max-age")) {
            val response = response(GMTDate(100_000)) {
                append(HttpHeaders.CacheControl, directive)
                append(HttpHeaders.Expires, GMTDate(200_000).toHttpDate())
            }

            assertEquals(100_000L, response.cacheExpires(false).timestamp, directive)
        }
    }

    @Test
    fun `duplicate max age and shared max age use the first value`() {
        val directives = listOf("max-age=60, s-maxage=30", "max-age=120, s-maxage=90")
        for (values in listOf(directives, listOf(directives.joinToString(", ")))) {
            val response = response(GMTDate(100_000)) {
                appendAll(HttpHeaders.CacheControl, values)
            }

            assertEquals(160_000L, response.cacheExpires(false).timestamp, values.toString())
            assertEquals(130_000L, response.cacheExpires(true).timestamp, values.toString())
        }
    }

    @Test
    fun `overflowing age makes the response stale`() {
        val response = response(GMTDate(100_000)) {
            append(HttpHeaders.CacheControl, "max-age=60")
            append(HttpHeaders.Age, "99999999999999999999999999")
        }

        assertTrue(response.cacheExpires(false).timestamp < response.responseTime.timestamp)
    }

    @Test
    fun `overflowing max age uses two to the power of 31 seconds`() {
        val cases = listOf("2147483649", Long.MAX_VALUE.toString(), "99999999999999999999999999")
        for (maxAge in cases) {
            val response = response(GMTDate(100_000)) {
                append(HttpHeaders.CacheControl, "max-age=$maxAge")
            }

            assertEquals(2_147_483_748_000L, response.cacheExpires(false).timestamp, maxAge)
        }
    }

    @Test
    fun `large Age and max age values preserve remaining freshness`() {
        val response = response(GMTDate(100_000)) {
            append(HttpHeaders.CacheControl, "max-age=2000000000")
            append(HttpHeaders.Age, "1500000000")
        }

        assertEquals(500_000_100_000L, response.cacheExpires(false).timestamp)
    }

    @Test
    fun `age uses the first value and ignores invalid values`() {
        val cases = listOf(
            listOf("20", "40") to 140_000L,
            listOf("20, 40") to 140_000L,
            listOf("bad", "40") to 160_000L,
            listOf("bad, 40") to 160_000L,
            listOf("-20") to 160_000L,
            listOf("+20") to 160_000L,
            listOf("1.5") to 160_000L,
            listOf("") to 160_000L
        )
        for ((values, expected) in cases) {
            val response = response(GMTDate(100_000)) {
                append(HttpHeaders.CacheControl, "max-age=60")
                appendAll(HttpHeaders.Age, values)
            }

            assertEquals(expected, response.cacheExpires(false).timestamp, values.toString())
        }
    }

    @Test
    fun `shared max age takes precedence in shared caches`() {
        val response = response(GMTDate(100_000)) {
            append(HttpHeaders.CacheControl, "max-age-extension=1, max-age=60, S-MAXAGE=\"30\"")
            append(HttpHeaders.Age, "20")
            append(HttpHeaders.Expires, GMTDate(300_000).toHttpDate())
        }

        assertEquals(140_000L, response.cacheExpires(false).timestamp)
        assertEquals(110_000L, response.cacheExpires(true).timestamp)
    }

    @Test
    fun `quoted cache control extension does not set max age`() {
        val response = response(GMTDate(100_000)) {
            append(HttpHeaders.CacheControl, "extension=\"a,max-age=600,b\", max-age=60")
        }

        assertEquals(160_000L, response.cacheExpires(false).timestamp)
    }

    @Test
    fun `expires uses response time when date is missing or invalid`() {
        for (date in listOf(null, "invalid")) {
            val response = response(GMTDate(100_000), GMTDate(102_000)) {
                date?.let { append(HttpHeaders.Date, it) }
                append(HttpHeaders.Expires, GMTDate(160_000).toHttpDate())
                append(HttpHeaders.Age, "20")
            }

            assertEquals(138_000L, response.cacheExpires(false).timestamp, "Date: $date")
        }
    }

    @Test
    fun `invalid shared max age makes shared cache response stale`() {
        val response = response(GMTDate(100_000)) {
            append(HttpHeaders.CacheControl, "s-maxage=invalid, max-age=60")
        }

        assertEquals(100_000L, response.cacheExpires(true).timestamp)
        assertEquals(160_000L, response.cacheExpires(false).timestamp)
    }

    @Test
    fun `duplicate expires uses the first value`() {
        val response = response(GMTDate(100_000)) {
            append(HttpHeaders.Expires, GMTDate(200_000).toHttpDate())
            append(HttpHeaders.Expires, GMTDate(300_000).toHttpDate())
        }

        assertEquals(200_000L, response.cacheExpires(false).timestamp)
    }

    @Test
    fun `cache expiration accounts for a backwards clock adjustment`() {
        val response = response(GMTDate(102_000), GMTDate(100_000)) {
            append(HttpHeaders.Date, GMTDate(110_000).toHttpDate())
            append(HttpHeaders.CacheControl, "max-age=60")
            append(HttpHeaders.Age, "20")
        }

        assertEquals(142_000L, response.cacheExpires(false).timestamp)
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
        override val requestTime: GMTDate,
        override val responseTime: GMTDate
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
