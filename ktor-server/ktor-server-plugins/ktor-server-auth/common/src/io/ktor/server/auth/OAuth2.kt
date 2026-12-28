/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.server.auth

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.util.internal.*
import io.ktor.utils.io.charsets.*
import io.ktor.utils.io.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

internal suspend fun ApplicationCall.oauth2HandleCallback(): OAuthCallback? {
    val params = when (request.contentType()) {
        ContentType.Application.FormUrlEncoded -> {
            attributes.put(cacheOAuthFormReceiveKey, Unit)
            receiveParameters()
        }

        else -> parameters
    }
    val code = params[OAuth2RequestParameters.Code]
    val state = params[OAuth2RequestParameters.State]
    val error = params[OAuth2RequestParameters.Error]
    val errorDescription = params[OAuth2RequestParameters.ErrorDescription]

    return when {
        error != null -> OAuthCallback.Error(error, errorDescription)
        code != null && state != null -> OAuthCallback.TokenSingle(code, state)
        else -> null
    }
}

internal class OAuth2Client(
    private val httpClient: HttpClient,
    private val settings: OAuthServerSettings.OAuth2ServerSettings,
    private val callbackUrl: String,
) {

    fun authorizationUrl(request: ApplicationRequest, state: String): String {
        val url = URLBuilder(settings.authorizeUrl)
        val parameters = url.parameters
        parameters.append(OAuth2RequestParameters.ClientId, settings.clientId)
        parameters.append(OAuth2RequestParameters.RedirectUri, callbackUrl)
        parameters.append(OAuth2RequestParameters.State, state)
        parameters.append(OAuth2RequestParameters.ResponseType, "code")
        if (settings.defaultScopes.isNotEmpty()) {
            val scopes = settings.defaultScopes.joinToString(" ")
            parameters.append(OAuth2RequestParameters.Scope, scopes)
        }
        for ((name, value) in settings.extraAuthParameters) {
            parameters.append(name, value)
        }
        settings.authorizeUrlInterceptor(url, request)
        return url.buildString()
    }

    suspend fun exchangeCode(
        call: ApplicationCall,
        callback: OAuthCallback.TokenSingle,
    ): OAuthAccessTokenResponse.OAuth2 {
        if (!settings.verifyState(call, callback.state)) {
            throw OAuth2Exception.InvalidNonce()
        }

        val extraParameters = settings.extraTokenParameters + settings.extraTokenParametersProvider(call, callback)
        val grantParameters = Parameters.build {
            append(OAuth2RequestParameters.GrantType, OAuthGrantTypes.AuthorizationCode)
            append(OAuth2RequestParameters.State, callback.state)
            append(OAuth2RequestParameters.Code, callback.token)
            append(OAuth2RequestParameters.RedirectUri, callbackUrl)
            for ((name, value) in extraParameters) {
                append(name, value)
            }
        }

        return httpClient.requestToken(
            settings = settings,
            method = settings.requestMethod,
            shouldUseBasicAuth = settings.accessTokenRequiresBasicAuth,
            grantParameters = grantParameters,
            state = callback.state,
        )
    }
}

private suspend fun HttpClient.requestToken(
    settings: OAuthServerSettings.OAuth2ServerSettings,
    method: HttpMethod,
    shouldUseBasicAuth: Boolean,
    grantParameters: Parameters,
    state: String?,
): OAuthAccessTokenResponse.OAuth2 {
    val tokenRequest = buildTokenRequest(settings, method, shouldUseBasicAuth, grantParameters)
    val response = request(tokenRequest)
    return response.toTokenResponse(state)
}

private fun buildTokenRequest(
    settings: OAuthServerSettings.OAuth2ServerSettings,
    method: HttpMethod,
    shouldUseBasicAuth: Boolean,
    grantParameters: Parameters,
): HttpRequestBuilder {
    val parameters = Parameters.build {
        append(OAuth2RequestParameters.ClientId, settings.clientId)
        // RFC 6749 2.3: the client must not use more than one authentication method per request,
        // so the secret goes in the Authorization header or the body, never both.
        if (!shouldUseBasicAuth) {
            append(OAuth2RequestParameters.ClientSecret, settings.clientSecret)
        }
        appendAll(grantParameters)
    }

    val request = HttpRequestBuilder()
    request.method = method
    request.url.takeFrom(settings.accessTokenUrl)
    when (method) {
        HttpMethod.Get -> request.url.parameters.appendAll(parameters)

        HttpMethod.Post -> if (settings.passParamsInURL) {
            request.url.parameters.appendAll(parameters)
        } else {
            request.setBody(TextContent(parameters.formUrlEncode(), ContentType.Application.FormUrlEncoded))
        }

        else -> throw UnsupportedOperationException("Method $method is not supported. Use GET or POST")
    }

    val acceptedContentTypes = listOf(ContentType.Application.FormUrlEncoded, ContentType.Application.Json)
    request.header(HttpHeaders.Accept, acceptedContentTypes.joinToString(","))
    if (shouldUseBasicAuth) {
        val credentials = "${settings.clientId}:${settings.clientSecret}".toByteArray(Charsets.ISO_8859_1)
        val authorization = HttpAuthHeader.Single(AuthScheme.Basic, Base64.encode(credentials))
        request.header(HttpHeaders.Authorization, authorization.render())
    }
    settings.accessTokenInterceptor(request)

    return request
}

private suspend fun HttpResponse.toTokenResponse(state: String?): OAuthAccessTokenResponse.OAuth2 {
    val tokenUrlPath = request.url.encodedPath
    if (status == HttpStatusCode.NotFound) {
        throw OAuth2TokenRequestFailedException(status, tokenUrlPath)
    }

    val body = bodyAsText()
    val contentType = headers[HttpHeaders.ContentType]?.let(ContentType::parse) ?: ContentType.Any
    val format = tokenResponseFormatOrNull(contentType, body)
    val parameters = when (format) {
        TokenResponseFormat.FormUrlEncoded -> body.parseUrlEncodedParameters()
        TokenResponseFormat.Json -> decodeJsonTokenResponse(body)
        null -> null
    }

    val errorCode = parameters?.get(OAuth2ResponseParameters.Error)
    if (errorCode != null) {
        throwOAuthError(errorCode, parameters)
    }
    if (!status.isSuccess()) {
        throw OAuth2TokenRequestFailedException(status, tokenUrlPath)
    }
    if (parameters == null) {
        throw OAuth2MalformedTokenResponseException(
            "OAuth2 access token response from $tokenUrlPath has unsupported Content-Type $contentType"
        )
    }

    val accessToken = parameters[OAuth2ResponseParameters.AccessToken] ?: throw OAuth2Exception.MissingAccessToken()
    val expiresInText = parameters[OAuth2ResponseParameters.ExpiresIn]
    val expiresIn = expiresInText?.toLongOrNull()
    if (expiresInText != null && expiresIn == null) {
        throw OAuth2MalformedTokenResponseException(
            "OAuth2 access token response from $tokenUrlPath has a non-numeric expires_in"
        )
    }
    return OAuthAccessTokenResponse.OAuth2(
        accessToken = accessToken,
        tokenType = parameters[OAuth2ResponseParameters.TokenType] ?: "",
        state = state,
        expiresIn = expiresIn ?: 0L,
        refreshToken = parameters[OAuth2ResponseParameters.RefreshToken],
        extraParameters = parameters
    )
}

private enum class TokenResponseFormat { Json, FormUrlEncoded }

private val FormUrlEncodedBody = Regex("([a-zA-Z\\d_-]+=[^=&]+&?)+")

private fun tokenResponseFormatOrNull(contentType: ContentType, body: String): TokenResponseFormat? {
    val trimmedBody = body.trim()
    return when {
        contentType.match(ContentType.Application.FormUrlEncoded) -> TokenResponseFormat.FormUrlEncoded

        contentType.match(ContentType.Application.Json) -> TokenResponseFormat.Json

        // Some servers respond with a wrong content type, so the format is guessed from the content.
        trimmedBody.startsWith("{") && trimmedBody.endsWith("}") -> TokenResponseFormat.Json

        FormUrlEncodedBody.matches(body) -> TokenResponseFormat.FormUrlEncoded

        else -> null
    }
}

private fun decodeJsonTokenResponse(body: String): Parameters {
    val json = Json.decodeFromString(JsonObject.serializer(), body)
    return Parameters.build {
        for ((key, element) in json) {
            if (element !is JsonPrimitive || element is JsonNull) continue
            append(key, element.content)
        }
    }
}

/**
 * Implements Resource Owner Password Credentials Grant.
 *
 * Takes [UserPasswordCredential] and validates it using OAuth2 sequence, provides [OAuthAccessTokenResponse.OAuth2] if succeeds.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.verifyWithOAuth2)
 *
 * @throws OAuth2Exception when the OAuth2 server rejects the credentials.
 */
public suspend fun verifyWithOAuth2(
    credential: UserPasswordCredential,
    client: HttpClient,
    settings: OAuthServerSettings.OAuth2ServerSettings
): OAuthAccessTokenResponse.OAuth2 {
    // The password grant has no state, so the nonce manager verifies an empty one.
    if (!settings.nonceManager.verifyNonce("")) {
        throw OAuth2Exception.InvalidNonce()
    }

    val grantParameters = Parameters.build {
        append(OAuth2RequestParameters.GrantType, OAuthGrantTypes.Password)
        append(OAuth2RequestParameters.UserName, credential.name)
        append(OAuth2RequestParameters.Password, credential.password)
    }

    return client.requestToken(
        settings = settings,
        method = HttpMethod.Post,
        shouldUseBasicAuth = true,
        grantParameters = grantParameters,
        state = null,
    )
}

/**
 * List of OAuth2 request parameters for both peers.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2RequestParameters)
 */

public object OAuth2RequestParameters {
    public const val ClientId: String = "client_id"
    public const val Scope: String = "scope"
    public const val ClientSecret: String = "client_secret"
    public const val GrantType: String = "grant_type"
    public const val Code: String = "code"
    public const val Error: String = "error"
    public const val ErrorDescription: String = "error_description"
    public const val State: String = "state"
    public const val RedirectUri: String = "redirect_uri"
    public const val ResponseType: String = "response_type"
    public const val UserName: String = "username"
    public const val Password: String = "password"
}

/**
 * List of OAuth2 server response parameters.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2ResponseParameters)
 */

public object OAuth2ResponseParameters {
    public const val AccessToken: String = "access_token"
    public const val TokenType: String = "token_type"
    public const val ExpiresIn: String = "expires_in"
    public const val RefreshToken: String = "refresh_token"
    public const val Error: String = "error"
    public const val ErrorDescription: String = "error_description"
}

private fun throwOAuthError(errorCode: String, parameters: Parameters): Nothing {
    val errorDescription = parameters["error_description"] ?: "OAuth2 Server responded with $errorCode"

    throw when (errorCode) {
        "invalid_grant" -> OAuth2Exception.InvalidGrant(errorDescription)
        else -> OAuth2Exception.UnknownException(errorDescription, errorCode)
    }
}

/**
 * Represents an error during communicating to OAuth2 server.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2Exception)
 *
 * @property errorCode OAuth2 server replied with
 */
public sealed class OAuth2Exception(message: String, public val errorCode: String?) : Exception(message) {
    /**
     * Thrown when OAuth2 server responds with the "invalid_grant" error.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2Exception.InvalidGrant)
     */
    public class InvalidGrant(message: String) : OAuth2Exception(message, "invalid_grant")

    /**
     * Thrown when a nonce verification failed.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2Exception.InvalidNonce)
     */
    public class InvalidNonce : OAuth2Exception("Nonce verification failed", null)

    /**
     * Thrown when an OAuth2 server responds with a successful HTTP status and expected content type that was successfully
     * decoded but the response doesn't contain a error code nor access token.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2Exception.MissingAccessToken)
     */
    public class MissingAccessToken : OAuth2Exception(
        "OAuth2 server response is OK neither error nor access token provided",
        null
    )

    /**
     * Thrown when an OAuth2 server responds with the "unsupported_grant_type" error.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2Exception.UnsupportedGrantType)
     *
     * @param grantType that was passed to the server
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    public class UnsupportedGrantType(public val grantType: String) :
        OAuth2Exception(
            "OAuth2 server doesn't support grant type $grantType",
            "unsupported_grant_type"
        ),
        CopyableThrowable<UnsupportedGrantType> {
        override fun createCopy(): UnsupportedGrantType = UnsupportedGrantType(grantType).also {
            it.initCauseBridge(this)
        }
    }

    /**
     * Thrown when an OAuth2 server responds with [errorCode].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2Exception.UnknownException)
     *
     * @param errorCode the OAuth2 server replied with
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    public class UnknownException(
        private val details: String,
        errorCode: String
    ) : OAuth2Exception("$details (error code = $errorCode)", errorCode), CopyableThrowable<UnknownException> {
        override fun createCopy(): UnknownException = UnknownException(details, errorCode!!).also {
            it.initCauseBridge(this)
        }
    }
}

/**
 * Thrown when the OAuth2 token endpoint responds with an unsuccessful status and no OAuth2 error code.
 */
internal class OAuth2TokenRequestFailedException(
    status: HttpStatusCode,
    tokenUrlPath: String,
) : Exception("OAuth2 access token request to $tokenUrlPath failed with status $status")

/**
 * Thrown when the OAuth2 token endpoint responds with a successful status and a body that is not a token response.
 */
internal class OAuth2MalformedTokenResponseException(message: String) : Exception(message)
