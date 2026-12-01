/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.concurrencylimit

import io.ktor.server.routing.*
import io.ktor.util.*

/**
 * Creates a route with a concurrency limit applied to it.
 *
 * Limits of enclosing `concurrencyLimit` routes apply as well. Each limit is acquired at the route where it is
 * declared, so guards installed between nested limits (such as `authenticate`) run after the enclosing limit
 * and before the inner one. Nesting a limit inside a route that already applies it has no further effect.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.concurrencyLimit)
 *
 * @see [ConcurrencyLimit]
 *
 * @param name the name of a limit registered in the [ConcurrencyLimit] plugin configuration.
 * @throws IllegalStateException if no limit with [name] is registered.
 * @throws IllegalArgumentException if [name] is [ConcurrencyLimitName.global], which applies to every call already.
 */
public fun Route.concurrencyLimit(
    name: ConcurrencyLimitName = LIMIT_NAME_EMPTY,
    build: Route.() -> Unit
): Route {
    require(name != ConcurrencyLimitName.global) {
        "The global concurrency limit applies to every call and cannot be applied to a route"
    }
    val appliedByParent = generateSequence(this) { it.parent }
        .any { it.attributes.getOrNull(ConcurrencyLimitNameKey) == name }

    val limitedRoute = createChild(ConcurrencyLimitRouteSelector(name))
    limitedRoute.attributes.put(ConcurrencyLimitNameKey, name)
    if (!appliedByParent) {
        limitedRoute.install(concurrencyLimitInterceptors(name))
    }
    limitedRoute.build()
    return limitedRoute
}

/**
 * A route node with a concurrency limit, usually created by the [Route.concurrencyLimit] DSL function.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitRouteSelector)
 *
 * @param name of the limit applied to this route.
 */
public class ConcurrencyLimitRouteSelector(public val name: ConcurrencyLimitName) : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int): RouteSelectorEvaluation =
        RouteSelectorEvaluation.Transparent

    override fun toString(): String = "(ConcurrencyLimit ${name.name})"
}

private val ConcurrencyLimitNameKey = AttributeKey<ConcurrencyLimitName>("ConcurrencyLimitNameKey")
