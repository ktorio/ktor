/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.server.auth.saml.routing.*
import io.ktor.utils.io.*
import org.opensaml.security.credential.Credential

/**
 * Single Logout endpoint of the service provider.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SingleLogoutOptions)
 */
@KtorDsl
@ExperimentalKtorApi
public class SingleLogoutOptions internal constructor() {
    internal var url: String = "/saml/slo"

    /**
     * Binding used to send logout requests and logout responses to the identity provider.
     * Default is [SamlBinding.HttpRedirect].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SingleLogoutOptions.binding)
     */
    public var binding: SamlBinding = SamlBinding.HttpRedirect

    /**
     * Whether logout messages of the identity provider must be signed. Default is `true`.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SingleLogoutOptions.requireSigned)
     */
    public var requireSigned: Boolean = true
}

/**
 * Configuration of the service provider, which is this application. Configure it with
 * [SamlPluginConfig.serviceProvider] for all identity providers and with
 * [SamlIdentityProviderConfig.serviceProvider] for one of them.
 *
 * ```kotlin
 * serviceProvider {
 *     entityId = "https://myapp.example.com/saml/okta"
 *     signingCredential = SamlCrypto.loadCredential(
 *         keystorePath = "/path/to/keystore.jks",
 *         keystorePassword = "password",
 *         keyAlias = "sp-key",
 *         keyPassword = "password"
 *     )
 *     singleLogout { binding = SamlBinding.HttpPost }
 *     organizationName = "Example Corp"
 * }
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlServiceProviderMetadata)
 */
@KtorDsl
@ExperimentalKtorApi
public class SamlServiceProviderMetadata internal constructor() {

    /**
     * The Service Provider (SP) entity ID.
     * This is a unique identifier for your application in the SAML federation.
     * Typically, a URL, but can be any unique string.
     */
    public var entityId: String? = null

    /**
     * The Assertion Consumer Service (ACS) endpoint, which receives the responses of the identity provider:
     * a path such as `/saml/okta/acs`, or an absolute URL such as `https://myapp.example.com/saml/okta/acs`.
     *
     * With a path, the URL of the endpoint follows the scheme, host, and port of each request, so the same
     * configuration works for every address the application is reached at. Behind a reverse proxy, install
     * the `XForwardedHeaders` or `ForwardedHeaders` plugin, so requests carry the public address.
     * With an absolute URL, that URL is always used, and its path is the path of the route.
     *
     * The URL is sent to the identity provider in authentication requests, published in the service provider
     * metadata document, and compared with `Recipient` and `Destination` of the responses.
     *
     * Default: `/saml/{name}/acs`, where `name` is the provider name.
     */
    public var assertionConsumerServiceUrl: String = "/saml/acs"

    /** The application root path, set when the provider is registered. */
    internal var rootPath: String = ""

    internal val assertionConsumerService: SamlEndpoint by lazy {
        SamlEndpoint.parse(assertionConsumerServiceUrl, rootPath)
    }

    internal val singleLogoutService: SamlEndpoint by lazy { SamlEndpoint.parse(singleLogoutOptions.url, rootPath) }

    /**
     * Path of the route that serves the service provider metadata document, or `null` to not serve it.
     *
     * Default: `/saml/{name}/metadata`, where `name` is the provider name.
     */
    public var metadataPath: String? = null

    internal val singleLogoutOptions = SingleLogoutOptions()

    /** Whether logout is enabled with [SamlIdentityProviderConfig.logout]. */
    internal var singleLogoutEnabled: Boolean = false

    /** The Single Logout settings, or `null` when logout is not enabled. */
    internal val singleLogout: SingleLogoutOptions?
        get() = singleLogoutOptions.takeIf { singleLogoutEnabled }

    /**
     * Configures the Single Logout endpoint, which receives logout requests and logout responses of
     * the identity provider.
     *
     * The settings take effect only when logout is enabled with [SamlIdentityProviderConfig.logout].
     * The endpoint is then served and included in the generated SP metadata.
     *
     * @param url a path or an absolute URL of the endpoint, with the same rules as [assertionConsumerServiceUrl].
     * Default is `/saml/{name}/slo`, where `name` is the provider name.
     * @param configure configures the binding and whether logout messages must be signed.
     */
    public fun singleLogout(
        url: String = singleLogoutOptions.url,
        configure: SingleLogoutOptions.() -> Unit = {},
    ) {
        singleLogoutOptions.url = url
        singleLogoutOptions.apply(configure)
    }

    /**
     * Whether the SP metadata asks the IdP to sign assertions (`WantAssertionsSigned`).
     *
     * This is only what the metadata document advertises. What is required of a response is configured with
     * [SamlIdentityProviderConfig.requireSignedAssertions] and [SamlIdentityProviderConfig.requireSignedResponse].
     *
     * Default: true
     */
    public var wantAssertionsSigned: Boolean = true

    /**
     * List of supported NameID formats for SP metadata.
     *
     * When generating SP metadata, these formats are advertised to the IdP.
     * If empty, no NameIDFormat elements will be included in the metadata.
     */
    public var supportedNameIdFormats: List<NameIdFormat> = emptyList()

    /**
     * The organization name for SP metadata.
     *
     * This value is included in the generated SP metadata document.
     *
     * Optional - only included in metadata if set.
     */
    public var organizationName: String? = null

    /**
     * The organization display name for SP metadata.
     *
     * This is a human-readable name for the organization, typically longer than [organizationName].
     *
     * Optional - only included in metadata if set.
     */
    public var organizationDisplayName: String? = null

    /**
     * The organization URL for SP metadata.
     *
     * A URL pointing to the organization's website.
     *
     * Optional - only included in metadata if set.
     */
    public var organizationUrl: String? = null

    internal val technicalContacts = mutableListOf<SamlContactPerson>()
    internal val supportContacts = mutableListOf<SamlContactPerson>()

    /**
     * Adds a technical contact to the SP metadata.
     *
     * Technical contacts are typically IT staff who can be reached for
     * technical issues related to the SAML integration.
     *
     * ## Example
     * ```kotlin
     * serviceProvider {
     *     technicalContact {
     *         givenName = "John"
     *         surname = "Doe"
     *         emailAddress = "john.doe@example.com"
     *     }
     * }
     * ```
     *
     * @param configure Configuration block for the contact
     */
    public fun technicalContact(configure: SamlContactPerson.() -> Unit) {
        technicalContacts.add(SamlContactPerson().apply(configure))
    }

    /**
     * Adds a support contact to the SP metadata.
     *
     * Support contacts are typically help desk or support staff who can help users with login issues.
     *
     * ## Example
     * ```kotlin
     * serviceProvider {
     *     supportContact {
     *         givenName = "Help"
     *         surname = "Desk"
     *         emailAddress = "support@example.com"
     *     }
     * }
     * ```
     *
     * @param configure Configuration block for the contact
     */
    public fun supportContact(configure: SamlContactPerson.() -> Unit) {
        supportContacts.add(SamlContactPerson().apply(configure))
    }

    /**
     * The SP's signing credential containing a certificate and private key for signing SAML requests and metadata.
     *
     * Use [SamlCrypto.loadCredential] to load the credential from a KeyStore.
     *
     * ## Example
     * ```kotlin
     * serviceProvider {
     *     signingCredential = SamlCrypto.loadCredential(
     *         keystorePath = "/path/to/keystore.jks",
     *         keystorePassword = "password",
     *         keyAlias = "sp-key",
     *         keyPassword = "password"
     *     )
     * }
     * ```
     *
     * Optional - only needed if you want to sign SAML requests or include a certificate in SP metadata.
     */
    public var signingCredential: SamlKey? = null

    /**
     * The SP's encryption credential for decrypting SAML assertions.
     *
     * This credential is used to decrypt encrypted assertions from the IdP using RSA key transport (RSA-OAEP).
     * If not set, [signingCredential] will be used for decryption if it has an RSA key.
     * Use [SamlCrypto.loadCredential] to load the credential from a KeyStore.
     *
     * ## Example
     * ```kotlin
     * serviceProvider {
     *     // RSA credential for encryption
     *     encryptionCredential = SamlCrypto.loadCredential(
     *         keystorePath = "/path/to/keystore.jks",
     *         keystorePassword = "password",
     *         keyAlias = "sp-encryption-key",
     *         keyPassword = "password"
     *     )
     * }
     * ```
     *
     * Optional - defaults to [signingCredential] if not set and the signing key supports encryption.
     */
    public var encryptionCredential: SamlKey? = null
}

/**
 * Contact person information for SP metadata.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlContactPerson)
 */
@KtorDsl
@ExperimentalKtorApi
public class SamlContactPerson {
    /**
     * The contact's given name (first name).
     */
    public var givenName: String? = null

    /**
     * The contact's surname (last name).
     */
    public var surname: String? = null

    /**
     * The contact's email address.
     */
    public var emailAddress: String? = null

    /**
     * The contact's telephone number.
     */
    public var telephoneNumber: String? = null
}

/**
 * Metadata of a SAML identity provider, parsed with [parseSamlIdentityProviderMetadata] or fetched from
 * [SamlIdentityProviderConfig.metadataUrl].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderMetadata)
 *
 * @property entityId unique identifier of the identity provider.
 * @property singleSignOnRedirectUrl Single Sign-On endpoint for the HTTP-Redirect binding, if any.
 * @property singleSignOnPostUrl Single Sign-On endpoint for the HTTP-POST binding, if any.
 * @property singleLogoutRedirectUrl Single Logout endpoint for the HTTP-Redirect binding, if any.
 * @property singleLogoutPostUrl Single Logout endpoint for the HTTP-POST binding, if any.
 */
@ExperimentalKtorApi
public class SamlIdentityProviderMetadata internal constructor(
    public val entityId: String,
    internal val signingCredentials: List<Credential>,
    public val singleSignOnRedirectUrl: String? = null,
    public val singleSignOnPostUrl: String? = null,
    public val singleLogoutRedirectUrl: String? = null,
    public val singleLogoutPostUrl: String? = null,
) {
    init {
        require(entityId.isNotBlank()) { "Identity provider entity ID must not be blank" }
        requireNotNull(singleSignOnRedirectUrl ?: singleSignOnPostUrl) {
            "No SingleSignOnService endpoint found in metadata"
        }
        require(signingCredentials.isNotEmpty()) {
            "No signing certificates found in IdP metadata. Signature verification will fail."
        }
    }

    internal fun singleSignOnUrl(binding: SamlBinding): String? = when (binding) {
        SamlBinding.HttpRedirect -> singleSignOnRedirectUrl
        SamlBinding.HttpPost -> singleSignOnPostUrl
    }

    internal fun singleLogoutUrl(binding: SamlBinding): String? = when (binding) {
        SamlBinding.HttpRedirect -> singleLogoutRedirectUrl
        SamlBinding.HttpPost -> singleLogoutPostUrl
    }
}
