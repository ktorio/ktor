/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.server.auth

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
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
import kotlinx.io.*
import kotlinx.serialization.*
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

private const val RequestUriParameter = "request_uri"
private val RequestUriScheme = Regex("[A-Za-z][A-Za-z0-9+.-]*")
private val InvalidRequestUriPart = Regex("""[^A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]|%(?![A-Fa-f0-9]{2})""")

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

internal fun ApplicationCall.oauth2AuthorizeUrl(
    settings: OAuthServerSettings.OAuth2ServerSettings,
    callbackRedirectUrl: String,
    state: String,
    url: URLBuilder = URLBuilder(settings.authorizeUrl)
): URLBuilder {
    url.parameters.apply {
        append(OAuth2RequestParameters.ClientId, settings.clientId)
        append(OAuth2RequestParameters.RedirectUri, callbackRedirectUrl)
        if (settings.defaultScopes.isNotEmpty()) {
            append(OAuth2RequestParameters.Scope, settings.defaultScopes.joinToString(" "))
        }
        append(OAuth2RequestParameters.State, state)
        append(OAuth2RequestParameters.ResponseType, "code")
        settings.extraAuthParameters.forEach { (key, value) -> append(key, value) }
    }
    settings.authorizeUrlInterceptor(url, request)
    return url
}

internal suspend fun ApplicationCall.oauth2PushedAuthorizationUrl(
    client: HttpClient,
    settings: OAuthServerSettings.OAuth2ServerSettings,
    parUrl: String,
    callbackRedirectUrl: String,
    state: String
): Result<URLBuilder> {
    val url = URLBuilder(settings.authorizeUrl)
    val endpointQuery = url.encodedParameters
    url.encodedParameters = ParametersBuilder()
    oauth2AuthorizeUrl(settings, callbackRedirectUrl, state, url)

    val request = buildOAuth2PushedAuthorizationRequest(parUrl, settings, url.parameters.build())
    val requestUri = try {
        readPushedAuthorizationRequestUri(client.request(request))
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Throwable) {
        currentCoroutineContext().ensureActive()
        return Result.failure(cause)
    }

    url.encodedParameters = endpointQuery
    url.parameters[OAuth2RequestParameters.ClientId] = settings.clientId
    url.parameters[RequestUriParameter] = requestUri
    return Result.success(url)
}

private fun buildOAuth2PushedAuthorizationRequest(
    parUrl: String,
    settings: OAuthServerSettings.OAuth2ServerSettings,
    authorizationParameters: Parameters
): HttpRequestBuilder {
    require(RequestUriParameter !in authorizationParameters) {
        "A pushed authorization request must not contain request_uri"
    }
    require(authorizationParameters.getAll(OAuth2RequestParameters.ClientId) == listOf(settings.clientId)) {
        "A pushed authorization request must contain exactly the configured client_id"
    }

    require(OAuth2RequestParameters.ClientSecret !in authorizationParameters) {
        "Set the pushed authorization request client_secret through OAuth2ServerSettings.clientSecret"
    }
    if (settings.accessTokenRequiresBasicAuth || settings.clientSecret.isNotEmpty()) {
        require("client_assertion" !in authorizationParameters && "client_assertion_type" !in authorizationParameters) {
            "A pushed authorization request must use one client authentication method"
        }
    }

    return HttpRequestBuilder().apply {
        method = HttpMethod.Post
        url.takeFrom(parUrl)
        expectSuccess = false
        accept(ContentType.Application.Json)
        val parameters = ParametersBuilder().apply { appendAll(authorizationParameters) }
        if (settings.accessTokenRequiresBasicAuth) {
            oauth2BasicAuth(settings.clientId, settings.clientSecret)
        } else if (settings.clientSecret.isNotEmpty()) {
            parameters.append(OAuth2RequestParameters.ClientSecret, settings.clientSecret)
        }
        setBody(FormDataContent(parameters.build()))
    }
}

private suspend fun readPushedAuthorizationRequestUri(response: HttpResponse): String {
    if (response.contentType()?.match(ContentType.Application.Json) != true) {
        throw IOException("PAR endpoint returned HTTP ${response.status} with a non-JSON response")
    }
    val content = try {
        Json.decodeFromString<JsonObject>(response.bodyAsText())
    } catch (cause: SerializationException) {
        throw IOException("PAR endpoint returned HTTP ${response.status} with an invalid JSON response", cause)
    }

    fun stringField(name: String): String? =
        (content[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    stringField(OAuth2ResponseParameters.Error)?.let { code ->
        throwOAuthError(code, stringField(OAuth2ResponseParameters.ErrorDescription))
    }
    if (response.status != HttpStatusCode.Created) {
        throw IOException("Expected 201 Created from the PAR endpoint, got ${response.status}")
    }

    val requestUri = stringField(RequestUriParameter)
    if (requestUri == null || !requestUri.isAbsoluteRequestUri()) {
        throw IOException("PAR response must contain an absolute request_uri")
    }
    val expiresIn = (content[OAuth2ResponseParameters.ExpiresIn] as? JsonPrimitive)
        ?.takeUnless { it.isString }?.longOrNull
    if (expiresIn == null || expiresIn <= 0) {
        throw IOException("PAR response expires_in must be a positive integer number of seconds")
    }
    return requestUri
}

private fun String.isAbsoluteRequestUri(): Boolean {
    val schemeEnd = indexOf(':')
    return schemeEnd in 1 until lastIndex &&
        RequestUriScheme.matches(substring(0, schemeEnd)) &&
        !InvalidRequestUriPart.containsMatchIn(this)
}

private fun HttpRequestBuilder.oauth2BasicAuth(clientId: String, clientSecret: String) {
    basicAuth(clientId.encodeURLParameter(spaceToPlus = true), clientSecret.encodeURLParameter(spaceToPlus = true))
}

internal suspend fun ApplicationCall.oauth2RequestAccessToken(
    client: HttpClient,
    settings: OAuthServerSettings.OAuth2ServerSettings,
    usedRedirectUrl: String,
    callbackResponse: OAuthCallback.TokenSingle,
    configure: (HttpRequestBuilder.() -> Unit)? = null
): OAuthAccessTokenResponse.OAuth2 {
    if (!settings.verifyState(this, callbackResponse.state)) {
        throw OAuth2Exception.InvalidNonce()
    }

    val interceptor: HttpRequestBuilder.() -> Unit = when (configure) {
        null -> settings.accessTokenInterceptor

        else -> fun HttpRequestBuilder.() {
            settings.accessTokenInterceptor(this)
            configure()
        }
    }
    val tokenParameters = settings.extraTokenParameters + settings.extraTokenParametersProvider(this, callbackResponse)

    return oauth2RequestAccessToken(
        client = client,
        method = settings.requestMethod,
        usedRedirectUrl = usedRedirectUrl,
        baseUrl = settings.accessTokenUrl,
        clientId = settings.clientId,
        clientSecret = settings.clientSecret,
        state = callbackResponse.state,
        code = callbackResponse.token,
        extraParameters = tokenParameters,
        configure = interceptor,
        useBasicAuth = settings.accessTokenRequiresBasicAuth,
        encodeBasicAuthCredentials = settings.pushedAuthorizationRequestUrl != null,
        passParamsInURL = settings.passParamsInURL
    )
}

private suspend fun oauth2RequestAccessToken(
    client: HttpClient,
    method: HttpMethod,
    usedRedirectUrl: String?,
    baseUrl: String,
    clientId: String,
    clientSecret: String,
    state: String?,
    code: String?,
    extraParameters: List<Pair<String, String>> = emptyList(),
    configure: HttpRequestBuilder.() -> Unit = {},
    useBasicAuth: Boolean = false,
    encodeBasicAuthCredentials: Boolean = false,
    passParamsInURL: Boolean = false,
    grantType: String = OAuthGrantTypes.AuthorizationCode
): OAuthAccessTokenResponse.OAuth2 {
    val request = HttpRequestBuilder()
    request.url.takeFrom(baseUrl)

    val urlParameters = ParametersBuilder().apply {
        append(OAuth2RequestParameters.ClientId, clientId)
        // RFC 6749 2.3: the client must not use more than one authentication method per request,
        // so the secret goes in the Authorization header or the body, never both.
        if (!useBasicAuth) {
            append(OAuth2RequestParameters.ClientSecret, clientSecret)
        }
        append(OAuth2RequestParameters.GrantType, grantType)
        if (state != null) {
            append(OAuth2RequestParameters.State, state)
        }
        if (code != null) {
            append(OAuth2RequestParameters.Code, code)
        }
        if (usedRedirectUrl != null) {
            append(OAuth2RequestParameters.RedirectUri, usedRedirectUrl)
        }
        extraParameters.forEach { (k, v) -> append(k, v) }
    }.build()

    when (method) {
        HttpMethod.Get -> request.url.parameters.appendAll(urlParameters)

        HttpMethod.Post -> {
            if (passParamsInURL) {
                request.url.parameters.appendAll(urlParameters)
            } else {
                request.setBody(
                    TextContent(
                        urlParameters.formUrlEncode(),
                        ContentType.Application.FormUrlEncoded
                    )
                )
            }
        }

        else -> throw UnsupportedOperationException("Method $method is not supported. Use GET or POST")
    }

    request.apply {
        this.method = method
        header(
            HttpHeaders.Accept,
            listOf(ContentType.Application.FormUrlEncoded, ContentType.Application.Json).joinToString(",")
        )
        if (useBasicAuth && encodeBasicAuthCredentials) {
            oauth2BasicAuth(clientId, clientSecret)
        } else if (useBasicAuth) {
            header(
                HttpHeaders.Authorization,
                HttpAuthHeader.Single(
                    AuthScheme.Basic,
                    Base64.encode("$clientId:$clientSecret".toByteArray(Charsets.ISO_8859_1))
                ).render()
            )
        }

        configure()
    }

    val response = client.request(request)

    val body = response.bodyAsText()

    val (contentType, content) = try {
        if (response.status == HttpStatusCode.NotFound) {
            throw IOException("Access token query failed with http status 404 for the page $baseUrl")
        }
        val contentType = response.headers[HttpHeaders.ContentType]?.let { ContentType.parse(it) } ?: ContentType.Any

        Pair(contentType, body)
    } catch (ioe: IOException) {
        throw ioe
    } catch (cause: Throwable) {
        throw IOException("Failed to acquire request token due to wrong content: $body", cause)
    }

    val contentDecodeResult = Result.runCatching { decodeContent(content, contentType) }
    val errorCode = contentDecodeResult.map { it[OAuth2ResponseParameters.Error] }

    // try error code first
    errorCode.getOrNull()?.let {
        throwOAuthError(it, contentDecodeResult.getOrThrow()[OAuth2ResponseParameters.ErrorDescription])
    }

    // ensure status code is successful
    if (!response.status.isSuccess()) {
        throw IOException(
            "Access token query failed with http status ${response.status} for the page $baseUrl"
        )
    }

    // will fail if content decode failed but status is OK
    val contentDecoded = contentDecodeResult.getOrThrow()

    // finally, extract access token
    return OAuthAccessTokenResponse.OAuth2(
        accessToken = contentDecoded[OAuth2ResponseParameters.AccessToken]
            ?: throw OAuth2Exception.MissingAccessToken(),
        tokenType = contentDecoded[OAuth2ResponseParameters.TokenType] ?: "",
        state = state,
        expiresIn = contentDecoded[OAuth2ResponseParameters.ExpiresIn]?.toLong() ?: 0L,
        refreshToken = contentDecoded[OAuth2ResponseParameters.RefreshToken],
        extraParameters = contentDecoded
    )
}

private fun decodeContent(content: String, contentType: ContentType): Parameters = when {
    contentType.match(ContentType.Application.FormUrlEncoded) -> content.parseUrlEncodedParameters()

    contentType.match(ContentType.Application.Json) -> Parameters.build {
        Json.decodeFromString(JsonObject.serializer(), content).forEach { (key, element) ->
            (element as? JsonPrimitive)?.content?.let { append(key, it) }
        }
    }

    else -> {
        // some servers may respond with a wrong content type, so we have to try to guess
        when {
            content.startsWith("{") && content.trim().endsWith("}") -> decodeContent(
                content.trim(),
                ContentType.Application.Json
            )

            content.matches("([a-zA-Z\\d_-]+=[^=&]+&?)+".toRegex()) -> decodeContent(
                content,
                ContentType.Application.FormUrlEncoded
            )

            else -> throw IOException("unsupported content type $contentType")
        }
    }
}

/**
 * Implements Resource Owner Password Credentials Grant.
 *
 * Takes [UserPasswordCredential] and validates it using OAuth2 sequence, provides [OAuthAccessTokenResponse.OAuth2] if succeeds.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.verifyWithOAuth2)
 */
public suspend fun verifyWithOAuth2(
    credential: UserPasswordCredential,
    client: HttpClient,
    settings: OAuthServerSettings.OAuth2ServerSettings
): OAuthAccessTokenResponse.OAuth2 {
    val nonce = "" // because state is null
    if (!settings.nonceManager.verifyNonce(nonce)) {
        throw OAuth2Exception.InvalidNonce()
    }
    return oauth2RequestAccessToken(
        client = client,
        method = HttpMethod.Post,
        usedRedirectUrl = null,
        baseUrl = settings.accessTokenUrl,
        clientId = settings.clientId,
        clientSecret = settings.clientSecret,
        code = null,
        state = null,
        configure = settings.accessTokenInterceptor,
        extraParameters = listOf(
            OAuth2RequestParameters.UserName to credential.name,
            OAuth2RequestParameters.Password to credential.password
        ),
        useBasicAuth = true,
        passParamsInURL = settings.passParamsInURL,
        grantType = OAuthGrantTypes.Password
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

private fun throwOAuthError(errorCode: String, description: String?): Nothing {
    val errorDescription = description ?: "OAuth2 Server responded with $errorCode"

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
