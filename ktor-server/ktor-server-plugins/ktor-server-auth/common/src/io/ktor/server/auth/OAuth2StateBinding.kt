/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.sessions.*
import io.ktor.utils.io.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Binds the OAuth 2.0 `state` parameter to the browser that started the authorization, which protects against
 * login CSRF (RFC 6749 section 10.12).
 * Implement this interface to keep the `state` elsewhere, for example, in a server-side session.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2StateBinding)
 */
@ExperimentalKtorApi
public interface OAuth2StateBinding {

    /**
     * Remembers the [state] issued to the browser of the [call], before the authorization redirect.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2StateBinding.bind)
     */
    public suspend fun bind(call: ApplicationCall, state: String)

    /**
     * Returns `true` if the callback [state] was issued to the browser of the [call], before the access token
     * request.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2StateBinding.verify)
     */
    public suspend fun verify(call: ApplicationCall, state: String?): Boolean

    /**
     * Keeps the `state` in a short-lived `HttpOnly` cookie and accepts each `state` once.
     * Parallel authorizations in one browser share the cookie, so only the last one started can complete.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.auth.OAuth2StateBinding.Cookie)
     *
     * @param name the cookie name. Use a different name for each OAuth 2.0 server.
     * @param maxAge how long the browser keeps the cookie. Default is `10.minutes`.
     * @param sameSite the `SameSite` attribute of the cookie. Use [SameSite.None] for the `form_post` response mode,
     * which returns with a cross-site `POST`.
     * @throws IllegalArgumentException if [maxAge] is not positive or [sameSite] is not a [SameSite] value.
     */
    public class Cookie(
        name: String,
        maxAge: Duration = 10.minutes,
        sameSite: String = SameSite.Lax,
    ) : OAuth2StateBinding {
        private val cookie = AuthenticationStateCookie(name, maxAge, sameSite)

        override suspend fun bind(call: ApplicationCall, state: String) {
            cookie.write(call, state)
        }

        override suspend fun verify(call: ApplicationCall, state: String?): Boolean {
            val expectedState = cookie.read(call)
            if (expectedState.isNullOrEmpty()) return false
            cookie.clear(call)
            return state != null && isEqualInConstantTime(expectedState, state)
        }
    }
}

internal fun oauth2StateCookieName(settingsName: String): String =
    "KTOR_OAUTH_STATE_${settingsName.uppercase()}".assertCookieName()

private fun isEqualInConstantTime(expected: String, actual: String): Boolean {
    if (expected.length != actual.length) return false
    var difference = 0
    for (index in expected.indices) {
        difference = difference or (expected[index].code xor actual[index].code)
    }
    return difference == 0
}
