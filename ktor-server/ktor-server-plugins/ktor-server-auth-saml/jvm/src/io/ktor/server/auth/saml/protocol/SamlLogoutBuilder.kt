/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import io.ktor.server.auth.saml.*
import org.opensaml.saml.saml2.core.*
import kotlin.time.Clock
import kotlin.time.toJavaInstant

internal fun SamlContext.buildLogoutRequest(
    logout: SamlLogoutSettings,
    credential: SamlCredential,
    relayState: String? = null,
): SamlOutboundMessage {
    val builderFactory = LibSaml.builderFactory
    val requestId = generateSamlId()
    val singleLogoutUrl = requireSingleLogoutUrl(logout)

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
    return encode(logoutRequest, requestId, logout.binding, singleLogoutUrl, "SAMLRequest", relayState)
}

/** Builds a successful LogoutResponse and packages it for the Single Logout binding. */
internal fun SamlContext.buildLogoutResponse(
    logout: SamlLogoutSettings,
    inResponseTo: String,
    relayState: String?,
): SamlOutboundMessage {
    val builderFactory = LibSaml.builderFactory
    val responseId = generateSamlId()
    val singleLogoutUrl = requireSingleLogoutUrl(logout)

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
    return encode(logoutResponse, responseId, logout.binding, singleLogoutUrl, "SAMLResponse", relayState)
}

private fun SamlContext.requireSingleLogoutUrl(logout: SamlLogoutSettings): String =
    checkNotNull(singleLogoutUrl(logout)) {
        "No Single Logout URL for the ${logout.binding} binding found in identity provider metadata"
    }
