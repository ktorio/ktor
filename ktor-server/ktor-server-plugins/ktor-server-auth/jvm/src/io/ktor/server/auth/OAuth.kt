/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth

import io.ktor.server.application.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.IOException

context(context: AuthenticationContext, settings: OAuthServerSettings.OAuth1aServerSettings)
internal actual suspend fun OAuthAuthenticationProvider.authenticateOAuth1a() {
    val call = context.call

    val token = call.oauth1aHandleCallback()
    val cause = when {
        token == null -> AuthenticationFailedCause.NoCredentials
        else -> requestAccessTokenOrError(token)
    } ?: return

    if (cause is AuthenticationFailedCause.Error) {
        runFallback(call, cause)
        return
    }

    context.challenge(OAuthKey, cause) { challenge, challengeCall ->
        try {
            val callbackUrl = challengeCall.urlProvider(settings)
            val requestToken = simpleOAuth1aStep1(client, settings, callbackUrl)
            challengeCall.redirectAuthenticateOAuth1a(settings, requestToken)
            challenge.complete()
        } catch (cause: IOException) {
            currentCoroutineContext().ensureActive()
            runFallback(challengeCall, AuthenticationFailedCause.Error(cause.message ?: "IOException"))
        } catch (cause: OAuth1aRequestException) {
            runFallback(challengeCall, AuthenticationFailedCause.Error(cause.message.orEmpty()))
        }
    }
}

context(context: AuthenticationContext)
private suspend fun OAuthAuthenticationProvider.runFallback(
    call: ApplicationCall,
    cause: AuthenticationFailedCause.Error
) {
    fallback.invoke(call, cause)
    context.error(OAuthKey, cause)
}

context(context: AuthenticationContext, settings: OAuthServerSettings.OAuth1aServerSettings)
private suspend fun OAuthAuthenticationProvider.requestAccessTokenOrError(
    token: OAuthCallback.TokenPair
): AuthenticationFailedCause? {
    val accessToken = try {
        requestOAuth1aAccessToken(client, settings, token)
    } catch (_: OAuth1aException.MissingTokenException) {
        return AuthenticationFailedCause.InvalidCredentials
    } catch (cause: Throwable) {
        currentCoroutineContext().ensureActive()
        return AuthenticationFailedCause.Error("OAuth1a failed to get OAuth1 access token due to $cause")
    }
    context.principal(name, accessToken)
    return null
}

internal fun String.appendUrlParameters(parameters: String): String {
    val separator = when {
        parameters.isEmpty() -> ""
        endsWith("?") -> ""
        "?" in this -> "&"
        else -> "?"
    }
    return "$this$separator$parameters"
}
