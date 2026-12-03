/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.server.auth.saml.*
import org.opensaml.saml.common.SignableSAMLObject
import org.opensaml.saml.common.assertion.ValidationContext
import org.opensaml.saml.common.assertion.ValidationResult
import org.opensaml.saml.saml2.assertion.ConditionValidator
import org.opensaml.saml.saml2.assertion.SAML20AssertionValidator
import org.opensaml.saml.saml2.assertion.StatementValidator
import org.opensaml.saml.saml2.assertion.SubjectConfirmationValidator
import org.opensaml.saml.saml2.assertion.impl.AudienceRestrictionConditionValidator
import org.opensaml.saml.saml2.assertion.impl.BearerSubjectConfirmationValidator
import org.opensaml.saml.saml2.core.Assertion
import org.opensaml.saml.security.impl.SAMLSignatureProfileValidator
import org.opensaml.security.credential.Credential
import org.opensaml.security.credential.MutableCredential
import org.opensaml.security.credential.impl.CollectionCredentialResolver
import org.opensaml.xmlsec.config.impl.DefaultSecurityConfigurationBootstrap
import org.opensaml.xmlsec.signature.Signature
import org.opensaml.xmlsec.signature.support.SignatureValidator
import org.opensaml.xmlsec.signature.support.impl.ExplicitKeySignatureTrustEngine
import org.opensaml.xmlsec.signature.support.impl.SignatureAlgorithmValidator
import kotlin.io.encoding.Base64

/**
 * Verifies signatures of the identity provider: allowed algorithms, the SAML signature profile
 * (XSW protection), and the cryptographic check against the credentials of [identityProviderMetadata].
 */
internal class SamlSignatureVerifier(
    val identityProviderMetadata: SamlIdentityProviderMetadata,
    private val allowedSignatureAlgorithms: Set<SignatureAlgorithm>? = null,
    private val allowedDigestAlgorithms: Set<DigestAlgorithm>? = null,
) {
    init {
        LibSaml.ensureInitialized()
    }

    /** The trust engine resolves credentials by entity ID. */
    private val credentials: List<Credential> = identityProviderMetadata.signingCredentials.map { credential ->
        credential.apply {
            if (this is MutableCredential) {
                entityId = identityProviderMetadata.entityId
            }
        }
    }

    private val algorithmValidator: SignatureAlgorithmValidator? =
        if (allowedSignatureAlgorithms != null || allowedDigestAlgorithms != null) {
            val whitelistAlgorithms = buildSet {
                allowedSignatureAlgorithms?.let { algorithms -> addAll(algorithms.map { it.requireXmlUri() }) }
                allowedDigestAlgorithms?.let { algorithms -> addAll(algorithms.map { it.requireXmlUri() }) }
            }
            SignatureAlgorithmValidator(whitelistAlgorithms, null)
        } else {
            null
        }

    private val signatureProfileValidator = SAMLSignatureProfileValidator()

    private val signatureTrustEngine = run {
        val credentialResolver = CollectionCredentialResolver(credentials)
        val keyInfoResolver = DefaultSecurityConfigurationBootstrap
            .buildBasicInlineKeyInfoCredentialResolver()
        ExplicitKeySignatureTrustEngine(credentialResolver, keyInfoResolver)
    }

    /** Trusts the credentials of this verifier, so it must not outlive a metadata refresh. */
    private val assertionValidator = SAML20AssertionValidator(
        listOf<ConditionValidator>(AudienceRestrictionConditionValidator()),
        listOf<SubjectConfirmationValidator>(BearerSubjectConfirmationValidator()),
        emptyList<StatementValidator>(),
        null, // No generic assertion validator extension
        signatureTrustEngine,
        signatureProfileValidator,
    )

    /**
     * Validates [assertion]. A signature, when present, must use allowed algorithms and verify.
     * Failure reasons are added to [ValidationContext.getValidationFailureMessages].
     *
     * @throws SamlSignatureVerificationException when no credential verifies the signature of the assertion.
     */
    fun validateAssertion(assertion: Assertion, validationContext: ValidationContext): ValidationResult {
        if (assertion.signature != null) {
            verifyObject(assertion)
        }
        return assertionValidator.validate(assertion, validationContext)
    }

    private fun requireAllowedAlgorithms(signature: Signature) {
        val validator = algorithmValidator ?: return
        try {
            validator.validate(signature)
        } catch (e: Exception) {
            val signatureAlgorithm = signature.signatureAlgorithm
            val signatureAlgorithmAllowed = allowedSignatureAlgorithms == null ||
                allowedSignatureAlgorithms.any { it.xmlUri == signatureAlgorithm }
            val message = if (signatureAlgorithmAllowed) {
                "The signature uses a digest algorithm that is not allowed: ${e.message}. " +
                    "Change allowedDigestAlgorithms to accept it."
            } else {
                "The signature algorithm $signatureAlgorithm is not allowed. " +
                    "Change allowedSignatureAlgorithms to accept it."
            }
            throw SamlValidationException(message, e)
        }
    }

    fun verifyObject(signedObject: SignableSAMLObject) {
        val signature = samlRequire(signedObject.signature) { "No signature to verify" }
        requireAllowedAlgorithms(signature)

        try {
            signatureProfileValidator.validate(signature)
        } catch (e: Exception) {
            throw SamlValidationException("Signature profile validation failed: ${e.message}", e)
        }

        val valid = credentials.any { credential ->
            runCatching { SignatureValidator.validate(signature, credential) }.isSuccess
        }
        if (!valid) {
            throw SamlSignatureVerificationException("Signature verification failed with all IdP credentials")
        }
    }

    /** Verifies the query string signature of the HTTP-Redirect binding. */
    fun verifyQueryString(
        queryString: String,
        signatureBase64: String,
        signatureAlgorithmUri: String
    ) {
        val signatureAlgorithm = samlRequire(SignatureAlgorithm.fromXmlUri(signatureAlgorithmUri)) {
            "Unsupported signature algorithm."
        }

        samlAssert(allowedSignatureAlgorithms == null || signatureAlgorithm in allowedSignatureAlgorithms) {
            "Signature algorithm not in allowlist."
        }

        val signatureBytes = try {
            Base64.decode(source = signatureBase64)
        } catch (e: Exception) {
            throw SamlValidationException("Invalid Base64 signature", e)
        }

        val signedBytes = signedQueryString(queryString).toByteArray(Charsets.UTF_8)

        val verified = credentials.any { credential ->
            val publicKey = credential.publicKey ?: return@any false
            runCatching {
                val signature = signatureAlgorithm.toJcaSignature()
                signature.initVerify(publicKey)
                signature.update(signedBytes)
                signature.verify(signatureBytes)
            }.getOrDefault(false)
        }

        if (!verified) {
            throw SamlSignatureVerificationException("HTTP-Redirect signature verification failed")
        }
    }

    /**
     * The string that the HTTP-Redirect signature covers: the message, `RelayState` when present, and `SigAlg`,
     * in this order and as they were encoded in the request, whatever order they arrived in.
     */
    private fun signedQueryString(queryString: String): String {
        val values = HashMap<String, String>()
        for (parameter in queryString.split('&')) {
            val name = parameter.substringBefore('=').decodeURLQueryComponent(plusIsSpace = true)
            if (name !in RedirectBindingParameters) continue
            // With a repeated parameter, the verified value could differ from the value that is used.
            samlAssert(values.put(name, parameter.substringAfter('=', "")) == null) {
                "The $name parameter is repeated"
            }
        }
        val messageName = samlRequire(MessageParameters.singleOrNull { it in values }) {
            "Expected either SAMLRequest or SAMLResponse"
        }
        samlAssert("Signature" in values) { "Missing Signature parameter" }
        samlAssert("SigAlg" in values) { "Missing SigAlg parameter" }
        return listOf(messageName, "RelayState", "SigAlg")
            .filter { it in values }
            .joinToString("&") { "$it=${values[it]}" }
    }

    /** HTTP-Redirect messages are signed over the query string, HTTP-POST messages in the XML. */
    fun verify(signedObject: SignableSAMLObject, message: SamlInboundMessage) {
        if (message.binding == SamlBinding.HttpPost) {
            return verifyObject(signedObject)
        }
        verifyQueryString(
            queryString = checkNotNull(message.queryString),
            signatureBase64 = samlRequire(message.signature) { "Signature is missing" },
            signatureAlgorithmUri = samlRequire(message.signatureAlgorithm) { "SigAlg is missing" }
        )
    }
}

private val MessageParameters = listOf("SAMLRequest", "SAMLResponse")
private val RedirectBindingParameters = MessageParameters + listOf("RelayState", "SigAlg", "Signature")
