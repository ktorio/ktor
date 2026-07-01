/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.util.*

/**
 * AuthnRequest encoded for HTTP-POST binding.
 *
 * @property requestId The ID of the AuthnRequest (for correlating the response)
 * @property idpSsoUrl The IdP's SSO URL (form action)
 * @property samlRequest The Base64-encoded SAMLRequest
 * @property relayState Optional RelayState for the IdP to return
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlAuthnRequestPostData)
 */
public class SamlAuthnRequestPostData(
    public val requestId: String,
    public val idpSsoUrl: String,
    public val samlRequest: String,
    public val relayState: String?,
) {
    internal fun toAutoSubmitHtml(): String = renderSamlPostBindingHtml(
        destinationUrl = idpSsoUrl,
        parameterName = "SAMLRequest",
        parameterValue = samlRequest,
        relayState = relayState,
        pageTitle = "Redirecting to Identity Provider...",
        continueButtonText = "Continue to Identity Provider",
    )
}

internal fun SamlLogoutInitiationResult.Post.toAutoSubmitHtml(): String = renderSamlPostBindingHtml(
    destinationUrl = idpSloUrl,
    parameterName = "SAMLRequest",
    parameterValue = samlRequest,
    relayState = relayState,
    pageTitle = "Logging out...",
    continueButtonText = "Continue to Identity Provider",
)

/**
 * LogoutResponse encoded for HTTP-POST binding.
 *
 * @property messageId The ID of the LogoutResponse
 * @property idpSloUrl The IdP's SLO URL (form action)
 * @property samlResponse The Base64-encoded SAMLResponse
 * @property relayState Optional RelayState for post-logout redirect
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlLogoutResponsePostData)
 */
public class SamlLogoutResponsePostData(
    public val messageId: String,
    public val idpSloUrl: String,
    public val samlResponse: String,
    public val relayState: String?,
) {
    internal fun toAutoSubmitHtml(): String = renderSamlPostBindingHtml(
        destinationUrl = idpSloUrl,
        parameterName = "SAMLResponse",
        parameterValue = samlResponse,
        relayState = relayState,
        pageTitle = "Completing logout...",
        continueButtonText = "Continue",
    )
}

internal fun renderSamlPostBindingHtml(
    destinationUrl: String,
    parameterName: String,
    parameterValue: String,
    relayState: String?,
    pageTitle: String,
    continueButtonText: String,
): String {
    val relayStateInput = if (relayState != null) {
        """<input type="hidden" name="RelayState" value="${relayState.escapeHTML()}"/>"""
    } else {
        ""
    }
    return """
        |<!DOCTYPE html>
        |<html>
        |<head>
        |    <meta charset="UTF-8">
        |    <title>${pageTitle.escapeHTML()}</title>
        |</head>
        |<body onload="document.forms[0].submit()">
        |    <noscript>
        |        <p>JavaScript is disabled. Please click the button below to continue.</p>
        |    </noscript>
        |    <form method="POST" action="${destinationUrl.escapeHTML()}">
        |        <input type="hidden" name="$parameterName" value="${parameterValue.escapeHTML()}"/>
        |        $relayStateInput
        |        <noscript><button type="submit">${continueButtonText.escapeHTML()}</button></noscript>
        |    </form>
        |</body>
        |</html>
    """.trimMargin()
}
