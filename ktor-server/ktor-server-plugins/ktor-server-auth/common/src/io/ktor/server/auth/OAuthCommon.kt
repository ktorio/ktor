/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.util.*

/**
 * OAuth versions used in configuration.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthVersion)
 */

public enum class OAuthVersion {
    V10a,
    V20,
}

/**
 * OAuth server settings.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthServerSettings)
 *
 * @property name configuration name
 * @property version OAuth version (1a or 2)
 */
public sealed class OAuthServerSettings(public val name: String, public val version: OAuthVersion) {
    /**
     * OAuth1a server settings
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthServerSettings.OAuth1aServerSettings)
     *
     * @property requestTokenUrl OAuth server token request URL
     * @property authorizeUrl OAuth server authorization page URL
     * @property accessTokenUrl OAuth server access token request URL
     * @property consumerKey consumer key parameter (provided by OAuth server vendor)
     * @property consumerSecret a secret key parameter (provided by OAuth server vendor)
     */
    public class OAuth1aServerSettings(
        name: String,
        public val requestTokenUrl: String,
        public val authorizeUrl: String,
        public val accessTokenUrl: String,

        public val consumerKey: String,
        public val consumerSecret: String,

        public val accessTokenInterceptor: HttpRequestBuilder.() -> Unit = {}
    ) : OAuthServerSettings(name, OAuthVersion.V10a)

    /**
     * OAuth2 server settings
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthServerSettings.OAuth2ServerSettings)
     *
     * @property authorizeUrl OAuth server authorization page URL
     * @property accessTokenUrl OAuth server access token request URL. PAR requires an absolute HTTPS URL.
     * @property refreshUrl OAuth server refresh token request URL (optional, only used for API Docs)
     * @property requestMethod HTTP request method for the token exchange. PAR requires and defaults to POST.
     * @property clientId client id parameter (provided by OAuth server vendor)
     * @property clientSecret client secret parameter (provided by OAuth server vendor)
     * @property defaultScopes OAuth scopes used by default
     * @property accessTokenRequiresBasicAuth whether to use HTTP Basic authentication for token and PAR requests.
     * With PAR, both requests form-encode the client ID and secret before constructing the Basic header.
     * @property passParamsInURL whether to send token request parameters in the URL instead of the POST body.
     * PAR requires this to be false.
     * @property nonceManager to be used to produce and verify nonce values
     * @property authorizeUrlInterceptor an interceptor function to customize authorization URL
     * @property extraAuthParameters extra parameters to send during authentication
     * @property extraTokenParameters extra parameters to send with getting access token call
     * @property accessTokenInterceptor an interceptor function to customize the access token request
     * @property onStateCreated a callback invoked when a new state is generated
     * @property verifyState verifies the callback state before the access token request. For PAR, supply a verifier
     * that checks the state against the initiating browser's login transaction.
     * @property extraTokenParametersProvider produces extra parameters to send with the access token request
     * @property pushedAuthorizationRequestUrl absolute HTTPS endpoint for pushed authorization requests (PAR, RFC 9126).
     * When set, Ktor posts the authorization parameters, including [extraAuthParameters] and parameters set by
     * [authorizeUrlInterceptor], before redirecting the browser. The query in [authorizeUrl] is reserved for endpoint
     * routing and stays on the browser URL. The HTTP client must have redirects disabled. `null` disables PAR.
     */
    public class OAuth2ServerSettings(
        name: String,
        public val authorizeUrl: String,
        public val accessTokenUrl: String,
        public val refreshUrl: String? = null,
        public val pushedAuthorizationRequestUrl: String?,
        public val requestMethod: HttpMethod =
            if (pushedAuthorizationRequestUrl == null) HttpMethod.Get else HttpMethod.Post,
        public val clientId: String,
        public val clientSecret: String,
        public val defaultScopes: List<String> = emptyList(),
        // TODO: merge `defaultScopes` and `defaultScopeDescriptions` in the next major release
        public val defaultScopeDescriptions: Map<String, String> = emptyMap(),
        public val accessTokenRequiresBasicAuth: Boolean = false,
        public val nonceManager: NonceManager = GenerateOnlyNonceManager,
        public val authorizeUrlInterceptor: URLBuilder.(ApplicationRequest) -> Unit = {},
        public val passParamsInURL: Boolean = false,
        public val extraAuthParameters: List<Pair<String, String>> = emptyList(),
        public val extraTokenParameters: List<Pair<String, String>> = emptyList(),
        public val accessTokenInterceptor: HttpRequestBuilder.() -> Unit = {},
        public val onStateCreated: suspend (call: ApplicationCall, state: String) -> Unit = { _, _ -> },
        public val verifyState: suspend (call: ApplicationCall, state: String?) -> Boolean,
        public val extraTokenParametersProvider: suspend (
            call: ApplicationCall,
            callback: OAuthCallback.TokenSingle
        ) -> List<Pair<String, String>> = { _, _ -> emptyList() }
    ) : OAuthServerSettings(name, OAuthVersion.V20) {

        init {
            if (pushedAuthorizationRequestUrl != null) {
                val parUrl = URLBuilder(pushedAuthorizationRequestUrl)
                require(parUrl.protocol == URLProtocol.HTTPS && parUrl.host.isNotBlank()) {
                    "Pushed authorization requests require an absolute HTTPS PAR endpoint URL"
                }
                require(requestMethod == HttpMethod.Post && !passParamsInURL) {
                    "Pushed authorization requests require a token exchange with a form POST"
                }
                val tokenUrl = URLBuilder(accessTokenUrl)
                require(tokenUrl.protocol == URLProtocol.HTTPS && tokenUrl.host.isNotBlank()) {
                    "Pushed authorization requests require an absolute HTTPS token endpoint URL"
                }
            }
        }

        /**
         * Keeps the existing constructor signature and trailing [extraTokenParametersProvider] lambda.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthServerSettings.OAuth2ServerSettings.OAuth2ServerSettings)
         */
        public constructor(
            name: String,
            authorizeUrl: String,
            accessTokenUrl: String,
            refreshUrl: String? = null,
            requestMethod: HttpMethod = HttpMethod.Get,
            clientId: String,
            clientSecret: String,
            defaultScopes: List<String> = emptyList(),
            defaultScopeDescriptions: Map<String, String> = emptyMap(),
            accessTokenRequiresBasicAuth: Boolean = false,
            nonceManager: NonceManager = GenerateOnlyNonceManager,
            authorizeUrlInterceptor: URLBuilder.(ApplicationRequest) -> Unit = {},
            passParamsInURL: Boolean = false,
            extraAuthParameters: List<Pair<String, String>> = emptyList(),
            extraTokenParameters: List<Pair<String, String>> = emptyList(),
            accessTokenInterceptor: HttpRequestBuilder.() -> Unit = {},
            onStateCreated: suspend (call: ApplicationCall, state: String) -> Unit = { _, _ -> },
            verifyState: suspend (call: ApplicationCall, state: String?) -> Boolean = { _, state ->
                nonceManager.verifyNonce(state.orEmpty())
            },
            extraTokenParametersProvider: suspend (
                call: ApplicationCall,
                callback: OAuthCallback.TokenSingle
            ) -> List<Pair<String, String>> = { _, _ -> emptyList() }
        ) : this(
            name,
            authorizeUrl,
            accessTokenUrl,
            refreshUrl,
            pushedAuthorizationRequestUrl = null,
            requestMethod,
            clientId,
            clientSecret,
            defaultScopes,
            defaultScopeDescriptions,
            accessTokenRequiresBasicAuth,
            nonceManager,
            authorizeUrlInterceptor,
            passParamsInURL,
            extraAuthParameters,
            extraTokenParameters,
            accessTokenInterceptor,
            onStateCreated,
            verifyState,
            extraTokenParametersProvider
        )

        /**
         * Constructor kept for binary compatibility.
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthServerSettings.OAuth2ServerSettings.OAuth2ServerSettings)
         */
        public constructor(
            name: String,
            authorizeUrl: String,
            accessTokenUrl: String,
            refreshUrl: String? = null,
            requestMethod: HttpMethod = HttpMethod.Get,
            clientId: String,
            clientSecret: String,
            defaultScopes: List<String> = emptyList(),
            defaultScopeDescriptions: Map<String, String> = emptyMap(),
            accessTokenRequiresBasicAuth: Boolean = false,
            nonceManager: NonceManager = GenerateOnlyNonceManager,
            authorizeUrlInterceptor: URLBuilder.(ApplicationRequest) -> Unit = {},
            passParamsInURL: Boolean = false,
            extraAuthParameters: List<Pair<String, String>> = emptyList(),
            extraTokenParameters: List<Pair<String, String>> = emptyList(),
            accessTokenInterceptor: HttpRequestBuilder.() -> Unit = {},
            onStateCreated: suspend (call: ApplicationCall, state: String) -> Unit = { _, _ -> }
        ) : this(
            name,
            authorizeUrl,
            accessTokenUrl,
            refreshUrl,
            requestMethod,
            clientId,
            clientSecret,
            defaultScopes,
            defaultScopeDescriptions,
            accessTokenRequiresBasicAuth,
            nonceManager,
            authorizeUrlInterceptor,
            passParamsInURL,
            extraAuthParameters,
            extraTokenParameters,
            accessTokenInterceptor,
            onStateCreated,
            verifyState = { _, state -> nonceManager.verifyNonce(state.orEmpty()) },
            extraTokenParametersProvider = { _, _ -> emptyList() }
        )

        /**
         * Constructor that accepts the old style authorizeUrlInterceptor for backward compatibility
         *
         * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthServerSettings.OAuth2ServerSettings.OAuth2ServerSettings)
         */
        @Deprecated(level = DeprecationLevel.HIDDEN, message = "Compatibility with authorizeUrlInterceptor change")
        public constructor(
            name: String,
            authorizeUrl: String,
            accessTokenUrl: String,
            requestMethod: HttpMethod = HttpMethod.Get,
            clientId: String,
            clientSecret: String,
            defaultScopes: List<String> = emptyList(),
            accessTokenRequiresBasicAuth: Boolean = false,
            nonceManager: NonceManager = GenerateOnlyNonceManager,
            authorizeUrlInterceptor: URLBuilder.() -> Unit = {},
            passParamsInURL: Boolean = false,
            extraAuthParameters: List<Pair<String, String>> = emptyList(),
            extraTokenParameters: List<Pair<String, String>> = emptyList(),
            accessTokenInterceptor: HttpRequestBuilder.() -> Unit = {},
            onStateCreated: suspend (call: ApplicationCall, state: String) -> Unit = { _, _ -> }
        ) : this(
            name,
            authorizeUrl,
            accessTokenUrl,
            refreshUrl = null,
            requestMethod,
            clientId,
            clientSecret,
            defaultScopes,
            defaultScopeDescriptions = emptyMap(),
            accessTokenRequiresBasicAuth,
            nonceManager,
            authorizeUrlInterceptor = { _: ApplicationRequest -> authorizeUrlInterceptor() },
            passParamsInURL,
            extraAuthParameters,
            extraTokenParameters,
            accessTokenInterceptor,
            onStateCreated
        )
    }
}

/**
 * OAuth callback parameters.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthCallback)
 */
public sealed class OAuthCallback {
    /**
     * OAuth1a token pair callback parameters.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthCallback.TokenPair)
     *
     * @property token OAuth1a token
     * @property tokenSecret OAuth1a token secret
     */
    public data class TokenPair(val token: String, val tokenSecret: String) : OAuthCallback()

    /**
     * An OAuth2 token callback parameter.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthCallback.TokenSingle)
     *
     * @property token OAuth2 token provided by server
     * @property state passed from a client (ktor server) during authorization startup
     */
    public data class TokenSingle(val token: String, val state: String) : OAuthCallback()

    /**
     * Oauth2 error callback parameters
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthCallback.Error)
     *
     * @property error the error code passed from the identity provider
     * @property errorDescription optionally passed, human-readable description of the error code
     */
    public data class Error(val error: String, val errorDescription: String?) : OAuthCallback()
}

/**
 * An OAuth access token acquired from the server.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthAccessTokenResponse)
 */
public sealed class OAuthAccessTokenResponse {
    /**
     * OAuth1a access token acquired from the server
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthAccessTokenResponse.OAuth1a)
     *
     * @property token itself
     * @property tokenSecret token secret to be used with [token]
     * @property extraParameters contains additional parameters provided by the server
     */
    public data class OAuth1a(
        val token: String,
        val tokenSecret: String,
        val extraParameters: Parameters = Parameters.Empty
    ) : OAuthAccessTokenResponse()

    /**
     * OAuth2 access token acquired from the server
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthAccessTokenResponse.OAuth2)
     *
     * @property accessToken access token from server
     * @property tokenType OAuth2 token type (usually Bearer)
     * @property expiresIn token expiration timestamp
     * @property refreshToken to be used to refresh access token after expiration
     * @property state generated state used for the OAuth procedure
     * @property extraParameters contains additional parameters provided by the server
     */
    public data class OAuth2(
        val accessToken: String,
        val tokenType: String,
        val expiresIn: Long,
        val refreshToken: String?,
        val extraParameters: Parameters = Parameters.Empty,
    ) : OAuthAccessTokenResponse() {

        public var state: String? = null
            private set

        public constructor(
            accessToken: String,
            tokenType: String,
            expiresIn: Long,
            refreshToken: String?,
            extraParameters: Parameters = Parameters.Empty,
            state: String? = null
        ) : this(accessToken, tokenType, expiresIn, refreshToken, extraParameters) {
            this.state = state
        }
    }
}

/**
 * OAuth grant types constants.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuthGrantTypes)
 */

public object OAuthGrantTypes {
    public const val AuthorizationCode: String = "authorization_code"
    public const val Password: String = "password"
}
