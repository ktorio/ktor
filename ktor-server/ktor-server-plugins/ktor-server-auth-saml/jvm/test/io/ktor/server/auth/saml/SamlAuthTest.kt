/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.saml.SamlTestApp.ACS_URL
import io.ktor.server.auth.saml.SamlTestApp.IDP_ENTITY_ID
import io.ktor.server.auth.saml.SamlTestApp.IDP_SSO_URL
import io.ktor.server.auth.saml.SamlTestApp.LOGIN_URL
import io.ktor.server.auth.saml.SamlTestApp.PROTECTED_URL
import io.ktor.server.auth.saml.SamlTestApp.SP_ENTITY_ID
import io.ktor.server.auth.saml.SamlTestApp.encodedResponse
import io.ktor.server.auth.saml.SamlTestApp.idpCredentials
import io.ktor.server.auth.saml.SamlTestApp.requestIdOf
import io.ktor.server.auth.saml.SamlTestApp.spCredentials
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.auth.saml.routing.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlin.test.*
import kotlin.time.Duration

class SamlAuthTest {

    @Test
    fun `login redirects to IdP with SAMLRequest and RelayState`() = testApplication {
        installSaml()

        val relay = "/protected/resource?param=value"
        val response = browser().get("$LOGIN_URL?RelayState=${relay.encodeURLParameter()}")

        assertEquals(HttpStatusCode.Found, response.status)
        val location = assertNotNull(response.headers[HttpHeaders.Location])
        assertTrue(location.startsWith(IDP_SSO_URL), "Should redirect to IdP SSO URL")
        val url = Url(location)
        val requestXml = assertNotNull(url.parameters["SAMLRequest"]).decodeRedirectSamlMessage()
        assertContains(requestXml, "AssertionConsumerServiceURL=\"$ACS_URL\"")
        assertEquals(relay, url.parameters["RelayState"])
    }

    @Test
    fun `login with HTTP-POST binding returns auto-submit form`() = testApplication {
        installSaml { authenticationRequestBinding = SamlBinding.HttpPost }

        val relay = "/protected/resource?param=value&other=123"
        val response = client.get("$LOGIN_URL?RelayState=${relay.encodeURLParameter()}")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Text.Html.withCharset(Charsets.UTF_8), response.contentType())
        val body = response.bodyAsText()
        assertContains(body, "<form method=\"POST\"")
        assertContains(body, "action=\"$IDP_SSO_URL\"")
        assertContains(body, "name=\"SAMLRequest\"")
        assertContains(body, "name=\"RelayState\" value=\"/protected/resource?param=value&amp;other=123\"")
        assertContains(body, "onload=\"document.forms[0].submit()\"")
    }

    @Test
    fun `custom authentication request handler overrides POST page`() = testApplication {
        installSaml {
            authenticationRequestBinding = SamlBinding.HttpPost
            authenticationRequest { message -> call.respondText("Custom page for ${message.destinationUrl}") }
        }

        assertEquals("Custom page for $IDP_SSO_URL", client.get(LOGIN_URL).bodyAsText())
    }

    @Test
    fun `login stores the pending request in an encrypted cross-site cookie`() = testApplication {
        installSaml()

        val response = browser().get(LOGIN_URL)

        val requestId = requestIdOf(assertNotNull(response.headers[HttpHeaders.Location]))
        val cookie = response.setCookie().single()
        assertEquals("KTOR_SAML_STATE_SAML-AUTH", cookie.name)
        assertTrue(cookie.httpOnly)
        assertTrue(cookie.secure)
        assertEquals("None", cookie.extensions["SameSite"])
        assertEquals(600, cookie.maxAge)
        assertFalse(requestId in cookie.value, "The request ID must not be readable from the cookie")
    }

    @Test
    fun `signed assertion establishes a login session`() = testApplication {
        installSaml { requireSignedAssertions = true }
        val browser = browser()

        val response = browser.postSamlResponse(encodedResponse(sign = true))

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("Callback, user@example.com", response.bodyAsText())
        val protectedResponse = browser.get(PROTECTED_URL)
        assertEquals(HttpStatusCode.OK, protectedResponse.status)
        assertEquals("Hello, user@example.com", protectedResponse.bodyAsText())
    }

    @Test
    fun `signed response with an unsigned assertion establishes a login session`() = testApplication {
        installSaml()
        val browser = browser()

        val response = browser.postSamlResponse(encodedResponse(sign = false, signResponse = true))

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(HttpStatusCode.OK, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `signed response with an unsigned assertion is rejected when signed assertions are required`() =
        testApplication {
            installSaml { requireSignedAssertions = true }

            val response = browser().postSamlResponse(encodedResponse(sign = false, signResponse = true))

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun `response without any signature is rejected whatever the metadata asks for`() = testApplication {
        installSaml {
            serviceProvider {
                entityId = SP_ENTITY_ID
                wantAssertionsSigned = false
            }
        }
        val browser = browser()

        assertEquals(HttpStatusCode.Unauthorized, browser.postSamlResponse(encodedResponse(sign = false)).status)
        assertEquals(HttpStatusCode.Unauthorized, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `encrypted assertion is accepted when the assertion or the response is signed`() = testApplication {
        installSaml()

        for (signedPart in listOf("assertion", "response")) {
            val assertion = SamlTestUtils.createTestAssertion(
                nameId = "encrypted-$signedPart@example.com",
                issuerEntityId = IDP_ENTITY_ID,
                audienceEntityId = SP_ENTITY_ID,
                recipientUrl = ACS_URL,
            )
            if (signedPart == "assertion") SamlTestUtils.signAssertion(assertion, idpCredentials.credential)
            val samlResponse = SamlTestUtils.createTestResponseWithEncryptedAssertion(
                encryptedAssertion = SamlTestUtils.encryptAssertion(assertion, spCredentials.credential),
                issuerEntityId = IDP_ENTITY_ID,
            )
            if (signedPart == "response") SamlTestUtils.signResponse(samlResponse, idpCredentials.credential)

            val response = browser().postSamlResponse(SamlTestUtils.encodeResponseToBase64(samlResponse))

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("Callback, encrypted-$signedPart@example.com", response.bodyAsText())
        }
    }

    @Test
    fun `session cookie is not readable by scripts and stores only an identifier`() = testApplication {
        installSaml()

        val response = browser().postSamlResponse(encodedResponse(nameId = "user@example.com"))

        val cookie = response.setCookie().single { it.name == SamlTestApp.PROVIDER }
        assertTrue(cookie.httpOnly)
        assertEquals("lax", cookie.extensions["SameSite"])
        assertFalse("user" in cookie.value)
    }

    @Test
    fun `sessions can be renamed`() = testApplication {
        installSaml { sessions { name = "app-login" } }

        val response = browser().postSamlResponse(encodedResponse())

        assertNotNull(response.setCookie().singleOrNull { it.name == "app-login" })
    }

    @Test
    fun `by default login redirects to a safe RelayState`() = testApplication {
        installSaml { onAuthenticatedDefault() }

        val safe = browser().postSamlResponse(encodedResponse(), relayState = "/dashboard?tab=1")
        assertEquals(HttpStatusCode.Found, safe.status)
        assertEquals("/dashboard?tab=1", safe.headers[HttpHeaders.Location])

        val unsafe = browser().postSamlResponse(encodedResponse(), relayState = "https://evil.example.com/")
        assertEquals("/", unsafe.headers[HttpHeaders.Location])

        val absent = browser().postSamlResponse(encodedResponse())
        assertEquals("/", absent.headers[HttpHeaders.Location])
    }

    @Test
    fun `RelayState of another origin is followed when a custom validator allows it`() = testApplication {
        installSaml {
            onAuthenticatedDefault()
            relayStateValidator = RelayStateValidator.AllowList(listOf("https://partner.example.com/"))
        }

        val allowed = browser().postSamlResponse(encodedResponse(), relayState = "https://partner.example.com/app")
        assertEquals("https://partner.example.com/app", allowed.headers[HttpHeaders.Location])

        val other = browser().postSamlResponse(encodedResponse(), relayState = "https://evil.example.com/")
        assertEquals("/", other.headers[HttpHeaders.Location])
    }

    @Test
    fun `login replaces the session ID`() = testApplication {
        installSaml()
        val browser = browser()

        fun HttpResponse.sessionId() = setCookie().single { it.name == SamlTestApp.PROVIDER }.value
        val first = browser.postSamlResponse(encodedResponse()).sessionId()
        val second = browser.postSamlResponse(encodedResponse()).sessionId()

        assertNotEquals(first, second)
        assertEquals(HttpStatusCode.OK, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `endpoint URLs and default redirects include the application root path`() = testApplication {
        serverConfig { rootPath = "/app" }
        installSaml { onAuthenticatedDefault() }
        val acs = "https://localhost/app/saml/${SamlTestApp.PROVIDER}/acs"

        val login = browser().get("https://localhost/app/saml/${SamlTestApp.PROVIDER}/login")
        val samlRequest =
            assertNotNull(Url(assertNotNull(login.headers[HttpHeaders.Location])).parameters["SAMLRequest"])
        assertContains(samlRequest.decodeRedirectSamlMessage(), "AssertionConsumerServiceURL=\"$acs\"")

        val response = browser().postSamlResponse(encodedResponse(recipient = acs), url = acs)
        assertEquals("/app/", response.headers[HttpHeaders.Location])
    }

    @Test
    fun `endpoint configured with an absolute URL does not follow the request`() = testApplication {
        val publicAcs = "https://public.example.com/saml/${SamlTestApp.PROVIDER}/acs"
        installSaml {
            serviceProvider {
                entityId = SP_ENTITY_ID
                assertionConsumerServiceUrl = publicAcs
            }
        }

        val login = browser().get(LOGIN_URL)
        val samlRequest =
            assertNotNull(Url(assertNotNull(login.headers[HttpHeaders.Location])).parameters["SAMLRequest"])
        assertContains(samlRequest.decodeRedirectSamlMessage(), "AssertionConsumerServiceURL=\"$publicAcs\"")

        // The route is the path of the URL; the response must name the public URL, not the one of this request.
        assertEquals(HttpStatusCode.Unauthorized, browser().postSamlResponse(encodedResponse()).status)
        assertEquals(HttpStatusCode.OK, browser().postSamlResponse(encodedResponse(recipient = publicAcs)).status)
    }

    @Test
    fun `response without its login state is rejected with a reason`() = testApplication {
        installSaml {
            allowIdentityProviderInitiatedSingleSignOn = false
            onAuthenticationFailed { cause ->
                call.respond(HttpStatusCode.Forbidden, (cause as AuthenticationFailedCause.Error).message)
            }
        }

        val response = browser().postSamlResponse(encodedResponse(inResponseTo = "_request_of_a_lost_login"))

        assertContains(response.bodyAsText(), "No pending login request")
    }

    @Test
    fun `missing SAMLResponse invokes the failure handler`() = testApplication {
        installSaml()

        val response = client.post(ACS_URL) {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("RelayState=/some-page")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `custom failure handler receives the cause`() = testApplication {
        installSaml {
            onAuthenticationFailed { cause -> call.respond(HttpStatusCode.Forbidden, "Custom failure: $cause") }
        }

        val response = browser().postSamlResponse(encodedResponse(sign = false))

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertContains(response.bodyAsText(), "Custom failure")
        assertEquals(HttpStatusCode.Unauthorized, client.get(PROTECTED_URL).status)
    }

    @Test
    fun `protected route without session responds with 401`() = testApplication {
        installSaml()

        assertEquals(HttpStatusCode.Unauthorized, client.get(PROTECTED_URL).status)
    }

    @Test
    fun `response to a login request is accepted only from the browser that started it`() = testApplication {
        installSaml { allowIdentityProviderInitiatedSingleSignOn = false }
        val browser = browser()
        val requestId = requestIdOf(assertNotNull(browser.get(LOGIN_URL).headers[HttpHeaders.Location]))

        val otherBrowser = browser().postSamlResponse(encodedResponse(inResponseTo = requestId))
        assertEquals(HttpStatusCode.Unauthorized, otherBrowser.status)

        val sameBrowser = browser.postSamlResponse(encodedResponse(inResponseTo = requestId))
        assertEquals(HttpStatusCode.OK, sameBrowser.status)
        assertEquals(HttpStatusCode.OK, browser.get(PROTECTED_URL).status)
    }

    @Test
    fun `pending login request is used up by a successful login`() = testApplication {
        installSaml { allowIdentityProviderInitiatedSingleSignOn = false }
        val browser = browser()
        val requestId = requestIdOf(assertNotNull(browser.get(LOGIN_URL).headers[HttpHeaders.Location]))

        assertEquals(HttpStatusCode.OK, browser.postSamlResponse(encodedResponse(inResponseTo = requestId)).status)

        val second = browser.postSamlResponse(encodedResponse(inResponseTo = requestId))
        assertEquals(HttpStatusCode.Unauthorized, second.status)
    }

    @Test
    fun `response to another request is rejected`() = testApplication {
        installSaml { allowIdentityProviderInitiatedSingleSignOn = false }
        val browser = browser()
        browser.get(LOGIN_URL)

        val response = browser.postSamlResponse(encodedResponse(inResponseTo = "_another_request"))

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `IdP-initiated login is rejected unless allowed`() = testApplication {
        installSaml { allowIdentityProviderInitiatedSingleSignOn = false }

        assertEquals(HttpStatusCode.Unauthorized, browser().postSamlResponse(encodedResponse()).status)
    }

    @Test
    fun `principal of the session can be mapped`() = testApplication {
        data class User(val email: String)

        application {
            val provider = install(Saml) { metadataRefreshInterval = Duration.ZERO }.identityProvider("mapped") {
                configureTestProvider()
            }
            val users = provider.session.mapPrincipal { credential -> User(credential.nameId) }
            routing {
                authenticateWith(users) {
                    get("/user") { call.respondText("User ${call.principal.email}") }
                }
            }
        }
        val browser = browser()

        browser.postSamlResponse(encodedResponse(recipient = MAPPED_ACS), url = MAPPED_ACS)

        assertEquals("User user@example.com", browser.get("https://localhost/user").bodyAsText())
    }

    @Test
    fun `without sessions the credential is only passed to the handler`() = testApplication {
        lateinit var provider: SamlIdentityProvider
        application {
            provider = install(Saml) { metadataRefreshInterval = Duration.ZERO }.identityProvider("stateless") {
                configureTestProvider()
                disableSessions()
                onAuthenticated { credential -> call.respondText("Credential of ${credential.nameId}") }
            }
        }
        startApplication()

        val acs = "https://localhost/saml/stateless/acs"
        val response = browser().postSamlResponse(encodedResponse(recipient = acs), url = acs)

        assertEquals("Credential of user@example.com", response.bodyAsText())
        assertTrue(response.setCookie().isEmpty(), "No session cookie is expected")
        assertFailsWith<IllegalStateException> { provider.session }
    }

    @Test
    fun `providers have separate routes and sessions`() = testApplication {
        val otherIdp = SamlTestUtils.generateTestCredentials()
        application {
            val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }
            val first = saml.identityProvider("idp1") { configureTestProvider() }
            val second = saml.identityProvider("idp2") {
                configureTestProvider()
                serviceProvider {
                    entityId = "https://sp.example.com/idp2"
                }
                metadata(
                    SamlIdentityProviderMetadata(
                        entityId = "https://idp2.example.com",
                        singleSignOnRedirectUrl = "https://idp2.example.com/sso",
                        signingCredentials = listOf(otherIdp.credential),
                    )
                )
            }
            routing {
                authenticateWith(first.session) {
                    get("/first") { call.respondText("First ${call.principal.nameId}") }
                }
                authenticateWith(second.session) {
                    get("/second") { call.respondText("Second ${call.principal.nameId}") }
                }
            }
        }
        val browser = browser()

        val firstAcs = "https://localhost/saml/idp1/acs"
        val login = browser.postSamlResponse(encodedResponse(recipient = firstAcs), url = firstAcs)
        assertEquals(HttpStatusCode.OK, login.status)

        assertEquals("First user@example.com", browser.get("https://localhost/first").bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, browser.get("https://localhost/second").status)
        val secondLogin = browser().get("https://localhost/saml/idp2/login")
        assertTrue(assertNotNull(secondLogin.headers[HttpHeaders.Location]).startsWith("https://idp2.example.com/sso"))

        // A response of the first identity provider is not accepted by the second one.
        val secondAcs = "https://localhost/saml/idp2/acs"
        val crossed = browser().postSamlResponse(
            encodedResponse(recipient = secondAcs, audience = "https://sp.example.com/idp2"),
            url = secondAcs,
        )
        assertEquals(HttpStatusCode.Unauthorized, crossed.status)
    }

    @Test
    fun `state cookie of one provider is not accepted by another`() = testApplication {
        application {
            val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }
            saml.identityProvider("idp1") {
                configureTestProvider()
                allowIdentityProviderInitiatedSingleSignOn = false
            }
            saml.identityProvider("idp2") {
                configureTestProvider()
                serviceProvider {
                    entityId = "https://sp.example.com/idp2"
                }
                allowIdentityProviderInitiatedSingleSignOn = false
            }
        }
        val login = browser().get("https://localhost/saml/idp1/login")
        val requestId = requestIdOf(assertNotNull(login.headers[HttpHeaders.Location]))
        val stateValue = login.setCookie().single().value

        // Both providers share the encryption key, so the provider name inside the state must be checked.
        val response = client.post("https://localhost/saml/idp2/acs") {
            contentType(ContentType.Application.FormUrlEncoded)
            header(HttpHeaders.Cookie, "${samlStateCookieName("idp2")}=$stateValue")
            setBody(
                "SAMLResponse=" + encodedResponse(
                    inResponseTo = requestId,
                    audience = "https://sp.example.com/idp2",
                    recipient = "https://localhost/saml/idp2/acs",
                ).encodeURLParameter()
            )
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `metadata route serves service provider metadata`() = testApplication {
        installSaml()

        val response = client.get(SamlTestApp.METADATA_URL)

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertContains(body, "entityID=\"$SP_ENTITY_ID\"")
        assertContains(body, ACS_URL)
    }

    @Test
    fun `route paths can be customized and the metadata route disabled`() = testApplication {
        installSaml {
            loginPath = "/sign-in"
            serviceProvider {
                entityId = SP_ENTITY_ID
                metadataPath = null
            }
        }

        assertEquals(HttpStatusCode.Found, browser().get("https://localhost/sign-in").status)
        assertEquals(HttpStatusCode.NotFound, client.get(LOGIN_URL).status)
        assertEquals(HttpStatusCode.NotFound, client.get(SamlTestApp.METADATA_URL).status)
    }

    private companion object {
        const val MAPPED_ACS = "https://localhost/saml/mapped/acs"
    }

    private fun SamlIdentityProviderConfig.onAuthenticatedDefault() {
        onAuthenticated = null
    }

    private fun SamlIdentityProviderConfig.configureTestProvider() {
        serviceProvider {
            entityId = SP_ENTITY_ID
        }
        metadata(
            SamlIdentityProviderMetadata(
                entityId = IDP_ENTITY_ID,
                singleSignOnRedirectUrl = IDP_SSO_URL,
                signingCredentials = listOf(idpCredentials.credential),
            )
        )
        stateEncryptionKey = SamlTestApp.stateEncryptionKey
        allowIdentityProviderInitiatedSingleSignOn = true
        requireDestination = false
        onAuthenticated { credential -> call.respondText("Callback, ${credential.nameId}") }
    }
}
