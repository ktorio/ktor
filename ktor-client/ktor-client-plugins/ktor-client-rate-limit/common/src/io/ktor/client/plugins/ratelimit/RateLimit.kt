/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.ratelimit

import io.ktor.client.plugins.api.*
import io.ktor.http.*
import io.ktor.ratelimit.*
import io.ktor.util.*
import io.ktor.util.collections.*
import io.ktor.utils.io.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlin.time.Duration

@OptIn(InternalAPI::class)
internal val RateLimitProviderNamesKey = AttributeKey<RateLimitProviderNames>("RateLimitProviderNames")

/**
 * Limits outgoing request attempts, suspending requests in FIFO order until tokens are available.
 *
 * Installing without providers respects server cooldown headers for all requests without imposing a token quota.
 * Cooldowns apply to every request to the same origin (scheme, host, and port), regardless of provider selection.
 * Without providers, waiting requests may resume together when the cooldown expires.
 * The global provider applies automatically; other providers must be selected in each request builder.
 * Each provider and key has an unbounded queue. Each provider allows up to five seconds of waiting by default.
 * A provider with a non-positive maximum wait time rejects immediately when tokens are unavailable.
 * Waiting does not occupy an engine connection, and cancelling a request removes it from the queue.
 * Closing the client cancels waiting requests. Completing an HTTP request does not return consumed tokens.
 * Server cooldowns are checked first, then global and selected providers acquire tokens in selection order.
 * A final cooldown check respects feedback received while waiting for provider tokens.
 * Consumed tokens are not returned if admission to a later provider fails.
 * Server Retry-After and exhausted quota headers postpone future admission for the response's origin,
 * independently of providers. Cooldown waiting continues until the deadline expires or the request is cancelled.
 * Provider wait budgets start after the initial cooldown ends. Tokens already consumed are retained during the
 * final cooldown wait, so several admitted requests can resume together when the cooldown ends.
 * Supports Retry-After seconds and HTTP dates, draft RateLimit items with r/t parameters, legacy RateLimit-Remaining
 * with relative RateLimit-Reset, and X-RateLimit/X-Rate-Limit remaining/reset headers with Unix epoch resets.
 * X-RateLimit-Reset-After is interpreted as relative seconds, including fractional seconds.
 * Server hints do not replace local quotas or automatically retry responses.
 */
@OptIn(InternalAPI::class)
public val RateLimit: ClientPlugin<RateLimitConfig> = createClientPlugin("RateLimit", ::RateLimitConfig) {
    val global = pluginConfig.global
    val providers = pluginConfig.providers.toMap()
    client.attributes.put(
        RateLimitProviderNamesKey,
        RateLimitProviderNames("client-rate-limit").apply { reserve(providers.keys) },
    )
    val queues = RateLimiterQueues()
    val cooldown = RateLimitCooldown()
    val serverCooldownExtractor = pluginConfig.serverCooldownExtractor

    on(SendingRequest) { request, _ ->
        val selections = request.attributes.getOrNull(RateLimitSelectionsKey).orEmpty()
        val applicable = buildList<Pair<RateLimitProvider, Duration?>> {
            val globalSelection = RateLimitSelection.ByName(RateLimitName.global)
            if (global != null) add(global to selections[globalSelection])
            for ((selection, maxWaitTime) in selections) {
                val provider = when (selection) {
                    is RateLimitSelection.ByProvider -> {
                        require(selection.provider.owner === client) {
                            "A rate limit provider can only be used with the client that created it"
                        }
                        selection.provider
                    }

                    is RateLimitSelection.ByName -> {
                        if (selection == globalSelection) continue
                        requireNotNull(providers[selection.name]) {
                            "Rate limit provider '${selection.name.name}' is not registered"
                        }
                    }
                }
                add(provider to maxWaitTime)
            }
        }
        val origin = RateLimitOrigin.from(request.url.build())

        coroutineScope {
            val admission = coroutineContext.job
            val cancellation = request.executionContext.invokeOnCompletion { cause ->
                if (cause != null) {
                    admission.cancel("HTTP request was cancelled while waiting for rate limit tokens", cause)
                }
            }
            try {
                cooldown.await(origin)
                for ((provider, maxWaitTime) in applicable) {
                    val key = provider.requestKey(request)
                    val weight = provider.requestWeight(request, key)
                    require(weight >= 0) {
                        "Rate limit provider '${provider.name.name}' returned a negative request weight ($weight)"
                    }
                    val queue = queues.get(provider, key)
                    try {
                        queue.acquire(weight, maxWaitTime = maxWaitTime ?: provider.maxWaitTime)
                    } catch (cause: RateLimitRejectedException) {
                        val name = when (provider.name) {
                            LIMITER_NAME_GLOBAL -> "global"
                            LIMITER_NAME_EMPTY -> "default"
                            else -> provider.name.name
                        }
                        throw RateLimitRejectedException(
                            cause.maxWaitTime,
                            "Provider $name rejected the ${request.method.value} ${request.url.encodedPath} request: " +
                                cause.message,
                            providerName = provider.name,
                        )
                    }
                }
                cooldown.await(origin)
            } finally {
                cancellation.dispose()
            }
        }
    }

    onResponse { response ->
        val delay = serverCooldownExtractor(response) ?: return@onResponse
        val url = response.call.request.url
        val origin = RateLimitOrigin.from(url)
        cooldown.postpone(origin, delay)
    }

    onClose {
        cooldown.close()
        queues.close()
    }
}

private data class RateLimitOrigin(val scheme: String, val host: String, val port: Int) {
    companion object {
        fun from(url: Url): RateLimitOrigin =
            RateLimitOrigin(url.protocol.name.lowercase(), url.host.lowercase(), url.port)
    }
}

@OptIn(InternalAPI::class)
private class RateLimiterQueues {
    private data class QueueKey(val provider: RateLimitProvider, val requestKey: Any)

    private val queues = ConcurrentMap<QueueKey, RateLimiterQueue>()
    private val closed = atomic(false)

    fun get(provider: RateLimitProvider, key: Any): RateLimiterQueue {
        val queue = queues.computeIfAbsent(QueueKey(provider, key)) {
            RateLimiterQueue(provider.rateLimiterFactory(key), provider.maxWaitTime)
        }
        if (closed.value) queue.close()
        return queue
    }

    fun close() {
        closed.value = true
        queues.values.forEach { it.close() }
    }
}
