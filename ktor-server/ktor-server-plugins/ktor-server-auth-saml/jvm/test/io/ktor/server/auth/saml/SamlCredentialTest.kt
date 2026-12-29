/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.server.auth.saml.protocol.*
import kotlinx.serialization.json.Json
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toJavaInstant

class SamlCredentialTest {

    @Test
    fun `credential extracts nameId and sessionIndex`() {
        val expectedNameId = "user123@example.com"
        val expectedSessionIndex = "session-12345"
        val assertion = SamlTestUtils.createTestAssertion(
            nameId = expectedNameId,
            sessionIndex = expectedSessionIndex,
        )

        val credential = SamlCredential.from(assertion)

        assertEquals(expectedNameId, credential.nameId)
        assertEquals(expectedSessionIndex, credential.sessionIndex)
        assertEquals("test-idp", credential.issuer)
    }

    @Test
    fun `credential extracts attributes`() {
        val assertion = SamlTestUtils.createTestAssertion(
            attributes = mapOf(
                "email" to listOf("user@example.com"),
                "roles" to listOf("admin", "user"),
            ),
        )

        val credential = SamlCredential.from(assertion)

        assertTrue(credential.hasAttribute("email"))
        assertEquals("user@example.com", credential.getAttribute("email"))
        assertEquals(listOf("admin", "user"), credential.getAttributeValues("roles"))
        assertEquals("admin", credential.getAttribute("roles"))
    }

    @Test
    fun `credential throws when NameID is missing`() {
        val assertion = SamlTestUtils.createTestAssertion().apply {
            subject?.nameID = null // Remove the NameID
        }
        assertFailsWith<SamlValidationException> {
            SamlCredential.from(assertion)
        }
    }

    @Test
    fun `credential sessionIndex is null when AuthnStatement is missing`() {
        val assertion = SamlTestUtils.createTestAssertion(sessionIndex = null)
        val credential = SamlCredential.from(assertion)

        assertNull(credential.sessionIndex)
    }

    @Test
    fun `credential missing attribute`() {
        val assertion = SamlTestUtils.createTestAssertion()
        val credential = SamlCredential.from(assertion)

        assertFalse(credential.hasAttribute("nonexistent"))
        assertNull(credential.getAttribute("nonexistent"))
        assertTrue(credential.getAttributeValues("nonexistent").isEmpty())
    }

    @Test
    fun `credential keeps the session expiration of the identity provider`() {
        val expiresAt = Instant.fromEpochSeconds(2_000_000_000)
        val assertion = SamlTestUtils.createTestAssertion()
        assertion.authnStatements.first().sessionNotOnOrAfter = expiresAt.toJavaInstant()

        val credential = SamlCredential.from(assertion)

        assertEquals(expiresAt, credential.sessionExpiresAt)
        assertFalse(credential.isExpired(FixedClock(expiresAt - 1.seconds)))
        assertTrue(credential.isExpired(FixedClock(expiresAt)))
    }

    @Test
    fun `credential without session expiration does not expire`() {
        val credential = SamlCredential.from(SamlTestUtils.createTestAssertion())

        assertNull(credential.sessionExpiresAt)
        assertFalse(credential.isExpired(FixedClock(Instant.DISTANT_FUTURE)))
    }

    @Test
    fun `credential survives serialization`() {
        val assertion = SamlTestUtils.createTestAssertion(
            nameId = "user@example.com",
            sessionIndex = "_session",
            attributes = mapOf("roles" to listOf("admin", "user")),
        )
        assertion.authnStatements.first().sessionNotOnOrAfter = java.time.Instant.ofEpochSecond(2_000_000_000)
        val credential = SamlCredential.from(assertion)

        val restored = Json.decodeFromString<SamlCredential>(Json.encodeToString(credential))

        assertEquals(credential.nameId, restored.nameId)
        assertEquals(credential.sessionIndex, restored.sessionIndex)
        assertEquals(credential.issuer, restored.issuer)
        assertEquals(credential.attributes, restored.attributes)
        assertEquals(credential.sessionExpiresAt, restored.sessionExpiresAt)
    }

    private class FixedClock(private val now: Instant) : Clock {
        override fun now(): Instant = now
    }
}
