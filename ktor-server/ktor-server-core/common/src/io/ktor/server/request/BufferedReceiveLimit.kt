/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.request

import io.ktor.server.application.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private val BUFFERED_RECEIVE_LIMIT = AttributeKey<BufferedReceiveLimit>("ktor.server.request.bufferedReceiveLimit")
private val BUFFERED_RECEIVE_PERMIT = AttributeKey<Unit>("ktor.server.request.bufferedReceivePermit")

internal expect val DEFAULT_MAX_CONCURRENT_BUFFERED_RECEIVES: Int

private class BufferedReceiveLimit(val semaphore: Semaphore?)

/**
 * Runs [block] while holding one of the application's permits for in-memory receive operations, suspending until
 * a permit is available. Nested calls for the same call reuse the permit that is already held.
 *
 * The number of permits bounds how many request bodies are read into memory and converted at the same time
 * across the application. It defaults to the larger of 64 and one permit per 4 MiB of maximum heap on the JVM,
 * and 256 on other platforms. It can be overridden with the `io.ktor.server.request.maxConcurrentBufferedReceives`
 * system property or `ktor.deployment.maxConcurrentBufferedReceives`; `0` or [Int.MAX_VALUE] disables the limit.
 *
 * @throws IllegalArgumentException if the configured number of permits is negative.
 */
@InternalAPI
public suspend fun <T> ApplicationCall.withBufferedReceivePermit(block: suspend () -> T): T {
    if (attributes.contains(BUFFERED_RECEIVE_PERMIT)) return block()
    val semaphore = application.bufferedReceiveLimit().semaphore ?: return block()
    return semaphore.withPermit {
        attributes.put(BUFFERED_RECEIVE_PERMIT, Unit)
        try {
            block()
        } finally {
            attributes.remove(BUFFERED_RECEIVE_PERMIT)
        }
    }
}

private fun Application.bufferedReceiveLimit(): BufferedReceiveLimit =
    attributes.computeIfAbsent(BUFFERED_RECEIVE_LIMIT) {
        val configuredReceives = environment.config.propertyOrNull("ktor.deployment.maxConcurrentBufferedReceives")
            ?.getString()?.takeIf { it.isNotBlank() }?.toInt()
        val maxReceives = configuredReceives ?: DEFAULT_MAX_CONCURRENT_BUFFERED_RECEIVES
        require(maxReceives >= 0) { "maxConcurrentBufferedReceives must not be negative: $maxReceives" }
        val isEnabled = maxReceives in 1 until Int.MAX_VALUE
        val semaphore = if (isEnabled) Semaphore(maxReceives) else null
        BufferedReceiveLimit(semaphore)
    }
