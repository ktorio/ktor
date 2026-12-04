/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.*
import io.ktor.utils.io.*

/**
 * Handler that delivers a SAML message to the identity provider with the HTTP-POST binding.
 * It must respond with a page that posts the [SamlPostBindingMessage] to its destination.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlPostBindingHandler)
 */
public typealias SamlPostBindingHandler = suspend RoutingContext.(SamlPostBindingMessage) -> Unit

/**
 * A SAML message encoded for the HTTP-POST binding. The browser delivers it by posting a form with
 * the field [parameterName] and, when [relayState] is present, the field `RelayState` to [destinationUrl].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlPostBindingMessage)
 *
 * @property destinationUrl endpoint of the identity provider that the form is posted to.
 * @property parameterName name of the form field: `SAMLRequest` or `SAMLResponse`.
 * @property parameterValue Base64-encoded SAML message.
 * @property relayState value of the `RelayState` form field, or `null` to omit the field.
 */
@ExperimentalKtorApi
public class SamlPostBindingMessage internal constructor(
    internal val messageId: String,
    public val destinationUrl: String,
    public val parameterName: String,
    public val parameterValue: String,
    public val relayState: String?,
) {
    internal fun toAutoSubmitHtml(): String {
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
            |    <title>Redirecting to Identity Provider...</title>
            |</head>
            |<body onload="document.forms[0].submit()">
            |    <noscript>
            |        <p>JavaScript is disabled. Please click the button below to continue.</p>
            |    </noscript>
            |    <form method="POST" action="${destinationUrl.escapeHTML()}">
            |        <input type="hidden" name="$parameterName" value="${parameterValue.escapeHTML()}"/>
            |        $relayStateInput
            |        <noscript><button type="submit">Continue</button></noscript>
            |    </form>
            |</body>
            |</html>
        """.trimMargin()
    }
}

/** Responds with an HTML form that submits itself. */
internal val AutoSubmitPostBindingHandler: SamlPostBindingHandler = { message ->
    call.respondText(message.toAutoSubmitHtml(), ContentType.Text.Html)
}
