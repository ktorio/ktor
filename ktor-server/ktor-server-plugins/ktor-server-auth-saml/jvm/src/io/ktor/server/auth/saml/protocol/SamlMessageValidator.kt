/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.protocol

import io.ktor.server.auth.saml.*
import org.opensaml.saml.saml2.core.RequestAbstractType
import org.opensaml.saml.saml2.core.StatusResponseType
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/** Validates the fields that all SAML messages share (issuer, issue instant, destination) and detects replays. */
internal class SamlMessageValidator(private val context: SamlContext, private val lifetime: Duration) {
    private val clockSkew = context.config.clockSkew

    fun validateRequest(
        message: RequestAbstractType,
        expectedDestination: String?,
        messageType: String
    ): String {
        validateIssuer(message.issuer?.value, messageType)
        validateIssueInstant(message.issueInstant, messageType)
        validateDestination(message.destination, expectedDestination, messageType)
        return samlRequire(message.id) { "$messageType must have an ID" }
    }

    fun validateResponse(
        response: StatusResponseType,
        expectedRequestId: String?,
        expectedDestination: String?,
        messageType: String
    ): String {
        if (expectedRequestId != null) {
            samlAssert(response.inResponseTo == expectedRequestId) { "$messageType InResponseTo mismatch" }
        }
        validateIssuer(response.issuer?.value, messageType)
        validateIssueInstant(response.issueInstant, messageType)
        validateDestination(response.destination, expectedDestination, messageType)

        val status = samlRequire(response.status) { "$messageType has no Status element" }
        return samlRequire(status.statusCode?.value) { "$messageType Status has no StatusCode" }
    }

    suspend fun checkReplay(messageId: String, expirationTime: Instant, messageType: String) {
        when (context.replayCache.recordAssertion(messageId, expirationTime)) {
            SamlReplayCheckResult.Recorded -> Unit

            SamlReplayCheckResult.Replayed -> throw SamlValidationException(
                "$messageType has already been processed (replay attack)"
            )

            SamlReplayCheckResult.CapacityExceeded -> throw SamlValidationException(
                "$messageType cannot be checked for replay, because the replay cache is full"
            )

            else -> throw SamlValidationException("$messageType cannot be checked for replay")
        }
    }

    private fun validateIssuer(issuerValue: String?, messageType: String) {
        val issuer = samlRequire(issuerValue) { "$messageType Issuer is required" }
        samlAssert(issuer == context.identityProviderMetadata.entityId) { "$messageType Issuer mismatch" }
    }

    private fun validateIssueInstant(issueInstant: java.time.Instant?, messageType: String) {
        val instant = samlRequire(issueInstant?.toKotlinInstant()) {
            "$messageType IssueInstant is required"
        }

        val now = Clock.System.now()
        val effectiveMinTime = now - clockSkew - lifetime
        val effectiveMaxTime = now + clockSkew

        samlAssert(instant >= effectiveMinTime) { "$messageType IssueInstant is too old" }
        samlAssert(instant <= effectiveMaxTime) { "$messageType IssueInstant is in the future" }
    }

    private fun validateDestination(
        destination: String?,
        expectedDestination: String?,
        messageType: String
    ) {
        if (expectedDestination == null) {
            return
        }
        samlRequire(destination != null) { "$messageType Destination is not present" }
        samlAssert(destination == expectedDestination) { "$messageType Destination mismatch" }
    }
}
