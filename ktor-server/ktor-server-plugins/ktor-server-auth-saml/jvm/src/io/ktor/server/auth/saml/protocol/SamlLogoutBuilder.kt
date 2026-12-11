/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import io.ktor.server.auth.saml.*
import org.opensaml.saml.common.SignableSAMLObject
import org.opensaml.saml.saml2.core.*
import kotlin.time.Clock
import kotlin.time.toJavaInstant

internal fun SamlContext.buildLogoutRequest(
    credential: SamlCredential,
    relayState: String? = null,
): SamlOutboundMessage {
    val builderFactory = LibSaml.builderFactory
    val requestId = generateSamlId()
    val singleLogoutUrl = requireSingleLogoutUrl()

    val nameIdElement = builderFactory.build<NameID>(NameID.DEFAULT_ELEMENT_NAME) {
        value = credential.nameId
        format = credential.nameIdFormat?.uri
        nameQualifier = credential.nameQualifier
        spNameQualifier = credential.spNameQualifier
    }
    val sessionIndexElement = credential.sessionIndex?.let {
        builderFactory.build<SessionIndex>(SessionIndex.DEFAULT_ELEMENT_NAME) {
            value = it
        }
    }
    val logoutRequest = builderFactory.build<LogoutRequest>(LogoutRequest.DEFAULT_ELEMENT_NAME) {
        id = requestId
        issueInstant = Clock.System.now().toJavaInstant()
        destination = singleLogoutUrl
        issuer = buildIssuer()
        this.nameID = nameIdElement
        sessionIndexElement?.let { sessionIndexes.add(it) }
    }
    return encodeLogoutMessage(logoutRequest, requestId, singleLogoutUrl, "SAMLRequest", relayState)
}

/** Builds a successful LogoutResponse and packages it for the Single Logout binding. */
internal fun SamlContext.buildLogoutResponse(inResponseTo: String, relayState: String?): SamlOutboundMessage {
    val builderFactory = LibSaml.builderFactory
    val responseId = generateSamlId()
    val singleLogoutUrl = requireSingleLogoutUrl()

    val statusCode = builderFactory.build<StatusCode>(StatusCode.DEFAULT_ELEMENT_NAME) {
        value = StatusCode.SUCCESS
    }
    val status = builderFactory.build<Status>(Status.DEFAULT_ELEMENT_NAME) {
        this.statusCode = statusCode
    }
    val logoutResponse = builderFactory.build<LogoutResponse>(LogoutResponse.DEFAULT_ELEMENT_NAME) {
        this.id = responseId
        this.issueInstant = Clock.System.now().toJavaInstant()
        this.destination = singleLogoutUrl
        this.inResponseTo = inResponseTo
        this.issuer = buildIssuer()
        this.status = status
    }
    return encodeLogoutMessage(logoutResponse, responseId, singleLogoutUrl, "SAMLResponse", relayState)
}

private fun SamlContext.requireSingleLogoutUrl(): String = checkNotNull(singleLogoutUrl) {
    "No Single Logout URL for the $singleLogoutBinding binding found in identity provider metadata"
}

private fun SamlContext.encodeLogoutMessage(
    message: SignableSAMLObject,
    messageId: String,
    singleLogoutUrl: String,
    parameterName: String,
    relayState: String?,
): SamlOutboundMessage = encode(
    message = message,
    messageId = messageId,
    binding = checkNotNull(singleLogoutBinding) { "Single Logout is not enabled" },
    destinationUrl = singleLogoutUrl,
    parameterName = parameterName,
    relayState = relayState,
)
