/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.auth.saml.routing.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlin.test.*

class SamlSpMetadataGeneratorTest {

    @BeforeTest
    fun setup() {
        LibSaml.ensureInitialized()
    }

    private fun renderMetadata(sp: SamlServiceProviderMetadata, isLogoutEnabled: Boolean = true): String {
        var xml = ""
        val singleLogoutEndpoint = if (isLogoutEnabled) sp.singleLogoutService else null
        testApplication {
            routing { get("/metadata") { xml = sp.metadataXml(call, singleLogoutEndpoint) } }
            // Endpoint URLs take the scheme, host, and port of the request.
            client.get("/metadata") { header(HttpHeaders.Host, "sp.example.com") }
        }
        return xml
    }

    @Test
    fun `test generates minimal SP metadata`() {
        val spMetadata = SamlServiceProviderMetadata {
            entityId = "https://sp.example.com"
            assertionConsumerServiceUrl = "/saml/acs"
            singleLogout(url = "/saml/slo")
            supportedNameIdFormats = emptyList()
        }
        val metadata = renderMetadata(spMetadata)

        val expected = readTestResource("sp-metadata-minimal.xml")

        assertEquals(expected.normalizeXml(), metadata.normalizeXml())
    }

    @Test
    fun `test generates complete SP metadata with all options`() {
        val credentials = SamlTestUtils.generateTestCredentials()
        val tempKeyStore = SamlTestUtils.createTempKeyStore(credentials)

        val spMetadata = SamlServiceProviderMetadata {
            entityId = "https://sp.example.com/saml/metadata"
            assertionConsumerServiceUrl = "/saml/acs"
            singleLogout(url = "/saml/slo")
            signingCredential = SamlCrypto.loadCredential(
                keystorePath = tempKeyStore.absolutePath,
                keystorePassword = "test-pass",
                keyAlias = "test-key",
                keyPassword = "test-pass"
            )
            supportedNameIdFormats = listOf(
                NameIdFormat.Email,
                NameIdFormat.Persistent,
                NameIdFormat.Transient
            )
            wantAssertionsSigned = true
            organizationName = "Example Corp"
            organizationDisplayName = "Example Corporation"
            organizationUrl = "https://example.com"
            technicalContact {
                givenName = "Tech"
                surname = "Support"
                emailAddress = "tech@example.com"
                telephoneNumber = "+1-555-1234"
            }
            supportContact {
                givenName = "Help"
                surname = "Desk"
                emailAddress = "help@example.com"
            }
        }
        val metadata = renderMetadata(spMetadata)

        val expected = readTestResource("sp-metadata-full.xml")

        assertEquals(expected.normalizeXml(), metadata.normalizeXml().maskCertificates())
    }

    @Test
    fun `test metadata omits SLO when sloUrl is null`() {
        val spMetadata = SamlServiceProviderMetadata {
            entityId = "https://sp.example.com"
            assertionConsumerServiceUrl = "/saml/acs"
        }
        val xml = renderMetadata(spMetadata, isLogoutEnabled = false)

        assertFalse(xml.contains("SingleLogoutService"))
        assertTrue(xml.contains("AssertionConsumerService"))
    }

    @Test
    fun `metadata generator includes encryption certificate for RSA signing credential`() {
        val rsaCredential = SamlTestUtils.generateRsaTestCredentials().credential

        val spMetadata = SamlServiceProviderMetadata {
            entityId = "https://sp.example.com"
            assertionConsumerServiceUrl = "/saml/acs"
            singleLogout(url = "/saml/slo")
            signingCredential = SamlKey(rsaCredential)
            // No separate encryption credential - should use signing credential
        }

        val xml = renderMetadata(spMetadata)

        // Should contain both signing and encryption key descriptors (using the same RSA cert)
        assertTrue(xml.contains("use=\"signing\""), "Metadata should contain signing key descriptor")
        assertTrue(xml.contains("use=\"encryption\""), "Metadata should contain encryption key descriptor")
    }

    @Test
    fun `metadata generator omits encryption certificate for ECDSA signing without encryption credential`() {
        val ecdsaSigningCredential = SamlTestUtils.generateEcdsaTestCredentials().credential

        val spMetadata = SamlServiceProviderMetadata {
            entityId = "https://sp.example.com"
            assertionConsumerServiceUrl = "/saml/acs"
            singleLogout(url = "/saml/slo")
            signingCredential = SamlKey(ecdsaSigningCredential)
            // No encryption credential
        }

        val xml = renderMetadata(spMetadata)

        assertTrue(xml.contains("use=\"signing\""), "Metadata should contain signing key descriptor")
        assertFalse(xml.contains("use=\"encryption\""), "Metadata should not contain encryption key descriptor")
    }

    private fun String.normalizeXml(): String =
        replace(Regex(">[\\s\\n]+<"), "><").trim()

    private fun String.maskCertificates(): String =
        replace(
            Regex("<ds:X509Certificate>[^<]+</ds:X509Certificate>"),
            "<ds:X509Certificate>{{CERTIFICATE}}</ds:X509Certificate>"
        )
}
