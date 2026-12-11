/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.client.*
import io.ktor.utils.io.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Configuration of the [Saml] plugin shared by all identity providers.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlPluginConfig)
 */
@KtorDsl
@ExperimentalKtorApi
public class SamlPluginConfig {
    /**
     * HTTP client used to fetch and refresh identity provider metadata from
     * [SamlIdentityProviderConfig.metadataUrl]. When not set, the plugin creates a client and closes it when
     * the application stops.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlPluginConfig.httpClient)
     */
    public var httpClient: HttpClient? = null

    /**
     * Interval between metadata refreshes after a successful fetch.
     * Set to [Duration.ZERO] to disable periodic refresh.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlPluginConfig.metadataRefreshInterval)
     */
    public var metadataRefreshInterval: Duration = 12.hours

    /**
     * Delay before the next metadata refresh attempt after a failed one. It must be positive.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlPluginConfig.metadataRefreshFailureDelay)
     */
    public var metadataRefreshFailureDelay: Duration = 1.minutes

    /**
     * Minimum time between metadata refreshes that are started by a signature that no known certificate verifies.
     *
     * Some identity providers publish a new signing certificate only when they start using it. When a signature
     * fails with all known certificates, the metadata is fetched from [SamlIdentityProviderConfig.metadataUrl]
     * at once and the message is verified again, so logins keep working after such a change.
     * Further failures do not start another refresh until this time passes, which bounds the requests that
     * forged messages can cause. Set to [Duration.ZERO] to disable these refreshes.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlPluginConfig.metadataRefreshOnSignatureFailure)
     */
    public var metadataRefreshOnSignatureFailure: Duration = 5.minutes

    /**
     * Number of attempts to fetch metadata when an identity provider is registered with [Saml.identityProvider].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlPluginConfig.initialMetadataAttempts)
     */
    public var initialMetadataAttempts: Int = 1

    /**
     * Delay between failed attempts to fetch metadata during registration.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlPluginConfig.initialMetadataRetryDelay)
     */
    public var initialMetadataRetryDelay: Duration = 5.seconds

    /**
     * Service provider defaults applied to every identity provider registered with [Saml.identityProvider].
     * A provider overrides them with [SamlIdentityProviderConfig.serviceProvider].
     *
     * ```kotlin
     * install(Saml) {
     *     serviceProvider {
     *         signingCredential = SamlCrypto.loadCredential(...)
     *         organizationName = "Example Corp"
     *     }
     * }
     * ```
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlPluginConfig.serviceProvider)
     *
     * @param configure configures the shared service provider metadata.
     */
    public fun serviceProvider(configure: SamlServiceProviderMetadata.() -> Unit) {
        sharedServiceProviderConfigure = configure
    }

    internal var sharedServiceProviderConfigure: (SamlServiceProviderMetadata.() -> Unit)? = null

    internal fun validate() {
        require(initialMetadataAttempts >= 1) {
            "initialMetadataAttempts must be greater than or equal to 1, but was $initialMetadataAttempts"
        }
        require(initialMetadataRetryDelay.isFinite() && !initialMetadataRetryDelay.isNegative()) {
            "initialMetadataRetryDelay must be finite and non-negative, but was $initialMetadataRetryDelay"
        }
        require(!metadataRefreshInterval.isNegative()) {
            "metadataRefreshInterval must not be negative, but was $metadataRefreshInterval"
        }
        require(!metadataRefreshOnSignatureFailure.isNegative()) {
            "metadataRefreshOnSignatureFailure must not be negative, but was $metadataRefreshOnSignatureFailure"
        }
        require(metadataRefreshFailureDelay.isPositive()) {
            "metadataRefreshFailureDelay must be positive, but was $metadataRefreshFailureDelay"
        }
    }
}
