/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.saml.*
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.slf4j.Logger

/**
 * Handles the logout route of the application and the Single Logout endpoint that the identity provider
 * talks to. It exists only when logout is enabled.
 */
internal class SamlLogoutHandler(
    private val context: SamlContext,
    private val stateStore: SamlStateStore,
    private val sessions: SamlSessions,
    private val logger: Logger,
) {
    private val config = context.config
    private val processor = SamlLogoutProcessor(context)

    /**
     * Ends the login session and sends a LogoutRequest to the IdP.
     * Without a Single Logout endpoint at the IdP, the logout is local and completes right away.
     */
    context(ctx: RoutingContext)
    suspend fun startLogout(credential: SamlCredential) {
        sessions.end(ctx.call, credential)
        if (context.singleLogoutUrl == null) {
            return config.logoutSuccess(ctx)
        }
        val relayState = ctx.call.request.queryParameters["RelayState"]
        val request = context.buildLogoutRequest(
            nameId = credential.nameId,
            sessionIndex = credential.sessionIndex,
            relayState = context.validatedRelayState(relayState),
        )
        stateStore.writeLogoutRequest(ctx.call, request.messageId)
        // The logout route is a POST, so the browser must switch to GET for the redirect.
        ctx.send(request, postHandler = config.logoutRequestHandler, redirectStatus = HttpStatusCode.SeeOther)
    }

    context(ctx: RoutingContext)
    suspend fun handleSingleLogout() {
        val call = ctx.call
        val parameters = when (val method = call.request.httpMethod) {
            HttpMethod.Get -> call.request.queryParameters
            HttpMethod.Post -> call.receiveParameters()
            else -> error("Method $method not allowed for SLO")
        }
        val samlRequest = parameters["SAMLRequest"]
        val samlResponse = parameters["SAMLResponse"]

        when {
            samlRequest != null && samlResponse != null ->
                call.respond(HttpStatusCode.BadRequest, "Malformed SAML message")

            samlRequest != null -> {
                val message = inboundMessage(samlRequest, parameters)
                handleLogoutRequest(message, parameters)
            }

            samlResponse != null -> {
                val message = inboundMessage(samlResponse, parameters)
                handleLogoutResponse(message)
            }

            else -> call.respond(HttpStatusCode.BadRequest, "Missing SAMLRequest or SAMLResponse parameter")
        }
    }

    context(ctx: RoutingContext)
    private fun inboundMessage(encoded: String, parameters: Parameters): SamlInboundMessage {
        val request = ctx.call.request
        return SamlInboundMessage(
            encoded = encoded,
            binding = if (request.httpMethod == HttpMethod.Post) SamlBinding.HttpPost else SamlBinding.HttpRedirect,
            queryString = request.queryString(),
            signature = parameters["Signature"],
            signatureAlgorithm = parameters["SigAlg"],
        )
    }

    private fun expectedDestination(call: ApplicationCall): String? {
        if (!config.requireDestination) return null
        return context.serviceProvider.singleLogoutService.url(call)
    }

    context(ctx: RoutingContext)
    private suspend fun handleLogoutRequest(message: SamlInboundMessage, parameters: Parameters) {
        val expectedDestination = expectedDestination(ctx.call)
        val logoutRequest = try {
            processor.processRequest(message, expectedDestination)
        } catch (cause: SamlValidationException) {
            logger.debug("SAML LogoutRequest is rejected", cause)
            return fail("Invalid logout request")
        }

        sessions.endByIdentityProvider(ctx.call, logoutRequest)

        val relayState = parameters["RelayState"]
        val response = context.buildLogoutResponse(
            inResponseTo = logoutRequest.requestId,
            relayState = context.validatedRelayState(relayState),
        )
        ctx.send(response, postHandler = config.logoutResponseHandler)
    }

    context(ctx: RoutingContext)
    private suspend fun handleLogoutResponse(message: SamlInboundMessage) {
        val call = ctx.call
        val expectedRequestId = stateStore.read(call)?.logoutRequestId
        stateStore.clear(call)
        if (expectedRequestId == null) {
            return fail("No pending logout request")
        }

        val expectedDestination = expectedDestination(ctx.call)
        val result = try {
            processor.processResponse(message, expectedRequestId, expectedDestination)
        } catch (cause: SamlValidationException) {
            logger.debug("SAML LogoutResponse is rejected", cause)
            return fail("Invalid logout response")
        }

        if (!result.isSuccess) {
            return fail("IdP logout failed: ${result.statusMessage ?: result.statusCode}")
        }
        config.logoutSuccess(ctx)
    }

    context(ctx: RoutingContext)
    private suspend fun fail(message: String) {
        val failure = AuthenticationFailedCause.Error(message)
        ctx.call.authentication.processFailure(failure, config.logoutFailure)
    }
}
