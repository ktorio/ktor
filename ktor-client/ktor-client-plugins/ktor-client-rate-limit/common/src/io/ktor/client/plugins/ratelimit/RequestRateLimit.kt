/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.ratelimit

import io.ktor.client.request.*
import io.ktor.ratelimit.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlin.time.Duration

internal val RateLimitSelectionsKey = AttributeKey<Map<RateLimitSelection, Duration?>>("RateLimitSelections")

internal sealed interface RateLimitSelection {
    data class ByName(val name: RateLimitName) : RateLimitSelection
    data class ByProvider(val provider: RateLimitProvider) : RateLimitSelection
}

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
 * Adds a registered provider to this request and its retries and redirects.
 * Omitting [name] selects the nameless provider. Repeated calls accumulate providers in selection order.
 * Each provider is applied once; selecting it again preserves its original position.
 * The global provider applies before all selected providers.
 * Use [global] to override the global provider's wait time for this request.
 * Tokens consumed from earlier providers are not returned if admission to a later provider fails.
 * [configure] updates overrides only for [name], or the nameless provider when [name] is omitted.
 * Settings from previous calls for the same provider are preserved unless explicitly replaced or reset to `null`.
 * Other providers retain their own settings.
 */
@OptIn(InternalAPI::class)
public fun HttpRequestBuilder.rateLimit(
    name: RateLimitName = LIMITER_NAME_EMPTY,
    configure: RateLimitRequestConfig.() -> Unit = {}
) {
    selectRateLimit(RateLimitSelection.ByName(name), configure)
}

/**
 * Overrides the configured global provider's wait time for this request and its retries and redirects.
 *
 * @param configure sets [RateLimitRequestConfig.maxWaitTime]. Set it to `null` to use the provider's default.
 */
public fun HttpRequestBuilder.global(configure: RateLimitRequestConfig.() -> Unit) {
    rateLimit(RateLimitName.global, configure)
}

internal fun HttpRequestBuilder.selectRateLimit(
    selection: RateLimitSelection,
    configure: RateLimitRequestConfig.() -> Unit,
) {
    val selections = attributes.getOrNull(RateLimitSelectionsKey).orEmpty()
    val config = RateLimitRequestConfig().apply {
        maxWaitTime = selections[selection]
    }.apply(configure)
    attributes.put(RateLimitSelectionsKey, selections + (selection to config.maxWaitTime))
}
