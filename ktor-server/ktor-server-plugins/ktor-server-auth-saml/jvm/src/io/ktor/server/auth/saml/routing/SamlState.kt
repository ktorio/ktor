/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.sessions.*
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

internal const val SamlStateCookiePrefix = "KTOR_SAML_STATE"

internal fun samlStateCookieName(providerName: String): String =
    "${SamlStateCookiePrefix}_${providerName.uppercase()}"

/** The ID of the request the browser was sent to the IdP with; the response must name it in `InResponseTo`. */
@Serializable
internal class SamlState(
    val provider: String,
    val authenticationRequestId: String? = null,
    val logoutRequestId: String? = null,
    val expiresAt: Instant,
)

/**
 * Keeps [SamlState] in an encrypted short-lived cookie. The IdP returns with a cross-site `POST`,
 * so the cookie is `SameSite=None` and therefore `Secure`.
 */
internal class SamlStateStore(
    private val providerName: String,
    encryptionKey: AuthenticationStateEncryptionKey,
    private val ttl: Duration,
    private val clock: Clock = Clock.System,
) {
    private val cookie = AuthenticationStateCookie(
        name = samlStateCookieName(providerName),
        maxAge = ttl,
        sameSite = SameSite.None
    )
    private val codec = AuthenticationStateCodec(encryptionKey, SamlState.serializer())

    fun read(call: ApplicationCall): SamlState? {
        val state = cookie.read(call)?.let(codec::decode) ?: return null
        return state.takeIf { it.provider == providerName && it.expiresAt > clock.now() }
    }

    fun writeAuthenticationRequest(call: ApplicationCall, requestId: String) {
        write(call, SamlState(providerName, authenticationRequestId = requestId, expiresAt = expiresAt()))
    }

    fun writeLogoutRequest(call: ApplicationCall, requestId: String) {
        val state = SamlState(providerName, logoutRequestId = requestId, expiresAt = expiresAt())
        write(call, state)
    }

    fun clear(call: ApplicationCall) {
        cookie.clear(call)
    }

    private fun write(call: ApplicationCall, state: SamlState) {
        cookie.write(call, codec.encode(state))
    }

    private fun expiresAt(): Instant = clock.now() + ttl
}
