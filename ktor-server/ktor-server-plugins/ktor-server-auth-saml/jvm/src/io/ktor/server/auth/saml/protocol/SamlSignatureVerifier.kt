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
import org.opensaml.xmlsec.signature.support.SignatureConstants
import org.opensaml.xmlsec.signature.support.SignatureException
import org.opensaml.xmlsec.signature.support.SignatureValidator
import org.opensaml.xmlsec.signature.support.impl.ExplicitKeySignatureTrustEngine
import org.w3c.dom.Element
import java.security.PublicKey
import kotlin.io.encoding.Base64

/**
 * Verifies signatures of the identity provider: allowed algorithms, the SAML signature profile
 * (XSW protection), and the cryptographic check against the credentials of [identityProviderMetadata].
 */
internal class SamlSignatureVerifier(
    val identityProviderMetadata: SamlIdentityProviderMetadata,
    private val allowedSignatureAlgorithms: Set<SignatureAlgorithm>? = null,
    allowedDigestAlgorithms: Set<DigestAlgorithm>? = null,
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

    private val allowedSignatureUris: Set<String>? =
        allowedSignatureAlgorithms?.mapTo(HashSet()) { it.requireXmlUri() }

    private val allowedDigestUris: Set<String>? =
        allowedDigestAlgorithms?.mapTo(HashSet()) { it.requireXmlUri() }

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
        val signatureAlgorithm = signature.signatureAlgorithm.orEmpty()
        if (allowedSignatureUris != null && signatureAlgorithm !in allowedSignatureUris) {
            val message = "The signature algorithm $signatureAlgorithm is not allowed. " +
                "Change allowedSignatureAlgorithms to accept it."
            throw SamlValidationException(message)
        }
        if (allowedDigestUris == null) return

        val digestAlgorithm = signature.digestAlgorithms().firstOrNull { it !in allowedDigestUris } ?: return
        val message =
            "The digest algorithm $digestAlgorithm is not allowed. Change allowedDigestAlgorithms to accept it."
        throw SamlValidationException(message)
    }

    private fun Signature.digestAlgorithms(): List<String> {
        val signature = samlRequire(dom) { "The signature has no DOM element" }
        val signedInfo = signature.descendant("SignedInfo") ?: return emptyList()
        return signedInfo.descendants("Reference").map { reference ->
            reference.descendant("DigestMethod")?.getAttribute("Algorithm").orEmpty()
        }
    }

    fun verifyObject(signedObject: SignableSAMLObject) {
        val signature = samlRequire(signedObject.signature) { "No signature to verify" }
        requireAllowedAlgorithms(signature)

        try {
            signatureProfileValidator.validate(signature)
        } catch (cause: SignatureException) {
            throw SamlValidationException("Signature profile validation failed: ${cause.message}", cause)
        }

        if (credentials.none { credential -> signature.isValidWith(credential) }) {
            throw SamlSignatureVerificationException("Signature verification failed with all IdP credentials")
        }
    }

    private fun Signature.isValidWith(credential: Credential): Boolean = try {
        SignatureValidator.validate(this, credential)
        true
    } catch (_: SignatureException) {
        false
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
        } catch (cause: IllegalArgumentException) {
            throw SamlValidationException("Invalid Base64 signature", cause)
        }

        val signedBytes = signedQueryString(queryString).toByteArray(Charsets.UTF_8)

        val isVerified = credentials.any { credential ->
            val publicKey = credential.publicKey ?: return@any false
            signatureAlgorithm.verifies(publicKey, signedBytes, signatureBytes)
        }
        if (!isVerified) {
            throw SamlSignatureVerificationException("HTTP-Redirect signature verification failed")
        }
    }

    private fun SignatureAlgorithm.verifies(publicKey: PublicKey, signedBytes: ByteArray, signature: ByteArray) = try {
        val verifier = toJcaSignature()
        verifier.initVerify(publicKey)
        verifier.update(signedBytes)
        verifier.verify(signature)
    } catch (_: java.security.InvalidKeyException) {
        false // The key of this credential is of another type than the algorithm.
    } catch (_: java.security.SignatureException) {
        false // The signature bytes are malformed for this key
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
        when (message) {
            is SamlInboundMessage.Post -> verifyObject(signedObject)

            is SamlInboundMessage.Redirect -> verifyQueryString(
                queryString = message.queryString,
                signatureBase64 = samlRequire(message.signature) { "Signature is missing" },
                signatureAlgorithmUri = samlRequire(message.signatureAlgorithm) { "SigAlg is missing" }
            )
        }
    }
}

private val MessageParameters = listOf("SAMLRequest", "SAMLResponse")
private val RedirectBindingParameters = MessageParameters + listOf("RelayState", "SigAlg", "Signature")

private fun Element.descendants(name: String): List<Element> {
    val nodes = getElementsByTagNameNS(SignatureConstants.XMLSIG_NS, name)
    return List(nodes.length) { nodes.item(it) as Element }
}

private fun Element.descendant(name: String): Element? = descendants(name).firstOrNull()
