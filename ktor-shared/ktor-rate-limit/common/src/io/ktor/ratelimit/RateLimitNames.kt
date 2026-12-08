/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.ratelimit

import io.ktor.utils.io.*
import io.ktor.utils.io.locks.*
import kotlinx.atomicfu.atomic
import kotlin.jvm.JvmInline

/**
 * Identifies a rate limit provider.
 *
 * @property name the provider name.
 */
@JvmInline
public value class RateLimitName(public val name: String) {
    public companion object {
        /** The name of the global rate limit provider. */
        @OptIn(InternalAPI::class)
        public val global: RateLimitName
            get() = LIMITER_NAME_GLOBAL
    }
}

/** The reserved name for the global rate limit provider. */
@InternalAPI
public val LIMITER_NAME_GLOBAL: RateLimitName = RateLimitName("KTOR_GLOBAL_RATE_LIMITER")

/** The reserved name for a rate limit provider registered without a name. */
@InternalAPI
public val LIMITER_NAME_EMPTY: RateLimitName = RateLimitName("KTOR_NO_NAME_RATE_LIMITER")

/**
 * Allocates unique provider names for one client or server application.
 *
 * @param generatedNamePrefix the prefix for automatically assigned names.
 */
@InternalAPI
public class RateLimitProviderNames(private val generatedNamePrefix: String) {
    private val lock = reentrantLock()
    private val reserved = mutableSetOf(LIMITER_NAME_GLOBAL, LIMITER_NAME_EMPTY)
    private val assigned = mutableMapOf<RateLimitName, Allocation>()
    private var lastId = 0

    /**
     * Reserves the names of registered providers. Generated names move if a registered name takes priority.
     * @throws IllegalArgumentException if a name was explicitly assigned to another provider.
     */
    public fun reserve(names: Set<RateLimitName>) {
        lock.withLock {
            for (name in names) {
                val allocation = assigned[name]
                require(allocation == null || allocation.generated) {
                    "Rate limit provider '${name.name}' is already configured"
                }
            }

            reserved.addAll(names)
            for (name in names) {
                val allocation = assigned.remove(name) ?: continue
                val replacement = nextName()
                allocation.rename(replacement)
                assigned[replacement] = allocation
            }
        }
    }

    /**
     * Assigns [name], or generates a name when [name] is `null`.
     * @throws IllegalArgumentException if the requested name is taken or reserved.
     */
    public fun allocate(name: String?): Allocation = lock.withLock {
        val value = if (name == null) nextName() else RateLimitName(name)
        require(value !in reserved && value !in assigned) {
            "Rate limit provider name '${value.name}' is already in use or reserved"
        }
        Allocation(value, generated = name == null).also { assigned[value] = it }
    }

    private fun nextName(): RateLimitName {
        var name: RateLimitName
        do {
            name = RateLimitName("$generatedNamePrefix-${++lastId}")
        } while (name in reserved || name in assigned)
        return name
    }

    /** Holds the name assigned to a provider. */
    public class Allocation internal constructor(name: RateLimitName, internal val generated: Boolean) {
        private val current = atomic(name.name)

        /** The provider's effective name. */
        public val value: RateLimitName get() = RateLimitName(current.value)

        internal fun rename(name: RateLimitName) {
            current.value = name.name
        }
    }
}
