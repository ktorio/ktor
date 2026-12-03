/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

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

            assertTrue(cache.tryRecordAssertion("test-assertion-id", expirationTime))
            assertFalse(cache.tryRecordAssertion("test-assertion-id", expirationTime))
            assertTrue(cache.tryRecordAssertion("new-assertion-id", expirationTime))
        }
    }

    @Test
    fun `test expired assertion is not a replay`() = runTest {
        InMemorySamlReplayCache().use { cache ->
            assertTrue(cache.tryRecordAssertion("expired-assertion-id", Clock.System.now() - 10.seconds))
            assertTrue(cache.tryRecordAssertion("expired-assertion-id", Clock.System.now() + 300.seconds))
            assertFalse(cache.tryRecordAssertion("expired-assertion-id", Clock.System.now() + 300.seconds))
        }
    }

    @Test
    fun `test max size enforcement`() = runTest {
        val maxSize = 10
        InMemorySamlReplayCache(maxSize = maxSize).use { cache ->
            val expirationTime = Clock.System.now() + 300.seconds

            // Add more than maxSize assertions
            for (i in 1..15) {
                assertTrue(cache.tryRecordAssertion("assertion-$i", expirationTime))
            }

            assertFalse(cache.tryRecordAssertion("assertion-15", expirationTime), "Recent assertion should be cached")
        }

        assertFailsWith<IllegalArgumentException> { InMemorySamlReplayCache(maxSize = -1) }
    }

    @Test
    fun `test expired entries are evicted before valid ones`() = runTest {
        InMemorySamlReplayCache(maxSize = 2).use { cache ->
            val validTime = Clock.System.now() + 300.seconds

            assertTrue(cache.tryRecordAssertion("expired-assertion", Clock.System.now() - 10.seconds))
            assertTrue(cache.tryRecordAssertion("valid-assertion", validTime))
            assertTrue(cache.tryRecordAssertion("another-assertion", validTime))

            assertFalse(cache.tryRecordAssertion("valid-assertion", validTime))
        }
    }

    @Test
    fun `test concurrent recording accepts an assertion once`() = runTest {
        InMemorySamlReplayCache().use { cache ->
            val expirationTime = Clock.System.now() + 300.seconds

            val results = (0 until 50).map {
                async(Dispatchers.Default) { cache.tryRecordAssertion("same-assertion", expirationTime) }
            }.awaitAll()

            assertEquals(1, results.count { it })
        }
    }
}
