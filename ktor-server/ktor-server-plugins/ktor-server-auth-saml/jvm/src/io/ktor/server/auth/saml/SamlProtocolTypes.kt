/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.http.auth.*
import io.ktor.utils.io.*
import kotlinx.serialization.Serializable
import org.opensaml.saml.saml2.core.NameIDType

/**
 * Represents a SAML NameID format.
 *
 * NameID formats specify how the user identifier (NameID) should be formatted in SAML assertions.
 * This class provides type-safe constants for common formats and allows custom formats.
 *
 * @property uri The URI string representing the NameID format
 */
@JvmInline
@Serializable
@ExperimentalKtorApi
public value class NameIdFormat(
    public val uri: String
) {
    public companion object {
        /**
         * The NameID will be formatted as an email address (e.g., "user@example.com").
         * This is commonly used when the user's email is the primary identifier.
         */
        public val Email: NameIdFormat = NameIdFormat(uri = NameIDType.EMAIL)

        /**
         * A persistent, opaque identifier that remains constant for a given user across
         * multiple sessions and potentially across different Service Providers.
         * Useful for account linking without exposing personal information.
         */
        public val Persistent: NameIdFormat = NameIdFormat(uri = NameIDType.PERSISTENT)

        /**
         * A temporary identifier that is unique to each authentication session.
         * The identifier changes with each authentication and should not be used
         * for account linking. Provides enhanced privacy.
         */
        public val Transient: NameIdFormat = NameIdFormat(uri = NameIDType.TRANSIENT)

        /**
         * Allows the IdP to choose an appropriate format.
         */
        public val Unspecified: NameIdFormat = NameIdFormat(uri = NameIDType.UNSPECIFIED)
    }
}

/**
 * Specifies how the SAML AuthnRequest should be sent to the IdP.
 *
 * ## Choosing a Binding
 *
 * - **HTTP-Redirect** (default): Simpler, works for small requests. Limited by URL length.
 *   The signature is in the query string.
 * - **HTTP-POST**: Better for larger requests. Signature is embedded in XML.
 *   Requires JavaScript or user interaction to submit the form.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlBinding)
 */
@ExperimentalKtorApi
public enum class SamlBinding {
    /**
     * HTTP-Redirect binding.
     *
     * The AuthnRequest is deflated, Base64-encoded, URL-encoded, and sent as a query parameter.
     * This is the most commonly used binding for AuthnRequests.
     */
    HttpRedirect,

    /**
     * HTTP-POST binding.
     *
     * The AuthnRequest is Base64-encoded (not deflated) and sent in an HTML form.
     * The browser automatically submits the form using JavaScript.
     */
    HttpPost
}

/**
 * Pre-defined sets of secure cryptographic algorithms for SAML signature validation.
 *
 * ## Example Usage
 *
 * ```kotlin
 * saml.identityProvider("okta") {
 *     // Use recommended secure algorithms
 *     allowedSignatureAlgorithms = SamlAlgorithms.RECOMMENDED_SIGNATURE_ALGORITHMS
 *     allowedDigestAlgorithms = SamlAlgorithms.RECOMMENDED_DIGEST_ALGORITHMS
 * }
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlAlgorithms)
 */
@ExperimentalKtorApi
public object SamlAlgorithms {
    /**
     * Recommended signature algorithms (SHA-256 and above).
     *
     * Includes RSA and ECDSA variants with SHA-256, SHA-384, and SHA-512.
     * Excludes SHA-1 based algorithms which are vulnerable to collision attacks.
     */
    public val RECOMMENDED_SIGNATURE_ALGORITHMS: Set<SignatureAlgorithm> = setOf(
        SignatureAlgorithm.RSA_SHA_256,
        SignatureAlgorithm.RSA_SHA_384,
        SignatureAlgorithm.RSA_SHA_512,
        SignatureAlgorithm.ECDSA_SHA_256,
        SignatureAlgorithm.ECDSA_SHA_384,
        SignatureAlgorithm.ECDSA_SHA_512
    )

    /**
     * Recommended digest algorithms (SHA-256 and above).
     *
     * Includes SHA-256, SHA-384, and SHA-512.
     * Excludes SHA-1 and MD5, which are vulnerable to collision attacks.
     */
    public val RECOMMENDED_DIGEST_ALGORITHMS: Set<DigestAlgorithm> = setOf(
        DigestAlgorithm.SHA_256,
        DigestAlgorithm.SHA_384,
        DigestAlgorithm.SHA_512
    )
}

/**
 * Represents a SAML AuthnContext class reference.
 *
 * AuthnContext specifies the authentication method used or required by the IdP.
 * This class provides type-safe constants for common authentication contexts.
 *
 * ## Example Usage
 *
 * ```kotlin
 * saml.identityProvider("okta") {
 *     // Require multi-factor authentication
 *     requestedAuthenticationContext = SamlAuthenticationContext.MultiFactor
 *
 *     // Or use a custom context
 *     requestedAuthenticationContext = SamlAuthenticationContext("urn:custom:authn:context")
 * }
 * ```
 *
 * @property uri The URI string representing the AuthnContext class reference
 */
@JvmInline
@ExperimentalKtorApi
public value class SamlAuthenticationContext(
    public val uri: String
) {
    public companion object {
        /**
         * Password authentication.
         *
         * The user is authenticated with a username and password.
         */
        public val Password: SamlAuthenticationContext =
            SamlAuthenticationContext("urn:oasis:names:tc:SAML:2.0:ac:classes:Password")

        /**
         * Password with protected transport authentication.
         *
         * The user is authenticated with a username and password over a secure channel (e.g., HTTPS).
         * This is more secure than plain password authentication.
         */
        public val PasswordProtectedTransport: SamlAuthenticationContext =
            SamlAuthenticationContext("urn:oasis:names:tc:SAML:2.0:ac:classes:PasswordProtectedTransport")

        /**
         * Multifactor authentication.
         *
         * The user is authenticated using multiple factors (e.g., password + OTP, password and biometric).
         * This provides stronger security than single-factor authentication.
         */
        public val MultiFactor: SamlAuthenticationContext =
            SamlAuthenticationContext("urn:oasis:names:tc:SAML:2.0:ac:classes:MultiFactor")

        /**
         * Kerberos authentication.
         *
         * The user is authenticated using Kerberos protocol.
         */
        public val Kerberos: SamlAuthenticationContext =
            SamlAuthenticationContext("urn:oasis:names:tc:SAML:2.0:ac:classes:Kerberos")

        /**
         * X.509 certificate authentication.
         *
         * The user authenticated using an X.509 client certificate.
         */
        public val X509: SamlAuthenticationContext =
            SamlAuthenticationContext("urn:oasis:names:tc:SAML:2.0:ac:classes:X509")
    }
}
