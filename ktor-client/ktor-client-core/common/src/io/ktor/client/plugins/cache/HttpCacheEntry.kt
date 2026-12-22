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

// GMTDate on native/mingw targets is backed by gmtime_r()/_mkgmtime(), which on Windows only
// supports dates from the Unix epoch through year 3000; outside that range they produce garbage
// (e.g. an out-of-bounds month), rather than failing predictably like JS/wasmJs's Date does. An
// outlandish Age/max-age value must be clamped into this range - comfortably within what every
// target's date construction supports - before constructing a GMTDate.
private const val CACHE_EXPIRES_FLOOR_MILLIS = 0L // epoch: already far in the past, so always stale.
private const val CACHE_EXPIRES_CEIL_MILLIS = 32_503_680_000_000L // 3000-01-01T00:00:00Z

internal fun HttpResponse.cacheExpires(isShared: Boolean, fallback: () -> GMTDate = { GMTDate() }): GMTDate {
    val cacheControl = headers.cacheControlDirectives()

    val maxAgeKey = if (isShared && cacheControl.any { it.value.startsWith("s-maxage") }) "s-maxage" else "max-age"

    val maxAge = cacheControl.firstOrNull { it.value.startsWith(maxAgeKey) }
        ?.value?.split("=")
        ?.getOrNull(1)?.toLongOrNull()

    if (maxAge != null) {
        // RFC 9111 §4.2.3: corrected_initial_age = max(apparent_age, corrected_age_value)
        val ageSeconds = headers[HttpHeaders.Age]?.trim()?.toLongOrNull()?.takeIf { it >= 0L } ?: 0L
        // Clamp before multiplying by 1000 so a huge header value can't overflow the Long
        // arithmetic below, or push the eventual GMTDate outside the range every target's date
        // construction can represent.
        val maxAgeSeconds = maxAge.coerceIn(-CACHE_EXPIRES_CEIL_MILLIS / 1000, CACHE_EXPIRES_CEIL_MILLIS / 1000)
        val ageValueMillis = ageSeconds.coerceAtMost(CACHE_EXPIRES_CEIL_MILLIS / 1000) * 1000L
        val responseDelayMillis = responseTime.timestamp - requestTime.timestamp
        val correctedAgeValue = ageValueMillis + responseDelayMillis

        val dateValueMillis = headers[HttpHeaders.Date]
            ?.let { runCatching { it.fromHttpToGmtDate().timestamp }.getOrNull() }
            ?: responseTime.timestamp
        val apparentAge = (responseTime.timestamp - dateValueMillis).coerceAtLeast(0L)

        val correctedInitialAge = maxOf(apparentAge, correctedAgeValue)
        val expiresMillis = (responseTime.timestamp + (maxAgeSeconds * 1000L) - correctedInitialAge)
            .coerceIn(CACHE_EXPIRES_FLOOR_MILLIS, CACHE_EXPIRES_CEIL_MILLIS)
        return GMTDate(expiresMillis)
    }

    val expires = headers[HttpHeaders.Expires]
    return expires?.let {
        // Handle "0" case faster
        if (it == "0" || it.isBlank()) return fallback()

        return try {
            it.fromHttpToGmtDate()
        } catch (_: Throwable) {
            fallback()
        }
    } ?: fallback()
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
