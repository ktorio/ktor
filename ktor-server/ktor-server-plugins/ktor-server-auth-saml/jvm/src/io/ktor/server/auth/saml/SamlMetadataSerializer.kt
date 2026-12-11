/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.server.auth.saml.protocol.*
import org.opensaml.core.xml.XMLObjectBuilderFactory
import org.opensaml.saml.common.xml.SAMLConstants
import org.opensaml.saml.saml2.metadata.*
import org.opensaml.security.credential.UsageType
import org.opensaml.xmlsec.signature.KeyInfo
import org.opensaml.xmlsec.signature.X509Certificate
import org.opensaml.xmlsec.signature.X509Data
import kotlin.io.encoding.Base64
import java.security.cert.X509Certificate as JavaX509Certificate

/**
 * Generates SAML Service Provider metadata XML.
 *
 * @param assertionConsumerServiceUrl the URL that the identity provider posts responses to.
 * @param singleLogoutUrl the URL of the Single Logout endpoint, or `null` when logout is not enabled.
 * @return XML string representing the SP metadata
 * @throws IllegalArgumentException if the entity ID is missing
 */
internal fun SamlServiceProviderMetadata.toXml(
    assertionConsumerServiceUrl: String,
    singleLogoutUrl: String?,
): String {
    require(!entityId.isNullOrBlank()) { "entityId is required for SP metadata" }

    val builderFactory = LibSaml.builderFactory
    val entityDescriptor = builderFactory.buildEntityDescriptor(
        metadata = this,
        assertionConsumerServiceUrl,
        singleLogoutUrl
    )
    return entityDescriptor.marshalToString()
}

private fun XMLObjectBuilderFactory.buildEntityDescriptor(
    metadata: SamlServiceProviderMetadata,
    assertionConsumerServiceUrl: String,
    singleLogoutUrl: String?,
): EntityDescriptor =
    build(EntityDescriptor.DEFAULT_ELEMENT_NAME) {
        roleDescriptors.add(buildSsoDescriptor(metadata, assertionConsumerServiceUrl, singleLogoutUrl))
        entityID = metadata.entityId
        metadata.toOrganization()?.let {
            organization = it
        }
        metadata.technicalContacts.forEach { contact ->
            contactPersons.add(contact.toOpenSaml(type = ContactPersonTypeEnumeration.TECHNICAL))
        }
        metadata.supportContacts.forEach { contact ->
            contactPersons.add(contact.toOpenSaml(type = ContactPersonTypeEnumeration.SUPPORT))
        }
    }

private fun XMLObjectBuilderFactory.buildSsoDescriptor(
    metadata: SamlServiceProviderMetadata,
    assertionConsumerServiceUrl: String,
    singleLogoutUrl: String?,
): SPSSODescriptor {
    val acs = build<AssertionConsumerService>(AssertionConsumerService.DEFAULT_ELEMENT_NAME) {
        binding = SAMLConstants.SAML2_POST_BINDING_URI
        location = assertionConsumerServiceUrl
        index = 0
        setIsDefault(true)
    }
    val signingCertificate = metadata.signingCredential?.credential?.entityCertificate
    return build(SPSSODescriptor.DEFAULT_ELEMENT_NAME) {
        addSupportedProtocol(SAMLConstants.SAML20P_NS)
        isAuthnRequestsSigned = signingCertificate != null
        wantAssertionsSigned = metadata.wantAssertionsSigned
        assertionConsumerServices.add(acs)

        // Add SLO endpoint if configured
        metadata.singleLogout?.let { logoutOptions ->
            val service = build<SingleLogoutService>(SingleLogoutService.DEFAULT_ELEMENT_NAME) {
                binding = when (logoutOptions.binding) {
                    SamlBinding.HttpRedirect -> SAMLConstants.SAML2_REDIRECT_BINDING_URI
                    SamlBinding.HttpPost -> SAMLConstants.SAML2_POST_BINDING_URI
                }
                location = checkNotNull(singleLogoutUrl) { "Single Logout is enabled, but its URL is missing" }
            }
            singleLogoutServices.add(service)
        }

        metadata.supportedNameIdFormats.forEach { format ->
            val nameIdFormat = build<NameIDFormat>(NameIDFormat.DEFAULT_ELEMENT_NAME) {
                uri = format.uri
            }
            nameIDFormats.add(nameIdFormat)
        }

        signingCertificate?.let { certificate ->
            keyDescriptors.add(buildKeyDescriptor(certificate, UsageType.SIGNING))
        }

        val encryptionCertificate = metadata.encryptionCredential?.credential?.entityCertificate
            ?: signingCertificate?.takeIf { metadata.signingCredential?.credential?.supportsDecryption == true }
        encryptionCertificate?.let { certificate ->
            keyDescriptors.add(buildKeyDescriptor(certificate, UsageType.ENCRYPTION))
        }
    }
}

private fun XMLObjectBuilderFactory.buildKeyDescriptor(
    certificate: JavaX509Certificate,
    usage: UsageType,
): KeyDescriptor {
    val x509Cert = buildXmlObject<X509Certificate>(X509Certificate.DEFAULT_ELEMENT_NAME) {
        value = Base64.encode(certificate.encoded)
    }
    val x509Data = buildXmlObject<X509Data>(X509Data.DEFAULT_ELEMENT_NAME) {
        x509Certificates.add(x509Cert)
    }
    val keyInfo = buildXmlObject<KeyInfo>(KeyInfo.DEFAULT_ELEMENT_NAME) {
        x509Datas.add(x509Data)
    }
    return build(KeyDescriptor.DEFAULT_ELEMENT_NAME) {
        use = usage
        this.keyInfo = keyInfo
    }
}

private fun SamlContactPerson.toOpenSaml(type: ContactPersonTypeEnumeration): ContactPerson {
    val builderFactory = LibSaml.builderFactory
    val contact = this
    return builderFactory.build(ContactPerson.DEFAULT_ELEMENT_NAME) {
        this.type = type
        contact.givenName?.let {
            givenName = builderFactory.build(GivenName.DEFAULT_ELEMENT_NAME) { value = it }
        }
        contact.surname?.let {
            surName = builderFactory.build(SurName.DEFAULT_ELEMENT_NAME) { value = it }
        }
        contact.emailAddress?.let {
            emailAddresses.add(builderFactory.build(EmailAddress.DEFAULT_ELEMENT_NAME) { uri = it })
        }
        contact.telephoneNumber?.let {
            telephoneNumbers.add(builderFactory.build(TelephoneNumber.DEFAULT_ELEMENT_NAME) { value = it })
        }
    }
}

private fun SamlServiceProviderMetadata.toOrganization(): Organization? {
    if (organizationUrl == null && organizationName == null && organizationDisplayName == null) {
        return null
    }
    val factory = LibSaml.builderFactory
    return factory.build(Organization.DEFAULT_ELEMENT_NAME) {
        organizationName?.let {
            val name = factory.build<OrganizationName>(OrganizationName.DEFAULT_ELEMENT_NAME) {
                value = it
                xmlLang = "en"
            }
            organizationNames.add(name)
        }

        organizationDisplayName?.let {
            val displayName = factory.build<OrganizationDisplayName>(OrganizationDisplayName.DEFAULT_ELEMENT_NAME) {
                value = it
                xmlLang = "en"
            }
            displayNames.add(displayName)
        }

        organizationUrl?.let {
            val url = factory.build<OrganizationURL>(OrganizationURL.DEFAULT_ELEMENT_NAME) {
                uri = it
                xmlLang = "en"
            }
            urLs.add(url)
        }
    }
}
