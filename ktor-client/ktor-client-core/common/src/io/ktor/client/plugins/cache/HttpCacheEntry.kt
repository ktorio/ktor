/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.cache

import io.ktor.client.call.*
import io.ktor.client.plugins.cache.storage.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.util.date.*
import io.ktor.util.logging.*
import io.ktor.utils.io.*
import kotlinx.io.readByteArray

@OptIn(InternalAPI::class)
internal suspend fun HttpCacheEntry(isShared: Boolean, response: HttpResponse): HttpCacheEntry {
    val body = response.rawContent.readBuffer().readByteArray()
    return HttpCacheEntry(response.cacheExpires(isShared), response.varyKeys(), response, body)
}

/**
 * Client single response cache with [expires] and [varyKeys].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.cache.HttpCacheEntry)
 */
public class HttpCacheEntry internal constructor(
    public val expires: GMTDate,
    public val varyKeys: Map<String, String>,
    public val response: HttpResponse,
    public val body: ByteArray
) {
    internal val responseHeaders: Headers = response.headers.filterForCacheStorage()

    internal fun produceResponse(): HttpResponse {
        val filteredResponse = object : HttpResponse() {
            override val call: HttpClientCall get() = response.call
            override val status: HttpStatusCode get() = response.status
            override val version: HttpProtocolVersion get() = response.version
            override val requestTime: GMTDate get() = response.requestTime
            override val responseTime: GMTDate get() = response.responseTime
            override val headers: Headers get() = responseHeaders
            override val coroutineContext get() = response.coroutineContext

            @OptIn(InternalAPI::class)
            override val rawContent: ByteReadChannel get() = response.rawContent
        }
        return SavedHttpCall(response.call.client, response.call.request, filteredResponse, body).response
    }

    override fun equals(other: Any?): Boolean {
        if (other == null || other !is HttpCacheEntry) return false
        if (other === this) return true
        return varyKeys == other.varyKeys
    }

    override fun hashCode(): Int {
        return varyKeys.hashCode()
    }
}

// RFC 7230 §3.2.2: multiple values for the same header field are equivalent to a comma-separated list.
internal fun List<String>?.joinHeaderValues(): String = this?.joinToString(",") ?: ""

internal fun HttpResponse.varyKeys(): Map<String, String> {
    val validationKeys = vary() ?: return emptyMap()

    val result = mutableMapOf<String, String>()
    val requestHeaders = call.request.headers

    for (key in validationKeys) {
        result[key.lowercase()] = requestHeaders.getAll(key).joinHeaderValues()
    }

    return result
}

// RFC 9111 §1.2.2: use 2^31 seconds for overflowing delta-seconds values.
private const val MAX_DELTA_SECONDS = 2_147_483_648L

internal fun HttpResponse.cacheExpires(
    isShared: Boolean,
    fallback: () -> GMTDate = { responseTime },
): GMTDate {
    val directives = headers.getSplitValues(HttpHeaders.CacheControl).orEmpty()

    // RFC 9111 §5.2 and §4.2.1: match names case-insensitively and use the first occurrence.
    fun findDirective(name: String): String? = directives.firstOrNull {
        it.substringBefore('=').trim().equals(name, ignoreCase = true)
    }

    // RFC 9111 §4.2.1: prefer s-maxage in shared caches, then max-age, then Expires.
    val maxAge = if (isShared) {
        findDirective("s-maxage") ?: findDirective("max-age")
    } else {
        findDirective("max-age")
    }

    // RFC 9110 §6.6.1: use the receipt time when Date is missing or invalid.
    val dateValue = headers.httpDate(HttpHeaders.Date)?.timestamp ?: responseTime.timestamp
    // RFC 9111 §5.1: use the first Age value and ignore invalid values.
    val ageValue = headers[HttpHeaders.Age]?.substringBefore(',')?.trim()?.deltaSecondsMillis() ?: 0L

    // RFC 9111 §4.2.1: treat invalid freshness information as stale.
    val freshnessLifetime = if (maxAge != null) {
        // RFC 9111 §5.2: accept both token and quoted-string arguments.
        maxAge.substringAfter('=', "").trim().removeSurrounding("\"").deltaSecondsMillis() ?: return fallback()
    } else {
        // RFC 9111 §5.3: an invalid Expires value indicates an already expired response.
        val expires = headers.httpDate(HttpHeaders.Expires) ?: return fallback()
        expires.timestamp - dateValue
    }

    // RFC 9111 §4.2.3
    val apparentAge = (responseTime.timestamp - dateValue).coerceAtLeast(0L)
    val responseDelay = responseTime.timestamp - requestTime.timestamp
    val correctedAgeValue = ageValue + responseDelay
    val correctedInitialAge = maxOf(apparentAge, correctedAgeValue)

    // RFC 9111 §4.2.3: calculate the expiration time.
    val remainingFreshness = freshnessLifetime - correctedInitialAge
    val expires = responseTime.timestamp + remainingFreshness
    return GMTDate(expires)
}

private fun Headers.httpDate(name: String): GMTDate? {
    val value = this[name] ?: return null
    return runCatching { value.fromHttpToGmtDate() }.getOrNull()
}

private fun String.deltaSecondsMillis(): Long? {
    // RFC 9111 §1.2.2: delta-seconds is a non-negative integer.
    if (isEmpty() || any { it !in '0'..'9' }) return null
    val seconds = toLongOrNull() ?: MAX_DELTA_SECONDS
    return seconds.coerceAtMost(MAX_DELTA_SECONDS) * 1000L
}

internal fun shouldValidate(
    cacheExpires: GMTDate,
    responseHeaders: Headers,
    request: HttpRequestBuilder,
    isShared: Boolean = false,
): ValidateStatus {
    val requestHeaders = request.headers
    val responseCacheControl = responseHeaders.cacheControlDirectives()
    val requestCacheControl = requestHeaders.cacheControlDirectives()

    if (CacheControl.NO_CACHE in requestCacheControl) {
        LOGGER.trace { "\"no-cache\" is set for ${request.url}, should validate cached response" }
        return ValidateStatus.ShouldValidate
    }

    val requestMaxAge = requestCacheControl.firstOrNull { it.value.startsWith("max-age=") }
        ?.value?.split("=")
        ?.get(1)?.let { it.toIntOrNull() ?: 0 }
    if (requestMaxAge == 0) {
        LOGGER.trace { "\"max-age\" is not set for ${request.url}, should validate cached response" }
        return ValidateStatus.ShouldValidate
    }

    if (CacheControl.NO_CACHE in responseCacheControl) {
        LOGGER.trace { "\"no-cache\" is set for ${request.url}, should validate cached response" }
        return ValidateStatus.ShouldValidate
    }
    val validMillis = cacheExpires.timestamp - getTimeMillis()
    if (validMillis > 0) {
        LOGGER.trace { "Cached response is valid for ${request.url}, should not validate" }
        return ValidateStatus.ShouldNotValidate
    }
    if (CacheControl.MUST_REVALIDATE in responseCacheControl) {
        LOGGER.trace { "\"must-revalidate\" is set for ${request.url}, should validate cached response" }
        return ValidateStatus.ShouldValidate
    }
    if (isShared && responseCacheControl.any { it == CacheControl.PROXY_REVALIDATE || it.isSMaxAge() }) {
        LOGGER.trace { "Shared cache must revalidate stale response for ${request.url}" }
        return ValidateStatus.ShouldValidate
    }

    val maxStale = requestCacheControl.firstOrNull { it.value.startsWith("max-stale=") }
        ?.value?.substring("max-stale=".length)
        ?.toIntOrNull() ?: 0
    val maxStaleMillis = maxStale * 1000L
    if (validMillis + maxStaleMillis > 0) {
        LOGGER.trace { "Cached response is stale for ${request.url} but less than max-stale, should warn" }
        return ValidateStatus.ShouldWarn
    }
    LOGGER.trace { "Cached response is stale for ${request.url}, should validate cached response" }
    return ValidateStatus.ShouldValidate
}

internal enum class ValidateStatus {
    ShouldValidate,
    ShouldNotValidate,
    ShouldWarn,
}

internal fun etagMatches(cachedEtag: String, validationEtag: String): Boolean =
    runCatching {
        val cached = EntityTagVersion.parseSingle(cachedEtag)
        val validation = EntityTagVersion.parseSingle(validationEtag)
        return cached.noneMatch(listOf(validation)) == VersionCheckResult.NOT_MODIFIED
    }.getOrDefault(false)

internal fun HttpCacheEntry.withFreshenedMetadata(
    expires: GMTDate,
    varyKeys: Map<String, String>,
    mergedHeaders: Headers,
): HttpCacheEntry {
    val freshenedResponse = object : HttpResponse() {
        override val call: HttpClientCall get() = response.call
        override val status: HttpStatusCode get() = response.status
        override val version: HttpProtocolVersion get() = response.version
        override val requestTime: GMTDate get() = response.requestTime
        override val responseTime: GMTDate get() = response.responseTime
        override val headers: Headers = mergedHeaders
        override val coroutineContext get() = response.coroutineContext

        @OptIn(InternalAPI::class)
        override val rawContent: ByteReadChannel get() = response.rawContent
    }
    return HttpCacheEntry(expires, varyKeys, freshenedResponse, body)
}
