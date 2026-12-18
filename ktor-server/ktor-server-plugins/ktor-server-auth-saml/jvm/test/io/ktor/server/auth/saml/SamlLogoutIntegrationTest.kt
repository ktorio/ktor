/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.auth.saml.SamlTestApp.BASE_URL
import io.ktor.server.auth.saml.SamlTestApp.IDP_ENTITY_ID
import io.ktor.server.auth.saml.SamlTestApp.IDP_SLO_URL
import io.ktor.server.auth.saml.SamlTestApp.IDP_SSO_URL
import io.ktor.server.auth.saml.SamlTestApp.LOGOUT_URL
import io.ktor.server.auth.saml.SamlTestApp.PROTECTED_URL
import io.ktor.server.auth.saml.SamlTestApp.SLO_URL
import io.ktor.server.auth.saml.SamlTestApp.requestIdOf
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.response.*
import io.ktor.server.testing.*
import org.opensaml.saml.saml2.core.StatusCode
import kotlin.test.*

class SamlLogoutIntegrationTest {

    @Test
    fun `logout clears the session and sends a LogoutRequest for the user`() = testApplication {
        installSamlWithLogout()
        val browser = browser()
        browser.logIn(nameId = "alice@example.com", sessionIndex = "_alice_session")

        val response = browser.postLogout(relayState = "/goodbye")

        assertEquals(HttpStatusCode.SeeOther, response.status)
        val location = assertNotNull(response.headers[HttpHeaders.Location])
        assertTrue(location.startsWith(IDP_SLO_URL), "Should redirect to IdP SLO URL")
        val url = Url(location)
        val xml = assertNotNull(url.parameters["SAMLRequest"]).decodeRedirectSamlMessage()
        assertContains(xml, "alice@example.com")
        assertContains(xml, "_alice_session")
        assertEquals("/goodbye", url.parameters["RelayState"])
        assertEquals(HttpStatusCode.Unauthorized, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `logout requires a login session`() = testApplication {
        installSamlWithLogout()

        assertEquals(HttpStatusCode.Unauthorized, browser().postLogout().status)
    }

    @Test
    fun `logout from another site is rejected and keeps the session`() = testApplication {
        installSamlWithLogout()
        val browser = browser()
        browser.logIn()

        val crossSite = browser.postLogout(origin = "https://evil.example.com")
        assertNotEquals(HttpStatusCode.SeeOther, crossSite.status)
        assertNull(crossSite.headers[HttpHeaders.Location])
        val get = browser.get(LOGOUT_URL)
        assertNotEquals(HttpStatusCode.SeeOther, get.status)

        assertEquals(HttpStatusCode.OK, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `logout with HTTP-POST binding returns auto-submit form`() = testApplication {
        installSamlWithLogout(binding = SamlBinding.HttpPost)
        val browser = browser()
        browser.logIn()

        val response = browser.postLogout()

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertContains(body, "<form method=\"POST\"")
        assertContains(body, "action=\"$IDP_SLO_URL\"")
        assertContains(body, "name=\"SAMLRequest\"")
    }

    @Test
    fun `logout is local when the identity provider has no Single Logout endpoint`() = testApplication {
        installSamlWithLogout {
            metadata(
                SamlIdentityProviderMetadata(
                    entityId = IDP_ENTITY_ID,
                    singleSignOnRedirectUrl = IDP_SSO_URL,
                    signingCredentials = listOf(SamlTestApp.idpCredentials.credential),
                )
            )
        }
        val browser = browser()
        browser.logIn()

        val response = browser.postLogout()

        assertEquals("Logout completed", response.bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `LogoutResponse completes the logout started by the same browser`() = testApplication {
        installSamlWithLogout()
        val browser = browser()
        browser.logIn()
        val requestId = browser.startLogout()

        val otherBrowser = browser().postLogoutResponse(logoutResponse(requestId))
        assertEquals(HttpStatusCode.BadRequest, otherBrowser.status)
        assertContains(otherBrowser.bodyAsText(), "No pending logout request")

        val response = browser.postLogoutResponse(logoutResponse(requestId))
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("Logout completed", response.bodyAsText())

        // The pending request is used up.
        val repeated = browser.postLogoutResponse(logoutResponse(requestId))
        assertEquals(HttpStatusCode.BadRequest, repeated.status)
    }

    @Test
    fun `LogoutResponse to another request invokes the failure handler`() = testApplication {
        installSamlWithLogout()
        val browser = browser()
        browser.logIn()
        browser.startLogout()

        val response = browser.postLogoutResponse(logoutResponse("_different_request_id"))

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertContains(response.bodyAsText(), "Invalid logout response")
    }

    @Test
    fun `failure reported by the identity provider invokes the failure handler`() = testApplication {
        installSamlWithLogout()
        val browser = browser()
        browser.logIn()
        val requestId = browser.startLogout()

        val response = browser.postLogoutResponse(
            logoutResponse(requestId, statusCode = StatusCode.RESPONDER, statusMessage = "Logout failed at IdP")
        )

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertContains(response.bodyAsText(), "IdP logout failed")
    }

    @Test
    fun `LogoutRequest of the identity provider clears the session of its user`() = testApplication {
        installSamlWithLogout()
        val browser = browser()
        browser.logIn(nameId = "alice@example.com", sessionIndex = "_alice_session")

        val forOtherUser = browser.sendLogoutRequest(nameId = "bob@example.com", sessionIndex = null)
        assertEquals(HttpStatusCode.Found, forOtherUser.status)
        assertEquals(HttpStatusCode.OK, browser.get(PROTECTED_URL).status)

        val forOtherSession = browser.sendLogoutRequest(nameId = "alice@example.com", sessionIndex = "_other")
        assertEquals(HttpStatusCode.Found, forOtherSession.status)
        assertEquals(HttpStatusCode.OK, browser.get(PROTECTED_URL).status)

        val response = browser.sendLogoutRequest(nameId = "alice@example.com", sessionIndex = "_alice_session")
        assertEquals(HttpStatusCode.Found, response.status)
        val location = assertNotNull(response.headers[HttpHeaders.Location])
        assertTrue(location.startsWith(IDP_SLO_URL), "Should redirect to IdP SLO URL")
        assertContains(location, "SAMLResponse=")
        assertEquals(HttpStatusCode.Unauthorized, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `LogoutRequest posted without the session cookie ends the session`() = testApplication {
        installSamlWithLogout()
        val browser = browser()
        browser.logIn(nameId = "alice@example.com", sessionIndex = "_alice_session")

        // A cross-site POST arrives without the session cookie, like this request from another client.
        suspend fun postLogoutRequest(sessionIndex: String) {
            val xml = SamlTestUtils.createLogoutRequest(
                issuer = IDP_ENTITY_ID,
                destination = SLO_URL,
                nameId = "alice@example.com",
                sessionIndex = sessionIndex,
            )
            val response = browser().post(SLO_URL) {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody("SAMLRequest=${SamlTestUtils.encodeForPost(xml).encodeURLParameter()}")
            }
            assertEquals(HttpStatusCode.Found, response.status)
        }

        postLogoutRequest(sessionIndex = "_other_session")
        assertEquals(HttpStatusCode.OK, browser.get(PROTECTED_URL).status)

        postLogoutRequest(sessionIndex = "_alice_session")
        assertEquals(HttpStatusCode.Unauthorized, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `LogoutRequest without session index clears the session of the user`() = testApplication {
        installSamlWithLogout()
        val browser = browser()
        browser.logIn(nameId = "alice@example.com")

        browser.sendLogoutRequest(nameId = "alice@example.com", sessionIndex = null)

        assertEquals(HttpStatusCode.Unauthorized, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `LogoutRequest via HTTP-POST is answered with a LogoutResponse carrying RelayState`() = testApplication {
        installSamlWithLogout()
        val requestXml = SamlTestUtils.createLogoutRequest(
            issuer = IDP_ENTITY_ID,
            destination = SLO_URL,
            nameId = "user@example.com",
        )

        val response = browser().post(SLO_URL) {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(
                "SAMLRequest=${SamlTestUtils.encodeForPost(requestXml).encodeURLParameter()}&RelayState=urn:uuid:5f1c"
            )
        }

        assertEquals(HttpStatusCode.Found, response.status)
        val url = Url(assertNotNull(response.headers[HttpHeaders.Location]))
        assertNotNull(url.parameters["SAMLResponse"])
        assertEquals("urn:uuid:5f1c", url.parameters["RelayState"])
    }

    @Test
    fun `LogoutRequest with HTTP-POST binding is answered with an auto-submit form`() = testApplication {
        installSamlWithLogout(binding = SamlBinding.HttpPost)

        val response = browser().sendLogoutRequest(nameId = "user@example.com", sessionIndex = null)

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertContains(body, "<form method=\"POST\"")
        assertContains(body, "name=\"SAMLResponse\"")
    }

    @Test
    fun `LogoutRequest with HTTP-Redirect binding passes the Destination check`() = testApplication {
        installSamlWithLogout { requireDestination = true }

        val response = browser().sendLogoutRequest(nameId = "user@example.com", sessionIndex = null)

        assertEquals(HttpStatusCode.Found, response.status)
    }

    @Test
    fun `logout request delivery can be customized`() = testApplication {
        installSamlWithLogout(binding = SamlBinding.HttpPost) {
            logoutRequest { message -> call.respondText("Custom request to ${message.destinationUrl}") }
        }
        val browser = browser()
        browser.logIn()

        assertEquals("Custom request to $IDP_SLO_URL", browser.postLogout().bodyAsText())
    }

    @Test
    fun `logout response delivery can be customized`() = testApplication {
        installSamlWithLogout(binding = SamlBinding.HttpPost) {
            logoutResponse { message -> call.respondText("Custom response to ${message.destinationUrl}") }
        }

        val response = browser().sendLogoutRequest(nameId = "user@example.com", sessionIndex = null)

        assertEquals("Custom response to $IDP_SLO_URL", response.bodyAsText())
    }

    @Test
    fun `invalid Single Logout messages are rejected`() = testApplication {
        installSamlWithLogout()
        val browser = browser()
        browser.logIn()

        assertEquals(HttpStatusCode.BadRequest, browser.get(SLO_URL).status)
        val both = browser.get(SLO_URL) {
            parameter("SAMLRequest", "request")
            parameter("SAMLResponse", "response")
        }
        assertEquals(HttpStatusCode.BadRequest, both.status)
        assertEquals(HttpStatusCode.BadRequest, browser.get(SLO_URL) { parameter("SAMLRequest", "garbage") }.status)
        val wrongIssuer = browser.sendLogoutRequest(
            nameId = "user@example.com",
            sessionIndex = null,
            issuer = "https://evil.example.com",
        )
        assertEquals(HttpStatusCode.BadRequest, wrongIssuer.status)

        assertEquals(HttpStatusCode.OK, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `unsigned LogoutRequest is rejected by default`() = testApplication {
        installSaml { logout() }
        val browser = browser()
        browser.logIn()

        val response = browser.sendLogoutRequest(nameId = "user@example.com", sessionIndex = null)

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(HttpStatusCode.OK, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `logout routes are absent unless logout is enabled`() = testApplication {
        installSaml()
        val browser = browser()
        browser.logIn()

        assertEquals(HttpStatusCode.NotFound, browser.get(SLO_URL).status)
        assertEquals(HttpStatusCode.NotFound, browser.postLogout().status)
    }

    @Test
    fun `logout path can be customized`() = testApplication {
        installSaml { logout(path = "/sign-out") }
        val browser = browser()
        browser.logIn()

        val response = browser.post("$BASE_URL/sign-out") {
            header(HttpHeaders.Host, "localhost")
            header(HttpHeaders.Origin, BASE_URL)
        }

        assertEquals(HttpStatusCode.SeeOther, response.status)
    }

    private fun ApplicationTestBuilder.installSamlWithLogout(
        binding: SamlBinding = SamlBinding.HttpRedirect,
        configure: SamlIdentityProviderConfig.() -> Unit = {},
    ) = installSaml {
        serviceProvider {
            entityId = SamlTestApp.SP_ENTITY_ID
            signingCredential = SamlKey(SamlTestApp.spCredentials.credential)
            singleLogout(url = "/saml/${SamlTestApp.PROVIDER}/slo") {
                this.binding = binding
                requireSigned = false
            }
        }
        logout(
            onFailure = { cause ->
                call.respond(HttpStatusCode.BadRequest, (cause as? AuthenticationFailedCause.Error)?.message.orEmpty())
            },
            onSuccess = { call.respondText("Logout completed") },
        )
        configure()
    }

    private suspend fun HttpClient.postLogout(relayState: String? = null, origin: String = BASE_URL): HttpResponse =
        post(LOGOUT_URL) {
            header(HttpHeaders.Host, "localhost")
            header(HttpHeaders.Origin, origin)
            relayState?.let { parameter("RelayState", it) }
        }

    /** Starts logout and returns the ID of the LogoutRequest sent to the IdP. */
    private suspend fun HttpClient.startLogout(): String {
        val response = postLogout()
        assertEquals(HttpStatusCode.SeeOther, response.status)
        return requestIdOf(assertNotNull(response.headers[HttpHeaders.Location]))
    }

    private fun logoutResponse(
        inResponseTo: String,
        statusCode: String = StatusCode.SUCCESS,
        statusMessage: String? = null,
    ): String = SamlTestUtils.createLogoutResponse(
        inResponseTo = inResponseTo,
        statusCode = statusCode,
        statusMessage = statusMessage,
        issuer = IDP_ENTITY_ID,
        destination = SLO_URL,
    )

    private suspend fun HttpClient.postLogoutResponse(xml: String): HttpResponse = post(SLO_URL) {
        contentType(ContentType.Application.FormUrlEncoded)
        setBody("SAMLResponse=${SamlTestUtils.encodeForPost(xml).encodeURLParameter()}")
    }

    /** Delivers a LogoutRequest of the IdP with the HTTP-Redirect binding, as a top-level navigation would. */
    private suspend fun HttpClient.sendLogoutRequest(
        nameId: String,
        sessionIndex: String?,
        issuer: String = IDP_ENTITY_ID,
    ): HttpResponse {
        val xml = SamlTestUtils.createLogoutRequest(
            issuer = issuer,
            destination = SLO_URL,
            nameId = nameId,
            sessionIndex = sessionIndex,
        )
        return get(SLO_URL) { parameter("SAMLRequest", xml.encodeSamlMessage(deflate = true)) }
    }
}
