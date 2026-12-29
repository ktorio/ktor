/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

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
        assertEquals("/saml/slo", metadata.singleLogoutOptions.url)
        assertTrue(metadata.wantAssertionsSigned)
    }

    @Test
    fun `test SamlServiceProviderMetadata with custom values`() {
        val metadata = SamlServiceProviderMetadata {
            entityId = "https://example.com"
            assertionConsumerServiceUrl = "/acs"
            singleLogout(url = "/slo")
            wantAssertionsSigned = false
        }

        assertEquals("https://example.com", metadata.entityId)
        assertEquals("/acs", metadata.assertionConsumerServiceUrl)
        assertEquals("/slo", metadata.singleLogoutOptions.url)
        assertFalse(metadata.wantAssertionsSigned)
    }

    @Test
    fun `certificate wrapped into lines is parsed`() {
        val wrapped = TEST_CERTIFICATE_BASE64.chunked(76).joinToString(separator = "\n", prefix = "\n", postfix = "\n")
        val metadata = parseSamlIdentityProviderMetadata(
            xml = idpMetadataXml(IDP_ENTITY_ID, wrapped)
        )
        assertEquals(
            TEST_IDP_METADATA.signingCredentials.single().publicKey,
            metadata.signingCredentials.single().publicKey
        )
    }

    @Test
    fun `invalid metadata is reported with SamlInvalidMetadataException`() {
        val invalidDocuments = listOf(
            "not xml",
            "<Other xmlns=\"urn:example\"/>",
            idpMetadataXml(IDP_ENTITY_ID, "not base64 !"),
            idpMetadataXml(IDP_ENTITY_ID, "AAAA"),
        )
        for (xml in invalidDocuments) {
            assertFailsWith<SamlInvalidMetadataException>(xml) { parseSamlIdentityProviderMetadata(xml) }
        }
    }

    @Test
    fun `certificate of a key descriptor without use is trusted for signing`() {
        val signingXml = idpMetadataXml(IDP_ENTITY_ID, TEST_CERTIFICATE_BASE64)
        val unspecifiedXml = signingXml.replace(" use=\"signing\"", "")
        assertNotEquals(signingXml, unspecifiedXml)

        val metadata = parseSamlIdentityProviderMetadata(unspecifiedXml)
        assertEquals(
            TEST_IDP_METADATA.signingCredentials.single().publicKey,
            metadata.signingCredentials.single().publicKey
        )

        val encryptionXml = signingXml.replace("use=\"signing\"", "use=\"encryption\"")
        assertFailsWith<SamlInvalidMetadataException> { parseSamlIdentityProviderMetadata(encryptionXml) }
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

        private const val IDP_ENTITY_ID = "https://idp.example.com"

        private val TEST_IDP_METADATA =
            parseSamlIdentityProviderMetadata(xml = idpMetadataXml(IDP_ENTITY_ID, TEST_CERTIFICATE_BASE64))
    }
}
