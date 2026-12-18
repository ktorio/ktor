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

@Serializable
internal enum class SamlPendingRequest { Login, Logout }

@Serializable
internal class SamlState(
    val provider: String,
    val request: SamlPendingRequest,
    val requestId: String,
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

    fun readRequestId(call: ApplicationCall, request: SamlPendingRequest): String? {
        val state = cookie.read(call)?.let(codec::decode) ?: return null
        val isPending = state.provider == providerName && state.request == request && state.expiresAt > clock.now()
        return state.requestId.takeIf { isPending }
    }

    fun writeAuthenticationRequest(call: ApplicationCall, requestId: String) {
        write(call, SamlPendingRequest.Login, requestId)
    }

    fun writeLogoutRequest(call: ApplicationCall, requestId: String) {
        write(call, SamlPendingRequest.Logout, requestId)
    }

    fun clear(call: ApplicationCall) {
        cookie.clear(call)
    }

    private fun write(call: ApplicationCall, request: SamlPendingRequest, requestId: String) {
        val state = SamlState(providerName, request, requestId, expiresAt = clock.now() + ttl)
        cookie.write(call, codec.encode(state))
    }
}
