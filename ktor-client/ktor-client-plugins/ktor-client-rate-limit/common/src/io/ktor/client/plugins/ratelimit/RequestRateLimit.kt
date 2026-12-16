/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.ratelimit

import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlin.time.Duration

internal val RateLimitSelectionsKey = AttributeKey<Map<RateLimitProvider, Duration?>>("RateLimitSelections")
internal val GlobalRateLimitWaitTimeKey = AttributeKey<Duration>("GlobalRateLimitWaitTime")

/**
 * Per-request overrides for the selected rate limit provider.
 */
@KtorDsl
public class RateLimitRequestConfig {
    /**
     * Overrides the specified provider's maximum wait time for this request only.
     * Includes FIFO and token waiting. Zero or negative values reject immediately if admission
     * is unavailable. Set to `null` to use the selected provider's configured value.
     * The override is preserved for retries and redirects.
     */
    public var maxWaitTime: Duration? = null
}

/**
 * Overrides the configured global provider's wait time for this request and its retries and redirects.
 *
 * @param configure sets [RateLimitRequestConfig.maxWaitTime]. An empty block keeps any existing override.
 * Set the wait time to `null` to use the provider's default.
 */
public fun HttpRequestBuilder.global(configure: RateLimitRequestConfig.() -> Unit) {
    val config = RateLimitRequestConfig().apply {
        maxWaitTime = attributes.getOrNull(GlobalRateLimitWaitTimeKey)
        configure()
    }
    val waitTime = config.maxWaitTime
    if (waitTime == null) {
        attributes.remove(GlobalRateLimitWaitTimeKey)
    } else {
        attributes.put(GlobalRateLimitWaitTimeKey, waitTime)
    }
}

@OptIn(InternalAPI::class)
internal fun HttpRequestBuilder.selectRateLimit(
    provider: RateLimitProvider,
    configure: RateLimitRequestConfig.() -> Unit,
) {
    val selections = attributes.getOrNull(RateLimitSelectionsKey).orEmpty()
    val config = RateLimitRequestConfig().apply {
        maxWaitTime = selections[provider]
        configure()
    }
    attributes.put(RateLimitSelectionsKey, selections + (provider to config.maxWaitTime))
    requirePlugin(RateLimit)
}
