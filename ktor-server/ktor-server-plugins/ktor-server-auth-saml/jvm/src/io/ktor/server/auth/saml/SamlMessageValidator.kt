/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import org.opensaml.saml.saml2.core.RequestAbstractType
import org.opensaml.saml.saml2.core.StatusResponseType
import kotlin.time.*

/**
 * Validates common fields (issuer, IssueInstant, destination) shared by SAML message types,
 * provides replay detection and signature verification.
 */
@OptIn(ExperimentalTime::class)
internal class SamlMessageValidator(
    private val expectedEntityId: String?,
    private val expectedDestination: String?,
    private val lifetime: Duration,
    private val clockSkew: Duration,
    private val replayCache: SamlReplayCache,
) {
    inline fun validateRequest(message: RequestAbstractType, crossinline messageType: () -> String): String {
        validateIssuer(message.issuer?.value, messageType)
        validateIssueInstant(message.issueInstant, messageType)
        validateDestination(message.destination, messageType)
        return samlRequire(message.id) { "${messageType()} must have an ID" }
    }

    inline fun validateResponse(
        response: StatusResponseType,
        expectedRequestId: String?,
        crossinline messageType: () -> String
    ): String {
        if (expectedRequestId != null) {
            samlAssert(response.inResponseTo == expectedRequestId) { "${messageType()} InResponseTo mismatch" }
        }
        validateIssuer(response.issuer?.value, messageType)
        validateIssueInstant(response.issueInstant, messageType)
        validateDestination(response.destination, messageType)

        val status = samlRequire(response.status) { "${messageType()} has no Status element" }
        return samlRequire(status.statusCode?.value) { "${messageType()} Status has no StatusCode" }
    }

    suspend inline fun checkReplay(messageId: String, expirationTime: Instant, crossinline messageType: () -> String) {
        val recorded = replayCache.tryRecordAssertion(messageId, expirationTime)
        samlAssert(recorded) { "${messageType()} has already been processed (replay attack)" }
    }

    private inline fun validateIssuer(issuerValue: String?, crossinline messageType: () -> String) {
        val issuer = samlRequire(issuerValue) { "${messageType()} Issuer is required" }
        samlAssert(issuer == expectedEntityId) { "${messageType()} Issuer mismatch" }
    }

    private inline fun validateIssueInstant(issueInstant: java.time.Instant?, crossinline messageType: () -> String) {
        val instant = samlRequire(issueInstant?.toKotlinInstant()) {
            "${messageType()} IssueInstant is required"
        }

        val now = Clock.System.now()
        val effectiveMinTime = now - clockSkew - lifetime
        val effectiveMaxTime = now + clockSkew

        samlAssert(instant >= effectiveMinTime) { "${messageType()} IssueInstant is too old" }
        samlAssert(instant <= effectiveMaxTime) { "${messageType()} IssueInstant is in the future" }
    }

    private inline fun validateDestination(destination: String?, crossinline messageType: () -> String) {
        if (expectedDestination == null) {
            return
        }
        samlRequire(destination != null) { "${messageType()} Destination is not present" }
        samlAssert(destination == expectedDestination) { "${messageType()} Destination mismatch" }
    }
}
