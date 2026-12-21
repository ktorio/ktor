/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.auth

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.api.*
import io.ktor.client.plugins.auth.providers.BearerAuthProvider
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.util.*
import io.ktor.util.collections.*
import io.ktor.util.logging.*
import io.ktor.utils.io.*
import kotlinx.atomicfu.atomic

internal val LOGGER = KtorSimpleLogger("io.ktor.client.plugins.auth.Auth")

private val RequestedAuthorityKey = AttributeKey<String>("AuthRequestedAuthority")

private class AtomicCounter {
    val atomic = atomic(0)
}

/**
 * Configuration used by [Auth] plugin.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.AuthConfig)
 */
@KtorDsl
public class AuthConfig {
    /**
     * [AuthProvider] list to use.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.AuthConfig.providers)
     */
    public val providers: MutableList<AuthProvider> = mutableListOf()

    /**
     * The currently set function to control whether a response is unauthorized and should trigger a refresh / re-auth.
     *
     * By default checks against HTTP status 401.
     *
     * You can set this value via [reAuthorizeOnResponse].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.AuthConfig.isUnauthorizedResponse)
     */
    @InternalAPI
    public var isUnauthorizedResponse: suspend (HttpResponse) -> Boolean = { it.status == HttpStatusCode.Unauthorized }
        private set

    /**
     * Sets a custom function to control whether a response is unauthorized and should trigger a refresh / re-auth.
     *
     * Use this to change the value of [isUnauthorizedResponse].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.AuthConfig.reAuthorizeOnResponse)
     */
    public fun reAuthorizeOnResponse(block: suspend (HttpResponse) -> Boolean) {
        @OptIn(InternalAPI::class)
        isUnauthorizedResponse = block
    }
}

/**
 * Shows that request should skip auth and refresh token procedure.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.AuthCircuitBreaker)
 */
public val AuthCircuitBreaker: AttributeKey<Unit> = AttributeKey("auth-request")

/**
 * A client's plugin that handles authentication and authorization.
 * Typical usage scenarios include logging in users and gaining access to specific resources.
 *
 * You can learn more from [Authentication and authorization](https://ktor.io/docs/auth.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.Auth)
 *
 * @see [AuthConfig] for configuration options.
 */
@OptIn(InternalAPI::class)
public val Auth: ClientPlugin<AuthConfig> = createClientPlugin("Auth", ::AuthConfig) {
    val providers = pluginConfig.providers.toList()

    client.attributes.put(AuthProvidersKey, providers)

    val tokenVersions = ConcurrentMap<AuthProvider, AtomicCounter>()
    val tokenVersionsAttributeKey =
        AttributeKey<MutableMap<AuthProvider, Int>>("ProviderVersionAttributeKey")

    fun findProvider(
        call: HttpClientCall,
        candidateProviders: Set<AuthProvider>
    ): Pair<AuthProvider, HttpAuthHeader?>? {
        val headerValues = call.response.headers.getAll(HttpHeaders.WWWAuthenticate)
        val authHeaders = headerValues?.flatMap { parseAuthorizationHeaders(it) } ?: emptyList()

        return when {
            candidateProviders.size == 1 -> {
                val provider = candidateProviders.first()
                authHeaders.firstOrNull { provider.isApplicable(it) }?.let { header ->
                    provider to header
                } ?: when (provider) {
                    is BearerAuthProvider if !provider.isValidRealm(authHeaders) -> {
                        LOGGER.debug { "Bearer provider is not applicable for the challenged realm" }
                        null
                    }

                    else -> provider to null
                }
            }

            authHeaders.isEmpty() -> {
                LOGGER.trace {
                    "Unauthorized response ${call.request.url} has no or empty \"WWW-Authenticate\" header. " +
                        "Can not add or refresh token"
                }
                null
            }

            else -> authHeaders.firstNotNullOfOrNull { header ->
                candidateProviders.find { it.isApplicable(header) }?.let { it to header }
            }
        }
    }

    suspend fun refreshTokenIfNeeded(
        call: HttpClientCall,
        provider: AuthProvider,
        request: HttpRequestBuilder
    ): Boolean {
        val tokenVersion = tokenVersions.computeIfAbsent(provider) { AtomicCounter() }
        val requestTokenVersions = request.attributes
            .computeIfAbsent(tokenVersionsAttributeKey) { mutableMapOf() }
        val requestTokenVersion = requestTokenVersions[provider]

        if (requestTokenVersion != null && requestTokenVersion >= tokenVersion.atomic.value) {
            LOGGER.trace { "Refreshing token for ${call.request.url}" }
            if (!provider.refreshToken(call.response)) {
                LOGGER.trace { "Refreshing token failed for ${call.request.url}" }
                return false
            } else {
                requestTokenVersions[provider] = tokenVersion.atomic.incrementAndGet()
            }
        }
        return true
    }

    suspend fun Send.Sender.executeWithNewToken(
        call: HttpClientCall,
        provider: AuthProvider,
        oldRequest: HttpRequestBuilder,
        authHeader: HttpAuthHeader?
    ): HttpClientCall {
        val request = HttpRequestBuilder()
        request.takeFromWithExecutionContext(oldRequest)
        provider.addRequestHeaders(request, authHeader)
        request.attributes.put(AuthCircuitBreaker, Unit)

        LOGGER.trace { "Sending new request to ${call.request.url}" }
        return proceed(request)
    }

    onRequest { request, _ ->
        providers.filter { it.sendWithoutRequest(request) }.forEach { provider ->
            LOGGER.trace { "Adding auth headers for ${request.url} from provider $provider" }
            val tokenVersion = tokenVersions.computeIfAbsent(provider) { AtomicCounter() }
            val requestTokenVersions = request.attributes
                .computeIfAbsent(tokenVersionsAttributeKey) { mutableMapOf() }
            requestTokenVersions[provider] = tokenVersion.atomic.value
            provider.addRequestHeaders(request)
        }
    }

    on(Send) { originalRequest ->
        val requestedAuthority = originalRequest.attributes.getOrNull(RequestedAuthorityKey)
            ?: originalRequest.url.authority.takeIf { originalRequest.url.host.isNotEmpty() }

        val origin = proceed(originalRequest)

        val originalAuthority = requestedAuthority ?: origin.request.url.authority
        originalRequest.attributes.put(RequestedAuthorityKey, originalAuthority)

        if (!pluginConfig.isUnauthorizedResponse(origin.response)) return@on origin
        if (origin.request.attributes.contains(AuthCircuitBreaker)) return@on origin

        var call = origin

        val candidateProviders = HashSet(providers)

        while (pluginConfig.isUnauthorizedResponse(call.response)) {
            LOGGER.trace { "Unauthorized response for ${call.request.url}" }

            if (call.request.url.authority != originalAuthority) {
                LOGGER.trace {
                    "Not answering unauthorized response from ${call.request.url}: " +
                        "its authority differs from the requested $originalAuthority"
                }
                return@on call
            }

            val (provider, authHeader) = findProvider(call, candidateProviders) ?: run {
                LOGGER.trace { "Can not find auth provider for ${call.request.url}" }
                return@on call
            }

            LOGGER.trace { "Using provider $provider for ${call.request.url}" }

            candidateProviders.remove(provider)
            if (!refreshTokenIfNeeded(call, provider, originalRequest)) return@on call
            call = executeWithNewToken(call, provider, originalRequest, authHeader)
        }
        return@on call
    }
}

/**
 * Install [Auth] plugin.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.Auth)
 */
@Suppress("FunctionName")
public fun HttpClientConfig<*>.Auth(block: AuthConfig.() -> Unit) {
    install(Auth, block)
}

@PublishedApi
internal val AuthProvidersKey: AttributeKey<List<AuthProvider>> = AttributeKey("AuthProviders")

/**
 * Returns all auth providers configured for this client.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.authProviders)
 */
public val HttpClient.authProviders: List<AuthProvider>
    get() = attributes.getOrNull(AuthProvidersKey) ?: emptyList()

/**
 * Returns a single auth provider of the specified type, or null if not found or multiple providers exist.
 *
 * Example:
 * ```kotlin
 * val bearerProvider = client.authProvider<BearerAuthProvider>()
 * bearerProvider?.clearToken()
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.authProvider)
 */
public inline fun <reified T : AuthProvider> HttpClient.authProvider(): T? =
    authProviders.filterIsInstance<T>().singleOrNull()

/**
 * Clears cached tokens/credentials from all auth providers that support token clearing.
 *
 * This is a convenience method that calls clearToken on all applicable auth providers:
 * - [io.ktor.client.plugins.auth.providers.BearerAuthProvider]
 * - [io.ktor.client.plugins.auth.providers.BasicAuthProvider]
 *
 * Use this method when:
 * - User logs out and tokens should be invalidated
 * - Credentials have been updated externally
 * - You want to force fresh token/credential loading
 *
 * Note: This only affects providers where caching is enabled (default behavior).
 * If [io.ktor.client.plugins.auth.providers.BearerAuthConfig.cacheTokens] or
 * [io.ktor.client.plugins.auth.providers.BasicAuthConfig.cacheTokens] is set to `false`,
 * this method has no effect on those providers.
 *
 * Example:
 * ```kotlin
 * // Clear all cached auth tokens on logout
 * client.clearAuthTokens()
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.client.plugins.auth.clearAuthTokens)
 */
public fun HttpClient.clearAuthTokens() {
    authProviders.forEach { provider ->
        provider.clearToken()
    }
}
