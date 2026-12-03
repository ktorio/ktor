/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.server.auth.saml.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.charsets.name
import org.opensaml.core.xml.XMLObject
import org.opensaml.saml.common.SignableSAMLObject
import org.opensaml.saml.saml2.core.Issuer
import org.opensaml.security.credential.Credential
import org.opensaml.xmlsec.keyinfo.impl.X509KeyInfoGeneratorFactory
import org.opensaml.xmlsec.signature.Signature
import org.opensaml.xmlsec.signature.support.SignatureConstants
import org.opensaml.xmlsec.signature.support.Signer
import java.net.URLEncoder
import kotlin.io.encoding.Base64
import kotlin.text.Charsets

/**
 * A SAML message of this application packaged for the binding it is sent with.
 *
 * @property messageId the ID of the SAML message, which the reply refers to in `InResponseTo`.
 */
internal sealed interface SamlOutboundMessage {
    val messageId: String

    /** HTTP-Redirect binding: the browser is redirected to [redirectUrl], which carries the message. */
    class Redirect(override val messageId: String, val redirectUrl: String) : SamlOutboundMessage

    /** HTTP-POST binding: the browser posts [message] to the identity provider. */
    class Post(val message: SamlPostBindingMessage) : SamlOutboundMessage {
        override val messageId: String get() = message.messageId
    }
}

/**
 * Packages [message] for [binding]: a signed redirect URL or a signed form post.
 *
 * @param parameterName the parameter that carries the message: `SAMLRequest` or `SAMLResponse`.
 */
internal fun SamlContext.encode(
    message: SignableSAMLObject,
    messageId: String,
    binding: SamlBinding,
    destinationUrl: String,
    parameterName: String,
    relayState: String?,
): SamlOutboundMessage = when (binding) {
    SamlBinding.HttpRedirect -> {
        val encodedMessage = message.marshalToString().encodeSamlMessage(deflate = true)
        val redirectUrl = buildRedirectUrl(destinationUrl, parameterName, encodedMessage, relayState)
        SamlOutboundMessage.Redirect(messageId, redirectUrl)
    }

    SamlBinding.HttpPost -> SamlOutboundMessage.Post(
        SamlPostBindingMessage(
            messageId = messageId,
            destinationUrl = destinationUrl,
            parameterName = parameterName,
            parameterValue = message.marshalSignAndEncodeForPostBinding(signingCredential, signatureAlgorithm),
            relayState = relayState,
        )
    )
}

/**
 * Responds with this message: a redirect with [redirectStatus], or the page produced by [postHandler].
 */
context(ctx: RoutingContext)
internal suspend fun SamlOutboundMessage.send(
    postHandler: SamlPostBindingHandler,
    redirectStatus: HttpStatusCode = HttpStatusCode.Found,
) {
    when (this) {
        is SamlOutboundMessage.Redirect -> {
            ctx.call.response.headers.append(HttpHeaders.Location, redirectUrl)
            ctx.call.respond(redirectStatus)
        }

        is SamlOutboundMessage.Post -> postHandler(ctx, message)
    }
}

/**
 * A SAML message received from the identity provider, with the parts of the request its signature is verified with.
 *
 * @property encoded the Base64-encoded message, deflated for the HTTP-Redirect binding.
 * @property queryString the raw query string, which the string signed in the HTTP-Redirect binding is taken from.
 * @property signature the `Signature` parameter of the HTTP-Redirect binding.
 * @property signatureAlgorithm the `SigAlg` parameter of the HTTP-Redirect binding.
 */
internal class SamlInboundMessage(
    val encoded: String,
    val binding: SamlBinding,
    val queryString: String? = null,
    val signature: String? = null,
    val signatureAlgorithm: String? = null,
) {
    /** @throws SamlValidationException when the message is malformed or is not a [T]. */
    inline fun <reified T : XMLObject> parse(): T = withValidationException {
        val xml = encoded.decodeSamlMessage(isDeflated = binding == SamlBinding.HttpRedirect)
        parseSamlMessage(xml.toByteArray())
    }
}

private fun SamlContext.buildRedirectUrl(
    destinationUrl: String,
    parameterName: String,
    encodedMessage: String,
    relayState: String?,
): String {
    val enc = Charsets.UTF_8.name
    val urlEncodedMessage = URLEncoder.encode(encodedMessage, enc)

    val urlBuilder = StringBuilder(destinationUrl)
    urlBuilder.append(if (destinationUrl.contains("?")) "&" else "?")
    urlBuilder.append(parameterName).append("=").append(urlEncodedMessage)

    if (!relayState.isNullOrBlank()) {
        urlBuilder.append("&RelayState=").append(URLEncoder.encode(relayState, enc))
    }
    if (signingCredential != null) {
        urlBuilder
            .append("&SigAlg=")
            .append(URLEncoder.encode(signatureAlgorithm.requireXmlUri(), enc))

        val queryString = urlBuilder.toString().substringAfter("?")
        val signature = signQueryString(queryString, signingCredential, signatureAlgorithm)
        urlBuilder
            .append("&Signature=")
            .append(URLEncoder.encode(signature, enc))
    }

    return urlBuilder.toString()
}

/**
 * Builds the `Issuer` element of an outbound message: the entity ID of the service provider.
 */
internal fun SamlContext.buildIssuer(): Issuer =
    LibSaml.builderFactory.build(Issuer.DEFAULT_ELEMENT_NAME) {
        value = serviceProviderEntityId
    }

/**
 * Signs a query string for the HTTP-Redirect binding, where the signature covers the raw query string
 * and not the XML.
 */
internal fun signQueryString(
    queryString: String,
    credential: Credential,
    signatureAlgorithm: SignatureAlgorithm
): String {
    val privateKey = requireNotNull(credential.privateKey) {
        "Credential must have a private key for signing"
    }

    val signature = signatureAlgorithm.toJcaSignature()
    signature.initSign(privateKey)
    signature.update(queryString.toByteArray(Charsets.UTF_8))

    val signatureBytes = signature.sign()
    return Base64.encode(source = signatureBytes)
}

internal fun SignatureAlgorithm.requireXmlUri(): String =
    requireNotNull(xmlUri) { "Signature algorithm '$name' has no XML Signature URI" }

internal fun DigestAlgorithm.requireXmlUri(): String =
    requireNotNull(uri) { "Digest algorithm '$name' has no XML Signature URI" }

private val KeyInfoGeneratorFactory = X509KeyInfoGeneratorFactory().apply { setEmitEntityCertificate(true) }

/** Adds an unsigned XML Signature element; the value is computed after marshalling. */
internal fun SignableSAMLObject.addXmlSignature(credential: Credential, signatureAlgorithm: SignatureAlgorithm) {
    val keyInfoGenerator = KeyInfoGeneratorFactory.newInstance()
    signature = LibSaml.builderFactory.buildXmlObject(Signature.DEFAULT_ELEMENT_NAME) {
        signingCredential = credential
        this.signatureAlgorithm = signatureAlgorithm.requireXmlUri()
        keyInfo = keyInfoGenerator.generate(credential)
        canonicalizationAlgorithm = SignatureConstants.ALGO_ID_C14N_EXCL_OMIT_COMMENTS
    }
}

/**
 * Marshals a signable SAML object, optionally signs it, and Base64-encodes the result for HTTP-POST binding.
 */
internal fun SignableSAMLObject.marshalSignAndEncodeForPostBinding(
    signingCredential: Credential?,
    signatureAlgorithm: SignatureAlgorithm,
): String {
    if (signingCredential != null) {
        addXmlSignature(signingCredential, signatureAlgorithm)
    }
    var xml = marshalToString()
    if (signingCredential != null) {
        Signer.signObject(checkNotNull(signature))
        xml = marshalToString()
    }
    return Base64.encode(source = xml.toByteArray(Charsets.UTF_8))
}
