/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.http.*
import io.ktor.network.tls.certificates.*
import io.ktor.server.auth.saml.protocol.*
import kotlinx.coroutines.test.runTest
import org.opensaml.saml.saml2.core.NameIDType
import org.opensaml.saml.saml2.core.StatusCode
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SamlLogoutTest {

    @Test
    fun `build logout request redirect with and without signing`() {
        val credentials = SamlTestUtils.generateTestCredentials()

        val unsignedResult = logoutContext().buildLogoutRequest(
            credential = credential(sessionIndex = "_session123"),
            relayState = "/dashboard",
        )
        assertIs<SamlOutboundMessage.Redirect>(unsignedResult)
        assertTrue(unsignedResult.messageId.startsWith("_"))
        assertTrue(unsignedResult.redirectUrl.startsWith("https://idp.example.com/saml/slo"))
        assertTrue(unsignedResult.redirectUrl.contains("SAMLRequest="))
        assertTrue(unsignedResult.redirectUrl.contains("RelayState="))
        assertFalse(unsignedResult.redirectUrl.contains("Signature="))

        val signedResult = logoutContext(
            signingCredential = credentials.credential
        ).buildLogoutRequest(credential(sessionIndex = null))
        assertIs<SamlOutboundMessage.Redirect>(signedResult)
        assertTrue(signedResult.redirectUrl.contains("SAMLRequest="))
        assertTrue(signedResult.redirectUrl.contains("SigAlg="))
        assertTrue(signedResult.redirectUrl.contains("Signature="))
    }

    @Test
    fun `logout request names the subject as the identity provider issued it`() {
        val assertion = SamlTestUtils.createTestAssertion(
            nameId = "persistent-id",
            nameIdFormat = NameIDType.PERSISTENT,
            nameQualifier = "https://idp.example.com",
            spNameQualifier = "https://sp.example.com",
        )

        val result = logoutContext().buildLogoutRequest(SamlCredential.from(assertion))

        assertIs<SamlOutboundMessage.Redirect>(result)
        val message = assertNotNull(Url(result.redirectUrl).parameters["SAMLRequest"]).decodeRedirectSamlMessage()
        assertContains(message, "Format=\"${NameIDType.PERSISTENT}\"")
        assertContains(message, "NameQualifier=\"https://idp.example.com\"")
        assertContains(message, "SPNameQualifier=\"https://sp.example.com\"")
    }

    @Test
    fun `redirect signature does not cover the parameters of the endpoint`() {
        val credentials = SamlTestUtils.generateTestCredentials()
        val context = logoutContext(
            signingCredential = credentials.credential,
            sloUrl = "https://idp.example.com/saml/slo?tenant=123",
        )

        val result = context.buildLogoutRequest(credential(), relayState = "/dashboard")

        assertIs<SamlOutboundMessage.Redirect>(result)
        val url = Url(result.redirectUrl)
        assertEquals("123", url.parameters["tenant"])
        val spMetadata = SamlIdentityProviderMetadata(
            entityId = "https://sp.example.com",
            signingCredentials = listOf(credentials.credential),
            singleSignOnRedirectUrl = "https://sp.example.com/sso",
        )
        val verifier = SamlSignatureVerifier(spMetadata)
        verifier.verifyQueryString(
            queryString = url.encodedQuery,
            signatureBase64 = assertNotNull(url.parameters["Signature"]),
            signatureAlgorithmUri = assertNotNull(url.parameters["SigAlg"]),
        )
    }

    @Test
    fun `inflating a redirect message larger than the limit is rejected`() {
        val message = "a".repeat(10_000).encodeSamlMessage(deflate = true)

        assertEquals("a".repeat(10_000), message.decodeSamlMessage(isDeflated = true, maxInflatedSize = 10_000))
        assertFailsWith<SamlValidationException> {
            message.decodeSamlMessage(isDeflated = true, maxInflatedSize = 9_999)
        }
    }

    @Test
    fun `build logout request post with and without signing`() {
        val credentials = SamlTestUtils.generateTestCredentials()

        val unsignedResult = logoutContext(binding = SamlBinding.HttpPost).buildLogoutRequest(
            credential = credential(sessionIndex = "_session123"),
            relayState = "/dashboard",
        )
        assertIs<SamlOutboundMessage.Post>(unsignedResult)
        assertTrue(unsignedResult.messageId.startsWith("_"))
        assertEquals("https://idp.example.com/saml/slo", unsignedResult.message.destinationUrl)
        assertEquals("SAMLRequest", unsignedResult.message.parameterName)
        assertTrue(unsignedResult.message.parameterValue.isNotBlank())

        val html = unsignedResult.message.toAutoSubmitHtml()
        assertTrue(html.contains("name=\"SAMLRequest\""))
        assertTrue(html.contains("name=\"RelayState\""))

        val signedResult = logoutContext(SamlBinding.HttpPost, credentials.credential).buildLogoutRequest(credential())
        assertIs<SamlOutboundMessage.Post>(signedResult)
        assertTrue(signedResult.message.parameterValue.isNotBlank())
    }

    @Test
    fun `build logout response post`() {
        val result = logoutContext(binding = SamlBinding.HttpPost).buildLogoutResponse(
            inResponseTo = "_request123",
            relayState = "/home"
        )
        assertIs<SamlOutboundMessage.Post>(result)
        assertEquals("SAMLResponse", result.message.parameterName)
        assertTrue(result.message.parameterValue.isNotBlank())

        val html = result.message.toAutoSubmitHtml()
        assertTrue(html.contains("name=\"SAMLResponse\""))
        assertTrue(html.contains("name=\"RelayState\""))
    }

    private fun credential(sessionIndex: String? = null) = SamlCredential(
        nameId = "user@example.com",
        sessionIndex = sessionIndex,
        issuer = null,
        attributes = emptyMap(),
    )

    private fun logoutContext(
        binding: SamlBinding = SamlBinding.HttpRedirect,
        signingCredential: org.opensaml.security.x509.BasicX509Credential? = null,
        sloUrl: String = "https://idp.example.com/saml/slo",
    ): SamlContext = SamlTestUtils.createTestContext(
        spEntityId = "https://sp.example.com",
        signingCredential = signingCredential,
        idpMetadata = SamlTestUtils.createTestIdPMetadata(sloUrl = sloUrl),
        serviceProvider = { singleLogout { this.binding = binding } },
    )

    @Test
    fun `process logout response with different status codes`() = runTest {
        val idpMetadata = SamlTestUtils.createTestIdPMetadata()
        val processor = createProcessor(idpMetadata)

        val successResponse = SamlTestUtils.createLogoutResponse(
            inResponseTo = "_request123",
            statusCode = StatusCode.SUCCESS,
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo"
        )
        val successResult = processor.processResponse(
            samlResponseBase64 = SamlTestUtils.encodeForPost(successResponse),
            expectedRequestId = "_request123",
            binding = SamlBinding.HttpPost
        )
        assertTrue(successResult.isSuccess)
        assertEquals(StatusCode.SUCCESS, successResult.statusCode)

        val failedResponse = SamlTestUtils.createLogoutResponse(
            inResponseTo = "_request456",
            statusCode = StatusCode.RESPONDER,
            statusMessage = "Logout failed at IdP",
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo"
        )
        val failedResult = processor.processResponse(
            samlResponseBase64 = SamlTestUtils.encodeForPost(failedResponse),
            expectedRequestId = "_request456",
            binding = SamlBinding.HttpPost
        )
        assertFalse(failedResult.isSuccess)
        assertEquals(StatusCode.RESPONDER, failedResult.statusCode)
        assertEquals("Logout failed at IdP", failedResult.statusMessage)
    }

    @Test
    fun `process logout response validation failures`() = runTest {
        val idpMetadata = SamlTestUtils.createTestIdPMetadata()
        val processor = createProcessor(idpMetadata)

        val mismatchedInResponseTo = SamlTestUtils.createLogoutResponse(
            inResponseTo = "_different_request",
            statusCode = StatusCode.SUCCESS,
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo"
        )
        assertFailsWith<SamlValidationException> {
            processor.processResponse(
                samlResponseBase64 = SamlTestUtils.encodeForPost(mismatchedInResponseTo),
                expectedRequestId = "_request123",
                binding = SamlBinding.HttpPost
            )
        }

        val wrongIssuer = SamlTestUtils.createLogoutResponse(
            inResponseTo = "_request123",
            statusCode = StatusCode.SUCCESS,
            issuer = "https://malicious-idp.example.com",
            destination = "https://sp.example.com/saml/slo"
        )
        assertFailsWith<SamlValidationException> {
            processor.processResponse(
                samlResponseBase64 = SamlTestUtils.encodeForPost(wrongIssuer),
                expectedRequestId = "_request123",
                binding = SamlBinding.HttpPost
            )
        }
    }

    @Test
    fun `IdP metadata SLO URL parsing`() {
        val withSloUrl = parseSamlIdentityProviderMetadata(
            xml = idpMetadataXml("https://idp.example.com", TEST_CERTIFICATE_BASE64, withSingleLogout = true),
            validateCertificateExpiration = false
        )
        assertEquals("https://idp.example.com", withSloUrl.entityId)
        assertEquals("https://idp.example.com/sso", withSloUrl.singleSignOnRedirectUrl)
        assertEquals("https://idp.example.com/slo", withSloUrl.singleLogoutRedirectUrl)
        assertEquals("https://idp.example.com/slo-post", withSloUrl.singleLogoutPostUrl)

        val withoutSloUrl = parseSamlIdentityProviderMetadata(
            xml = idpMetadataXml("https://idp.example.com", TEST_CERTIFICATE_BASE64),
            validateCertificateExpiration = false
        )
        assertEquals("https://idp.example.com", withoutSloUrl.entityId)
        assertEquals("https://idp.example.com/sso", withoutSloUrl.singleSignOnRedirectUrl)
        assertNull(withoutSloUrl.singleLogoutRedirectUrl)
    }

    @Test
    fun `HTTP-Redirect signature verification for requests and responses`() = runTest {
        val credentials = SamlTestUtils.sharedIdpCredentials
        val idpMetadata = SamlTestUtils.createTestIdPMetadataWithSlo(credentials = credentials)
        val processor = createProcessor(
            idpMetadata = idpMetadata,
            requireSignedLogout = true,
        )

        val signedRequest = SamlTestUtils.createSignedLogoutRequestRedirect(
            credentials = credentials,
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            nameId = "user@example.com",
            sessionIndex = "_session123"
        )
        val requestResult = processor.processRequest(
            samlRequestBase64 = signedRequest.samlMessageBase64,
            binding = SamlBinding.HttpRedirect,
            queryString = signedRequest.fullQueryString,
            signature = signedRequest.signatureBase64,
            signatureAlgorithm = signedRequest.signatureAlgorithmUri
        )
        assertEquals("user@example.com", requestResult.nameId)
        assertEquals("_session123", requestResult.sessionIndexes.single())

        val signedResponse = SamlTestUtils.createSignedLogoutResponseRedirect(
            credentials = credentials,
            inResponseTo = "_request123",
            statusCode = StatusCode.SUCCESS,
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo"
        )
        val responseResult = processor.processResponse(
            samlResponseBase64 = signedResponse.samlMessageBase64,
            expectedRequestId = "_request123",
            binding = SamlBinding.HttpRedirect,
            queryString = signedResponse.fullQueryString,
            signature = signedResponse.signatureBase64,
            signatureAlgorithm = signedResponse.signatureAlgorithmUri
        )
        assertTrue(responseResult.isSuccess)
    }

    @Test
    fun `signature verification failures`() = runTest {
        val signingCredentials = SamlTestUtils.generateTestCredentials()
        val verificationCredentials = SamlTestUtils.generateTestCredentials()
        val idpMetadata = SamlTestUtils.createTestIdPMetadataWithSlo(credentials = verificationCredentials)
        val processor = createProcessor(
            idpMetadata = idpMetadata,
            requireSignedLogout = true,
        )

        val wrongKey = SamlTestUtils.createSignedLogoutRequestRedirect(
            credentials = signingCredentials,
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            nameId = "user@example.com"
        )
        assertFailsWith<SamlValidationException> {
            processor.processRequest(
                samlRequestBase64 = wrongKey.samlMessageBase64,
                binding = SamlBinding.HttpRedirect,
                queryString = wrongKey.fullQueryString
            )
        }

        val validCredentials = SamlTestUtils.sharedIdpCredentials
        val validMetadata = SamlTestUtils.createTestIdPMetadataWithSlo(credentials = validCredentials)
        val validProcessor = createProcessor(
            idpMetadata = validMetadata,
            requireSignedLogout = true,
        )
        val signedMessage = SamlTestUtils.createSignedLogoutRequestRedirect(
            credentials = validCredentials,
            issuer = validMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            nameId = "user@example.com"
        )
        suspend fun process(queryString: String) = validProcessor.processRequest(
            samlRequestBase64 = signedMessage.samlMessageBase64,
            binding = SamlBinding.HttpRedirect,
            queryString = queryString,
            signature = signedMessage.signatureBase64,
            signatureAlgorithm = signedMessage.signatureAlgorithmUri
        )

        val query = signedMessage.fullQueryString
        val tamperedQueryStrings = listOf(
            query.replace("&SigAlg=", "&RelayState=%2Fadded&SigAlg="),
            "$query&SigAlg=other",
            "SAMLRe%71uest=other&$query",
            query.replace("&Signature=", "&Signature=AAAA&Signature="),
        )
        for (tampered in tamperedQueryStrings) {
            assertFailsWith<SamlValidationException>(tampered) { process(tampered) }
        }
    }

    @Test
    fun `redirect signature is verified in any parameter order`() = runTest {
        val credentials = SamlTestUtils.sharedIdpCredentials
        val idpMetadata = SamlTestUtils.createTestIdPMetadataWithSlo(credentials = credentials)
        val signedMessage = SamlTestUtils.createSignedLogoutRequestRedirect(
            credentials = credentials,
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            nameId = "user@example.com",
            relayState = "/after logout"
        )
        val (message, relayState, signatureAlgorithm, signature) = signedMessage.fullQueryString.split('&')

        // Microsoft Entra ID sends Signature before SigAlg; parameters that are not signed are ignored
        val queryStrings = listOf(
            "$message&$relayState&$signature&$signatureAlgorithm",
            "$signature&$signatureAlgorithm&extra=param&$relayState&$message",
        )
        for (queryString in queryStrings) {
            // A new processor for each attempt, because the replay cache remembers the request ID
            val processor = createProcessor(idpMetadata = idpMetadata, requireSignedLogout = true)
            val result = processor.processRequest(
                samlRequestBase64 = signedMessage.samlMessageBase64,
                binding = SamlBinding.HttpRedirect,
                queryString = queryString,
                signature = signedMessage.signatureBase64,
                signatureAlgorithm = signedMessage.signatureAlgorithmUri
            )
            assertEquals("user@example.com", result.nameId, queryString)
        }
    }

    @Test
    fun `missing Issuer is rejected`() = runTest {
        val idpMetadata = SamlTestUtils.createTestIdPMetadata()
        val processor = createProcessor(idpMetadata)

        val requestWithoutIssuer = SamlTestUtils.createLogoutRequest(
            issuer = null,
            destination = "https://sp.example.com/saml/slo",
            nameId = "user@example.com"
        )
        val requestException = assertFailsWith<SamlValidationException> {
            processor.processRequest(
                samlRequestBase64 = SamlTestUtils.encodeForPost(requestWithoutIssuer),
                binding = SamlBinding.HttpPost
            )
        }
        assertContains(requestException.message.orEmpty(), "Issuer is required")

        val responseWithoutIssuer = SamlTestUtils.createLogoutResponse(
            inResponseTo = "_request123",
            statusCode = StatusCode.SUCCESS,
            issuer = null,
            destination = "https://sp.example.com/saml/slo"
        )
        assertFailsWith<SamlValidationException> {
            processor.processResponse(
                samlResponseBase64 = SamlTestUtils.encodeForPost(responseWithoutIssuer),
                expectedRequestId = "_request123",
                binding = SamlBinding.HttpPost
            )
        }
    }

    @Test
    fun `IssueInstant validation for LogoutRequest`() = runTest {
        val idpMetadata = SamlTestUtils.createTestIdPMetadata()
        val processor = createProcessor(idpMetadata)

        val oldIssueInstant = Clock.System.now() - 10.minutes
        val oldRequest = SamlTestUtils.createLogoutRequest(
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            nameId = "user@example.com",
            issueInstant = oldIssueInstant
        )
        assertFailsWith<SamlValidationException> {
            processor.processRequest(
                samlRequestBase64 = SamlTestUtils.encodeForPost(oldRequest),
                binding = SamlBinding.HttpPost
            )
        }

        val futureIssueInstant = Clock.System.now() + 5.minutes
        val futureRequest = SamlTestUtils.createLogoutRequest(
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            nameId = "user@example.com",
            issueInstant = futureIssueInstant
        )
        assertFailsWith<SamlValidationException> {
            processor.processRequest(
                samlRequestBase64 = SamlTestUtils.encodeForPost(futureRequest),
                binding = SamlBinding.HttpPost
            )
        }

        val withinSkew = Clock.System.now() + 30.seconds
        val validRequest = SamlTestUtils.createLogoutRequest(
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            nameId = "user@example.com",
            issueInstant = withinSkew
        )
        val result = processor.processRequest(
            samlRequestBase64 = SamlTestUtils.encodeForPost(validRequest),
            binding = SamlBinding.HttpPost
        )
        assertEquals("user@example.com", result.nameId)
    }

    @Test
    fun `IssueInstant validation for LogoutResponse`() = runTest {
        val idpMetadata = SamlTestUtils.createTestIdPMetadata()
        val processor = createProcessor(idpMetadata)

        val oldIssueInstant = Clock.System.now() - 10.minutes
        val oldResponse = SamlTestUtils.createLogoutResponse(
            inResponseTo = "_request123",
            statusCode = StatusCode.SUCCESS,
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            issueInstant = oldIssueInstant
        )
        assertFailsWith<SamlValidationException> {
            processor.processResponse(
                samlResponseBase64 = SamlTestUtils.encodeForPost(oldResponse),
                expectedRequestId = "_request123",
                binding = SamlBinding.HttpPost
            )
        }

        val futureIssueInstant = Clock.System.now() + 5.minutes
        val futureResponse = SamlTestUtils.createLogoutResponse(
            inResponseTo = "_request123",
            statusCode = StatusCode.SUCCESS,
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            issueInstant = futureIssueInstant
        )
        assertFailsWith<SamlValidationException> {
            processor.processResponse(
                samlResponseBase64 = SamlTestUtils.encodeForPost(futureResponse),
                expectedRequestId = "_request123",
                binding = SamlBinding.HttpPost
            )
        }
    }

    @Test
    fun `replay protection for LogoutRequest`() = runTest {
        val idpMetadata = SamlTestUtils.createTestIdPMetadata()
        val replayCache = InMemorySamlReplayCache()
        val processor = createProcessor(idpMetadata, replayCache = replayCache)

        val firstRequest = SamlTestUtils.createLogoutRequest(
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            nameId = "user@example.com",
            requestId = "_fixed_request_id"
        )
        val encodedRequest = SamlTestUtils.encodeForPost(firstRequest)
        val result = processor.processRequest(
            samlRequestBase64 = encodedRequest,
            binding = SamlBinding.HttpPost
        )
        assertEquals("user@example.com", result.nameId)

        assertFailsWith<SamlValidationException> {
            processor.processRequest(samlRequestBase64 = encodedRequest, binding = SamlBinding.HttpPost)
        }

        val secondRequest = SamlTestUtils.createLogoutRequest(
            issuer = idpMetadata.entityId,
            destination = "https://sp.example.com/saml/slo",
            nameId = "user@example.com",
            requestId = "_different_request_id"
        )
        val result2 = processor.processRequest(
            samlRequestBase64 = SamlTestUtils.encodeForPost(secondRequest),
            binding = SamlBinding.HttpPost
        )
        assertEquals("user@example.com", result2.nameId)

        replayCache.close()
    }

    @Test
    fun `forged LogoutRequest does not use up the ID of a genuine one`() = runTest {
        val credentials = SamlTestUtils.sharedIdpCredentials
        val idpMetadata = SamlTestUtils.createTestIdPMetadataWithSlo(credentials = credentials)
        val processor = createProcessor(idpMetadata, requireSignedLogout = true)

        suspend fun send(signedWith: SamlTestUtils.TestCredentials): LogoutRequestResult {
            val message = SamlTestUtils.createSignedLogoutRequestRedirect(
                credentials = signedWith,
                issuer = idpMetadata.entityId,
                requestId = "_shared_request_id",
            )
            return processor.processRequest(
                samlRequestBase64 = message.samlMessageBase64,
                binding = SamlBinding.HttpRedirect,
                queryString = message.fullQueryString,
                signature = message.signatureBase64,
                signatureAlgorithm = message.signatureAlgorithmUri,
            )
        }

        assertFailsWith<SamlValidationException> { send(signedWith = SamlTestUtils.generateTestCredentials()) }
        assertEquals("user@example.com", send(signedWith = credentials).nameId)
        assertFailsWith<SamlValidationException> { send(signedWith = credentials) }
    }

    private fun createProcessor(
        idpMetadata: SamlIdentityProviderMetadata,
        requireSignedLogout: Boolean = false,
        replayCache: SamlReplayCache = InMemorySamlReplayCache(),
    ): SamlLogoutProcessor {
        val context = SamlTestUtils.createTestContext(
            idpMetadata = idpMetadata,
            serviceProvider = { singleLogout { requireSigned = requireSignedLogout } },
            configure = { replayCache(replayCache) },
        )
        return SamlLogoutProcessor(context, checkNotNull(context.logout))
    }

    companion object {
        private val TEST_CERTIFICATE_BASE64: String by lazy {
            val keyStore = buildKeyStore {
                certificate("test") {
                    password = "test"
                }
            }
            val cert = keyStore.getCertificate("test") as java.security.cert.X509Certificate
            Base64.encode(cert.encoded)
        }
    }
}
