/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import java.net.URLEncoder
import kotlin.test.*

class SamlRequestBuilderTest {

    private val assertionConsumerServiceUrl = "http://localhost:8080/saml/acs"
    private val singleSignOnUrl = "http://idp.example.com/sso"
    private val context = SamlTestUtils.createTestContext(
        spEntityId = "test-sp",
        idpMetadata = SamlTestUtils.createTestIdPMetadata(ssoUrl = singleSignOnUrl),
    )

    @Test
    fun `test buildAuthnRequestRedirect generates valid request ID and URL`() {
        val result = context.buildAuthenticationRequestRedirect(assertionConsumerServiceUrl, relayState = null)

        assertNotNull(result.messageId)
        assertTrue(result.messageId.startsWith("_"))
        assertTrue(result.redirectUrl.startsWith(singleSignOnUrl))
        assertTrue(result.redirectUrl.contains("SAMLRequest="))
        assertTrue(result.redirectUrl.startsWith("$singleSignOnUrl?"))

        assertFalse(result.redirectUrl.contains("Signature="))
        assertFalse(result.redirectUrl.contains("SigAlg="))
    }

    @Test
    fun `test buildAuthnRequestRedirect includes RelayState when provided`() {
        val relayState = "/protected/resource"

        val result = context.buildAuthenticationRequestRedirect(assertionConsumerServiceUrl, relayState = relayState)

        assertTrue(result.redirectUrl.contains("RelayState="))
        assertTrue(result.redirectUrl.contains(URLEncoder.encode(relayState, "UTF-8")))
    }

    @Test
    fun `test buildAuthnRequestRedirect generates unique request IDs`() {
        val result1 = context.buildAuthenticationRequestRedirect(assertionConsumerServiceUrl, relayState = null)
        val result2 = context.buildAuthenticationRequestRedirect(assertionConsumerServiceUrl, relayState = null)

        assertNotEquals(result1.messageId, result2.messageId)
    }

    @Test
    fun `test buildAuthnRequestRedirect with forceAuthentication`() {
        val forceAuthnContext = SamlTestUtils.createTestContext(
            spEntityId = "test-sp",
            idpMetadata = SamlTestUtils.createTestIdPMetadata(ssoUrl = singleSignOnUrl),
            configure = { forceAuthentication = true },
        )
        val result = forceAuthnContext.buildAuthenticationRequestRedirect(
            assertionConsumerServiceUrl,
            relayState = null
        )

        assertNotNull(result.messageId)
        assertTrue(result.redirectUrl.contains("SAMLRequest="))
    }

    @Test
    fun `test NameIdFormat constants`() {
        assertEquals("urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress", NameIdFormat.Email.uri)
        assertEquals("urn:oasis:names:tc:SAML:2.0:nameid-format:persistent", NameIdFormat.Persistent.uri)
        assertEquals("urn:oasis:names:tc:SAML:2.0:nameid-format:transient", NameIdFormat.Transient.uri)
        assertEquals("urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified", NameIdFormat.Unspecified.uri)
        assertEquals("urn:custom:format", NameIdFormat("urn:custom:format").uri)
    }
}
