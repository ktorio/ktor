/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.plugins.concurrencylimit

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.util.*
import io.ktor.util.logging.*
import io.ktor.util.pipeline.*

internal val LOGGER = KtorSimpleLogger("io.ktor.server.plugins.concurrencylimit.ConcurrencyLimit")
internal val LIMIT_NAME_EMPTY = ConcurrencyLimitName("KTOR_NO_NAME_CONCURRENCY_LIMIT")

internal val ConcurrencyLimitersKey =
    AttributeKey<Map<ConcurrencyLimitName, ConcurrencyLimitProvider>>("ConcurrencyLimitersKey")

/**
 * A plugin that caps the number of calls in flight at the same time.
 *
 * Unlike the `RateLimit` plugin, which limits the number of requests per time window,
 * this plugin limits how many calls are processed concurrently. When a limit is full, a call is rejected
 * immediately with `503 Service Unavailable` and `Retry-After` (configurable), instead of being queued.
 * A permit is held until the response body has been written to the engine, and is released when the call
 * completes, fails, or is cancelled.
 *
 * On cancellation, the permit is released once the cancellation has unwound the route handler, including its
 * structured child coroutines (for example, those started inside `coroutineScope { }`). Blocking calls that
 * ignore cancellation hold the permit until they return. Coroutines that outlive the handler are not counted:
 * this includes ones launched on the call itself (`call.launch`, `call.async`) or on the application.
 * Use `coroutineScope { }` inside the handler for work that should count against the limit.
 *
 * Limits are route-scoped: register them here and apply them with [io.ktor.server.routing.Route.concurrencyLimit].
 * Routes outside a `concurrencyLimit` block, such as health checks and metrics, are never limited.
 *
 * ```kotlin
 * install(ConcurrencyLimit) {
 *     register(ConcurrencyLimitName("ingest")) {
 *         maxConcurrent = 64
 *     }
 * }
 * routing {
 *     concurrencyLimit(ConcurrencyLimitName("ingest")) {
 *         post("/webhook") { ... }
 *     }
 * }
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.ConcurrencyLimit)
 */
public val ConcurrencyLimit: ApplicationPlugin<ConcurrencyLimitConfig> =
    createApplicationPlugin("ConcurrencyLimit", ::ConcurrencyLimitConfig) {
        val global = pluginConfig.global
        val providers = when {
            global != null -> pluginConfig.providers + (ConcurrencyLimitName.global to global)
            else -> pluginConfig.providers.toMap()
        }
        check(providers.isNotEmpty()) { "At least one concurrency limit must be registered" }
        application.attributes.put(ConcurrencyLimitersKey, providers)

        if (global == null) return@createApplicationPlugin
        application.install(ConcurrencyLimitApplicationInterceptors)
    }

/**
 * Returns the limiters registered in the [ConcurrencyLimit] plugin, keyed by name.
 * The global limiter, if configured, is included as well.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.concurrencyLimiters)
 */
public val Application.concurrencyLimiters: Map<ConcurrencyLimitName, ConcurrencyLimiter>
    get() = attributes.getOrNull(ConcurrencyLimitersKey).orEmpty().mapValues { it.value.limiter }

/**
 * Returns the limiter registered with [name] in the [ConcurrencyLimit] plugin.
 * Use [ConcurrencyLimitName.global] for the global limiter.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.plugins.concurrencylimit.getConcurrencyLimiter)
 *
 * @throws IllegalStateException if no limit with [name] is registered.
 */
public fun Application.getConcurrencyLimiter(name: ConcurrencyLimitName = LIMIT_NAME_EMPTY): ConcurrencyLimiter =
    concurrencyLimiters[name] ?: error("Concurrency limit with name ${name.name} is not configured")

internal class ConcurrencyLimitProvider(config: ConcurrencyLimitProviderConfig) {
    val name = config.name
    val requestKey = config.requestKey
    val onRejected = config.onRejected
    val limiter = ConcurrencyLimiter(
        name = config.name,
        limit = config.maxConcurrent.takeIf { it > 0 }
            ?: error("Please set maxConcurrent for concurrency limit ${name.name}"),
        maxWaitTime = config.maxWaitTime,
    )
}

/**
 * Wraps the rest of the call pipeline (route handler and response sending) so that the permit is released
 * after the response body has been written, or the call has failed or been cancelled.
 */
private class AroundPhase(
    private val phase: PipelinePhase
) : Hook<suspend (call: ApplicationCall, proceed: suspend () -> Unit) -> Unit> {
    override fun install(
        pipeline: ApplicationCallPipeline,
        handler: suspend (call: ApplicationCall, proceed: suspend () -> Unit) -> Unit
    ) {
        pipeline.intercept(phase) { handler(call) { proceed() } }
    }
}

/**
 * Creates the route-scoped plugin that applies the limit [name] at the route where it is installed.
 *
 * Each limit gets a plugin of its own: a route-scoped plugin only runs its installation closest to the matched
 * route, so sharing one plugin between nested `concurrencyLimit` routes would move the enclosing limits down
 * to the innermost route, after any guards (such as authentication) installed between them.
 */
internal fun concurrencyLimitInterceptors(name: ConcurrencyLimitName): RouteScopedPlugin<Unit> =
    createRouteScopedPlugin("ConcurrencyLimitInterceptors(${name.name})") {
        val provider = application.providerFor(name)
        on(AroundPhase(ApplicationCallPipeline.Validators)) { call, proceed ->
            withPermit(call, provider, proceed)
        }
    }

internal val ConcurrencyLimitApplicationInterceptors =
    createApplicationPlugin("ConcurrencyLimitApplicationInterceptors") {
        val provider = application.providerFor(ConcurrencyLimitName.global)
        on(AroundPhase(ApplicationCallPipeline.Plugins)) { call, proceed ->
            withPermit(call, provider, proceed)
        }
    }

private fun Application.providerFor(name: ConcurrencyLimitName): ConcurrencyLimitProvider =
    attributes.getOrNull(ConcurrencyLimitersKey)?.get(name) ?: error(
        "Concurrency limit with name ${name.name} is not configured. " +
            "Make sure that you install the ConcurrencyLimit plugin before you use it in Routing"
    )

private suspend fun withPermit(
    call: ApplicationCall,
    provider: ConcurrencyLimitProvider,
    proceed: suspend () -> Unit,
) {
    if (call.isHandled) return

    val key = provider.requestKey(call)
    val permit = provider.limiter.acquire(key)
    if (permit == null) {
        LOGGER.trace { "Rejecting ${call.request.uri}: concurrency limit ${provider.name.name} is full" }
        provider.onRejected(call, provider.limiter)
        if (!call.isHandled) call.respond(HttpStatusCode.ServiceUnavailable)
        return
    }
    try {
        proceed()
    } finally {
        provider.limiter.release(permit)
    }
}
