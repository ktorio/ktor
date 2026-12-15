/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.auth.providers

import io.ktor.client.*
import io.ktor.client.plugins.auth.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.util.logging.*
import io.ktor.utils.io.*

/**
 * Installs the client's [BearerAuthProvider].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.bearer)
 */
public fun AuthConfig.bearer(block: BearerAuthConfig.() -> Unit) {
    with(BearerAuthConfig().apply(block)) {
        this@bearer.providers.add(
            BearerAuthProvider(
                refreshTokens,
                loadTokens,
                sendWithoutRequest,
                realm,
                cacheTokens,
                nonCancellableRefresh
            )
        )
    }
}

public class BearerTokens(
    public val accessToken: String,
    public val refreshToken: String?
)

/**
 * Parameters to be passed to [BearerAuthConfig.refreshTokens] lambda.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.RefreshTokensParams)
 */
public class RefreshTokensParams(
    public val client: HttpClient,
    public val response: HttpResponse,
    public val oldTokens: BearerTokens?
) {

    /**
     * Marks that this request is for refreshing auth tokens, resulting in a special handling of it.
     *
     * When a request is marked, no additional Authorization headers are included, and any custom
     * Authorization headers are kept.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.RefreshTokensParams.markAsRefreshTokenRequest)
     */
    public fun HttpRequestBuilder.markAsRefreshTokenRequest() {
        attributes.put(AuthCircuitBreaker, Unit)
    }
}

/**
 * A configuration for [BearerAuthProvider].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthConfig)
 */
@KtorDsl
public class BearerAuthConfig {
    internal var refreshTokens: suspend RefreshTokensParams.() -> BearerTokens? = { null }
    internal var loadTokens: suspend () -> BearerTokens? = { null }
    internal var sendWithoutRequest: (HttpRequestBuilder) -> Boolean = { true }

    /**
     * Specifies the authentication realm this provider should answer.
     *
     * The realm is matched against the `realm` parameter from a `WWW-Authenticate: Bearer`
     * challenge. Leave it `null` (default) when the client has a single bearer provider or when
     * the server does not distinguish bearer credentials by realm. Set it when multiple bearer
     * providers are installed, and this provider should only handle challenges for a particular
     * protection space.
     *
     * Typical values are the exact realm strings advertised by the server, for example `api`,
     * `admin`, or another application-defined name. Do not include the `Bearer` scheme name.
     * When set, a bearer challenge whose `realm` parameter is absent or different is ignored by
     * this provider.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthConfig.realm)
     */
    public var realm: String? = null

    /**
     * Configures whether to cache the result of [loadTokens].
     *
     * When `true` (default), the result of [loadTokens] is cached and reused for subsequent requests.
     * When `false`, [loadTokens] is called on every request, allowing external token management systems
     * (like Firebase Auth) to provide fresh tokens without redundant caching.
     *
     * Set this to `false` when:
     * - You manage token caching externally (e.g., Firebase Auth, or other authentication SDKs)
     * - You need fine-grained control over token lifecycle
     * - You want to avoid calling [BearerAuthProvider.clearToken] on logout
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthConfig.cacheTokens)
     */
    public var cacheTokens: Boolean = true

    /**
     * Configures a callback that refreshes bearer tokens when the client receives an unauthorized response.
     *
     * The callback is synchronized with the provider's token cache. If several requests receive an unauthorized
     * response for the same cached token at the same time, only one refresh callback is executed and the other
     * requests reuse the refreshed token.
     *
     * Return new tokens when refresh succeeds. With the default [cacheTokens] value, the returned tokens replace
     * the cached tokens and are used to retry the failed request. Return `null` when refresh is not possible; the
     * original request is not retried with new bearer credentials, and the unauthorized response is returned.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthConfig.refreshTokens)
     *
     * @param block a callback that receives the unauthorized response, client, and previously loaded tokens, and
     * returns refreshed bearer tokens or `null` when refresh fails.
     */
    public fun refreshTokens(block: suspend RefreshTokensParams.() -> BearerTokens?) {
        refreshTokens = block
    }

    /**
     * Configures a callback that loads a cached token from a local storage.
     * Note: Using the same client instance here to make a request will result in a deadlock.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthConfig.loadTokens)
     */
    public fun loadTokens(block: suspend () -> BearerTokens?) {
        loadTokens = block
    }

    /**
     * Configures when bearer credentials are sent without waiting for [HttpStatusCode.Unauthorized].
     *
     * By default, bearer authentication sends credentials with every request. Use this predicate to limit
     * preemptive authentication to trusted hosts, paths, or other request properties.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthConfig.sendWithoutRequest)
     *
     * @param block a predicate that receives an outgoing request and returns `true` when bearer credentials
     * should be sent with it before receiving a challenge.
     */
    public fun sendWithoutRequest(block: (HttpRequestBuilder) -> Boolean) {
        sendWithoutRequest = block
    }

    /**
     * When enabled, token refresh function is executed in a NonCancellable coroutine context.
     * This prevents cancellation of the originating request from rolling back a successful token refresh.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthConfig.nonCancellableRefresh)
     */
    public var nonCancellableRefresh: Boolean = false
}

/**
 * An authentication provider for the Bearer HTTP authentication scheme.
 * Bearer authentication involves security tokens called bearer tokens.
 * As an example, these tokens can be used as a part of OAuth flow to authorize users of your application
 * by using external providers, such as Google, Facebook, Twitter, and so on.
 *
 * You can learn more from [Bearer authentication](https://ktor.io/docs/bearer-client.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthProvider)
 */
public class BearerAuthProvider(
    private val refreshTokens: suspend RefreshTokensParams.() -> BearerTokens?,
    loadTokens: suspend () -> BearerTokens?,
    private val sendWithoutRequestCallback: (HttpRequestBuilder) -> Boolean = { true },
    private val realm: String?,
    cacheTokens: Boolean = true,
    private val nonCancellableRefresh: Boolean = false,
) : AuthProvider {

    @Deprecated("Maintained for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        refreshTokens: suspend (RefreshTokensParams) -> BearerTokens?,
        loadTokens: suspend () -> BearerTokens?,
        sendWithoutRequestCallback: (HttpRequestBuilder) -> Boolean = { true },
        realm: String?,
    ) : this(
        refreshTokens,
        loadTokens,
        sendWithoutRequestCallback,
        realm,
        cacheTokens = true,
        nonCancellableRefresh = false
    )

    @Suppress("OverridingDeprecatedMember")
    @Deprecated("Please use sendWithoutRequest function instead", level = DeprecationLevel.ERROR)
    override val sendWithoutRequest: Boolean
        get() = error("Deprecated")

    private val tokensHolder = AuthTokenHolder(loadTokens, cacheTokens)

    override fun sendWithoutRequest(request: HttpRequestBuilder): Boolean = sendWithoutRequestCallback(request)

    internal fun isValidRealm(authHeaders: List<HttpAuthHeader>): Boolean {
        if (realm == null) return true

        val hasBearerChallenge = authHeaders.any {
            AuthScheme.Bearer.equals(it.authScheme, ignoreCase = true)
        }
        return !hasBearerChallenge || authHeaders.any { isApplicable(it) }
    }

    /**
     * Checks if current provider is applicable to the request.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthProvider.isApplicable)
     */
    override fun isApplicable(auth: HttpAuthHeader): Boolean {
        if (!AuthScheme.Bearer.equals(auth.authScheme, ignoreCase = true)) {
            LOGGER.trace { "Bearer Auth Provider is not applicable for $auth" }
            return false
        }
        val isSameRealm = when {
            realm == null -> true
            auth !is HttpAuthHeader.Parameterized -> false
            else -> auth.parameter("realm") == realm
        }
        if (!isSameRealm) {
            LOGGER.trace("Bearer Auth Provider is not applicable for this realm")
        }
        return isSameRealm
    }

    /**
     * Adds an authentication method headers and credentials.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthProvider.addRequestHeaders)
     */
    override suspend fun addRequestHeaders(request: HttpRequestBuilder, authHeader: HttpAuthHeader?) {
        if (request.attributes.contains(AuthCircuitBreaker)) return
        val token = tokensHolder.loadToken() ?: return

        request.headers {
            val tokenValue = "Bearer ${token.accessToken}"
            this[HttpHeaders.Authorization] = tokenValue
        }
    }

    public override suspend fun refreshToken(response: HttpResponse): Boolean {
        val newToken = tokensHolder.setToken(nonCancellableRefresh) {
            refreshTokens(RefreshTokensParams(response.call.client, response, tokensHolder.loadToken()))
        }
        return newToken != null
    }

    /**
     * Clears the currently stored authentication tokens from the cache.
     *
     * This method should be called in the following cases:
     * - When access or refresh tokens have been updated externally
     * - When you want to clear sensitive token data (for example, during logout)
     *
     * Note: The result of `loadTokens` invocation is cached internally by default.
     * Calling this method will force the next authentication attempt to fetch fresh tokens
     * through the configured `loadTokens` function.
     *
     * If [BearerAuthConfig.cacheTokens] is set to `false`, this method has no effect
     * as tokens are not cached.
     *
     * Example usage:
     * ```kotlin
     * // Clear tokens on logout
     * client.authProvider<BearerAuthProvider>()?.clearToken()
     * // Or use the convenience extension
     * client.clearAuthTokens()
     * ```
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.providers.BearerAuthProvider.clearToken)
     */
    public override fun clearToken() {
        tokensHolder.clearToken()
    }
}
