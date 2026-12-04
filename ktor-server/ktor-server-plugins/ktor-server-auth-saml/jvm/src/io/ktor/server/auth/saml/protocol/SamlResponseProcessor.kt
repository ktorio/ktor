/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import io.ktor.server.auth.saml.*
import org.opensaml.saml.common.assertion.ValidationContext
import org.opensaml.saml.common.assertion.ValidationResult
import org.opensaml.saml.saml2.assertion.SAML2AssertionValidationParameters
import org.opensaml.saml.saml2.core.Assertion
import org.opensaml.saml.saml2.core.EncryptedAssertion
import org.opensaml.saml.saml2.core.Response
import org.opensaml.saml.saml2.core.StatusCode
import org.opensaml.saml.saml2.encryption.Decrypter
import org.opensaml.saml.saml2.encryption.EncryptedElementTypeEncryptedKeyResolver
import org.opensaml.security.credential.Credential
import org.opensaml.xmlsec.encryption.support.ChainingEncryptedKeyResolver
import org.opensaml.xmlsec.encryption.support.InlineEncryptedKeyResolver
import org.opensaml.xmlsec.encryption.support.SimpleRetrievalMethodEncryptedKeyResolver
import org.opensaml.xmlsec.keyinfo.impl.StaticKeyInfoCredentialResolver
import kotlin.time.*
import kotlin.time.Duration.Companion.minutes

/**
 * Maximum acceptable age for Response IssueInstant.
 */
private val RESPONSE_LIFETIME = 5.minutes

/**
 * Validates SAML responses of the identity provider: decrypts assertions, verifies signatures, validates
 * the assertions (time, audience, subject confirmation), and detects replays.
 *
 * Every assertion must be covered by a valid signature: its own or the signature of the response.
 */
internal class SamlResponseProcessor(private val context: SamlContext) {
    private val config = context.config
    private val clockSkew = config.clockSkew
    private val decryptionCredential = context.serviceProvider.resolveDecryptionCredential()

    private val messageValidator = SamlMessageValidator(context, RESPONSE_LIFETIME)

    /**
     * @param expectedRequestId the ID of the AuthnRequest that this response must answer, or `null`.
     * @param assertionConsumerServiceUrl the URL that `Recipient` and `Destination` must name.
     * @throws SamlValidationException if validation fails
     */
    suspend fun processResponse(
        samlResponseBase64: String,
        expectedRequestId: String?,
        assertionConsumerServiceUrl: String,
    ): SamlCredential {
        val expectedDestination = assertionConsumerServiceUrl.takeIf { config.requireDestination }
        val assertions = context.withSignatureVerifier { verifier ->
            val response = parseResponse(samlResponseBase64)
            val responseSigned = response.validate(verifier, expectedRequestId, expectedDestination)
            response.extractAssertions().onEach { assertion ->
                assertion.requireSignature(responseSigned)
                assertion.validateSemantics(verifier, responseSigned, expectedRequestId, assertionConsumerServiceUrl)
            }
        }
        // IDs are recorded only after all signatures are verified, so the validation can run again after a refresh.
        assertions.forEach { it.checkReplay() }
        return SamlCredential.from(assertions.first())
    }

    private fun parseResponse(samlResponseBase64: String): Response = withValidationException {
        parseSamlMessage(samlResponseBase64.decodeSamlBase64())
    }

    /** Validates the response envelope. Returns `true` when the response is signed; its signature is then verified. */
    private fun Response.validate(
        verifier: SamlSignatureVerifier,
        expectedRequestId: String?,
        expectedDestination: String?,
    ): Boolean {
        val statusCode = messageValidator
            .validateResponse(response = this, expectedRequestId, expectedDestination, "AuthnResponse")
        samlAssert(statusCode == StatusCode.SUCCESS) {
            val statusMessage = status?.statusMessage?.value ?: "No message"
            "SAML response status is not Success: $statusCode - $statusMessage"
        }
        if (signature == null) {
            samlAssert(!config.requireSignedResponse) {
                "The response is not signed, but requireSignedResponse is enabled"
            }
            return false
        }
        verifier.verifyObject(this)
        return true
    }

    /** An assertion needs a valid signature: its own (verified by the assertion validator) or the response's. */
    private fun Assertion.requireSignature(responseSigned: Boolean) {
        if (signature != null) return
        samlAssert(!config.requireSignedAssertions) {
            "The assertion is not signed, but requireSignedAssertions is enabled"
        }
        samlAssert(responseSigned) {
            "Neither the response nor the assertion is signed. The identity provider must sign at least one of them."
        }
    }

    private fun Response.extractAssertions(): List<Assertion> {
        return listOf(encryptedAssertions.map { it.decrypt() }, assertions).flatten().also {
            if (config.allowMultipleAssertions) {
                samlAssert(it.isNotEmpty()) { "No assertions found in SAML response" }
            } else {
                samlAssert(it.size == 1) { "One assertion is expected in SAML response" }
            }
        }
    }

    private fun EncryptedAssertion.decrypt(): Assertion = withValidationException {
        val decryptionCredential = checkNotNull(decryptionCredential) {
            "No valid decryption credential is provided"
        }
        val kekResolver = StaticKeyInfoCredentialResolver(decryptionCredential)

        val encKeyResolvers = listOf(
            InlineEncryptedKeyResolver(),
            EncryptedElementTypeEncryptedKeyResolver(),
            SimpleRetrievalMethodEncryptedKeyResolver()
        )
        val encryptedKeyResolver = ChainingEncryptedKeyResolver(encKeyResolvers)

        val decrypter = Decrypter(null, kekResolver, encryptedKeyResolver).apply {
            isRootInNewDocument = true
        }
        decrypter.decrypt(this)
    }

    /** Validates time, audience, subject confirmation, issuer, and signature of the assertion. */
    private fun Assertion.validateSemantics(
        verifier: SamlSignatureVerifier,
        responseSigned: Boolean,
        expectedRequestId: String?,
        assertionConsumerServiceUrl: String
    ) = withValidationException {
        val validationContext = buildValidationContext(
            issuer = verifier.identityProviderMetadata.entityId,
            signatureRequired = !responseSigned || config.requireSignedAssertions,
            expectedRequestId = expectedRequestId,
            assertionConsumerServiceUrl = assertionConsumerServiceUrl,
        )

        val result = verifier.validateAssertion(this, validationContext)
        samlAssert(result == ValidationResult.VALID) {
            val reasons = validationContext.validationFailureMessages.joinToString("; ").ifEmpty { result.name }
            "SAML assertion validation failed: $reasons"
        }
    }

    private fun buildValidationContext(
        issuer: String,
        signatureRequired: Boolean,
        expectedRequestId: String?,
        assertionConsumerServiceUrl: String
    ): ValidationContext {
        val params = buildMap<String, Any> {
            put(SAML2AssertionValidationParameters.CLOCK_SKEW, clockSkew.toJavaDuration())
            put(SAML2AssertionValidationParameters.VALID_ISSUERS, setOf(issuer))
            put(SAML2AssertionValidationParameters.COND_VALID_AUDIENCES, setOf(context.serviceProviderEntityId))
            put(SAML2AssertionValidationParameters.SIGNATURE_REQUIRED, signatureRequired)
            put(SAML2AssertionValidationParameters.SC_CHECK_ADDRESS, false)
            put(SAML2AssertionValidationParameters.SC_VALID_RECIPIENTS, setOf(assertionConsumerServiceUrl))
            put(SAML2AssertionValidationParameters.SC_IN_RESPONSE_TO_REQUIRED, expectedRequestId != null)
            expectedRequestId?.let { put(SAML2AssertionValidationParameters.SC_VALID_IN_RESPONSE_TO, it) }
        }
        return ValidationContext(params)
    }

    private suspend fun Assertion.checkReplay() {
        val assertionId = samlRequire(id) { "Assertion must have an ID" }
        val confirmations = subject?.subjectConfirmations.orEmpty()
        val notOnOrAfter = confirmations.mapNotNull { it.subjectConfirmationData?.notOnOrAfter } +
            listOfNotNull(conditions?.notOnOrAfter)
        val lastValidInstant = notOnOrAfter.maxOrNull()?.toKotlinInstant()
            ?: (Clock.System.now() + RESPONSE_LIFETIME)
        // The assertion is accepted for the clock skew after it expires, so its ID is remembered until then.
        messageValidator.checkReplay(assertionId, lastValidInstant + clockSkew, "Assertion")
    }
}

private fun SamlServiceProviderMetadata.resolveDecryptionCredential(): Credential? {
    encryptionCredential?.let { return it.credential }
    val signing = signingCredential ?: return null
    return signing.credential.takeIf { it.supportsDecryption }
}
