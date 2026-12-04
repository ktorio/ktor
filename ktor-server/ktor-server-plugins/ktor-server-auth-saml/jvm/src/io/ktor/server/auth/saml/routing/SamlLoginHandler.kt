/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.server.auth.*
import io.ktor.server.auth.saml.*
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import org.slf4j.Logger

internal sealed interface SamlAcsOutcome {
    /** The response validated successfully and produced a [credential]; [relayState] is the raw, unvalidated value. */
    class Success(val credential: SamlCredential, val relayState: String?) : SamlAcsOutcome

    /** The request carried no `SAMLResponse` parameter. */
    data object Missing : SamlAcsOutcome

    /** The response was present but rejected during validation or by the IdP-initiated-SSO policy. */
    class Rejected(val cause: AuthenticationFailedCause.Error) : SamlAcsOutcome
}

/**
 * Handles the login endpoints of one identity provider: the login route and the assertion consumer service.
 *
 * @property stateStore keeps the identifier of the pending request in an encrypted cookie, so a response is accepted
 * only from the browser that the request was sent with.
 */
internal class SamlLoginHandler(
    private val context: SamlContext,
    private val stateStore: SamlStateStore,
    private val logger: Logger,
) {
    private val config = context.config
    private val responseProcessor = SamlResponseProcessor(context)

    /** Starts SP-initiated login by sending an AuthnRequest to the IdP. */
    context(ctx: RoutingContext)
    suspend fun startLogin() {
        val request = context.buildAuthenticationRequest(
            assertionConsumerServiceUrl = context.serviceProvider.assertionConsumerService.url(),
            relayState = ctx.call.request.queryParameters["RelayState"],
        )
        stateStore.writeAuthenticationRequest(ctx.call, request.messageId)
        request.send(postHandler = config.authenticationRequestHandler)
    }

    /**
     * Validates the response posted to the assertion consumer service against the pending AuthnRequest.
     * It does not respond.
     */
    context(ctx: RoutingContext)
    suspend fun processAssertionConsumerService(): SamlAcsOutcome {
        val call = ctx.call
        val parameters = call.receiveParameters()
        val samlResponse = parameters["SAMLResponse"] ?: return SamlAcsOutcome.Missing
        val relayState = parameters["RelayState"]
        val expectedRequestId = stateStore.read(call)?.authenticationRequestId
        val assertionConsumerServiceUrl = context.serviceProvider.assertionConsumerService.url()

        val credential = try {
            responseProcessor.processResponse(samlResponse, expectedRequestId, assertionConsumerServiceUrl)
        } catch (cause: SamlValidationException) {
            // Without the state cookie, the response of a login started here fails validation for that reason.
            val hint = if (noPendingLogin(expectedRequestId)) ". $NoPendingLoginMessage" else ""
            logger.warnRejected("SAML response", cause, hint)
            return SamlAcsOutcome.Rejected(AuthenticationFailedCause.Error(cause.message + hint))
        }

        if (noPendingLogin(expectedRequestId)) {
            return SamlAcsOutcome.Rejected(AuthenticationFailedCause.Error(NoPendingLoginMessage))
        }
        if (expectedRequestId != null) {
            // The pending request is used up: the same response cannot complete another login.
            stateStore.clear(call)
        }
        return SamlAcsOutcome.Success(credential, relayState)
    }

    /** Responds to a failed login: the configured handler first, then `401 Unauthorized` if it did not respond. */
    context(ctx: RoutingContext)
    suspend fun fail(cause: AuthenticationFailedCause) {
        ctx.call.authentication.processFailure(cause, config.authenticationFailure)
    }

    /**
     * Where to send the user after login when the application has no handler of its own.
     *
     * `RelayState` can be chosen by whoever links to the login route, so a URL of another origin is followed
     * only when the application configured its own validator.
     */
    fun defaultRedirectTarget(relayState: String?): String {
        val target = context.validatedRelayState(relayState) ?: return context.homePath
        val isLocalPath = target.startsWith("/")
        val isExplicitlyAllowed = config.relayStateValidator !== RelayStateValidator.Default
        return if (isLocalPath || isExplicitlyAllowed) target else context.homePath
    }

    /** The login was started at the IdP, or started here and the state cookie expired or was not sent. */
    private fun noPendingLogin(expectedRequestId: String?): Boolean =
        expectedRequestId == null && !config.allowIdentityProviderInitiatedSingleSignOn
}

private const val NoPendingLoginMessage =
    "No pending login request: the login state is missing or expired, and IdP-initiated SSO is not allowed"
