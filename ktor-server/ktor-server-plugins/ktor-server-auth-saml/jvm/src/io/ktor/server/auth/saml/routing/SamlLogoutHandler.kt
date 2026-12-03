/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.auth.saml.*
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import org.slf4j.Logger

/**
 * Handles the logout route of the application and the Single Logout endpoint that the identity provider
 * talks to. It exists only when logout is enabled.
 */
internal class SamlLogoutHandler(
    private val context: SamlContext,
    private val stateStore: SamlStateStore,
    private val sessionName: String,
    private val sessionIndex: SamlSessionIndex,
    private val logger: Logger,
) {
    private val config = context.config
    private val processor = SamlLogoutProcessor(context)

    /**
     * Sends a LogoutRequest to the IdP; the login session is already cleared.
     * Without a Single Logout endpoint at the IdP, the logout is local and completes right away.
     */
    context(ctx: RoutingContext)
    suspend fun startLogout(credential: SamlCredential) {
        credential.sessionIndex?.let { sessionIndex.forget(credential.nameId, it) }
        if (context.singleLogoutUrl == null) {
            return config.logoutSuccess(ctx)
        }
        val request = context.buildLogoutRequest(
            nameId = credential.nameId,
            sessionIndex = credential.sessionIndex,
            relayState = context.validatedRelayState(ctx.call.request.queryParameters["RelayState"]),
        )
        stateStore.writeLogoutRequest(ctx.call, request.messageId)
        // The logout route is a POST, so the browser must switch to GET for the redirect.
        request.send(postHandler = config.logoutRequestHandler, redirectStatus = HttpStatusCode.SeeOther)
    }

    /** Dispatches an inbound Single Logout message (IdP LogoutRequest or LogoutResponse) at the SLO endpoint. */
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

            samlRequest != null -> handleLogoutRequest(inboundMessage(samlRequest, parameters), parameters)

            samlResponse != null -> handleLogoutResponse(inboundMessage(samlResponse, parameters))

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

    /** The URL that logout messages must name in `Destination`, or `null` when the attribute is not required. */
    context(ctx: RoutingContext)
    private fun expectedDestination(): String? {
        if (!config.requireDestination) return null
        return context.serviceProvider.singleLogoutService.url()
    }

    /** Handles a logout started at the identity provider. */
    context(ctx: RoutingContext)
    private suspend fun handleLogoutRequest(message: SamlInboundMessage, parameters: Parameters) {
        val logoutRequest = try {
            processor.processRequest(message, expectedDestination())
        } catch (cause: SamlValidationException) {
            logger.warnRejected("SAML LogoutRequest", cause)
            return ctx.call.respond(HttpStatusCode.BadRequest, "Invalid logout request")
        }

        // The sessions are ended in the storage, because the request may not carry the session cookie.
        sessionIndex.endSessions(logoutRequest.nameId, logoutRequest.sessionIndexes)
        clearSessionOf(logoutRequest)

        val response = context.buildLogoutResponse(
            inResponseTo = logoutRequest.requestId,
            relayState = context.validatedRelayState(parameters["RelayState"]),
        )
        response.send(postHandler = config.logoutResponseHandler)
    }

    /** Clears the session cookie of the browser that delivered the LogoutRequest when it belongs to its user. */
    context(ctx: RoutingContext)
    private fun clearSessionOf(logoutRequest: LogoutRequestResult) {
        val current = ctx.call.sessions.get(sessionName) as? SamlCredential ?: return
        val sameSession = logoutRequest.sessionIndexes.isEmpty() ||
            current.sessionIndex == null ||
            current.sessionIndex in logoutRequest.sessionIndexes
        if (current.nameId == logoutRequest.nameId && sameSession) {
            ctx.call.sessions.clear(sessionName)
        }
    }

    /** Completes a logout started by this application. */
    context(ctx: RoutingContext)
    private suspend fun handleLogoutResponse(message: SamlInboundMessage) {
        val call = ctx.call
        val expectedRequestId = stateStore.read(call)?.logoutRequestId
        stateStore.clear(call)
        if (expectedRequestId == null) {
            return fail("No pending logout request")
        }

        val result = try {
            processor.processResponse(message, expectedRequestId, expectedDestination())
        } catch (cause: SamlValidationException) {
            logger.warnRejected("SAML LogoutResponse", cause)
            return fail("Invalid logout response")
        }

        if (!result.isSuccess) {
            return fail("IdP logout failed: ${result.statusMessage ?: result.statusCode}")
        }
        config.logoutSuccess(ctx)
    }

    context(ctx: RoutingContext)
    private suspend fun fail(message: String) {
        ctx.call.authentication.processFailure(AuthenticationFailedCause.Error(message), config.logoutFailure)
    }
}
