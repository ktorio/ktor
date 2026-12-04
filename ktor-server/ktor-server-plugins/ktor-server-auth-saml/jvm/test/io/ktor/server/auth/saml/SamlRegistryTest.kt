/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.testing.*
import kotlinx.coroutines.delay
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private const val RefreshIdp = "https://idp.refresh.example.com"

class SamlRegistryTest {

    @Test
    fun `duplicate provider name is rejected`() = testApplication {
        application {
            val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }
            saml.identityProvider("okta") { configure(idp = "https://idp1.example.com") }

            val failure = assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("okta") { configure(idp = "https://idp2.example.com") }
            }
            assertContains(failure.message.orEmpty(), "okta is already configured")
        }
    }

    @Test
    fun `invalid provider name is rejected`() = testApplication {
        application {
            val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }

            for (name in listOf("Okta", "okta_1", "-okta", "okta-", "")) {
                assertFailsWith<IllegalArgumentException>(name) {
                    saml.identityProvider(name) { configure() }
                }
            }
        }
    }

    @Test
    fun `duplicate pair of service provider and identity provider entity IDs is rejected`() = testApplication {
        application {
            val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }
            saml.identityProvider("first") { configure() }

            assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("second") { configure() }
            }
            // The same identity provider can be registered again for another service provider entity ID.
            saml.identityProvider("third") { configure(sp = "https://sp.example.com/third") }
        }
    }

    @Test
    fun `failed registration releases the provider name`() = testApplication {
        application {
            val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }
            assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("okta") { serviceProvider { entityId = "https://sp.example.com" } }
            }

            saml.identityProvider("okta") { configure() }
        }
    }

    @Test
    fun `exactly one metadata source is required`() = testApplication {
        application {
            val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }

            val none = assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("none") { serviceProvider { entityId = "https://sp.example.com" } }
            }
            assertContains(none.message.orEmpty(), "Found: none")

            val several = assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("several") {
                    configure()
                    metadataUrl = "https://idp.example.com/metadata"
                }
            }
            assertContains(several.message.orEmpty(), "Found: metadataUrl, metadata")
        }
    }

    @Test
    fun `service provider entity ID is required`() = testApplication {
        application {
            val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }

            assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("okta") {
                    metadata = SamlIdentityProviderMetadata(
                        entityId = "https://idp.example.com",
                        singleSignOnRedirectUrl = "https://idp.example.com/sso",
                        signingCredentials = listOf(SamlTestUtils.sharedIdpCredentials.credential),
                    )
                }
            }
        }
    }

    @Test
    fun `configuration mistakes are reported before the metadata is fetched`() = testApplication {
        var fetches = 0
        val mockClient = metadataClient {
            fetches++
            metadataXml("https://idp.example.com", certificateOf(SamlTestUtils.sharedIdpCredentials))
        }
        application {
            val saml = install(Saml) {
                httpClient = mockClient
                metadataRefreshInterval = Duration.ZERO
            }
            fun SamlIdentityProviderConfig.fromUrl() {
                metadataUrl = "https://idp.example.com/metadata"
            }

            assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("blank") {
                    fromUrl()
                    serviceProvider { entityId = " " }
                }
            }
            assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("path") {
                    fromUrl()
                    serviceProvider { entityId = "https://sp.example.com" }
                    loginPath = "sign-in?next=1"
                }
            }
            assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("discarded") {
                    fromUrl()
                    serviceProvider { entityId = "https://sp.example.com" }
                    disableSessions()
                }
            }
            assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("algorithms") {
                    fromUrl()
                    serviceProvider { entityId = "https://sp.example.com" }
                    allowedSignatureAlgorithms = emptySet()
                }
            }
            assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("endpoint") {
                    fromUrl()
                    serviceProvider {
                        entityId = "https://sp.example.com"
                        assertionConsumerServiceUrl = "ftp://sp.example.com/saml/acs"
                    }
                }
            }
            assertEquals(0, fetches)
        }
    }

    @Test
    fun `binding without an endpoint in the metadata is rejected`() = testApplication {
        application {
            val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }

            val failure = assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("okta") {
                    configure()
                    authenticationRequestBinding = SamlBinding.HttpPost
                }
            }
            assertContains(failure.message.orEmpty(), "no Single Sign-On endpoint")
        }
    }

    @Test
    fun `refresh delays are validated`() = testApplication {
        application {
            assertFailsWith<IllegalArgumentException> {
                install(Saml) { metadataRefreshFailureDelay = Duration.ZERO }
            }
        }
    }

    @Test
    fun `logout requires sessions`() = testApplication {
        application {
            val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }

            assertFailsWith<IllegalArgumentException> {
                saml.identityProvider("okta") {
                    configure()
                    disableSessions()
                    logout()
                }
            }
        }
    }

    @Test
    fun `shared service provider configuration applies to every provider and can be overridden`() = testApplication {
        application {
            val saml = install(Saml) {
                metadataRefreshInterval = Duration.ZERO
                serviceProvider {
                    entityId = "https://shared.example.com"
                    organizationName = "Shared"
                }
            }
            val first = saml.identityProvider("first") {
                metadata = SamlIdentityProviderMetadata(
                    entityId = "https://idp.example.com",
                    singleSignOnRedirectUrl = "https://idp.example.com/sso",
                    signingCredentials = listOf(SamlTestUtils.sharedIdpCredentials.credential),
                )
            }
            val second = saml.identityProvider("second") { configure(sp = "https://sp.example.com/second") }

            assertEquals("https://shared.example.com", first.context.serviceProviderEntityId)
            assertEquals("https://sp.example.com/second", second.context.serviceProviderEntityId)
            assertEquals("Shared", second.context.serviceProvider.organizationName)
        }
    }

    @Test
    fun `metadata is fetched from the metadata URL`() = testApplication {
        val mockClient = metadataClient {
            metadataXml("https://idp.discovered.example.com", certificateOf(SamlTestUtils.sharedIdpCredentials))
        }
        application {
            val provider = install(Saml) {
                httpClient = mockClient
                metadataRefreshInterval = Duration.ZERO
            }.identityProvider("discovered") {
                metadataUrl = "https://idp.discovered.example.com/metadata"
                serviceProvider { entityId = "https://sp.example.com/discovered" }
            }
            assertEquals("https://idp.discovered.example.com", provider.currentMetadata().entityId)
        }

        val response = createClient { followRedirects = false }.get("/saml/discovered/login")

        assertEquals(HttpStatusCode.Found, response.status)
        assertTrue(response.headers[HttpHeaders.Location]!!.startsWith("https://idp.discovered.example.com/sso"))
    }

    @Test
    fun `initial metadata fetch is retried and then fails`() = testApplication {
        var attempts = 0
        val failingClient = HttpClient(MockEngine) {
            engine {
                addHandler {
                    attempts++
                    respondError(HttpStatusCode.ServiceUnavailable)
                }
            }
        }
        application {
            val saml = install(Saml) {
                httpClient = failingClient
                initialMetadataAttempts = 3
                initialMetadataRetryDelay = Duration.ZERO
            }

            assertFailsWith<SamlMetadataFetchException> {
                saml.identityProvider("okta") {
                    metadataUrl = "https://idp.example.com/metadata"
                    serviceProvider { entityId = "https://sp.example.com" }
                }
            }
            assertEquals(3, attempts)
        }
    }

    @Test
    fun `metadata refresh swaps the signing certificate`() = testApplication {
        val idp = "https://idp.refresh.example.com"
        val rotated = SamlTestUtils.generateTestCredentials()
        var fetchCount = 0
        val mockClient = metadataClient {
            val credentials = if (++fetchCount == 1) SamlTestUtils.sharedIdpCredentials else rotated
            metadataXml(idp, certificateOf(credentials))
        }
        application {
            install(Saml) {
                httpClient = mockClient
                metadataRefreshInterval = 20.milliseconds
            }.identityProvider("refresh") {
                metadataUrl = "$idp/metadata"
                serviceProvider { entityId = "https://sp.example.com/refresh" }
                allowIdentityProviderInitiatedSingleSignOn = true
                requireDestination = false
            }
        }
        startApplication()
        while (fetchCount < 2) delay(10.milliseconds)
        delay(50.milliseconds)

        val assertion = SamlTestUtils.createTestAssertion(
            nameId = "user@refresh.com",
            issuerEntityId = idp,
            audienceEntityId = "https://sp.example.com/refresh",
            recipientUrl = "http://localhost/saml/refresh/acs",
        )
        SamlTestUtils.signAssertion(assertion, rotated.credential)
        val samlResponse = SamlTestUtils.createTestResponse(assertion = assertion, issuerEntityId = idp)
        val response = createClient { followRedirects = false }.postSamlResponse(
            SamlTestUtils.encodeResponseToBase64(samlResponse),
            url = "/saml/refresh/acs",
        )

        assertEquals(HttpStatusCode.Found, response.status)
    }

    @Test
    fun `signature failure refreshes the metadata at once and not again within the interval`() = testApplication {
        val rotated = SamlTestUtils.generateTestCredentials()
        var fetchCount = 0
        val mockClient = metadataClient {
            val credentials = if (++fetchCount == 1) SamlTestUtils.sharedIdpCredentials else rotated
            metadataXml(RefreshIdp, certificateOf(credentials))
        }
        application {
            install(Saml) {
                httpClient = mockClient
                metadataRefreshInterval = Duration.ZERO
            }.identityProvider("refresh") { configureRefresh() }
        }
        startApplication()
        val client = createClient { followRedirects = false }

        assertEquals(HttpStatusCode.Found, client.postSignedResponse(rotated).status)
        assertEquals(2, fetchCount)

        val unknown = SamlTestUtils.generateTestCredentials()
        assertNotEquals(HttpStatusCode.Found, client.postSignedResponse(unknown).status)
        assertEquals(2, fetchCount)
        assertEquals(HttpStatusCode.Found, client.postSignedResponse(rotated).status)
    }

    @Test
    fun `signature failure does not refresh the metadata when disabled`() = testApplication {
        val rotated = SamlTestUtils.generateTestCredentials()
        var fetchCount = 0
        val mockClient = metadataClient {
            val credentials = if (++fetchCount == 1) SamlTestUtils.sharedIdpCredentials else rotated
            metadataXml(RefreshIdp, certificateOf(credentials))
        }
        application {
            install(Saml) {
                httpClient = mockClient
                metadataRefreshInterval = Duration.ZERO
                metadataRefreshOnSignatureFailure = Duration.ZERO
            }.identityProvider("refresh") { configureRefresh() }
        }
        startApplication()

        val response = createClient { followRedirects = false }.postSignedResponse(rotated)
        assertNotEquals(HttpStatusCode.Found, response.status)
        assertEquals(1, fetchCount)
    }

    @Test
    fun `refreshMetadata fetches the metadata on demand`() = testApplication {
        val rotated = SamlTestUtils.generateTestCredentials()
        var fetchCount = 0
        val mockClient = metadataClient {
            val credentials = if (++fetchCount == 1) SamlTestUtils.sharedIdpCredentials else rotated
            metadataXml(RefreshIdp, certificateOf(credentials))
        }
        application {
            val saml = install(Saml) {
                httpClient = mockClient
                metadataRefreshInterval = Duration.ZERO
            }
            val provider = saml.identityProvider("refresh") { configureRefresh() }
            provider.refreshMetadata()
            assertEquals(2, fetchCount)
            assertEquals(
                rotated.credential.publicKey,
                provider.currentMetadata().signingCredentials.single().publicKey
            )

            val static = saml.identityProvider("static") { configure() }
            assertFailsWith<IllegalStateException> { static.refreshMetadata() }
        }
        startApplication()
    }

    private fun SamlIdentityProviderConfig.configureRefresh() {
        metadataUrl = "$RefreshIdp/metadata"
        serviceProvider { entityId = "https://sp.example.com/refresh" }
        allowIdentityProviderInitiatedSingleSignOn = true
        requireDestination = false
    }

    private suspend fun HttpClient.postSignedResponse(credentials: SamlTestUtils.TestCredentials): HttpResponse {
        val assertion = SamlTestUtils.createTestAssertion(
            nameId = "user@refresh.com",
            issuerEntityId = RefreshIdp,
            audienceEntityId = "https://sp.example.com/refresh",
            recipientUrl = "http://localhost/saml/refresh/acs",
        )
        SamlTestUtils.signAssertion(assertion, credentials.credential)
        val samlResponse = SamlTestUtils.createTestResponse(assertion = assertion, issuerEntityId = RefreshIdp)
        return postSamlResponse(SamlTestUtils.encodeResponseToBase64(samlResponse), url = "/saml/refresh/acs")
    }

    @Test
    fun `failed metadata refresh raises an event and keeps the last metadata`() = testApplication {
        val idp = "https://idp.refresh.example.com"
        var fetchCount = 0
        val mockClient = HttpClient(MockEngine) {
            install(HttpTimeout)
            engine {
                addHandler {
                    if (++fetchCount == 1) {
                        val xml = metadataXml(idp, certificateOf(SamlTestUtils.sharedIdpCredentials))
                        respond(xml, headers = headersOf(HttpHeaders.ContentType, "application/xml"))
                    } else {
                        respondError(HttpStatusCode.ServiceUnavailable)
                    }
                }
            }
        }
        val failures = mutableListOf<SamlMetadataRefreshFailure>()
        lateinit var provider: SamlIdentityProvider
        application {
            monitor.subscribe(SamlMetadataRefreshFailed) { failures += it }
            provider = install(Saml) {
                httpClient = mockClient
                metadataRefreshInterval = 20.milliseconds
                metadataRefreshFailureDelay = 10.milliseconds
            }.identityProvider("refresh") {
                metadataUrl = "$idp/metadata"
                serviceProvider { entityId = "https://sp.example.com/refresh" }
            }
        }
        startApplication()
        while (failures.size < 2) delay(10.milliseconds)

        assertEquals(listOf(1, 2), failures.take(2).map { it.consecutiveFailures })
        assertSame(provider, failures.first().provider)
        assertEquals(idp, provider.currentMetadata().entityId)
    }

    private fun SamlIdentityProviderConfig.configure(
        sp: String = "https://sp.example.com",
        idp: String = "https://idp.example.com",
    ) {
        serviceProvider { entityId = sp }
        metadata = SamlIdentityProviderMetadata(
            entityId = idp,
            singleSignOnRedirectUrl = "$idp/sso",
            signingCredentials = listOf(SamlTestUtils.sharedIdpCredentials.credential),
        )
    }

    private fun metadataClient(xml: () -> String) = HttpClient(MockEngine) {
        install(HttpTimeout)
        engine {
            addHandler { respond(xml(), headers = headersOf(HttpHeaders.ContentType, "application/xml")) }
        }
    }

    private fun certificateOf(credentials: SamlTestUtils.TestCredentials): String =
        Base64.encode(credentials.certificate.encoded)

    private fun metadataXml(entityId: String, certificate: String): String = """
        <?xml version="1.0"?>
        <EntityDescriptor xmlns="urn:oasis:names:tc:SAML:2.0:metadata" entityID="$entityId">
          <IDPSSODescriptor protocolSupportEnumeration="urn:oasis:names:tc:SAML:2.0:protocol">
            <KeyDescriptor use="signing">
              <KeyInfo xmlns="http://www.w3.org/2000/09/xmldsig#">
                <X509Data><X509Certificate>$certificate</X509Certificate></X509Data>
              </KeyInfo>
            </KeyDescriptor>
            <SingleSignOnService Binding="urn:oasis:names:tc:SAML:2.0:bindings:HTTP-Redirect" Location="$entityId/sso"/>
          </IDPSSODescriptor>
        </EntityDescriptor>
    """.trimIndent()
}
