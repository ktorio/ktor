/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

@file:OptIn(InternalAPI::class)

package io.ktor.server.auth.oidc

import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.serialization.*
import io.ktor.util.reflect.*
import io.ktor.utils.io.*
import kotlinx.serialization.json.Json
import org.slf4j.Logger

private const val HEADER_LOG_LIMIT: Int = 96

internal fun OidcProvider.createJwtBearerScheme(): SimpleAuthenticationScheme<OidcToken.Access> {
    val typedConfig = TypedBearerAuthConfig<OidcToken.Access>().apply {
        val extractor = bearerConfig.tokenExtractor

        description = "OpenID Connect JWT Bearer"

        authHeader { extractBearerHeader(extractor, logger.takeIf { developmentMode }) }

        validate { credential ->
            try {
                verifyJwtAccessToken(credential.token)
            } catch (cause: OidcTokenRejectedException) {
                logger.trace("OpenID JWT access token authentication failed $cause")
                null
            }
        }

        onUnauthorized = {
            val parameters = resourceMetadataUrl?.let { mapOf("resource_metadata" to it) }.orEmpty()
            val challenge = HttpAuthHeader.Parameterized(AuthScheme.Bearer, parameters = parameters)
            call.respond(UnauthorizedResponse(challenge))
        }
    }

    return AuthenticationScheme.from(
        provider = typedConfig.buildProvider(name = "$name-jwt-bearer"),
        onUnauthorized = typedConfig.onUnauthorized,
    )
}

internal fun OidcProvider.createIntrospectionBearerScheme(
    resourceMetadataUrl: String?,
): SimpleAuthenticationScheme<OidcToken.Introspected> {
    val extractor = bearerConfig.tokenExtractor
    val typedConfig = TypedBearerAuthConfig<OidcToken.Introspected>().apply {
        description = "OpenID Connect Introspection Bearer"

        authHeader { extractBearerHeader(extractor, logger.takeIf { developmentMode }) }

        validate { credential ->
            try {
                introspectOpaqueToken(credential.token)
            } catch (cause: OidcTokenRejectedException) {
                logger.trace("OpenID token introspection authentication failed $cause")
                null
            }
        }

        onUnauthorized = {
            val parameters = resourceMetadataUrl?.let { mapOf("resource_metadata" to it) }.orEmpty()
            val challenge = HttpAuthHeader.Parameterized(AuthScheme.Bearer, parameters = parameters)
            call.respond(UnauthorizedResponse(challenge))
        }
    }

    return AuthenticationScheme.from(
        provider = typedConfig.buildProvider(name = "$name-introspection-bearer"),
        onUnauthorized = typedConfig.onUnauthorized,
    )
}

internal fun OidcProvider.createOAuthFailureHandler() = UnauthorizedHandler { cause ->
    val message = (cause as? AuthenticationFailedCause.Error)?.message ?: cause.toString()
    logger.debug("OAuth authentication failed for: {}", message)
    with(oauthConfig.onAuthenticationFailed) { onUnauthorized(cause) }
}

internal fun OidcProvider.createOAuthFlow(): OAuth2Flow {
    val loginPath = oidcRoutePath(oauthConfig.loginUri)
    val redirectPath = oidcRoutePath(oauthConfig.redirectUri)
    val onOAuthFailure = createOAuthFailureHandler()

    return oauth2(name) {
        client = this@createOAuthFlow.client
        providerLookup = { withCapturedState { oauthServerSettings() } }
        onUnauthorized = onOAuthFailure
        this.loginPath = loginPath

        callback(redirectPath) callback@{ response ->
            val token = handleOAuthCallbackSuccess(response, onOAuthFailure)
                ?: return@callback
            oauthConfig.onAuthenticated(this, token)
        }
    }
}

internal fun OidcProvider.createOAuthSession(
    secureCookie: Boolean
): OAuth2SessionFlow<OidcToken.Id, OidcToken.Id> {
    val config = oauthConfig
    val sessionConfig = sessionConfig
    val loginPath = oidcRoutePath(config.loginUri)
    val redirectPath = oidcRoutePath(config.redirectUri)
    val onOAuthFailure = createOAuthFailureHandler()

    val sessionFormat = Json { ignoreUnknownKeys = true }
    val sessionSerializer = KotlinxSessionSerializer(OidcToken.Id.serializer(), sessionFormat)

    val sessionFlowConfig = OAuthSessionFlowConfig<OidcToken.Id, OidcToken.Id>(name).apply {
        client = this@createOAuthSession.client
        providerLookup = { withCapturedState { oauthServerSettings() } }
        onUnauthorized = onOAuthFailure
        this.loginPath = loginPath

        callback(
            path = redirectPath,
            onSuccess = { config.onAuthenticated(this, call.session) },
        )

        sessions {
            sessionConfig.name?.let { name = it }

            transport = SessionTransportType.CookieId(sessionConfig.storage) {
                serializer = sessionSerializer
                cookie.httpOnly = true
                cookie.secure = secureCookie
                cookie.extensions["SameSite"] = "lax"
                sessionConfig.cookieConfigure?.invoke(this)
            }

            sessionCreator = { response -> handleOAuthCallbackSuccess(response, onOAuthFailure) }

            transformSession { refreshSessionIfNeeded(token = it) }

            validate { it }

            sessionConfig.csrfConfigurer?.let { configure ->
                csrfProtection(configure)
            }
        }
    }
    return OAuth2SessionFlow.from(
        name = name,
        config = sessionFlowConfig,
        principalType = OidcToken.Id::class,
        sessionTypeInfo = typeInfo<OidcToken.Id>(),
    )
}

context(state: OidcProvider.State)
internal fun OidcProvider.oauthServerSettings(): OAuthServerSettings.OAuth2ServerSettings {
    return oauth2Settings(name) {
        authorizeUrl = state.metadata.authorizationEndpoint
        accessTokenUrl = state.metadata.tokenEndpoint
        clientId = oauthConfig.clientId
        clientSecret = oauthConfig.clientSecret
        clientAuthentication = tokenEndpointClientAuthentication()
        for (scope in oauthConfig.scopes) {
            scope(scope)
        }
        for (resource in oauthConfig.resourceIndicators) {
            authorizeParameter("resource", resource)
            tokenParameter("resource", resource)
        }

        interceptAuthorizeUrl { request ->
            val authorizationState = parameters[OAuth2RequestParameters.State] ?: return@interceptAuthorizeUrl
            val transaction = request.call.readAuthorizationTransaction(stateCookie, stateCodec, authorizationState)
                ?: return@interceptAuthorizeUrl
            parameters.append("nonce", transaction.nonce)
            oauthConfig.codeChallengeMethod?.let { method ->
                parameters.append("code_challenge", transaction.codeChallenge())
                parameters.append("code_challenge_method", method.name)
            }
        }
        stateBinding = OidcStateBinding(this@oauthServerSettings)
        provideTokenParameters { call, callback ->
            if (oauthConfig.codeChallengeMethod == null) return@provideTokenParameters emptyList()
            val transaction = call.readAuthorizationTransaction(stateCookie, stateCodec, callback.state)
                ?: return@provideTokenParameters emptyList()
            listOf("code_verifier" to transaction.codeVerifier)
        }
    }
}

private class OidcStateBinding(private val provider: OidcProvider) : OAuth2StateBinding {
    override suspend fun bind(call: ApplicationCall, state: String) {
        val method = provider.oauthConfig.codeChallengeMethod ?: CodeChallengeMethod.S256
        call.createAuthorizationTransaction(provider.stateCookie, provider.stateCodec, method, state)
    }

    override suspend fun verify(call: ApplicationCall, state: String?): Boolean {
        provider.withCapturedState { call.validateAuthorizationResponseIssuer() }
        if (state == null) return false
        return call.readAuthorizationTransaction(provider.stateCookie, provider.stateCodec, state) != null
    }
}

private fun RoutingContext.extractBearerHeader(extractor: OidcTokenExtractor?, logger: Logger?): HttpAuthHeader? {
    if (extractor != null) {
        val blob = extractor() ?: return null
        return HttpAuthHeader.Single(AuthScheme.Bearer, blob)
    }
    val header = call.request.headers[HttpHeaders.Authorization] ?: return null
    val bearer = runCatching { parseAuthorizationHeader(header) }
        .onFailure { cause ->
            logger?.trace(
                "Malformed OpenID Connect Authorization header ignored: '{}': {}",
                header.truncateForLog(),
                cause.message,
            )
        }.getOrNull()
    if (bearer !is HttpAuthHeader.Single || bearer.authScheme != AuthScheme.Bearer) {
        return null
    }
    return HttpAuthHeader.Single(AuthScheme.Bearer, bearer.blob)
}

private fun String.truncateForLog(): String {
    val sanitized = replace('\r', ' ').replace('\n', ' ')
    return if (sanitized.length <= HEADER_LOG_LIMIT) {
        sanitized
    } else {
        sanitized.take(HEADER_LOG_LIMIT) + "..."
    }
}
