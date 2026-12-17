/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.util.*
import io.ktor.util.annotations.*
import io.ktor.utils.io.*

/**
 * Creates OAuth 2.0 server settings for the [oauth] provider and the [oauth2] and [oauth2Session] flows.
 *
 * ```kotlin
 * val google = oauth2Settings("google") {
 *     authorizeUrl = "https://accounts.google.com/o/oauth2/auth"
 *     accessTokenUrl = "https://oauth2.googleapis.com/token"
 *     clientId = "..."
 *     clientSecret = "..."
 *     scope("profile", description = "User profile")
 * }
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.oauth2Settings)
 *
 * @param name the name that identifies these settings.
 * @param configure sets the endpoints, client credentials, and hooks of the OAuth 2.0 server.
 * @throws IllegalArgumentException if authorizeUrl, accessTokenUrl, clientId, or clientSecret is not set.
 */
@ExperimentalKtorApi
public fun oauth2Settings(
    name: String,
    configure: OAuth2ServerSettingsConfig.() -> Unit
): OAuthServerSettings.OAuth2ServerSettings = OAuth2ServerSettingsConfig(name).apply(configure).build()

/**
 * Computes extra parameters for the access token request from the authorization callback of the [call].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2TokenParametersProvider)
 */
public typealias OAuth2TokenParametersProvider =
    suspend (call: ApplicationCall, callback: OAuthCallback.TokenSingle) -> List<Pair<String, String>>

/**
 * Configures OAuth 2.0 server settings created with [oauth2Settings].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig)
 *
 * @property name the name that identifies these settings.
 */
@KtorDsl
@ExperimentalKtorApi
public class OAuth2ServerSettingsConfig internal constructor(public val name: String) {

    /**
     * The URL of the OAuth server authorization page. Required.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.authorizeUrl)
     */
    public var authorizeUrl: String? = null

    /**
     * The URL of the OAuth server token endpoint. Required.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.accessTokenUrl)
     */
    public var accessTokenUrl: String? = null

    /**
     * The URL of the OAuth server refresh endpoint. Only API documentation uses it.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.refreshUrl)
     */
    public var refreshUrl: String? = null

    /**
     * The client ID issued by the OAuth server vendor. Required.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.clientId)
     */
    public var clientId: String? = null

    /**
     * The client secret issued by the OAuth server vendor. Required.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.clientSecret)
     */
    public var clientSecret: String? = null

    /**
     * How the access token request is sent. RFC 6749 section 3.2 requires `POST`, so the default is
     * [OAuth2TokenRequestEncoding.FormBody]. See the vendor documentation for the one it expects.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.tokenRequestEncoding)
     */
    public var tokenRequestEncoding: OAuth2TokenRequestEncoding = OAuth2TokenRequestEncoding.FormBody

    /**
     * How the client authenticates with its credentials at the token endpoint.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.clientAuthentication)
     */
    public var clientAuthentication: OAuth2ClientAuthentication = OAuth2ClientAuthentication.Parameters

    /**
     * Binds the `state` of each authorization to the browser that started it, which protects against login CSRF.
     * The default keeps the `state` in a cookie named after [name]; see [OAuth2StateBinding.Cookie].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.stateBinding)
     */
    public var stateBinding: OAuth2StateBinding = OAuth2StateBinding.Cookie(oauth2StateCookieName(name))

    private val scopes = mutableListOf<String>()
    private val scopeDescriptions = mutableMapOf<String, String>()
    private val authorizeParameters = mutableListOf<Pair<String, String>>()
    private val tokenParameters = mutableListOf<Pair<String, String>>()
    private var authorizeUrlInterceptor: URLBuilder.(ApplicationRequest) -> Unit = {}
    private var accessTokenInterceptor: HttpRequestBuilder.() -> Unit = {}
    private var tokenParametersProvider: OAuth2TokenParametersProvider = { _, _ -> emptyList() }

    /**
     * Requests the scope [name] in every authorization redirect.
     * The [description] appears in the generated API documentation.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.scope)
     */
    public fun scope(name: String, description: String? = null) {
        scopes += name
        description?.let { scopeDescriptions[name] = it }
    }

    /**
     * Adds the parameter [name] with [value] to every authorization redirect URL.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.authorizeParameter)
     */
    public fun authorizeParameter(name: String, value: String) {
        authorizeParameters += name to value
    }

    /**
     * Adds the parameter [name] with [value] to every access token request.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.tokenParameter)
     */
    public fun tokenParameter(name: String, value: String) {
        tokenParameters += name to value
    }

    /**
     * Customizes the authorization redirect URL after Ktor adds the standard parameters.
     * A later call replaces the [interceptor].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.interceptAuthorizeUrl)
     */
    public fun interceptAuthorizeUrl(interceptor: URLBuilder.(ApplicationRequest) -> Unit) {
        authorizeUrlInterceptor = interceptor
    }

    /**
     * Customizes the access token request before Ktor sends it.
     * A later call replaces the [interceptor].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.interceptAccessTokenRequest)
     */
    public fun interceptAccessTokenRequest(interceptor: HttpRequestBuilder.() -> Unit) {
        accessTokenInterceptor = interceptor
    }

    /**
     * Computes parameters for an access token request from the callback of the call.
     * Ktor sends them after the ones added with [tokenParameter]. A later call replaces the [provider].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ServerSettingsConfig.provideTokenParameters)
     */
    public fun provideTokenParameters(provider: OAuth2TokenParametersProvider) {
        tokenParametersProvider = provider
    }

    internal fun build(): OAuthServerSettings.OAuth2ServerSettings {
        val authorizeUrl = requireNotNull(authorizeUrl) { "OAuth2 settings '$name' require authorizeUrl" }
        val accessTokenUrl = requireNotNull(accessTokenUrl) { "OAuth2 settings '$name' require accessTokenUrl" }
        val clientId = requireNotNull(clientId) { "OAuth2 settings '$name' require clientId" }
        val clientSecret = requireNotNull(clientSecret) { "OAuth2 settings '$name' require clientSecret" }
        val requestMethod = when (tokenRequestEncoding) {
            OAuth2TokenRequestEncoding.FormBody, OAuth2TokenRequestEncoding.PostQuery -> HttpMethod.Post
            OAuth2TokenRequestEncoding.Query -> HttpMethod.Get
            else -> throw IllegalArgumentException("Unsupported token request encoding $tokenRequestEncoding")
        }
        val isBasicAuthentication = when (clientAuthentication) {
            OAuth2ClientAuthentication.Basic -> true
            OAuth2ClientAuthentication.Parameters -> false
            else -> throw IllegalArgumentException("Unsupported client authentication $clientAuthentication")
        }

        return OAuthServerSettings.OAuth2ServerSettings(
            name = name,
            authorizeUrl = authorizeUrl,
            accessTokenUrl = accessTokenUrl,
            refreshUrl = refreshUrl,
            requestMethod = requestMethod,
            clientId = clientId,
            clientSecret = clientSecret,
            defaultScopes = scopes.toList(),
            defaultScopeDescriptions = scopeDescriptions.toMap(),
            accessTokenRequiresBasicAuth = isBasicAuthentication,
            nonceManager = GenerateOnlyNonceManager,
            authorizeUrlInterceptor = authorizeUrlInterceptor,
            passParamsInURL = tokenRequestEncoding == OAuth2TokenRequestEncoding.PostQuery,
            extraAuthParameters = authorizeParameters.toList(),
            extraTokenParameters = tokenParameters.toList(),
            accessTokenInterceptor = accessTokenInterceptor,
            onStateCreated = stateBinding::bind,
            verifyState = stateBinding::verify,
            extraTokenParametersProvider = tokenParametersProvider,
        )
    }
}

/**
 * How an OAuth 2.0 access token request is sent to the token endpoint.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2TokenRequestEncoding)
 */
@ExperimentalKtorApi
@SubclassOptInRequired(InternalKtorSubclassing::class)
public interface OAuth2TokenRequestEncoding {
    /**
     * A `POST` request with the parameters in a `application/x-www-form-urlencoded` body, as RFC 6749 section 3.2
     * requires.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2TokenRequestEncoding.FormBody)
     */
    public object FormBody : OAuth2TokenRequestEncoding

    /**
     * A `GET` request with the parameters in the query string, for servers that do not follow RFC 6749.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2TokenRequestEncoding.Query)
     */
    public object Query : OAuth2TokenRequestEncoding

    /**
     * A `POST` request with the parameters in the query string, for servers that do not follow RFC 6749.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2TokenRequestEncoding.PostQuery)
     */
    public object PostQuery : OAuth2TokenRequestEncoding
}

/**
 * How an OAuth 2.0 client authenticates with its client ID and secret at the token endpoint (RFC 6749 section 2.3).
 *
 * Values correspond to the IANA "OAuth Token Endpoint Authentication Methods" registry.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ClientAuthentication)
 */
@ExperimentalKtorApi
@SubclassOptInRequired(InternalKtorSubclassing::class)
public interface OAuth2ClientAuthentication {
    /**
     * `client_secret_basic`: the credentials go in an HTTP Basic `Authorization` header.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ClientAuthentication.Basic)
     */
    public object Basic : OAuth2ClientAuthentication

    /**
     * `client_secret_post`: `client_id` and `client_secret` go with the other token request parameters.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ClientAuthentication.Parameters)
     */
    public object Parameters : OAuth2ClientAuthentication
}
