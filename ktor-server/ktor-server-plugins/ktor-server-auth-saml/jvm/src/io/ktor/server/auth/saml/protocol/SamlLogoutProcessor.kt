/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import io.ktor.server.auth.saml.*
import org.opensaml.saml.common.SignableSAMLObject
import org.opensaml.saml.saml2.core.LogoutRequest
import org.opensaml.saml.saml2.core.LogoutResponse
import org.opensaml.saml.saml2.core.StatusCode
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/** A validated LogoutRequest: its ID and the session it asks to end. */
internal class LogoutRequestResult(
    val requestId: String,
    val nameId: String,
    val sessionIndexes: List<String>,
)

/** The status of a validated LogoutResponse. */
internal class LogoutResult(
    val statusCode: String,
    val statusMessage: String?,
) {
    val isSuccess: Boolean get() = statusCode == StatusCode.SUCCESS
}

/**
 * Maximum acceptable age for LogoutRequest/LogoutResponse IssueInstant.
 */
private val LOGOUT_MESSAGE_LIFETIME = 5.minutes

/**
 * Validates LogoutRequest and LogoutResponse messages of the identity provider: issuer, issue instant,
 * destination, signature, and replay.
 */
internal class SamlLogoutProcessor(private val context: SamlContext) {
    private val clockSkew = context.config.clockSkew
    private val requireSigned = checkNotNull(context.serviceProvider.singleLogout).requireSigned

    private val messageValidator = SamlMessageValidator(context, LOGOUT_MESSAGE_LIFETIME)

    /**
     * @param expectedDestination the URL the request must name in `Destination`, or `null` to not check it.
     * @throws SamlValidationException if the request is malformed or invalid
     */
    suspend fun processRequest(message: SamlInboundMessage, expectedDestination: String?): LogoutRequestResult {
        val logoutRequest = message.parse<LogoutRequest>()
        val requestId = messageValidator.validateRequest(logoutRequest, expectedDestination, "LogoutRequest")
        verifySignature(logoutRequest, message)

        // The ID is recorded only after the signature is verified, so a forged request cannot use up the ID
        // of a genuine one.
        val expirationTime = Clock.System.now() + LOGOUT_MESSAGE_LIFETIME + clockSkew
        messageValidator.checkReplay(requestId, expirationTime, "LogoutRequest")

        val nameId = samlRequire(logoutRequest.nameID?.value) { "LogoutRequest must contain a NameID" }
        val sessionIndexes = logoutRequest.sessionIndexes.mapNotNull { it.value }
        return LogoutRequestResult(requestId, nameId, sessionIndexes)
    }

    /**
     * @param expectedRequestId the ID of the LogoutRequest that this response must answer.
     * @param expectedDestination the URL the response must name in `Destination`, or `null` to not check it.
     * @throws SamlValidationException if the response is malformed or invalid
     */
    suspend fun processResponse(
        message: SamlInboundMessage,
        expectedRequestId: String?,
        expectedDestination: String?,
    ): LogoutResult {
        val logoutResponse = message.parse<LogoutResponse>()
        verifySignature(logoutResponse, message)

        val statusCode = messageValidator
            .validateResponse(logoutResponse, expectedRequestId, expectedDestination, "LogoutResponse")
        return LogoutResult(statusCode, statusMessage = logoutResponse.status?.statusMessage?.value)
    }

    private suspend fun verifySignature(signedObject: SignableSAMLObject, message: SamlInboundMessage) {
        if (!requireSigned) return
        context.withSignatureVerifier { verifier -> verifier.verify(signedObject, message) }
    }
}
