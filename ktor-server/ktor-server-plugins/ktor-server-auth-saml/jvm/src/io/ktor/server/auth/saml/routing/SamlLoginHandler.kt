/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.server.auth.*
import io.ktor.server.auth.saml.*
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.slf4j.Logger

/**
 * Handles the login endpoints of one identity provider: the login route and the assertion consumer service.
 */
internal class SamlLoginHandler(
    private val context: SamlContext,
    private val stateStore: SamlStateStore,
    private val sessions: SamlSessions?,
    private val logger: Logger,
) {
    private val config = context.config
    private val responseProcessor = SamlResponseProcessor(context)
    private val asc = context.serviceProvider.assertionConsumerService

    context(ctx: RoutingContext)
    suspend fun startLogin() {
        val assertionConsumerServiceUrl = asc.url(ctx.call)
        val relayState = ctx.call.request.queryParameters["RelayState"]
        val request = context.buildAuthenticationRequest(assertionConsumerServiceUrl, relayState)
        stateStore.writeAuthenticationRequest(ctx.call, request.messageId)
        ctx.send(request, postHandler = config.authenticationRequestHandler)
    }

    context(ctx: RoutingContext)
    suspend fun handleAssertionConsumerService() {
        val call = ctx.call
        val parameters = call.receiveParameters()
        val response = parameters["SAMLResponse"]
            ?: return fail(AuthenticationFailedCause.NoCredentials)
        val relayState = parameters["RelayState"]
        val expectedRequestId = stateStore.readRequestId(call, SamlPendingRequest.Login)
        if (noPendingLogin(expectedRequestId)) {
            val message =
                "No pending login request: the login state is missing or expired, and IdP-initiated SSO is not allowed"
            return fail(cause = AuthenticationFailedCause.Error(message))
        }

        val credential = try {
            val assertionConsumerServiceUrl = asc.url(ctx.call)
            responseProcessor.processResponse(response, expectedRequestId, assertionConsumerServiceUrl)
        } catch (cause: SamlValidationException) {
            logger.debug("SAML response rejected", cause)
            return fail(cause = AuthenticationFailedCause.Error(cause.message ?: "Invalid SAML response"))
        }

        if (expectedRequestId != null) {
            stateStore.clear(call) // the same response cannot complete another login
        }
        complete(credential, relayState)
    }

    context(ctx: RoutingContext)
    private suspend fun complete(credential: SamlCredential, relayState: String?) {
        sessions?.start(ctx.call, credential)
        val onAuthenticated = config.onAuthenticated
        if (onAuthenticated == null) {
            val url = defaultRedirectTarget(relayState)
            return ctx.call.respondRedirect(url)
        }
        return onAuthenticated(ctx, credential)
    }

    context(ctx: RoutingContext)
    private suspend fun fail(cause: AuthenticationFailedCause) {
        ctx.call.authentication.processFailure(cause, config.authenticationFailure)
    }

    private fun defaultRedirectTarget(relayState: String?): String {
        val target = relayState
            ?.takeIf { it.isNotBlank() && config.relayStateValidator.validate(it) }
            ?: return context.homePath
        val isLocalPath = target.startsWith("/")
        val isExplicitlyAllowed = config.relayStateValidator !== RelayStateValidator.Default
        return if (isLocalPath || isExplicitlyAllowed) target else context.homePath
    }

    private fun noPendingLogin(expectedRequestId: String?): Boolean =
        expectedRequestId == null && !config.allowIdentityProviderInitiatedSingleSignOn
}
