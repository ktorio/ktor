/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.server.auth.saml.SamlReplayCheckResult.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

class InMemorySamlReplayCacheTest {

    @Test
    fun `test basic replay detection`() = runTest {
        InMemorySamlReplayCache().use { cache ->
            val expirationTime = Clock.System.now() + 300.seconds

            assertEquals(Recorded, cache.recordAssertion("test-assertion-id", expirationTime))
            assertEquals(Replayed, cache.recordAssertion("test-assertion-id", expirationTime))
            assertEquals(Recorded, cache.recordAssertion("new-assertion-id", expirationTime))
        }
    }

    @Test
    fun `test expired assertion is not a replay`() = runTest {
        InMemorySamlReplayCache().use { cache ->
            assertEquals(Recorded, cache.recordAssertion("expired-assertion-id", Clock.System.now() - 10.seconds))
            assertEquals(Recorded, cache.recordAssertion("expired-assertion-id", Clock.System.now() + 300.seconds))
            assertEquals(Replayed, cache.recordAssertion("expired-assertion-id", Clock.System.now() + 300.seconds))
        }
    }

    @Test
    fun `test valid entries are not evicted when the cache is full`() = runTest {
        InMemorySamlReplayCache(maxSize = 10).use { cache ->
            val expirationTime = Clock.System.now() + 300.seconds

            for (i in 1..10) {
                assertEquals(Recorded, cache.recordAssertion("assertion-$i", expirationTime))
            }

            assertEquals(CapacityExceeded, cache.recordAssertion("assertion-11", expirationTime))
            for (i in 1..10) {
                assertEquals(Replayed, cache.recordAssertion("assertion-$i", expirationTime))
            }
        }

        assertFailsWith<IllegalArgumentException> { InMemorySamlReplayCache(maxSize = -1) }
    }

    @Test
    fun `test expired entries are evicted before new ones are rejected`() = runTest {
        InMemorySamlReplayCache(maxSize = 2).use { cache ->
            val validTime = Clock.System.now() + 300.seconds

            assertEquals(Recorded, cache.recordAssertion("expired-assertion", Clock.System.now() - 10.seconds))
            assertEquals(Recorded, cache.recordAssertion("valid-assertion", validTime))
            assertEquals(Recorded, cache.recordAssertion("another-assertion", validTime))

            assertEquals(Replayed, cache.recordAssertion("valid-assertion", validTime))
        }
    }

    @Test
    fun `test concurrent recording accepts an assertion once`() = runTest {
        InMemorySamlReplayCache().use { cache ->
            val expirationTime = Clock.System.now() + 300.seconds

            val results = (0 until 50).map {
                async(Dispatchers.Default) { cache.recordAssertion("same-assertion", expirationTime) }
            }.awaitAll()

            assertEquals(1, results.count { it == Recorded })
        }
    }
}
