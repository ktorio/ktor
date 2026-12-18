/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.events.*
import io.ktor.events.EventDefinition
import io.ktor.server.application.*
import io.ktor.server.auth.saml.routing.*
import io.ktor.server.sessions.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

private val ProviderNameRegex = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")

/**
 * SAML 2.0 Web Browser Single Sign-On.
 *
 * Each identity provider registered with [identityProvider] gets its own routes under `/saml/{name}/`:
 * `login`, `acs` (assertion consumer service), `metadata`, and, when logout is enabled, `logout` and `slo`.
 * A successful login stores the [SamlCredential] in a login session, which protects routes through
 * [SamlIdentityProvider.session].
 *
 * Identity provider metadata can be supplied in two ways:
 * - `metadataUrl(...)`: fetched during registration, then refreshed periodically and when a signature fails with
 *   all known certificates.
 * - `metadata(...)`: static, parsed with [parseSamlIdentityProviderMetadata].
 *
 * ```kotlin
 * val saml = install(Saml) {
 *     serviceProvider {
 *         signingCredential = SamlCrypto.loadCredential(...)
 *     }
 * }
 *
 * val okta = saml.identityProvider("okta") {
 *     metadataUrl("https://example.okta.com/app/metadata")
 *     serviceProvider { entityId = "https://myapp.example.com/saml/okta" }
 *     stateEncryptionKey = AuthenticationStateEncryptionKey.of(key)
 *     logout()
 * }
 *
 * routing {
 *     authenticateWith(okta.session) {
 *         get("/me") { call.respondText(call.principal.nameId) }
 *     }
 * }
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.Saml)
 */
@ExperimentalKtorApi
public class Saml internal constructor(
    private val application: Application,
    private val config: SamlPluginConfig,
    private val client: HttpClient,
) {
    private val providers = ConcurrentHashMap<String, SamlIdentityProvider>()

    /** Names of the providers whose registration is in progress. */
    private val pendingNames = mutableSetOf<String>()
    private val registrationMutex = Mutex()

    /**
     * Registers a SAML identity provider and its routes.
     *
     * The function suspends while the metadata is fetched from [SamlIdentityProviderConfig.metadataUrl].
     * The configuration is validated before the fetch.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.Saml.identityProvider)
     *
     * @param name provider name used in the route paths. It can contain lowercase letters, digits,
     * and hyphens between them.
     * @param configure configures the metadata source, the service provider, sessions, and logout.
     * @throws IllegalArgumentException when [name] is invalid or already registered, or when another provider
     * is registered with the same service provider and identity provider entity IDs.
     * @throws SamlMetadataFetchException when the metadata cannot be fetched after all configured attempts.
     * @throws SamlInvalidMetadataException when the fetched document is not valid identity provider metadata.
     */
    public suspend fun identityProvider(
        name: String,
        configure: SamlIdentityProviderConfig.() -> Unit,
    ): SamlIdentityProvider {
        reserveProviderName(name)
        try {
            val providerConfig = SamlIdentityProviderConfig(name).apply {
                configure()
                validate()
            }
            val serviceProvider = providerConfig.buildServiceProvider(config, application.samlRootPath())
            val metadataSource = providerConfig.metadataSource
            val initialMetadata = when (metadataSource) {
                is SamlMetadataSource.Static -> metadataSource.metadata
                is SamlMetadataSource.Remote -> fetchInitialMetadata(name, metadataSource.url)
            }
            val trustedMetadata = SamlTrustedMetadata(providerConfig, initialMetadata)
            val refresher = when (metadataSource) {
                is SamlMetadataSource.Static -> null

                is SamlMetadataSource.Remote -> SamlMetadataRefresher(
                    client,
                    metadataSource.url,
                    trustedMetadata,
                    config.metadataRefreshOnSignatureFailure,
                    samlProviderLogger(name),
                )
            }
            val context = SamlContext(providerConfig, serviceProvider, trustedMetadata, refresher)
            try {
                val provider = SamlIdentityProvider(name, context, application.developmentMode)
                commitProvider(provider)
                return provider
            } catch (cause: Throwable) {
                context.close()
                throw cause
            }
        } finally {
            releaseProviderName(name)
        }
    }

    private suspend fun reserveProviderName(name: String) = registrationMutex.withLock {
        require(name.matches(ProviderNameRegex)) {
            "SAML identity provider name $name is invalid. Use lowercase letters, digits, and hyphen-separated segments"
        }
        require(!providers.containsKey(name) && pendingNames.add(name)) {
            "SAML identity provider $name is already configured"
        }
    }

    private suspend fun releaseProviderName(name: String) {
        withContext(NonCancellable) {
            registrationMutex.withLock {
                pendingNames.remove(name)
            }
        }
    }

    private fun requireUniqueEntityIds(provider: SamlIdentityProvider) {
        val serviceProviderEntityId = provider.context.serviceProviderEntityId
        val identityProviderEntityId = provider.currentMetadata().entityId
        val duplicate = providers.values.firstOrNull { other ->
            other.context.serviceProviderEntityId == serviceProviderEntityId &&
                other.currentMetadata().entityId == identityProviderEntityId
        }
        require(duplicate == null) {
            "SAML identity provider ${provider.name} has the same service provider and identity provider " +
                "entity IDs as provider ${duplicate?.name}: ($serviceProviderEntityId, $identityProviderEntityId)"
        }
    }

    private suspend fun fetchInitialMetadata(providerName: String, url: String): SamlIdentityProviderMetadata =
        client.fetchSamlIdentityProviderMetadata(
            url = url,
            maxAttempts = config.initialMetadataAttempts,
            retryDelay = config.initialMetadataRetryDelay,
        ) { nextAttempt, cause ->
            application.log.warn(
                "SAML IdP metadata fetch failed for provider $providerName. " +
                    "Retrying attempt $nextAttempt/${config.initialMetadataAttempts}: ${cause.message}"
            )
        }

    private suspend fun commitProvider(provider: SamlIdentityProvider) = registrationMutex.withLock {
        requireUniqueEntityIds(provider)
        warnAboutInMemorySessions(provider)
        application.configureSamlRoutes(provider)
        startRefreshingMetadata(provider)
        application.monitor.subscribe(ApplicationStopped) { provider.context.close() }
        providers[provider.name] = provider
    }

    private fun warnAboutInMemorySessions(provider: SamlIdentityProvider) {
        if (!application.developmentMode && provider.config.sessionConfig?.storage is SessionStorageMemory) {
            provider.logger.warn(
                "SAML is using in-memory session storage (SessionStorageMemory). " +
                    "Sessions will not be shared among application instances and will be lost when the " +
                    "application terminates. Configure shared SessionStorage for production deployments."
            )
        }
    }

    private fun startRefreshingMetadata(provider: SamlIdentityProvider) {
        val refresher = provider.context.metadataRefresher
        if (refresher == null || !config.metadataRefreshInterval.isPositive()) {
            return
        }
        application.launch {
            var consecutiveFailures = 0
            while (isActive) {
                val duration = if (consecutiveFailures > 0) {
                    config.metadataRefreshFailureDelay
                } else {
                    config.metadataRefreshInterval
                }
                delay(duration)
                try {
                    refresher.refresh()
                    consecutiveFailures = 0
                } catch (cause: Throwable) {
                    ensureActive()
                    application.monitor.raiseCatching(
                        definition = SamlMetadataRefreshFailed,
                        value = SamlMetadataRefreshFailure(provider, ++consecutiveFailures, cause),
                        logger = provider.logger,
                    )
                }
            }
        }
    }

    /**
     * Installs the [Saml] plugin.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.Saml.Plugin)
     */
    public companion object Plugin : BaseApplicationPlugin<Application, SamlPluginConfig, Saml> {
        override val key: AttributeKey<Saml> = AttributeKey("Saml")

        override fun install(pipeline: Application, configure: SamlPluginConfig.() -> Unit): Saml {
            val config = SamlPluginConfig().apply {
                configure()
                validate()
            }

            val managedClient = config.httpClient ?: defaultSamlHttpClient().also { client ->
                pipeline.monitor.subscribe(ApplicationStopped) { client.close() }
            }

            val plugin = Saml(
                application = pipeline,
                config = config,
                client = managedClient,
            )

            pipeline.monitor.subscribe(ApplicationModulesLoaded) {
                if (plugin.providers.isEmpty()) {
                    pipeline.log.warn("No SAML identity providers configured.")
                }
            }

            return plugin
        }
    }
}

private fun defaultSamlHttpClient(): HttpClient = HttpClient {
    install(HttpTimeout)
}

/**
 * Details of a failed periodic refresh of SAML identity provider metadata.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlMetadataRefreshFailure)
 *
 * @property provider the identity provider whose metadata could not be refreshed.
 * @property consecutiveFailures number of refresh failures in a row.
 * @property cause failure raised while fetching or parsing the metadata.
 */
@ExperimentalKtorApi
public class SamlMetadataRefreshFailure internal constructor(
    public val provider: SamlIdentityProvider,
    public val consecutiveFailures: Int,
    public val cause: Throwable,
)

/**
 * Monitor event raised when a periodic refresh of SAML identity provider metadata fails.
 * The provider keeps using the last metadata that was fetched successfully.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlMetadataRefreshFailed)
 */
@ExperimentalKtorApi
public val SamlMetadataRefreshFailed: EventDefinition<SamlMetadataRefreshFailure> = EventDefinition()
