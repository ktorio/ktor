/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.concurrencylimit

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.utils.io.*
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A config for the [ConcurrencyLimit] plugin.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitConfig)
 */
@KtorDsl
public class ConcurrencyLimitConfig {

    internal val providers: MutableMap<ConcurrencyLimitName, ConcurrencyLimitProvider> = mutableMapOf()
    internal var global: ConcurrencyLimitProvider? = null

    /**
     * Registers a concurrency limit that can be applied to sub-routes via the [io.ktor.server.routing.Route.concurrencyLimit]
     * function. Routes outside a `concurrencyLimit` block are not affected.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitConfig.register)
     *
     * @param name the name of the limit; the default name is used by `concurrencyLimit { }` without arguments.
     * @throws IllegalStateException if a limit with the same [name] is already registered.
     */
    public fun register(
        name: ConcurrencyLimitName = LIMIT_NAME_EMPTY,
        block: ConcurrencyLimitProviderConfig.() -> Unit
    ) {
        check(!providers.containsKey(name)) { "Concurrency limit with name $name is already configured" }
        providers[name] = ConcurrencyLimitProvider(ConcurrencyLimitProviderConfig(name).apply(block))
    }

    /**
     * Registers a concurrency limit that applies to every call of the application, including health check and
     * metrics routes. Prefer [register] with route-scoped limits so that probes are never rejected.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitConfig.global)
     */
    public fun global(block: ConcurrencyLimitProviderConfig.() -> Unit) {
        global = ConcurrencyLimitProvider(ConcurrencyLimitProviderConfig(ConcurrencyLimitName.global).apply(block))
    }
}

/**
 * A name of a registered [ConcurrencyLimit].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitName)
 */
@JvmInline
public value class ConcurrencyLimitName(public val name: String) {
    public companion object {
        /**
         * The name of the limit registered with [ConcurrencyLimitConfig.global].
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitName.Companion.global)
         */
        public val global: ConcurrencyLimitName = ConcurrencyLimitName("KTOR_GLOBAL_CONCURRENCY_LIMIT")
    }
}

/**
 * A config for a single limit inside [ConcurrencyLimitConfig].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitProviderConfig)
 */
@KtorDsl
public class ConcurrencyLimitProviderConfig internal constructor(internal val name: ConcurrencyLimitName) {

    /**
     * The maximum number of calls that may be in flight at the same time for one request key.
     * A call is in flight from the moment it passes the limit until its response body has been written
     * to the engine, it fails, or it is cancelled.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitProviderConfig.maxConcurrent)
     */
    public var maxConcurrent: Int = 0
        set(value) {
            require(value > 0) { "maxConcurrent must be positive, but was $value" }
            field = value
        }

    /**
     * The maximum time a call may wait for a free permit before it is rejected.
     * [Duration.ZERO] (the default) rejects immediately when the limit is full.
     * Waiting calls are held in memory, so keep this short.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitProviderConfig.maxWaitTime)
     */
    public var maxWaitTime: Duration = Duration.ZERO
        set(value) {
            require(!value.isNegative()) { "maxWaitTime must not be negative, but was $value" }
            field = value
        }

    /**
     * The value of the `Retry-After` header sent by the default rejection handler, rounded up to whole seconds.
     * `null` omits the header.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitProviderConfig.retryAfter)
     */
    public var retryAfter: Duration? = 1.seconds

    internal var requestKey: suspend (ApplicationCall) -> Any = { }

    internal var onRejected: suspend (ApplicationCall, ConcurrencyLimiter) -> Unit = { call, _ ->
        retryAfter?.let { call.response.header(HttpHeaders.RetryAfter, it.ceilSeconds()) }
        call.respond(HttpStatusCode.ServiceUnavailable)
    }

    /**
     * Sets a function that returns a key for a request. Requests with different keys have independent limits
     * of [maxConcurrent] each. Keys should have good `equals` and `hashCode` implementations.
     * By default, the key is [Unit], so all requests share one limit.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitProviderConfig.requestKey)
     */
    public fun requestKey(block: suspend (ApplicationCall) -> Any) {
        requestKey = block
    }

    /**
     * Sets a handler that responds to a rejected call. By default, it responds with `503 Service Unavailable`
     * and a `Retry-After` header (see [retryAfter]). If the handler does not respond,
     * `503 Service Unavailable` is sent anyway; a rejected call never reaches the route handler.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimitProviderConfig.onRejected)
     */
    public fun onRejected(block: suspend (call: ApplicationCall, limiter: ConcurrencyLimiter) -> Unit) {
        onRejected = block
    }
}

private fun Duration.ceilSeconds(): String = ((inWholeMilliseconds + 999) / 1000).toString()
