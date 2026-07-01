/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.http.auth.SignatureAlgorithm
import org.opensaml.core.xml.config.XMLObjectProviderRegistrySupport
import org.opensaml.saml.common.xml.SAMLConstants
import org.opensaml.saml.saml2.core.*
import org.opensaml.security.credential.Credential
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.toJavaInstant

private val DEFAULT_SIGNATURE_ALGORITHM = SignatureAlgorithm.RSA_SHA_256

/**
 * Builds an AuthnRequest and generates a redirect URL to the IdP.
 *
 * @param spEntityId The Service Provider entity ID
 * @param acsUrl The Assertion Consumer Service URL
 * @param idpSsoUrl The IdP's Single Sign-On URL
 * @param relayState Optional RelayState parameter (original requested URL)
 * @param signingCredential Credential for signing (if null, no signing is performed)
 * @param nameIdFormat Optional NameID format to request (e.g., email, persistent)
 * @param forceAuthn Whether to force re-authentication at the IdP
 * @param signatureAlgorithm Signature algorithm to use for signing
 * @param requestedAuthnContext Optional requested authentication context
 */
internal fun buildAuthnRequestRedirect(
    spEntityId: String,
    acsUrl: String,
    idpSsoUrl: String,
    relayState: String? = null,
    signingCredential: Credential? = null,
    nameIdFormat: NameIdFormat? = null,
    forceAuthn: Boolean = false,
    signatureAlgorithm: SignatureAlgorithm = DEFAULT_SIGNATURE_ALGORITHM,
    requestedAuthnContext: SamlAuthnContext? = null
): SamlRedirectResult {
    LibSaml.ensureInitialized()
    val authnRequest = buildAuthnRequest(
        spEntityId,
        acsUrl,
        destination = idpSsoUrl,
        nameIdFormat,
        forceAuthn,
        requestedAuthnContext
    )
    return buildSamlRedirectResult(
        messageId = checkNotNull(authnRequest.id),
        samlObject = authnRequest,
        destinationUrl = idpSsoUrl,
        parameterName = "SAMLRequest",
        relayState = relayState,
        signingCredential = signingCredential,
        signatureAlgorithm = signatureAlgorithm
    )
}

/**
 * Builds an AuthnRequest and returns the data for HTTP-POST binding.
 *
 * In HTTP-POST binding, the AuthnRequest is:
 * - Signed using XML Signature (embedded in the document) if signingCredential is provided
 * - Base64-encoded (without deflation)
 * - Sent in an HTML form that auto-submits via JavaScript
 */
internal fun buildAuthnRequestPost(
    spEntityId: String,
    acsUrl: String,
    idpSsoUrl: String,
    relayState: String? = null,
    signingCredential: Credential? = null,
    nameIdFormat: NameIdFormat? = null,
    forceAuthn: Boolean = false,
    signatureAlgorithm: SignatureAlgorithm = DEFAULT_SIGNATURE_ALGORITHM,
    requestedAuthnContext: SamlAuthnContext? = null
): SamlAuthnRequestPostData {
    LibSaml.ensureInitialized()
    val authnRequest = buildAuthnRequest(
        spEntityId,
        acsUrl,
        destination = idpSsoUrl,
        nameIdFormat,
        forceAuthn,
        requestedAuthnContext
    )
    val requestId = checkNotNull(authnRequest.id)
    val encodedRequest = authnRequest.marshalSignAndEncodeForPostBinding(
        signingCredential = signingCredential,
        signatureAlgorithm = signatureAlgorithm,
    )

    return SamlAuthnRequestPostData(
        requestId = requestId,
        idpSsoUrl = idpSsoUrl,
        samlRequest = encodedRequest,
        relayState = relayState
    )
}

@OptIn(ExperimentalTime::class)
private fun buildAuthnRequest(
    spEntityId: String,
    acsUrl: String,
    destination: String,
    nameIdFormat: NameIdFormat?,
    forceAuthn: Boolean,
    requestedAuthnContext: SamlAuthnContext?
): AuthnRequest {
    val builderFactory = XMLObjectProviderRegistrySupport.getBuilderFactory()
    val issuer = builderFactory.build<Issuer>(Issuer.DEFAULT_ELEMENT_NAME) {
        value = spEntityId
    }

    val nameIDPolicy = nameIdFormat?.let { format ->
        builderFactory.build<NameIDPolicy>(NameIDPolicy.DEFAULT_ELEMENT_NAME) {
            this.format = format.uri
            this.allowCreate = true
        }
    }

    val reqAuthnContext = requestedAuthnContext?.let { requestedAuthnContext ->
        val ref = builderFactory.build<AuthnContextClassRef>(AuthnContextClassRef.DEFAULT_ELEMENT_NAME) {
            this.uri = requestedAuthnContext.uri
        }

        builderFactory.build<RequestedAuthnContext>(RequestedAuthnContext.DEFAULT_ELEMENT_NAME) {
            this.authnContextClassRefs.add(ref)
            this.comparison = AuthnContextComparisonTypeEnumeration.EXACT
        }
    }

    return builderFactory.build(AuthnRequest.DEFAULT_ELEMENT_NAME) {
        this.issuer = issuer
        this.destination = destination
        this.nameIDPolicy = nameIDPolicy
        this.id = generateSecureSamlId()
        this.assertionConsumerServiceURL = acsUrl
        this.issueInstant = Clock.System.now().toJavaInstant()
        this.protocolBinding = SAMLConstants.SAML2_POST_BINDING_URI
        reqAuthnContext?.let { this.requestedAuthnContext = it }
        if (forceAuthn) {
            this.isForceAuthn = true
        }
    }
}
