/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.auth.saml.routing.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class SamlStateStoreTest {

    private class TestClock(var now: Instant = Instant.fromEpochSeconds(1_000_000)) : Clock {
        override fun now(): Instant = now
    }

    private val key = AuthenticationStateEncryptionKey.of(ByteArray(AuthenticationStateEncryptionKey.KEY_SIZE))
    private val clock = TestClock()
    private val ttl = 10.minutes

    private fun ApplicationTestBuilder.storeRoutes(vararg providers: String) = routing {
        for (provider in providers) {
            val store = SamlStateStore(provider, key, ttl, clock)
            get("/$provider/login") { store.writeAuthenticationRequest(call, "_login").also { call.respondText("") } }
            get("/$provider/logout") { store.writeLogoutRequest(call, "_logout").also { call.respondText("") } }
            get("/$provider/read") {
                val loginRequestId = store.readRequestId(call, SamlPendingRequest.Login)
                val logoutRequestId = store.readRequestId(call, SamlPendingRequest.Logout)
                call.respondText("$loginRequestId/$logoutRequestId")
            }
        }
    }

    private suspend fun ApplicationTestBuilder.stateOf(path: String): String =
        client.get(path).setCookie().single().value

    private suspend fun ApplicationTestBuilder.read(provider: String, value: String): String =
        client.get("/$provider/read") {
            header(HttpHeaders.Cookie, "${samlStateCookieName(provider)}=$value")
        }.bodyAsText()

    @Test
    fun `state keeps the pending request`() = testApplication {
        storeRoutes("okta")

        assertEquals("_login/null", read("okta", stateOf("/okta/login")))
        assertEquals("null/_logout", read("okta", stateOf("/okta/logout")))
        assertEquals("null/null", client.get("/okta/read").bodyAsText())
    }

    @Test
    fun `state expires`() = testApplication {
        storeRoutes("okta")
        val state = stateOf("/okta/login")

        clock.now += ttl
        assertEquals("null/null", read("okta", state))
    }

    @Test
    fun `state of another provider is ignored`() = testApplication {
        storeRoutes("okta", "entra")

        assertEquals("null/null", read("entra", stateOf("/okta/login")))
    }

    @Test
    fun `modified state is ignored`() = testApplication {
        storeRoutes("okta")
        val state = stateOf("/okta/login")
        val replacement = if (state[20] == 'A') 'B' else 'A'
        val modified = state.replaceRange(20, 21, replacement.toString())

        assertEquals("null/null", read("okta", modified))
        assertEquals("null/null", read("okta", "garbage"))
    }
}
