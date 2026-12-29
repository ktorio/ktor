/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.http.auth.*
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.auth.saml.routing.*
import net.shibboleth.shared.xml.ParserPool
import org.opensaml.security.credential.Credential

/**
 * Configuration of one identity provider, shared by the message builders and processors,
 * which is replaced when it is refreshed.
 */
internal class SamlContext(
    val config: SamlIdentityProviderConfig,
    val serviceProvider: SamlServiceProviderMetadata,
    val trustedMetadata: SamlTrustedMetadata,
    /** Refreshes the metadata from its URL, or `null` when the metadata is static. */
    val metadataRefresher: SamlMetadataRefresher? = null,
) {
    init {
        val binding = config.authenticationRequestBinding
        require(trustedMetadata.current.singleSignOnUrl(binding) != null) {
            "The metadata of SAML identity provider ${config.name} has no Single Sign-On endpoint for " +
                "the $binding binding. Change authenticationRequestBinding."
        }
    }

    val serviceProviderEntityId: String = requireNotNull(serviceProvider.entityId) {
        "Service provider entity ID must be configured for SAML identity provider ${config.name}. " +
            "Use serviceProvider { entityId = ... }."
    }

    val signingCredential: Credential? = serviceProvider.signingCredential?.credential

    val signatureAlgorithm: SignatureAlgorithm get() = config.signatureAlgorithm

    val parserPool: ParserPool by lazy {
        LibSaml.createParserPool(config.maxXmlDepth, config.maxXmlAttributes)
    }

    val replayCache: SamlReplayCache = config.replayCacheInstance ?: InMemorySamlReplayCache()

    val loginPath: String = samlRoutePath(config.loginPath)
    val metadataPath: String? = serviceProvider.metadataPath?.let(::samlRoutePath)
    val assertionConsumerServicePath: String = serviceProvider.assertionConsumerService.routePath

    /** Where the user is sent when there is no better target: the root of the application. */
    val homePath: String = serviceProvider.rootPath + "/"

    /** `null` when logout is not enabled with [SamlIdentityProviderConfig.logout]. */
    val logout: SamlLogoutSettings? = config.logoutPath?.let { path ->
        SamlLogoutSettings(
            path = samlRoutePath(path),
            endpoint = serviceProvider.singleLogoutService,
            binding = serviceProvider.singleLogoutOptions.binding,
            requireSigned = serviceProvider.singleLogoutOptions.requireSigned,
        )
    }

    val signatureVerifier: SamlSignatureVerifier get() = trustedMetadata.signatureVerifier

    val identityProviderMetadata: SamlIdentityProviderMetadata get() = trustedMetadata.current

    /** Closes the replay cache when it was created here and not supplied by the application. */
    fun close() {
        if (config.replayCacheInstance == null) replayCache.close()
    }

    /**
     * Runs [validate] with the current signature verifier. When a signature fails with all credentials,
     * the metadata is refreshed and [validate] runs once more, because the identity provider may have changed
     * its signing key. One verifier is used for a whole run, so a refresh cannot change the keys halfway.
     */
    suspend fun <T> withSignatureVerifier(validate: suspend (SamlSignatureVerifier) -> T): T {
        val verifier = signatureVerifier
        try {
            return validate(verifier)
        } catch (cause: SamlSignatureVerificationException) {
            val refreshed = metadataRefresher?.refreshAfterSignatureFailure(verifier)
            if (refreshed != true) throw cause
        }
        return validate(signatureVerifier)
    }

    val singleSignOnUrl: String
        get() {
            val binding = config.authenticationRequestBinding
            return checkNotNull(identityProviderMetadata.singleSignOnUrl(binding)) {
                "No Single Sign-On URL for the $binding binding found in identity provider metadata"
            }
        }

    /** The IdP's Single Logout endpoint, or `null` when the IdP has none for the binding of [logout]. */
    fun singleLogoutUrl(logout: SamlLogoutSettings): String? =
        identityProviderMetadata.singleLogoutUrl(logout.binding)
}

/**
 * @property path path of the logout route of the application.
 * @property endpoint the Single Logout endpoint of the service provider, which the identity provider talks to.
 */
internal class SamlLogoutSettings(
    val path: String,
    val endpoint: SamlEndpoint,
    val binding: SamlBinding,
    val requireSigned: Boolean,
)

/**
 * The identity provider metadata in use and the signature verifier that trusts its keys.
 */
internal class SamlTrustedMetadata(
    private val config: SamlIdentityProviderConfig,
    initialMetadata: SamlIdentityProviderMetadata,
) {
    @Volatile
    var signatureVerifier: SamlSignatureVerifier = createSignatureVerifier(initialMetadata)
        private set

    val current: SamlIdentityProviderMetadata
        get() = signatureVerifier.identityProviderMetadata

    fun update(metadata: SamlIdentityProviderMetadata) {
        signatureVerifier = createSignatureVerifier(metadata)
    }

    private fun createSignatureVerifier(metadata: SamlIdentityProviderMetadata) =
        SamlSignatureVerifier(
            identityProviderMetadata = metadata,
            allowedSignatureAlgorithms = config.allowedSignatureAlgorithms,
            allowedDigestAlgorithms = config.allowedDigestAlgorithms,
        )
}
