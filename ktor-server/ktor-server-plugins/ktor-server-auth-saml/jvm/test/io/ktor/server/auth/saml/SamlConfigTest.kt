/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.http.*
import io.ktor.network.tls.certificates.*
import java.security.cert.X509Certificate
import kotlin.io.encoding.Base64
import kotlin.test.*

class SamlConfigTest {
    @Test
    fun `test default SamlServiceProviderMetadata values`() {
        val metadata = SamlServiceProviderMetadata {}

        assertEquals(null, metadata.entityId)
        assertEquals("/saml/acs", metadata.assertionConsumerServiceUrl)
        assertNull(metadata.singleLogout)
        assertTrue(metadata.wantAssertionsSigned)
    }

    @Test
    fun `test SamlServiceProviderMetadata with custom values`() {
        val metadata = SamlServiceProviderMetadata {
            entityId = "https://example.com"
            assertionConsumerServiceUrl = "/acs"
            singleLogoutEnabled = true
            singleLogout(url = "/slo")
            wantAssertionsSigned = false
        }

        assertEquals("https://example.com", metadata.entityId)
        assertEquals("/acs", metadata.assertionConsumerServiceUrl)
        assertEquals("/slo", checkNotNull(metadata.singleLogout).url)
        assertFalse(metadata.wantAssertionsSigned)
    }

    @Test
    fun `certificate wrapped into lines is parsed`() {
        val wrapped = TEST_CERTIFICATE_BASE64.chunked(76).joinToString(separator = "\n", prefix = "\n", postfix = "\n")
        val metadata = parseSamlIdentityProviderMetadata(
            xml = MINIMAL_IDP_METADATA.replace(TEST_CERTIFICATE_BASE64, wrapped)
        )
        assertEquals(
            TEST_IDP_METADATA.signingCredentials.single().publicKey,
            metadata.signingCredentials.single().publicKey
        )
    }

    @Test
    fun `test idpMetadata parsing`() {
        assertEquals("https://idp.example.com", TEST_IDP_METADATA.entityId)
        assertEquals("https://idp.example.com/sso", TEST_IDP_METADATA.singleSignOnRedirectUrl)
    }

    companion object {
        private val TEST_KEY_STORE = buildKeyStore {
            certificate("test") {
                password = "test"
            }
        }

        private val TEST_CERTIFICATE = TEST_KEY_STORE.getCertificate("test") as X509Certificate

        private val TEST_CERTIFICATE_BASE64 = Base64.encode(TEST_CERTIFICATE.encoded)

        private val MINIMAL_IDP_METADATA = """
        <?xml version="1.0" encoding="UTF-8"?>
        <EntityDescriptor xmlns="urn:oasis:names:tc:SAML:2.0:metadata"
                          xmlns:ds="http://www.w3.org/2000/09/xmldsig#"
                          entityID="https://idp.example.com">
            <IDPSSODescriptor protocolSupportEnumeration="urn:oasis:names:tc:SAML:2.0:protocol">
                <KeyDescriptor use="signing">
                    <ds:KeyInfo>
                        <ds:X509Data>
                            <ds:X509Certificate>$TEST_CERTIFICATE_BASE64</ds:X509Certificate>
                        </ds:X509Data>
                    </ds:KeyInfo>
                </KeyDescriptor>
                <SingleSignOnService Binding="urn:oasis:names:tc:SAML:2.0:bindings:HTTP-Redirect"
                                     Location="https://idp.example.com/sso"/>
            </IDPSSODescriptor>
        </EntityDescriptor>
        """.trimIndent()

        private val TEST_IDP_METADATA = parseSamlIdentityProviderMetadata(xml = MINIMAL_IDP_METADATA)
    }
}
