/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.server.auth.saml.protocol.*
import kotlinx.coroutines.test.runTest
import org.opensaml.saml.saml2.core.Response
import org.opensaml.saml.saml2.core.StatusCode
import org.opensaml.xmlsec.signature.support.SignatureConstants
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SamlResponseProcessorTest {
    private lateinit var replayCache: InMemorySamlReplayCache

    @BeforeTest
    fun setup() {
        replayCache = InMemorySamlReplayCache()
    }

    @AfterTest
    fun teardown() {
        replayCache.close()
    }

    @Test
    fun `test decrypt encrypted assertion successfully`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false)

        // Create assertion with audience for SP
        val assertion = SamlTestUtils.createTestAssertion(
            nameId = "user@example.com",
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )
        val encryptedAssertion = SamlTestUtils.encryptAssertion(assertion, spCredentials.credential)
        val response = SamlTestUtils.createTestResponseWithEncryptedAssertion(
            encryptedAssertion = encryptedAssertion,
            issuerEntityId = IDP_ENTITY_ID
        )

        val base64Response = encode(response)

        val credential = processor.processResponse(base64Response, null)
        assertEquals("user@example.com", credential.nameId)
    }

    @Test
    fun `test decrypt fails without decryption credential`() = runTest {
        val idpMetadata = SamlIdentityProviderMetadata(
            entityId = IDP_ENTITY_ID,
            singleSignOnRedirectUrl = "https://idp.example.com/sso",
            signingCredentials = listOf(idpCredentials.credential),
        )
        // No decryption credential
        val processor = SamlResponseProcessor(
            SamlTestUtils.createTestContext(
                spEntityId = SP_ENTITY_ID,
                idpMetadata = idpMetadata,
                configure = {
                    clockSkew = 5.minutes
                    replayCache(replayCache)
                },
            )
        )

        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID
        )
        val encryptedAssertion = SamlTestUtils.encryptAssertion(assertion, spCredentials.credential)
        val response = SamlTestUtils.createTestResponseWithEncryptedAssertion(
            encryptedAssertion = encryptedAssertion,
            issuerEntityId = IDP_ENTITY_ID
        )
        val base64Response = encode(response)

        assertFailsWith<SamlValidationException> {
            processor.processResponse(base64Response, null)
        }
    }

    @Test
    fun `test decrypt fails with wrong key`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false)
        val otherCredentials = SamlTestUtils.generateTestCredentials()
        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID
        )
        val encryptedAssertion = SamlTestUtils.encryptAssertion(assertion, otherCredentials.credential)
        val response = SamlTestUtils.createTestResponseWithEncryptedAssertion(
            encryptedAssertion = encryptedAssertion,
            issuerEntityId = IDP_ENTITY_ID
        )
        val base64Response = encode(response)

        assertFailsWith<SamlValidationException> {
            processor.processResponse(base64Response, expectedRequestId = null)
        }
    }

    @Test
    fun `test response signature validation`() = runTest {
        val processorRequiresSig = createProcessor(requireSignedAssertions = false, requireSignedResponse = true)
        val processorNoSigRequired = createProcessor(requireSignedAssertions = false, requireSignedResponse = false)

        // A signed response is accepted, and its signature covers the unsigned assertion
        assertNotNull(processorRequiresSig.processResponse(encode(unsignedResponse(), signResponse = true), null))
        assertNotNull(processorNoSigRequired.processResponse(encode(unsignedResponse(), signResponse = true), null))

        // An unsigned response with a signed assertion is rejected only when the response signature is required
        assertFailsWith<SamlValidationException> {
            processorRequiresSig.processResponse(signedResponse(idpCredentials), null)
        }
        assertNotNull(processorNoSigRequired.processResponse(signedResponse(idpCredentials), null))
    }

    @Test
    fun `response without any signature is rejected even when no signature is required`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false, requireSignedResponse = false)

        val failure = assertFailsWith<SamlValidationException> {
            processor.processResponse(encode(unsignedResponse(), signResponse = false), null)
        }
        assertContains(failure.message.orEmpty(), "Neither the response nor the assertion is signed")
    }

    @Test
    fun `invalid response signature is rejected even when it is not required`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false, requireSignedResponse = false)
        val response = unsignedResponse()
        SamlTestUtils.signResponse(response, SamlTestUtils.generateTestCredentials().credential)

        assertFailsWith<SamlValidationException> { processor.processResponse(encode(response), null) }
    }

    @Test
    fun `replayed assertion is rejected while the clock skew still accepts it after expiry`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false, clockSkew = 5.minutes)
        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL,
            notOnOrAfter = Clock.System.now() - 30.seconds,
        )
        val response = SamlTestUtils.createTestResponse(assertion = assertion, issuerEntityId = IDP_ENTITY_ID)
        val base64Response = encode(response)

        assertNotNull(processor.processResponse(base64Response, null))
        assertFailsWith<SamlValidationException> { processor.processResponse(base64Response, null) }
    }

    @Test
    fun `assertion signed with an algorithm outside the allow list is rejected`() = runTest {
        fun sha1SignedResponse(): String {
            val assertion = SamlTestUtils.createTestAssertion(
                issuerEntityId = IDP_ENTITY_ID,
                audienceEntityId = SP_ENTITY_ID,
                recipientUrl = ACS_URL,
            )
            val sha1 = SignatureConstants.ALGO_ID_SIGNATURE_RSA_SHA1
            SamlTestUtils.signAssertion(assertion, idpCredentials.credential, algorithm = sha1)
            val response = SamlTestUtils.createTestResponse(assertion = assertion, issuerEntityId = IDP_ENTITY_ID)
            return encode(response, signResponse = false)
        }

        val failure = assertFailsWith<SamlValidationException> {
            createProcessor().processResponse(sha1SignedResponse(), null)
        }
        assertContains(failure.message.orEmpty(), "rsa-sha1")

        // The same response is accepted when the allow lists are turned off, so the rejection comes from them.
        val anyAlgorithm = SamlResponseProcessor(
            SamlTestUtils.createTestContext(
                spEntityId = SP_ENTITY_ID,
                idpMetadata = identityProviderMetadata(idpCredentials),
                configure = {
                    allowedSignatureAlgorithms = null
                    allowedDigestAlgorithms = null
                    replayCache(replayCache)
                },
            )
        )
        assertNotNull(anyAlgorithm.processResponse(sha1SignedResponse(), null))
    }

    @Test
    fun `turning off one allow list does not restrict the other category`() = runTest {
        fun processor(configure: SamlIdentityProviderConfig.() -> Unit) = SamlResponseProcessor(
            SamlTestUtils.createTestContext(
                spEntityId = SP_ENTITY_ID,
                idpMetadata = identityProviderMetadata(idpCredentials),
                configure = {
                    replayCache(replayCache)
                    configure()
                },
            )
        )

        fun signedResponse(algorithm: String): String {
            val assertion = SamlTestUtils.createTestAssertion(
                issuerEntityId = IDP_ENTITY_ID,
                audienceEntityId = SP_ENTITY_ID,
                recipientUrl = ACS_URL,
            )
            SamlTestUtils.signAssertion(assertion, idpCredentials.credential, algorithm)
            val response = SamlTestUtils.createTestResponse(assertion = assertion, issuerEntityId = IDP_ENTITY_ID)
            return encode(response, signResponse = false)
        }

        val sha256 = SignatureConstants.ALGO_ID_SIGNATURE_RSA_SHA256
        val sha1 = SignatureConstants.ALGO_ID_SIGNATURE_RSA_SHA1

        val anyDigest = processor { allowedDigestAlgorithms = null }
        assertNotNull(anyDigest.processResponse(signedResponse(sha256), null))
        assertFailsWith<SamlValidationException> { anyDigest.processResponse(signedResponse(sha1), null) }

        val anySignature = processor { allowedSignatureAlgorithms = null }
        assertNotNull(anySignature.processResponse(signedResponse(sha1), null))
    }

    @Test
    fun `response nested deeper than the configured limit is rejected before it is processed`() = runTest {
        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL,
        )
        val response = SamlTestUtils.createTestResponse(assertion = assertion, issuerEntityId = IDP_ENTITY_ID)
        val processor = SamlResponseProcessor(
            SamlTestUtils.createTestContext(
                spEntityId = SP_ENTITY_ID,
                idpMetadata = identityProviderMetadata(idpCredentials),
                configure = {
                    maxXmlDepth = 2
                    replayCache(replayCache)
                },
            )
        )

        assertFailsWith<SamlValidationException> { processor.processResponse(encode(response), null) }
    }

    @Test
    fun `test response with invalid signature is rejected`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false, requireSignedResponse = true)

        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )
        val response = SamlTestUtils.createTestResponse(assertion = assertion, issuerEntityId = IDP_ENTITY_ID)

        val wrongCredentials = SamlTestUtils.generateTestCredentials()
        SamlTestUtils.signResponse(response, wrongCredentials.credential)

        assertFailsWith<SamlValidationException> {
            processor.processResponse(encode(response), null)
        }
    }

    @Test
    fun `test assertion signature validation`() = runTest {
        val processorRequiresSig = createProcessor(requireSignedAssertions = true)
        val processorNoSigRequired = createProcessor(requireSignedAssertions = false)

        // Valid signed assertion is accepted
        val assertion1 = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )
        SamlTestUtils.signAssertion(assertion1, idpCredentials.credential)
        val response1 = SamlTestUtils.createTestResponse(assertion = assertion1, issuerEntityId = IDP_ENTITY_ID)
        assertNotNull(processorRequiresSig.processResponse(encode(response1), null))

        // Unsigned assertion is rejected when signature required
        val assertion2 = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID
        )
        val response2 = SamlTestUtils.createTestResponse(assertion = assertion2, issuerEntityId = IDP_ENTITY_ID)
        assertFailsWith<SamlValidationException> {
            processorRequiresSig.processResponse(encode(response2), null)
        }

        // Unsigned assertion is accepted when signature not required
        val assertion3 = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )
        val response3 = SamlTestUtils.createTestResponse(assertion = assertion3, issuerEntityId = IDP_ENTITY_ID)
        assertNotNull(processorNoSigRequired.processResponse(encode(response3), null))
    }

    @Test
    fun `assertion signatures are verified with the keys of refreshed metadata`() = runTest {
        val context = createContext(requireSignedAssertions = true)
        val processor = SamlResponseProcessor(context)
        val rotatedCredentials = SamlTestUtils.generateTestCredentials()

        // The first response is processed before the refresh, so nothing built for it can be reused afterwards.
        assertNotNull(processor.processResponse(signedResponse(idpCredentials), null))

        context.trustedMetadata.update(identityProviderMetadata(rotatedCredentials))

        assertNotNull(processor.processResponse(signedResponse(rotatedCredentials), null))
        assertFailsWith<SamlValidationException> {
            processor.processResponse(signedResponse(idpCredentials), null)
        }
    }

    @Test
    fun `test assertion with invalid signature is rejected`() = runTest {
        val processor = createProcessor(requireSignedAssertions = true)

        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID
        )

        val wrongCredentials = SamlTestUtils.generateTestCredentials()
        SamlTestUtils.signAssertion(assertion, wrongCredentials.credential)

        val response = SamlTestUtils.createTestResponse(assertion = assertion, issuerEntityId = IDP_ENTITY_ID)
        assertFailsWith<SamlValidationException> {
            processor.processResponse(encode(response), null)
        }
    }

    @Test
    fun `test reject wrong audience`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false)

        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = "https://wrong-sp.example.com", // Wrong audience!
            recipientUrl = ACS_URL
        )

        val response = SamlTestUtils.createTestResponse(
            assertion = assertion,
            issuerEntityId = IDP_ENTITY_ID
        )
        val base64Response = encode(response)

        val failure = assertFailsWith<SamlValidationException> {
            processor.processResponse(base64Response, null)
        }
        assertContains(failure.message.orEmpty(), "audience", ignoreCase = true)
    }

    @Test
    fun `test reject expired assertion`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false, clockSkew = 1.minutes)

        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            notBefore = Clock.System.now() - 1.hours,
            notOnOrAfter = Clock.System.now() - 10.minutes
        )

        val response = SamlTestUtils.createTestResponse(
            assertion = assertion,
            issuerEntityId = IDP_ENTITY_ID
        )
        val base64Response = encode(response)
        assertFailsWith<SamlValidationException> {
            processor.processResponse(base64Response, null)
        }
    }

    @Test
    fun `test reject assertion not yet valid`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false, clockSkew = 1.minutes)

        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            notBefore = Clock.System.now() + 10.minutes,
            notOnOrAfter = Clock.System.now() + 20.minutes
        )

        val response = SamlTestUtils.createTestResponse(
            assertion = assertion,
            issuerEntityId = IDP_ENTITY_ID
        )
        val base64Response = encode(response)

        assertFailsWith<SamlValidationException> {
            processor.processResponse(base64Response, null)
        }
    }

    @Test
    fun `test reject response with wrong issuer`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false)

        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID
        )
        val response = SamlTestUtils.createTestResponse(
            assertion = assertion,
            issuerEntityId = "https://wrong-idp.example.com" // Wrong issuer!
        )
        val base64Response = encode(response)

        assertFailsWith<SamlValidationException> {
            processor.processResponse(base64Response, null)
        }
    }

    @Test
    fun `test reject response with InResponseTo mismatch`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false)

        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )

        val response = SamlTestUtils.createTestResponse(
            assertion = assertion,
            issuerEntityId = IDP_ENTITY_ID,
            inResponseTo = "_wrong-request-id"
        )
        val base64Response = encode(response)

        assertFailsWith<SamlValidationException> {
            processor.processResponse(base64Response, "_expected-request-id")
        }
    }

    @Test
    fun `test reject error response status`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false)
        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID
        )
        val response = SamlTestUtils.createTestResponse(
            assertion = assertion,
            issuerEntityId = IDP_ENTITY_ID,
            statusCode = StatusCode.RESPONDER // Error status
        )
        val base64Response = encode(response)
        assertFailsWith<SamlValidationException> {
            processor.processResponse(base64Response, null)
        }
    }

    @Test
    fun `test IdP-initiated SSO handling`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false)

        // IdP-initiated SSO is accepted at processor level (provider enforces allowIdentityProviderInitiatedSingleSignOn)
        val assertion1 = SamlTestUtils.createTestAssertion(
            nameId = "idp-initiated-user@example.com",
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )
        val response1 = SamlTestUtils.createTestResponse(
            assertion = assertion1,
            issuerEntityId = IDP_ENTITY_ID,
            inResponseTo = null
        )
        val credential1 = processor.processResponse(
            encode(response1),
            expectedRequestId = null
        )
        assertEquals("idp-initiated-user@example.com", credential1.nameId)

        // SP-initiated flow works
        val requestId = "_sp-initiated-request-123"
        val assertion3 = SamlTestUtils.createTestAssertion(
            nameId = "sp-initiated-user@example.com",
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL,
            inResponseTo = requestId
        )
        val response3 = SamlTestUtils.createTestResponse(
            assertion = assertion3,
            issuerEntityId = IDP_ENTITY_ID,
            inResponseTo = requestId
        )
        val credential3 = processor.processResponse(
            encode(response3),
            expectedRequestId = requestId
        )
        assertEquals("sp-initiated-user@example.com", credential3.nameId)

        // InResponseTo is validated when expectedRequestId is provided
        val wrongRequestId = "_wrong-response-id"
        val assertion4 = SamlTestUtils.createTestAssertion(
            nameId = "user@example.com",
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL,
            inResponseTo = wrongRequestId
        )
        val response4 = SamlTestUtils.createTestResponse(
            assertion = assertion4,
            issuerEntityId = IDP_ENTITY_ID,
            inResponseTo = wrongRequestId
        )
        assertFailsWith<SamlValidationException> {
            processor.processResponse(
                encode(response4),
                expectedRequestId = "_expected-request-id"
            )
        }
    }

    @Test
    fun `test reject replayed assertion`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false)

        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )

        val response = SamlTestUtils.createTestResponse(
            assertion = assertion,
            issuerEntityId = IDP_ENTITY_ID
        )
        val base64Response = encode(response)

        val credential = processor.processResponse(base64Response, null)
        assertNotNull(credential)

        // The second request with the same assertion should fail (replay)
        assertFailsWith<SamlValidationException> {
            processor.processResponse(base64Response, null)
        }
    }

    @Test
    fun `test process complete signed and encrypted response`() = runTest {
        val processor = createProcessor(requireSignedAssertions = true)

        val requestId = "_test-request-123"
        val assertion = SamlTestUtils.createTestAssertion(
            nameId = "john.doe@example.com",
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL,
            inResponseTo = requestId
        )

        SamlTestUtils.signAssertion(assertion, idpCredentials.credential)
        val encryptedAssertion = SamlTestUtils.encryptAssertion(assertion, spCredentials.credential)
        val response = SamlTestUtils.createTestResponseWithEncryptedAssertion(
            encryptedAssertion = encryptedAssertion,
            issuerEntityId = IDP_ENTITY_ID,
            inResponseTo = requestId
        )
        val base64Response = encode(response)

        val credential = processor.processResponse(base64Response, requestId)

        assertEquals("john.doe@example.com", credential.nameId)
        assertEquals(IDP_ENTITY_ID, credential.issuer)
    }

    @Test
    fun `test assertion issuer mismatch`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false)
        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = "https://wrong-idp.example.com", // Wrong issuer in assertion!
            audienceEntityId = SP_ENTITY_ID
        )
        val response = SamlTestUtils.createTestResponse(
            assertion = assertion,
            issuerEntityId = IDP_ENTITY_ID // Correct issuer in response
        )
        val base64Response = encode(response)
        assertFailsWith<SamlValidationException> {
            processor.processResponse(base64Response, null)
        }
    }

    @Test
    fun `test Destination validation`() = runTest {
        val processorWithDestination = createProcessor(requireSignedAssertions = false, requireDestination = true)
        val assertionWrongDest = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )
        val responseWrongDest = SamlTestUtils.createTestResponse(
            assertion = assertionWrongDest,
            issuerEntityId = IDP_ENTITY_ID,
            destination = "https://attacker.example.com/acs"
        )
        assertFailsWith<SamlValidationException> {
            processorWithDestination.processResponse(encode(responseWrongDest), null)
        }

        val processorNoDestRequired = createProcessor(requireSignedAssertions = false, requireDestination = false)
        val assertionNoDest = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )
        val responseNoDest = SamlTestUtils.createTestResponse(
            assertion = assertionNoDest,
            issuerEntityId = IDP_ENTITY_ID,
            destination = null
        )
        assertNotNull(
            processorNoDestRequired.processResponse(encode(responseNoDest), null)
        )

        val processorDestRequired = createProcessor(requireSignedAssertions = false, requireDestination = true)
        val assertionNoDestRequired = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )
        val responseNoDestRequired = SamlTestUtils.createTestResponse(
            assertion = assertionNoDestRequired,
            issuerEntityId = IDP_ENTITY_ID,
            destination = null
        )
        val exception = assertFailsWith<SamlValidationException> {
            processorDestRequired.processResponse(encode(responseNoDestRequired), null)
        }
        assertTrue(exception.message!!.contains("Destination"))

        val assertionCorrectDest = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )
        val responseCorrectDest = SamlTestUtils.createTestResponse(
            assertion = assertionCorrectDest,
            issuerEntityId = IDP_ENTITY_ID,
            destination = ACS_URL
        )
        assertNotNull(
            processorWithDestination.processResponse(encode(responseCorrectDest), null)
        )
    }

    @Test
    fun `test Recipient validation`() = runTest {
        val processor = createProcessor(requireSignedAssertions = false, requireDestination = true)

        // Wrong recipient is rejected
        val assertionWrongRecipient = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = "https://attacker.example.com/acs"
        )
        val responseWrongRecipient = SamlTestUtils.createTestResponse(
            assertion = assertionWrongRecipient,
            issuerEntityId = IDP_ENTITY_ID,
            destination = ACS_URL
        )
        assertFailsWith<SamlValidationException> {
            processor.processResponse(encode(responseWrongRecipient), null)
        }

        // Missing recipient is accepted
        val assertionNoRecipient = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = null
        )
        val responseNoRecipient = SamlTestUtils.createTestResponse(
            assertion = assertionNoRecipient,
            issuerEntityId = IDP_ENTITY_ID,
            destination = ACS_URL
        )
        assertNotNull(processor.processResponse(encode(responseNoRecipient), null))

        // The correct recipient is accepted
        val assertionCorrectRecipient = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL
        )
        val responseCorrectRecipient = SamlTestUtils.createTestResponse(
            assertion = assertionCorrectRecipient,
            issuerEntityId = IDP_ENTITY_ID,
            destination = ACS_URL
        )
        assertNotNull(processor.processResponse(encode(responseCorrectRecipient), null))
    }

    private fun createProcessor(
        requireSignedAssertions: Boolean = true,
        requireSignedResponse: Boolean = false,
        requireDestination: Boolean = false,
        clockSkew: Duration = 5.minutes,
        allowMultipleAssertions: Boolean = false,
    ): SamlResponseProcessor = SamlResponseProcessor(
        createContext(
            requireSignedAssertions,
            requireSignedResponse,
            requireDestination,
            clockSkew,
            allowMultipleAssertions,
        )
    )

    private fun createContext(
        requireSignedAssertions: Boolean = true,
        requireSignedResponse: Boolean = false,
        requireDestination: Boolean = false,
        clockSkew: Duration = 5.minutes,
        allowMultipleAssertions: Boolean = false,
    ): SamlContext = SamlTestUtils.createTestContext(
        spEntityId = SP_ENTITY_ID,
        idpMetadata = identityProviderMetadata(idpCredentials),
        serviceProvider = { encryptionCredential = SamlKey(spCredentials.credential) },
        configure = {
            this.requireSignedAssertions = requireSignedAssertions
            this.requireSignedResponse = requireSignedResponse
            this.requireDestination = requireDestination
            this.clockSkew = clockSkew
            this.allowMultipleAssertions = allowMultipleAssertions
            replayCache(replayCache)
        },
    )

    private fun identityProviderMetadata(credentials: SamlTestUtils.TestCredentials) = SamlIdentityProviderMetadata(
        entityId = IDP_ENTITY_ID,
        singleSignOnRedirectUrl = "https://idp.example.com/sso",
        signingCredentials = listOf(credentials.credential),
    )

    private fun signedResponse(credentials: SamlTestUtils.TestCredentials): String {
        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL,
        )
        SamlTestUtils.signAssertion(assertion, credentials.credential)
        val response = SamlTestUtils.createTestResponse(assertion = assertion, issuerEntityId = IDP_ENTITY_ID)
        return encode(response, signResponse = false)
    }

    private fun unsignedResponse(): Response {
        val assertion = SamlTestUtils.createTestAssertion(
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = SP_ENTITY_ID,
            recipientUrl = ACS_URL,
        )
        return SamlTestUtils.createTestResponse(assertion = assertion, issuerEntityId = IDP_ENTITY_ID)
    }

    /**
     * Encodes [response]. Unless it is signed already or [signResponse] is `false`, the response is signed first,
     * because a response without any signature is never accepted.
     */
    private fun encode(response: Response, signResponse: Boolean = true): String {
        if (signResponse && response.signature == null) {
            SamlTestUtils.signResponse(response, idpCredentials.credential)
        }
        return SamlTestUtils.encodeResponseToBase64(response)
    }

    companion object {
        private const val SP_ENTITY_ID = "https://sp.example.com"
        private const val IDP_ENTITY_ID = "https://idp.example.com"
        private const val ACS_URL = "https://sp.example.com/saml/acs"
        private val idpCredentials: SamlTestUtils.TestCredentials by lazy {
            SamlTestUtils.sharedIdpCredentials
        }
        private val spCredentials: SamlTestUtils.TestCredentials by lazy {
            SamlTestUtils.sharedSpCredentials
        }
    }
}
