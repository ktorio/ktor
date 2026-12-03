/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import io.ktor.server.auth.saml.*
import org.opensaml.saml.common.xml.SAMLConstants
import org.opensaml.saml.saml2.core.*
import kotlin.time.Clock
import kotlin.time.toJavaInstant

/** Builds an AuthnRequest and packages it for the configured binding. */
internal fun SamlContext.buildAuthenticationRequest(
    assertionConsumerServiceUrl: String,
    relayState: String?,
): SamlOutboundMessage {
    val builderFactory = LibSaml.builderFactory
    val requestId = generateSecureSamlId()
    val singleSignOnUrl = singleSignOnUrl

    val nameIDPolicy = config.nameIdFormat?.let { format ->
        builderFactory.build<NameIDPolicy>(NameIDPolicy.DEFAULT_ELEMENT_NAME) {
            this.format = format.uri
            this.allowCreate = true
        }
    }

    val reqAuthnContext = config.requestedAuthenticationContext?.let { requestedAuthenticationContext ->
        val ref = builderFactory.build<AuthnContextClassRef>(AuthnContextClassRef.DEFAULT_ELEMENT_NAME) {
            this.uri = requestedAuthenticationContext.uri
        }

        builderFactory.build<RequestedAuthnContext>(RequestedAuthnContext.DEFAULT_ELEMENT_NAME) {
            this.authnContextClassRefs.add(ref)
            this.comparison = AuthnContextComparisonTypeEnumeration.EXACT
        }
    }

    val authnRequest = builderFactory.build<AuthnRequest>(AuthnRequest.DEFAULT_ELEMENT_NAME) {
        this.issuer = buildIssuer()
        this.destination = singleSignOnUrl
        this.nameIDPolicy = nameIDPolicy
        this.id = requestId
        this.assertionConsumerServiceURL = assertionConsumerServiceUrl
        this.issueInstant = Clock.System.now().toJavaInstant()
        this.protocolBinding = SAMLConstants.SAML2_POST_BINDING_URI
        reqAuthnContext?.let { this.requestedAuthnContext = it }
        if (config.forceAuthentication) {
            this.isForceAuthn = true
        }
    }
    return encode(
        message = authnRequest,
        messageId = requestId,
        binding = config.authenticationRequestBinding,
        destinationUrl = singleSignOnUrl,
        parameterName = "SAMLRequest",
        relayState = relayState,
    )
}
