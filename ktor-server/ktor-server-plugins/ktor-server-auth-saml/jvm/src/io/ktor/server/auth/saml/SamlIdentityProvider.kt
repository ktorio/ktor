/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.server.auth.*
import io.ktor.server.auth.saml.routing.*
import io.ktor.server.sessions.serialization.*
import io.ktor.utils.io.*
import kotlinx.serialization.json.Json
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * A SAML identity provider registered with [Saml.identityProvider].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProvider)
 *
 * @property name provider name used in the route paths, the session name, and cookie names.
 */
@ExperimentalKtorApi
public class SamlIdentityProvider internal constructor(
    public val name: String,
    internal val context: SamlContext,
    developmentMode: Boolean,
) {
    /**
     * The login session of this provider. Protect routes with `authenticateWith(provider.session)`;
     * their principal is the [SamlCredential] of the user. Use `mapPrincipal` to expose another principal type.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProvider.session)
     *
     * @throws IllegalStateException when sessions are disabled with [SamlIdentityProviderConfig.disableSessions].
     */
    public val session: SessionAuthenticationScheme<SamlCredential, SamlCredential>
        get() = checkNotNull(sessionScheme) {
            "Sessions are not enabled for SAML identity provider $name. Remove disableSessions()."
        }

    /**
     * Returns the identity provider metadata that is currently in use.
     * The value changes after a successful refresh.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProvider.currentMetadata)
     */
    public fun currentMetadata(): SamlIdentityProviderMetadata = context.identityProviderMetadata

    /**
     * Fetches the identity provider metadata from [SamlIdentityProviderConfig.metadataUrl] and starts using it.
     * Call it when the identity provider changed its signing certificate or endpoints and the application
     * should not wait for the next periodic refresh.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProvider.refreshMetadata)
     *
     * @throws IllegalStateException when the provider is configured with static
     * [SamlIdentityProviderConfig.metadata].
     * @throws SamlMetadataFetchException when the metadata cannot be fetched. The provider keeps using
     * the current metadata.
     * @throws SamlInvalidMetadataException when the fetched document is not valid identity provider metadata
     * or names another entity ID. The provider keeps using the current metadata.
     */
    public suspend fun refreshMetadata() {
        val refresher = checkNotNull(context.metadataRefresher) {
            "SAML identity provider $name uses static metadata. Configure metadataUrl to refresh it."
        }
        refresher.refresh()
    }

    internal val config: SamlIdentityProviderConfig get() = context.config

    internal val logger: Logger = samlProviderLogger(name)

    internal val sessionScheme: SessionAuthenticationScheme<SamlCredential, SamlCredential>? =
        config.sessionConfig?.let { createSessionScheme(sessionConfig = it, secureCookie = !developmentMode) }

    private val stateStore = SamlStateStore(
        providerName = name,
        encryptionKey = config.stateEncryptionKey ?: ephemeralStateEncryptionKey(),
        ttl = config.pendingRequestTimeout,
    )

    private val sessionIndex: SamlSessionIndex? = createSessionIndex()

    private val sessions: SamlSessions? = sessionScheme?.let { SamlSessions(it.name, sessionIndex) }

    internal val loginHandler = SamlLoginHandler(context, stateStore, sessions, logger)

    internal val logoutHandler: SamlLogoutHandler? = createLogoutHandler()

    init {
        val logout = context.logout
        if (logout != null && context.singleLogoutUrl(logout) == null) {
            logger.warn(
                "The metadata of SAML identity provider $name has no Single Logout endpoint for " +
                    "the ${logout.binding} binding. Logout clears only the session of this application."
            )
        }
    }

    private fun createSessionIndex(): SamlSessionIndex? {
        val sessionConfig = config.sessionConfig ?: return null
        if (context.logout == null) return null
        return SamlSessionIndex(name, sessionConfig.storage, sessionConfig.maxSessionsPerUser)
    }

    private fun createLogoutHandler(): SamlLogoutHandler? {
        val logout = context.logout ?: return null
        val sessions = checkNotNull(sessions) {
            "Logout of SAML identity provider $name requires sessions, which the configuration validates"
        }
        return SamlLogoutHandler(context, logout, stateStore, sessions, logger)
    }

    private fun ephemeralStateEncryptionKey(): AuthenticationStateEncryptionKey {
        logger.warn(
            "SAML stateEncryptionKey is not configured for provider $name. " +
                "An ephemeral key was generated for this process. In-flight logins will fail after restart " +
                "and across application instances. Configure a shared stateEncryptionKey for production deployments."
        )
        return AuthenticationStateEncryptionKey.random()
    }

    private fun createSessionScheme(
        sessionConfig: SamlSessionsConfig,
        secureCookie: Boolean,
    ): SessionAuthenticationScheme<SamlCredential, SamlCredential> {
        val sessionSerializer = KotlinxSessionSerializer(SamlCredential.serializer(), SamlSessionFormat)
        return session<SamlCredential, SamlCredential>(sessionConfig.name ?: name) {
            description = "SAML 2.0 login session"
            transport = SessionTransportType.CookieId(sessionConfig.storage) {
                serializer = sessionSerializer
                cookie.httpOnly = true
                cookie.secure = secureCookie
                cookie.extensions["SameSite"] = "lax"
                sessionConfig.cookieConfigure?.invoke(this)
                identity { call -> call.newSessionId() }
            }
            validate { credential -> credential.takeUnless { it.isExpired() } }
            sessionConfig.csrfConfigurer?.let { csrfProtection(it) }
        }
    }
}

/** The JSON format of the data this module keeps in the session storage. */
internal val SamlSessionFormat = Json { ignoreUnknownKeys = true }

internal fun samlProviderLogger(providerName: String): Logger =
    LoggerFactory.getLogger("io.ktor.server.auth.saml.SamlIdentityProvider[$providerName]")
