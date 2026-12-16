/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.ratelimit

import io.ktor.ratelimit.*
import io.ktor.server.application.*
import io.ktor.util.*
import io.ktor.util.collections.*
import io.ktor.util.logging.*
import io.ktor.utils.io.*
import io.ktor.ratelimit.RateLimitName as SharedRateLimitName
import io.ktor.ratelimit.RateLimiter as SharedRateLimiter

internal val LOGGER = KtorSimpleLogger("io.ktor.server.plugins.ratelimit.RateLimit")

@Suppress("DEPRECATION")
internal val RateLimiterConfigsRegistryKey =
    AttributeKey<Map<RateLimitName, RateLimitRules>>("RateLimiterConfigsRegistryKey")

private val GlobalRateLimitProviderKey = AttributeKey<RateLimitRules>("GlobalRateLimitProvider")

@OptIn(InternalAPI::class)
@PublicAPICandidate("3.0.0")
@Suppress("DEPRECATION")
// Make it public in 3.0.0 and change Pair to a separate class
internal val RateLimitersForCallKey =
    AttributeKey<List<Pair<RateLimitName, RateLimiter>>>("RateLimitersForCallKey")

/**
 * A plugin that provides rate limiting for incoming requests.
 *
 * An empty configuration applies no limits. Use [Application.rateLimit] to create providers for specific routes.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.ratelimit.RateLimit)
 */
@OptIn(InternalAPI::class)
public val RateLimit: ApplicationPlugin<RateLimitConfig> = createApplicationPlugin("RateLimit", ::RateLimitConfig) {
    val global = pluginConfig.global
    val providers = when {
        global != null -> pluginConfig.providers + (global.name to global)
        else -> pluginConfig.providers.toMap()
    }
    application.rateLimitProviderNames.reserve(providers.keys.mapTo(mutableSetOf()) { SharedRateLimitName(it.name) })
    application.attributes.put(RateLimiterConfigsRegistryKey, providers)

    if (global == null) return@createApplicationPlugin
    application.install(RateLimitApplicationInterceptors) {
        this.providers = listOf(global)
    }
    application.attributes.put(GlobalRateLimitProviderKey, global)
}

/**
 * Looks up the limiter configured by [RateLimitConfig.global]. A missing limiter is created without consuming tokens.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.ratelimit.getGlobalRateLimiter)
 *
 * @param key the request key used by the global provider. Defaults to [Unit].
 * @return the global limiter for [key].
 * @throws IllegalStateException if no global provider is configured or a missing limiter requires an application call.
 */
public fun Application.getGlobalRateLimiter(key: Any = Unit): SharedRateLimiter {
    val provider = checkNotNull(attributes.getOrNull(GlobalRateLimitProviderKey)) {
        "Configure a global rate limit provider in RateLimit before looking up its limiter"
    }
    return provider.getRateLimiter(key)
}

@OptIn(InternalAPI::class)
internal class RateLimitRules(
    config: RateLimitProviderConfig,
    allocateName: (() -> RateLimitProviderNames.Allocation)? = null,
) {
    private val configuredName = config.name
    val requestKey = config.requestKey
    val requestWeight = config.requestWeight
    val modifyResponse = config.modifyResponse
    private val rateLimiterFactory = config.rateLimiterFactory

    @Suppress("DEPRECATION")
    private val rateLimiter = config.rateLimiterProvider

    // TODO: Design safe eviction of unused limiters to bound memory use without resetting consumed quota.
    private val limiters = ConcurrentMap<Any, RateLimiter>()
    private val sharedLimiters = ConcurrentMap<Any, SharedRateLimiter>()

    init {
        check(rateLimiterFactory != null || rateLimiter != null) {
            "Please set rateLimiter or rateLimiterFactory in the plugin install block"
        }
    }

    private val allocatedName = allocateName?.invoke()

    @Suppress("DEPRECATION")
    val name: RateLimitName get() = allocatedName?.value?.let { RateLimitName(it.name) } ?: configuredName

    fun getRateLimiter(call: ApplicationCall, key: Any): RateLimiter = limiters.computeIfAbsent(key) {
        rateLimiterFactory?.invoke(key) ?: checkNotNull(rateLimiter)(call, key)
    }

    fun getRateLimiter(key: Any): SharedRateLimiter {
        val limiter = limiters.computeIfAbsent(key) {
            val factory = checkNotNull(rateLimiterFactory) {
                "Provider '$name' uses a call-dependent factory. " +
                    "Configure rateLimiterFactory to create limiters without a call."
            }
            factory(key)
        }
        return sharedLimiters.computeIfAbsent(key) { limiter.asSharedRateLimiter() }
    }
}
