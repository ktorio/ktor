/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.ratelimit

import io.ktor.ratelimit.*
import io.ktor.server.application.*
import io.ktor.server.routing.*
import io.ktor.util.*
import io.ktor.utils.io.*
import io.ktor.ratelimit.RateLimitName as SharedRateLimitName
import io.ktor.ratelimit.RateLimiter as SharedRateLimiter

/**
 * Creates a provider to apply to routes in this application.
 *
 * @param name a unique name for events and metrics. Defaults to a generated name.
 * @param configure configures the limiter factory, request keys, and request weights.
 * @throws IllegalArgumentException if [name] is taken or reserved.
 * @throws IllegalStateException if [configure] does not set a limiter factory.
 */
@OptIn(InternalAPI::class)
public fun Application.rateLimit(
    name: String? = null,
    configure: RateLimitProviderConfig.() -> Unit,
): RateLimitProvider {
    @Suppress("DEPRECATION")
    val config = RateLimitProviderConfig(RateLimitName(name ?: LIMITER_NAME_EMPTY.name)).apply(configure)
    val rules = RateLimitRules(config) { rateLimitProviderNames.allocate(name) }
    return RateLimitProvider(this, rules)
}

/**
 * A provider created by [Application.rateLimit]. All routes using this provider share one limiter per key.
 */
public class RateLimitProvider internal constructor(
    private val application: Application,
    private val rules: RateLimitRules,
) {
    /**
     * The effective name used in rate limit events and metrics.
     * A generated name can change if a provider with that name is registered later.
     */
    public val name: SharedRateLimitName get() = SharedRateLimitName(rules.name.name)

    private val selector = object : RouteSelector() {
        override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
            RouteSelectorEvaluation.Transparent

        override fun toString(): String = "(RateLimit ${rules.name.name})"
    }

    /**
     * Applies this provider to the routes declared by [build].
     *
     * @param path optional path relative to the current route. Omit it to add the block at the current path.
     * @param build declares the routes subject to this limit.
     * @return the route with rate limiting applied.
     * @throws IllegalArgumentException if the route belongs to a different application.
     */
    context(route: Route)
    public operator fun invoke(path: String? = null, build: Route.() -> Unit): Route {
        require(route.application === application) { "A rate limit provider can only be used in its own application" }
        val parent = if (path == null) route else route.createRouteFromPath(path)
        return parent.rateLimitedRoute(selector, rules, build)
    }

    /**
     * Returns the limiter used by requests with [key], creating it if needed without spending tokens.
     *
     * @param key the request key. Defaults to [Unit], the default key for requests.
     * @throws IllegalStateException if the limiter is missing and the provider uses a call-dependent factory.
     */
    public fun getRateLimiter(key: Any = Unit): SharedRateLimiter = rules.getRateLimiter(key)
}

@OptIn(InternalAPI::class)
private val RateLimitProviderNamesKey = AttributeKey<RateLimitProviderNames>("RateLimitProviderNames")

@OptIn(InternalAPI::class)
internal val Application.rateLimitProviderNames: RateLimitProviderNames
    get() = attributes.computeIfAbsent(RateLimitProviderNamesKey) { RateLimitProviderNames("server-rate-limit") }
