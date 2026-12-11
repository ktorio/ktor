/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.server.auth.saml.protocol.*
import io.ktor.utils.io.*
import org.opensaml.saml.common.xml.SAMLConstants
import org.opensaml.saml.saml2.metadata.Endpoint
import org.opensaml.saml.saml2.metadata.EntityDescriptor
import org.opensaml.saml.saml2.metadata.IDPSSODescriptor
import org.opensaml.security.credential.Credential
import org.opensaml.security.credential.UsageType
import org.opensaml.security.x509.BasicX509Credential
import org.opensaml.xmlsec.signature.KeyInfo
import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * Parses SAML IdP metadata from an XML string.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.parseSamlIdentityProviderMetadata)
 *
 * @param xml The metadata XML content
 * @param validateCertificateExpiration Whether to reject metadata with a signing certificate that is expired or
 * not yet valid. Default is `true`.
 * @return the parsed metadata.
 * @throws IllegalArgumentException when the metadata has no Single Sign-On endpoint or no signing certificate.
 */
@ExperimentalKtorApi
public fun parseSamlIdentityProviderMetadata(
    xml: String,
    validateCertificateExpiration: Boolean = true
): SamlIdentityProviderMetadata {
    val entityDescriptor = LibSaml.parserPool.parseXmlBytes<EntityDescriptor>(xml.toByteArray())
    return entityDescriptor.extractIdPMetadata(validateCertificateExpiration)
}

private fun EntityDescriptor.extractIdPMetadata(validateCertificateExpiration: Boolean): SamlIdentityProviderMetadata {
    val entityId = requireNotNull(entityID) { "EntityDescriptor must have an entityID" }
    val idpDescriptor = requireNotNull(getIDPSSODescriptor(SAMLConstants.SAML20P_NS)) {
        "No IDPSSODescriptor found in metadata"
    }

    val singleSignOn = idpDescriptor.singleSignOnServices
    val singleLogout = idpDescriptor.singleLogoutServices
    return SamlIdentityProviderMetadata(
        entityId = entityId,
        signingCredentials = idpDescriptor.extractSigningCredentials(validateCertificateExpiration),
        singleSignOnRedirectUrl = singleSignOn.locationFor(SAMLConstants.SAML2_REDIRECT_BINDING_URI),
        singleSignOnPostUrl = singleSignOn.locationFor(SAMLConstants.SAML2_POST_BINDING_URI),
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
            // Set entity ID using the parent EntityDescriptor's entity ID
            parentId?.let { credential.entityId = it }
            add(credential)
        }
    }
}

private fun KeyInfo.extractCertificates(validateCertificateExpiration: Boolean): List<X509Certificate> {
    val certificateFactory = CertificateFactory.getInstance("X.509")
    return buildList {
        x509Datas.forEach { x509Data ->
            x509Data.x509Certificates.forEach { x509CertificateType ->
                val certValue = x509CertificateType.value ?: return@forEach
                val certBytes = certValue.decodeSamlBase64()
                val certInputStream = ByteArrayInputStream(certBytes)
                val cert = certificateFactory.generateCertificate(certInputStream) as X509Certificate
                if (validateCertificateExpiration) {
                    cert.checkValidity()
                }
                add(cert)
            }
        }
    }
}
