/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.server.auth.saml.protocol.*
import io.ktor.utils.io.*
import net.shibboleth.shared.xml.XMLParserException
import org.opensaml.core.xml.io.UnmarshallingException
import org.opensaml.saml.common.xml.SAMLConstants
import org.opensaml.saml.saml2.metadata.Endpoint
import org.opensaml.saml.saml2.metadata.EntityDescriptor
import org.opensaml.saml.saml2.metadata.IDPSSODescriptor
import org.opensaml.security.credential.Credential
import org.opensaml.security.credential.UsageType
import org.opensaml.security.x509.BasicX509Credential
import org.opensaml.xmlsec.signature.KeyInfo
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate

/**
 * Thrown when a document is not valid SAML identity provider metadata.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlInvalidMetadataException)
 */
@ExperimentalKtorApi
public class SamlInvalidMetadataException internal constructor(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * Parses SAML IdP metadata from an XML string.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.parseSamlIdentityProviderMetadata)
 *
 * @param xml The metadata XML content
 * @param validateCertificateExpiration Whether to reject metadata with a signing certificate that is expired or
 * not yet valid. Default is `true`.
 * @return the parsed metadata.
 * @throws SamlInvalidMetadataException when the XML is malformed.
 */
@ExperimentalKtorApi
public fun parseSamlIdentityProviderMetadata(
    xml: String,
    validateCertificateExpiration: Boolean = true
): SamlIdentityProviderMetadata {
    val entityDescriptor = try {
        LibSaml.parserPool.parseXmlBytes<EntityDescriptor>(xml.toByteArray())
    } catch (cause: XMLParserException) {
        throw SamlInvalidMetadataException("The identity provider metadata is not well-formed XML", cause)
    } catch (cause: UnmarshallingException) {
        throw SamlInvalidMetadataException("The identity provider metadata is not an EntityDescriptor document", cause)
    }
    return entityDescriptor.extractIdPMetadata(validateCertificateExpiration)
}

private fun EntityDescriptor.extractIdPMetadata(validateCertificateExpiration: Boolean): SamlIdentityProviderMetadata {
    val entityId = entityID?.takeIf { it.isNotBlank() }
        ?: throw SamlInvalidMetadataException("The EntityDescriptor of the identity provider metadata has no entityID")
    val idpDescriptor = getIDPSSODescriptor(SAMLConstants.SAML20P_NS)
        ?: throw SamlInvalidMetadataException("No IDPSSODescriptor found in metadata")

    val singleSignOn = idpDescriptor.singleSignOnServices
    val singleLogout = idpDescriptor.singleLogoutServices
    val singleSignOnRedirectUrl = singleSignOn.locationFor(SAMLConstants.SAML2_REDIRECT_BINDING_URI)
    val singleSignOnPostUrl = singleSignOn.locationFor(SAMLConstants.SAML2_POST_BINDING_URI)
    if (singleSignOnRedirectUrl == null && singleSignOnPostUrl == null) {
        throw SamlInvalidMetadataException("No SingleSignOnService endpoint found in metadata")
    }
    val signingCredentials = idpDescriptor.extractSigningCredentials(validateCertificateExpiration)
    if (signingCredentials.isEmpty()) {
        throw SamlInvalidMetadataException("No signing certificates found in IdP metadata")
    }
    return SamlIdentityProviderMetadata(
        entityId = entityId,
        signingCredentials = signingCredentials,
        singleSignOnRedirectUrl = singleSignOnRedirectUrl,
        singleSignOnPostUrl = singleSignOnPostUrl,
        singleLogoutRedirectUrl = singleLogout.locationFor(SAMLConstants.SAML2_REDIRECT_BINDING_URI),
        singleLogoutPostUrl = singleLogout.locationFor(SAMLConstants.SAML2_POST_BINDING_URI),
    )
}

private fun List<Endpoint>.locationFor(bindingUri: String): String? =
    firstOrNull { it.binding == bindingUri }?.location

private fun IDPSSODescriptor.extractSigningCredentials(
    validateCertificateExpiration: Boolean
): List<Credential> = buildList {
    val parentId = (parent as? EntityDescriptor)?.entityID
    for (keyDescriptor in keyDescriptors) {
        // Use keys designated for signing or unspecified usage
        if (keyDescriptor.use != null && keyDescriptor.use != UsageType.SIGNING) {
            continue
        }
        val keyInfo = keyDescriptor.keyInfo ?: continue
        for (cert in keyInfo.extractCertificates(validateCertificateExpiration)) {
            val credential = BasicX509Credential(cert)
            parentId?.let { credential.entityId = it }
            add(credential)
        }
    }
}

private fun KeyInfo.extractCertificates(validateCertificateExpiration: Boolean): List<X509Certificate> {
    val certificateFactory = CertificateFactory.getInstance("X.509")
    val encodedCertificates = x509Datas.flatMap { it.x509Certificates }.mapNotNull { it.value }
    return encodedCertificates.map { encoded ->
        val certificate = certificateFactory.parseCertificate(encoded)
        if (validateCertificateExpiration) {
            certificate.requireValidNow()
        }
        certificate
    }
}

private fun CertificateFactory.parseCertificate(encoded: String): X509Certificate {
    val bytes = encoded.decodeSamlBase64OrNull()
        ?: throw SamlInvalidMetadataException("A signing certificate of the identity provider is not valid Base64")
    return try {
        generateCertificate(bytes.inputStream()) as X509Certificate
    } catch (cause: CertificateException) {
        throw SamlInvalidMetadataException("A signing certificate of the identity provider cannot be parsed", cause)
    }
}

private fun X509Certificate.requireValidNow() {
    try {
        checkValidity()
    } catch (cause: CertificateExpiredException) {
        throw SamlInvalidMetadataException("A signing certificate of the identity provider is expired", cause)
    } catch (cause: CertificateNotYetValidException) {
        throw SamlInvalidMetadataException("A signing certificate of the identity provider is not yet valid", cause)
    }
}
