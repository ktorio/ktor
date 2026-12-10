/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * SAML assertion replay protection.
 *
 * ## Security Consideration
 *
 * According to OWASP SAML Security Cheat Sheet, Service Providers MUST track
 * assertion IDs for at least the validity period of the assertion to prevent replay attacks.
 *
 * ## Implementation Requirements
 *
 * **Cache TTL**: The cache must retain assertion IDs for at least as long as the assertion's
 * validity period (typically defined by the `NotOnOrAfter` condition). If entries are evicted
 * too early, replay attacks become possible within the remaining validity window.
 *
 * **Capacity**: An implementation that cannot keep another record must not evict one that is still valid.
 * It returns [SamlReplayCheckResult.CapacityExceeded] instead, which rejects the assertion.
 *
 * @see <a href="https://cheatsheetseries.owasp.org/cheatsheets/SAML_Security_Cheat_Sheet.html">OWASP SAML Security</a>
 * @see InMemorySamlReplayCache
 */
@ExperimentalKtorApi
public interface SamlReplayCache : AutoCloseable {
    /**
     * Atomically checks if an assertion ID has been seen and records it if not.
     *
     * The check and the record must be one atomic operation: otherwise two concurrent requests with the same
     * assertion could both be accepted.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlReplayCache.tryRecordAssertion)
     *
     * @param assertionId The unique assertion ID to check and record
     * @param expirationTime The expiration time of the assertion (used for cache eviction)
     * @return whether the assertion was recorded. Only [SamlReplayCheckResult.Recorded] accepts the assertion.
     */
    public suspend fun recordAssertion(assertionId: String, expirationTime: Instant): SamlReplayCheckResult
}

/**
 * The outcome of [SamlReplayCache.recordAssertion].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlReplayCheckResult)
 */
@ExperimentalKtorApi
public interface SamlReplayCheckResult {
    /** The assertion was not seen before and is recorded now. */
    public object Recorded : SamlReplayCheckResult

    /** The assertion was already recorded, so this is a replay. */
    public object Replayed : SamlReplayCheckResult

    /** The assertion could not be recorded, because the cache is full of records that are still valid. */
    public object CapacityExceeded : SamlReplayCheckResult
}

/**
 * In-memory implementation of SamlReplayCache using coroutines.
 *
 * This implementation uses a Mutex-protected map to store assertion IDs in memory.
 *
 * ## Important Limitations
 *
 * **Single-Instance Only**: This cache stores data in-process memory and is NOT shared
 * across multiple application instances. In clustered or load-balanced deployments,
 * each instance maintains its own independent cache, which means:
 * - An assertion processed by Instance A can be replayed to Instance B
 * - Replay protection is effectively disabled in multi-instance environments
 *
 * For production deployments with multiple instances, implement a distributed cache
 * using Redis, Memcached, a database, or another shared storage mechanism.
 * See [SamlReplayCache] documentation for implementation examples.
 *
 * **Memory Considerations**: The cache grows with each unique assertion until entries
 * expire or the [maxSize] limit is reached. Ensure adequate memory for your expected
 * authentication volume.
 *
 * ## Eviction Policy
 *
 * Assertion IDs are automatically evicted after their expiration time to prevent
 * unbounded memory growth. A background coroutine removes expired entries
 * every 5 minutes. A record that is still valid is never evicted, because its assertion could then be replayed.
 * When [maxSize] records are valid, new assertions are rejected with [SamlReplayCheckResult.CapacityExceeded]
 * until some of the records expire.
 *
 * ## Cache TTL
 *
 * Entries are stored until their `expirationTime` (derived from the assertion's
 * `NotOnOrAfter` condition). This ensures replay protection remains effective
 * for the entire validity period of each assertion.
 *
 * @property maxSize Maximum number of valid assertion IDs to cache (default: 100,000).
 *                   When this limit is reached, new assertions are rejected until records expire.
 * @param parentScope Optional parent scope for cleanup coroutine lifecycle management
 */
@ExperimentalKtorApi
public class InMemorySamlReplayCache(
    private val maxSize: Int = 100_000,
    parentScope: CoroutineScope? = null
) : SamlReplayCache {

    private val cache = mutableMapOf<String, Instant>()
    private val mutex = Mutex()
    private val scope = parentScope ?: CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val cleanupJob: Job

    init {
        require(maxSize > 0) { "maxSize must be positive, got: $maxSize" }

        cleanupJob = scope.launch {
            while (isActive) {
                delay(5.minutes)
                cleanupExpiredEntries()
            }
        }
    }

    /**
     * Closes the replay cache and cancels the cleanup coroutine.
     * Should be called when the cache is no longer needed.
     */
    public override fun close() {
        cleanupJob.cancel()
    }

    override suspend fun recordAssertion(assertionId: String, expirationTime: Instant): SamlReplayCheckResult =
        mutex.withLock {
            val now = Clock.System.now()
            val recordedExpiration = cache[assertionId]
            if (recordedExpiration != null && recordedExpiration > now) {
                return SamlReplayCheckResult.Replayed
            }
            if (cache.size >= maxSize) {
                removeExpiredEntries(now)
            }
            if (cache.size >= maxSize && assertionId !in cache) {
                return SamlReplayCheckResult.CapacityExceeded
            }
            cache[assertionId] = expirationTime
            return SamlReplayCheckResult.Recorded
        }

    private suspend fun cleanupExpiredEntries() = mutex.withLock {
        removeExpiredEntries(Clock.System.now())
    }

    private fun removeExpiredEntries(now: Instant) {
        cache.values.removeAll { it < now }
    }
}
