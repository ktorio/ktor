/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.server.auth.*
import io.ktor.server.auth.saml.protocol.LibSaml
import io.ktor.server.auth.saml.routing.*
import io.ktor.server.plugins.csrf.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.ktor.utils.io.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Handler invoked after a SAML assertion is validated and, when sessions are enabled, the login session is stored.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlAuthenticatedHandler)
 */
public typealias SamlAuthenticatedHandler = suspend RoutingContext.(SamlCredential) -> Unit

/**
 * Configuration of a single SAML identity provider registered with [Saml.identityProvider].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig)
 *
 * @property name provider name used in the default route paths, the session name, and cookie names.
 */
@KtorDsl
@ExperimentalKtorApi
public class SamlIdentityProviderConfig internal constructor(public val name: String) {
    /**
     * Sets the URL of the identity provider metadata document. The metadata is fetched during registration and
     * refreshed every [SamlPluginConfig.metadataRefreshInterval].
     *
     * A provider has one metadata source: this URL or static [metadata]. The last call of the two wins.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.metadataUrl)
     *
     * @param url URL of the metadata document.
     * @throws IllegalArgumentException when [url] is blank.
     */
    public fun metadataUrl(url: String) {
        require(url.isNotBlank()) { "metadataUrl must not be blank for SAML identity provider '$name'" }
        configuredMetadataSource = SamlMetadataSource.Remote(url)
    }

    /**
     * Sets static identity provider metadata, parsed with [parseSamlIdentityProviderMetadata]. It is not refreshed.
     *
     * A provider has one metadata source: this metadata or [metadataUrl]. The last call of the two wins.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.metadata)
     *
     * @param metadata the identity provider metadata.
     */
    public fun metadata(metadata: SamlIdentityProviderMetadata) {
        configuredMetadataSource = SamlMetadataSource.Static(metadata)
    }

    /**
     * Key used to encrypt the temporary cookie that links a request sent to the identity provider with its response.
     *
     * When not set, an ephemeral key is generated and a warning is logged. Configure a shared key so logins that are
     * in flight remain valid across application restarts and instances.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.stateEncryptionKey)
     */
    public var stateEncryptionKey: AuthenticationStateEncryptionKey? = null

    /**
     * Path of the route that starts login by sending an authentication request to the identity provider.
     * Default is `/saml/{name}/login`.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.loginPath)
     */
    public var loginPath: String = "/saml/$name/login"

    /**
     * Binding used to send the authentication request. Default is [SamlBinding.HttpRedirect].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.authenticationRequestBinding)
     */
    public var authenticationRequestBinding: SamlBinding = SamlBinding.HttpRedirect

    /**
     * Tolerance applied when validating timestamps of SAML messages. Default is 60 seconds.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.clockSkew)
     */
    public var clockSkew: Duration = 60.seconds

    /**
     * Maximum acceptable age of the `IssueInstant` of a SAML message received from the identity provider.
     * It also sets how long the ID of a message without its own expiration is kept for replay detection.
     * It must be positive. Default is 5 minutes.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.messageLifetime)
     */
    public var messageLifetime: Duration = 5.minutes

    /**
     * Maximum time that the user can take at the identity provider to complete a login or a logout that was
     * started by the application, including authentication steps such as MFA. Default is 10 minutes.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.pendingRequestTimeout)
     */
    public var pendingRequestTimeout: Duration = 10.minutes

    /**
     * Maximum size in bytes of a message received with the HTTP-Redirect binding after it is inflated.
     * Larger messages are rejected. Default is 1 MiB.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.maxInflatedMessageSize)
     */
    public var maxInflatedMessageSize: Int = 1024 * 1024

    /**
     * Maximum accepted nesting depth of the XML of a message received from the identity provider.
     * Default is 50.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.maxXmlDepth)
     */
    public var maxXmlDepth: Int = LibSaml.DEFAULT_MAX_XML_DEPTH

    /**
     * Maximum accepted number of attributes of one XML element of a message received from the identity provider,
     * including namespace declarations. Default is 100.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.maxXmlAttributes)
     */
    public var maxXmlAttributes: Int = LibSaml.DEFAULT_MAX_XML_ATTRIBUTES

    /**
     * Whether every assertion must carry its own signature. Default is `false`.
     *
     * Whatever this setting and [requireSignedResponse] are, an assertion is accepted only when a valid signature
     * covers it: its own, or the signature of the response it arrived in. Responses that are not signed at all
     * are always rejected. Identity providers differ in what they sign by default, so both forms are accepted
     * unless one is required here.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.requireSignedAssertions)
     */
    public var requireSignedAssertions: Boolean = false

    /**
     * Whether the whole SAML response must be signed. Default is `false`.
     * A response that is signed is always verified, and it is rejected when the signature is not valid.
     *
     * See [requireSignedAssertions] for what is required when both settings are `false`.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.requireSignedResponse)
     */
    public var requireSignedResponse: Boolean = false

    /**
     * Whether a SAML response can contain more than one assertion. Default is `false`.
     * All assertions are validated, and the [SamlCredential] is built from the first one.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.allowMultipleAssertions)
     */
    public var allowMultipleAssertions: Boolean = false

    /**
     * Whether to accept responses that were not requested by this application (login started at the identity
     * provider). Such responses cannot be linked to the browser that started the login. Default is `false`.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.allowIdentityProviderInitiatedSingleSignOn)
     */
    public var allowIdentityProviderInitiatedSingleSignOn: Boolean = false

    /**
     * Validator of `RelayState` URLs that protects against open redirects.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.relayStateValidator)
     */
    public var relayStateValidator: RelayStateValidator = RelayStateValidator.Default

    /**
     * Whether inbound SAML messages must carry the `Destination` attribute, and it must be the URL of
     * the endpoint that received the message. When `false`, the attribute is not checked. Default is `true`.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.requireDestination)
     */
    public var requireDestination: Boolean = true

    /**
     * NameID format requested from the identity provider, or `null` to omit the `NameIDPolicy` element.
     * Default is [NameIdFormat.Unspecified].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.nameIdFormat)
     */
    public var nameIdFormat: NameIdFormat? = NameIdFormat.Unspecified

    /**
     * Whether the identity provider must authenticate the user again even when it has a session (`ForceAuthn`).
     * Default is `false`.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.forceAuthentication)
     */
    public var forceAuthentication: Boolean = false

    /**
     * Algorithm used to sign outbound messages. Default is RSA-SHA256.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.signatureAlgorithm)
     */
    public var signatureAlgorithm: SignatureAlgorithm = SignatureAlgorithm.RSA_SHA_256

    /**
     * Signature algorithms accepted on inbound messages, or `null` to accept any (not recommended).
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.allowedSignatureAlgorithms)
     */
    public var allowedSignatureAlgorithms: Set<SignatureAlgorithm>? =
        SamlAlgorithms.RECOMMENDED_SIGNATURE_ALGORITHMS

    /**
     * Digest algorithms accepted in signature references, or `null` to accept any (not recommended).
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.allowedDigestAlgorithms)
     */
    public var allowedDigestAlgorithms: Set<DigestAlgorithm>? =
        SamlAlgorithms.RECOMMENDED_DIGEST_ALGORITHMS

    /**
     * Authentication context class requested from the identity provider, or `null` to let it choose.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.requestedAuthenticationContext)
     */
    public var requestedAuthenticationContext: SamlAuthenticationContext? = null

    /**
     * Configures the service provider (this application) for this identity provider, on top of the defaults from
     * [SamlPluginConfig.serviceProvider].
     *
     * The assertion consumer service path defaults to `/saml/{name}/acs`.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.serviceProvider)
     *
     * @param configure configures the service provider metadata.
     */
    public fun serviceProvider(configure: SamlServiceProviderMetadata.() -> Unit) {
        serviceProviderConfigure = configure
    }

    /**
     * Sets the cache used to detect replayed assertions and logout messages.
     * Default is an [InMemorySamlReplayCache], which is not shared among application instances.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.replayCache)
     *
     * @param cache the replay cache.
     */
    public fun replayCache(cache: SamlReplayCache) {
        replayCacheInstance = cache
    }

    /**
     * Customizes how the authentication request is delivered when [authenticationRequestBinding] is
     * [SamlBinding.HttpPost]. By default, the response is an HTML form that submits itself.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.authenticationRequest)
     *
     * @param block responds with a page that posts the authentication request to the identity provider.
     */
    public fun authenticationRequest(block: SamlPostBindingHandler) {
        authenticationRequestHandler = block
    }

    /**
     * Configures the login session. Sessions are enabled by default; call this function to change their storage,
     * cookie, or CSRF protection.
     *
     * The session stores the [SamlCredential]. Protect routes with [SamlIdentityProvider.session].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.sessions)
     *
     * @param configure configures the session.
     */
    public fun sessions(configure: SamlSessionsConfig.() -> Unit = {}) {
        sessionConfig = (sessionConfig ?: SamlSessionsConfig()).apply(configure)
    }

    /**
     * Disables the login session. The validated [SamlCredential] is only passed to [onAuthenticated], and
     * [SamlIdentityProvider.session] and [logout] are not available.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.disableSessions)
     */
    public fun disableSessions() {
        sessionConfig = null
    }

    /**
     * Enables logout.
     *
     * A `POST` to [path] from a user with a login session clears the session and, when the identity provider
     * supports Single Logout, sends it a logout request. The route is protected by the CSRF protection of the
     * session. [onSuccess] runs when the identity provider confirms the logout, or right away when it does not
     * support Single Logout.
     *
     * Logout requests started at the identity provider are also handled: the sessions of the user named in
     * the request are ended in the session storage, in whatever browser they were created. The
     * Single Logout endpoint is `/saml/{name}/slo`; configure it with [SamlServiceProviderMetadata.singleLogout].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.logout)
     *
     * @param path path of the logout route. Default is `/saml/{name}/logout`.
     * @param onFailure handler invoked when the identity provider reports a failure or sends an invalid logout
     * message. After a logout started by the application, the login session is already cleared.
     * By default, it responds with `400 Bad Request`.
     * @param onSuccess handler invoked after a successful logout. By default, it redirects to the root of
     * the application.
     */
    public fun logout(
        path: String = "/saml/$name/logout",
        onFailure: UnauthorizedHandler = DefaultLogoutFailure,
        onSuccess: suspend RoutingContext.() -> Unit = DefaultLogoutSuccess,
    ) {
        logoutPath = path
        logoutFailure = onFailure
        logoutSuccess = onSuccess
    }

    /**
     * Customizes how the logout request is delivered to the identity provider when the Single Logout binding is
     * [SamlBinding.HttpPost]. By default, the response is an HTML form that submits itself.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.logoutRequest)
     *
     * @param block responds with a page that posts the logout request to the identity provider.
     */
    public fun logoutRequest(block: SamlPostBindingHandler) {
        logoutRequestHandler = block
    }

    /**
     * Customizes how the logout response is delivered to the identity provider when the Single Logout binding is
     * [SamlBinding.HttpPost]. By default, the response is an HTML form that submits itself.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.logoutResponse)
     *
     * @param block responds with a page that posts the logout response to the identity provider.
     */
    public fun logoutResponse(block: SamlPostBindingHandler) {
        logoutResponseHandler = block
    }

    /**
     * Sets the handler invoked after a successful login. When sessions are enabled, the login session is already
     * stored. The handler is responsible for the HTTP response.
     *
     * By default, the user is redirected to the `RelayState` URL when it is a path within this application,
     * and to `/` otherwise. `RelayState` URLs of other origins are followed only when a [relayStateValidator]
     * other than [RelayStateValidator.Default] accepts them, because the value can be chosen by whoever
     * links to the login route.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.onAuthenticated)
     *
     * @param block handler that receives the validated credential.
     */
    public fun onAuthenticated(block: SamlAuthenticatedHandler) {
        onAuthenticated = block
    }

    /**
     * Sets the handler invoked when the SAML response is missing, invalid, or rejected.
     * By default, it responds with `401 Unauthorized`.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlIdentityProviderConfig.onAuthenticationFailed)
     *
     * @param block handler that receives the failure cause.
     */
    public fun onAuthenticationFailed(block: UnauthorizedHandler) {
        authenticationFailure = block
    }

    internal var serviceProviderConfigure: (SamlServiceProviderMetadata.() -> Unit)? = null

    internal var sessionConfig: SamlSessionsConfig? = SamlSessionsConfig()

    internal var onAuthenticated: SamlAuthenticatedHandler? = null

    internal var logoutPath: String? = null
    internal var logoutFailure: UnauthorizedHandler = DefaultLogoutFailure
    internal var logoutSuccess: suspend RoutingContext.() -> Unit = DefaultLogoutSuccess
    internal var logoutRequestHandler: SamlPostBindingHandler = AutoSubmitPostBindingHandler
    internal var logoutResponseHandler: SamlPostBindingHandler = AutoSubmitPostBindingHandler

    internal var authenticationRequestHandler: SamlPostBindingHandler = AutoSubmitPostBindingHandler
    internal var authenticationFailure: UnauthorizedHandler =
        UnauthorizedHandler { call.respond(HttpStatusCode.Unauthorized) }

    internal var replayCacheInstance: SamlReplayCache? = null

    private var configuredMetadataSource: SamlMetadataSource? = null

    internal val metadataSource: SamlMetadataSource
        get() = requireNotNull(configuredMetadataSource) {
            "SAML identity provider '$name' requires a metadata source. Call metadataUrl(...) or metadata(...)."
        }

    internal fun validate() {
        metadataSource
        if (logoutPath != null) {
            require(sessionConfig != null) {
                "logout() requires sessions for SAML identity provider '$name'. Remove disableSessions()."
            }
        }
        require(clockSkew.isPositive()) { "clockSkew must be positive, but was $clockSkew" }
        require(messageLifetime.isPositive()) { "messageLifetime must be positive, but was $messageLifetime" }
        require(pendingRequestTimeout.isPositive()) {
            "pendingRequestTimeout must be positive, but was $pendingRequestTimeout"
        }
        require(maxXmlDepth > 0) { "maxXmlDepth must be positive, but was $maxXmlDepth" }
        require(maxXmlAttributes > 0) { "maxXmlAttributes must be positive, but was $maxXmlAttributes" }
        require(maxInflatedMessageSize > 0) {
            "maxInflatedMessageSize must be positive, but was $maxInflatedMessageSize"
        }
        sessionConfig?.let { sessions ->
            require(sessions.maxSessionsPerUser > 0) {
                "maxSessionsPerUser must be positive, but was ${sessions.maxSessionsPerUser}"
            }
        }
        require(sessionConfig != null || onAuthenticated != null) {
            "SAML identity provider '$name' has no sessions and no onAuthenticated handler, so a login would be " +
                "discarded. Remove disableSessions() or configure onAuthenticated { }."
        }
        require(allowedSignatureAlgorithms?.isEmpty() != true && allowedDigestAlgorithms?.isEmpty() != true) {
            "allowedSignatureAlgorithms and allowedDigestAlgorithms must not be empty for SAML identity provider " +
                "'$name'. Use null to accept any algorithm."
        }
    }

    /**
     * Builds the service provider metadata of this provider: the shared configuration of the plugin first,
     * then the configuration of the provider, with the default paths of the provider filled in.
     */
    internal fun buildServiceProvider(pluginConfig: SamlPluginConfig, rootPath: String): SamlServiceProviderMetadata {
        val providerName = name
        val serviceProvider = SamlServiceProviderMetadata().apply {
            this.rootPath = rootPath
            assertionConsumerServiceUrl = "/saml/$providerName/acs"
            metadataPath = "/saml/$providerName/metadata"
            singleLogout(url = "/saml/$providerName/slo")
        }
        pluginConfig.sharedServiceProviderConfigure?.invoke(serviceProvider)
        serviceProviderConfigure?.invoke(serviceProvider)

        validate(serviceProvider)
        return serviceProvider
    }
}

/**
 * Validates everything that does not depend on the identity provider metadata,
 * so a mistake is reported before the metadata is fetched.
 */
private fun SamlIdentityProviderConfig.validate(serviceProvider: SamlServiceProviderMetadata) {
    require(!serviceProvider.entityId.isNullOrBlank()) {
        "Service provider entity ID must be configured for SAML identity provider $name. " +
            "Use serviceProvider { entityId = ... }."
    }
    serviceProvider.encryptionCredential?.let { key ->
        require(key.credential.supportsDecryption) {
            "Encryption credential must use an RSA key for SAML assertion decryption."
        }
    }
    // Parsing the paths and endpoints reports invalid values
    samlRoutePath(loginPath)
    serviceProvider.metadataPath?.let(::samlRoutePath)
    logoutPath?.let(::samlRoutePath)
    serviceProvider.assertionConsumerService
    if (logoutPath != null) serviceProvider.singleLogoutService
}

internal sealed interface SamlMetadataSource {
    class Remote(val url: String) : SamlMetadataSource

    class Static(val metadata: SamlIdentityProviderMetadata) : SamlMetadataSource
}

private val DefaultLogoutFailure = UnauthorizedHandler { call.respond(HttpStatusCode.BadRequest) }

private val DefaultLogoutSuccess: suspend RoutingContext.() -> Unit = {
    call.respondRedirect(call.application.samlRootPath() + "/")
}

/**
 * Configuration of the login session of a SAML identity provider.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlSessionsConfig)
 */
@KtorDsl
@ExperimentalKtorApi
public class SamlSessionsConfig internal constructor() {
    /**
     * Name of the session and of its cookie. Default is the provider name.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlSessionsConfig.name)
     */
    public var name: String? = null

    /**
     * Storage of the session data. The cookie carries only the session identifier.
     * Default is [SessionStorageMemory], which is intended for local development and single-instance deployments.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlSessionsConfig.storage)
     */
    public var storage: SessionStorage = SessionStorageMemory()

    /**
     * Maximum number of sessions that one user can have at the same time, for example in different browsers.
     * When a new login exceeds it, the oldest sessions of the user are ended. Default is 10.
     *
     * The limit applies only when logout is enabled with [SamlIdentityProviderConfig.logout].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlSessionsConfig.maxSessionsPerUser)
     */
    public var maxSessionsPerUser: Int = 10

    /**
     * Customizes the session cookie. By default, it is `HttpOnly`, `SameSite=Lax`, and `Secure` outside of
     * development mode.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlSessionsConfig.cookie)
     *
     * @param configure configures the session cookie.
     */
    public fun cookie(configure: CookieIdSessionBuilder<SamlCredential>.() -> Unit) {
        cookieConfigure = configure
    }

    /**
     * Configures the CSRF protection of routes protected with the session, including the logout route.
     * By default, the `Origin` header must match the `Host` header.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlSessionsConfig.csrfProtection)
     *
     * @param configure configures the CSRF plugin.
     */
    public fun csrfProtection(configure: CSRFConfig.() -> Unit) {
        csrfConfigurer = configure
    }

    /**
     * Disables the CSRF protection of routes protected with the session.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.saml.SamlSessionsConfig.disableCsrfProtection)
     */
    public fun disableCsrfProtection() {
        csrfConfigurer = null
    }

    internal var cookieConfigure: (CookieIdSessionBuilder<SamlCredential>.() -> Unit)? = null

    internal var csrfConfigurer: (CSRFConfig.() -> Unit)? = { originMatchesHost() }
}
