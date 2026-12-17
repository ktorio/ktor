/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.auth

import io.ktor.client.*
import io.ktor.client.plugins.cookies.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.ktor.server.testing.*
import io.ktor.utils.io.*
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
data class OAuthSession(val accessToken: String)

data class OAuthPrincipal(val token: String, val source: String)

class OAuthFlowTest {

    private fun createOAuth(
        testClient: HttpClient,
        name: String = "test-oauth",
        pathPrefix: String = "",
        source: String = "session",
    ) =
        oauth2Session<OAuthPrincipal, OAuthSession>(name) {
            client = testClient
            settings = testProviderSettings()
            loginPath = "$pathPrefix/login"
            callback("$pathPrefix/callback") {
                val user = call.principal
                call.respondText(call.session.accessToken + ":" + user.token + ":" + user.source)
            }
            sessions {
                sessionCreator = { token ->
                    OAuthSession(token.accessToken)
                }
                validate { OAuthPrincipal(it.accessToken, source = source) }
            }
        }

    private fun ApplicationTestBuilder.mockOAuthServices(
        accessToken: String = "test_token",
        redirectUris: MutableList<String>? = null,
    ) {
        externalServices {
            hosts("http://oauth.test") {
                routing {
                    get("/authorize") {
                        val state = call.parameters["state"]!!
                        redirectUris?.add(call.parameters["redirect_uri"].orEmpty())
                        call.respondText(
                            "code=test_code&state=$state",
                            ContentType.Application.FormUrlEncoded
                        )
                    }
                    post("/token") {
                        redirectUris?.add(call.receiveParameters()["redirect_uri"].orEmpty())
                        call.respondText(
                            "access_token=$accessToken&token_type=bearer",
                            ContentType.Application.FormUrlEncoded
                        )
                    }
                }
            }
        }
    }

    private suspend fun performOAuthFlow(
        client: HttpClient,
        loginPath: String = "/login",
        callbackPath: String = "/callback",
    ): HttpResponse {
        val authorizeResponse = client.get(loginPath)
        assertEquals(HttpStatusCode.OK, authorizeResponse.status)
        val params = parseQueryString(authorizeResponse.bodyAsText())
        assertEquals("test_code", params["code"])
        return client.get("$callbackPath?code=${params["code"]!!}&state=${params["state"]!!}")
    }

    @Test
    fun `several session flows can be installed on the same route`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val first = createOAuth(testClient, name = "first", pathPrefix = "/first", source = "first")
        val second = createOAuth(testClient, name = "second", pathPrefix = "/second", source = "second")
        mockOAuthServices()

        routing {
            install(first)
            install(second)
            authenticateWith(first.session) {
                get("/first/profile") { call.respondText(call.principal.source) }
            }
            authenticateWith(second.session) {
                get("/second/profile") { call.respondText(call.principal.source) }
            }
        }

        performOAuthFlow(testClient, loginPath = "/first/login", callbackPath = "/first/callback")
        assertEquals("first", testClient.get("/first/profile").bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, testClient.get("/second/profile").status)

        performOAuthFlow(testClient, loginPath = "/second/login", callbackPath = "/second/callback")
        assertEquals("first", testClient.get("/first/profile").bodyAsText())
        assertEquals("second", testClient.get("/second/profile").bodyAsText())
    }

    @Test
    fun `oauth redirects to provider`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val scheme = oauth2(name = "test-oauth") {
            client = testClient
            settings = testProviderSettings()
            loginPath = "/login"
            callback("/callback") { call.respondText("done") }
        }
        mockOAuthServices()

        routing {
            install(scheme)
        }

        val response = testClient.get("/callback")
        assertEquals(HttpStatusCode.OK, response.status)
        val params = parseQueryString(response.bodyAsText())
        assertEquals("test_code", params["code"])
    }

    @Test
    fun `oauth error invokes onUnauthorized`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val scheme = oauth2(name = "test-oauth") {
            client = testClient
            settings = testProviderSettings()
            loginPath = "/login"
            onUnauthorized = { cause ->
                val message = (cause as? AuthenticationFailedCause.Error)?.message ?: cause.toString()
                call.respondText("forbidden:$message", status = HttpStatusCode.Forbidden)
            }
            callback("/callback") { call.respondText("done") }
        }

        routing {
            install(scheme)
        }

        val response = testClient.get("/callback?error=access_denied&error_description=denied")
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertEquals("forbidden:access_denied: denied", response.bodyAsText())
    }

    @Test
    fun `token endpoint failure status reaches onUnauthorized`() = testApplication {
        val failure =
            tokenRequestFailure(HttpStatusCode.InternalServerError, "<html>oops</html>", ContentType.Text.Html)
        assertContains(failure.message, "failed with status 500")
    }

    @Test
    fun `undecodable token response reaches onUnauthorized`() = testApplication {
        val failure = tokenRequestFailure(HttpStatusCode.OK, "{not json}", ContentType.Application.Json)
        assertContains(failure.message, "Failed to request OAuth2 access token")
    }

    private suspend fun ApplicationTestBuilder.tokenRequestFailure(
        status: HttpStatusCode,
        body: String,
        contentType: ContentType,
    ): AuthenticationFailedCause.Error {
        externalServices {
            hosts("http://oauth.test") {
                routing {
                    post("/token") { call.respondText(body, contentType, status) }
                }
            }
        }
        val oauthClient = createClient {}
        var failure: AuthenticationFailedCause? = null
        val scheme = oauth2(name = "test-oauth") {
            client = oauthClient
            settings = testProviderSettings { stateBinding = AcceptAnyState }
            loginPath = "/login"
            onUnauthorized = { cause ->
                failure = cause
                call.respond(HttpStatusCode.Forbidden)
            }
            callback("/callback") { call.respondText("done") }
        }
        routing {
            install(scheme)
        }

        val response = client.get("/callback?code=test_code&state=test_state")
        assertEquals(HttpStatusCode.Forbidden, response.status)
        return assertIs<AuthenticationFailedCause.Error>(failure)
    }

    @Test
    fun `oauth callback creates session and protects routes`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val oauth = createOAuth(testClient)
        mockOAuthServices(accessToken = "my_token")

        routing {
            install(oauth)
            authenticateWith(oauth.session) {
                get("/protected") {
                    val p = call.principal
                    call.respondText("${call.session.accessToken}:${p.token}:${p.source}")
                }
            }
        }

        val authResponse = performOAuthFlow(testClient)
        assertEquals("my_token:my_token:session", authResponse.bodyAsText())

        val protectedResponse = testClient.get("/protected")
        assertEquals(HttpStatusCode.OK, protectedResponse.status)
        assertEquals("my_token:my_token:session", protectedResponse.bodyAsText())
    }

    @Test
    fun `missing session returns 401`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val scheme = createOAuth(testClient)
        mockOAuthServices()

        routing {
            install(scheme)
            authenticateWith(scheme.session) {
                get("/protected") { call.respondText(call.principal.token) }
            }
        }

        assertEquals(HttpStatusCode.Unauthorized, testClient.get("/protected").status)
    }

    @Test
    fun `application install delegates to routing install`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val scheme = oauth2(name = "test-oauth") {
            client = testClient
            loginPath = "/login"
            settings = testProviderSettings()
            callback("/callback") { call.respondText("installed") }
        }
        mockOAuthServices()

        application {
            install(scheme)
        }

        val response = performOAuthFlow(testClient)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("installed", response.bodyAsText())
    }

    @Test
    fun `missing sessionCreator throws`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            HttpClient().use { c ->
                oauth2Session<OAuthPrincipal, OAuthSession>("google") {
                    client = c
                    providerLookup = { null }
                    loginPath = "/login"
                    callback("/callback") { call.respondText("done") }
                    sessions { }
                }
            }
        }
        assertContains(
            failure.message.orEmpty(),
            "OAuth session flow 'google' requires sessionCreator in sessions { ... }"
        )
    }

    @Test
    fun `missing validate throws`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            HttpClient().use { c ->
                oauth2Session<OAuthPrincipal, OAuthSession>(name = "google") {
                    client = c
                    loginPath = "/login"
                    providerLookup = { null }
                    callback("/callback") { call.respondText("done") }
                    sessions {
                        sessionCreator = { OAuthSession("token") }
                    }
                }
            }
        }
        assertContains(
            failure.message.orEmpty(),
            "OAuth session flow 'google' requires validate { ... } in sessions { ... }"
        )
    }

    @Test
    fun `missing callback throws`() {
        val failure = assertFailsWith<IllegalArgumentException> {
            HttpClient().use { c ->
                oauth2(name = "google") {
                    client = c
                    loginPath = "/login"
                    settings = testProviderSettings()
                }
            }
        }
        assertContains(failure.message.orEmpty(), "OAuth flow 'google' requires a callback route")
    }

    @Test
    fun `oauth form_post callback succeeds`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val scheme = oauth2(name = "test-oauth") {
            client = testClient
            loginPath = "/login"
            settings = testProviderSettings()
            callback("/callback") { call.respondText("form_post") }
        }
        mockOAuthServices()

        routing {
            install(scheme)
        }

        val authorizeResponse = testClient.get("/callback")
        assertEquals(HttpStatusCode.OK, authorizeResponse.status)
        val params = parseQueryString(authorizeResponse.bodyAsText())
        assertEquals("test_code", params["code"])

        val response = testClient.post("/callback") {
            header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
            setBody(
                listOf(
                    OAuth2RequestParameters.Code to params["code"]!!,
                    OAuth2RequestParameters.State to params["state"]!!,
                ).formUrlEncode()
            )
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("form_post", response.bodyAsText())
    }

    @Test
    fun `basic auth token request omits client secret from body`() = testApplication {
        var tokenAuthHeader: String? = null
        var tokenBodyClientSecret: String? = null
        externalServices {
            hosts("http://oauth.test") {
                routing {
                    get("/authorize") {
                        val state = call.parameters["state"]!!
                        call.respondText("code=test_code&state=$state", ContentType.Application.FormUrlEncoded)
                    }
                    post("/token") {
                        tokenAuthHeader = call.request.headers[HttpHeaders.Authorization]
                        tokenBodyClientSecret = call.receiveParameters()["client_secret"]
                        call.respondText(
                            "access_token=test_token&token_type=bearer",
                            ContentType.Application.FormUrlEncoded
                        )
                    }
                }
            }
        }

        val testClient = createClient { install(HttpCookies) }
        val scheme = oauth2(name = "test-oauth") {
            client = testClient
            settings = testProviderSettings { clientAuthentication = OAuth2ClientAuthentication.Basic }
            loginPath = "/login"
            callback("/callback") { call.respondText("done") }
        }

        routing {
            install(scheme)
        }

        val response = performOAuthFlow(testClient)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("Basic " + Base64.encode("test-client-id:test-client-secret".encodeToByteArray()), tokenAuthHeader)
        assertNull(tokenBodyClientSecret, "client_secret must not be sent in the body when Basic auth is used")
    }

    @Test
    fun `oauth callback rotates session id planted before login`() = testSessionIdRotation()

    @Test
    fun `oauth callback rotates session id when a sibling route has a by-value session of the same name`() =
        testSessionIdRotation(pathPrefix = "/account") {
            route("/shop") {
                install(Sessions) { cookie<OAuthSession>("user_session") }
            }
        }

    private fun testSessionIdRotation(
        pathPrefix: String = "",
        siblingRoutes: Route.() -> Unit = {},
    ) = testApplication {
        val storage = SessionStorageMemory()
        val testClient = createClient { install(HttpCookies) }
        val oauth = oauth2Session<OAuthPrincipal, OAuthSession>("test-oauth") {
            client = testClient
            settings = testProviderSettings()
            loginPath = "/login"
            callback("/callback") { call.respondText("ok") }
            sessions {
                name = "user_session"
                transport = SessionTransportType.CookieId(storage)
                sessionCreator = { OAuthSession(it.accessToken) }
                validate { OAuthPrincipal(it.accessToken, source = "session") }
            }
        }
        mockOAuthServices()

        routing {
            siblingRoutes()
            route(pathPrefix) {
                install(oauth)
                authenticateWith(oauth.session) {
                    get("/protected") { call.respondText(call.principal.token) }
                }
            }
        }

        // The attacker completes a login of their own to get a session ID known to them.
        val attackerCallback = performOAuthFlow(testClient, "$pathPrefix/login", "$pathPrefix/callback")
        assertEquals(HttpStatusCode.OK, attackerCallback.status)
        val plantedId = attackerCallback.setCookie().first { it.name == "user_session" }.value

        // The victim completes a login while the attacker's session ID is planted in their cookies.
        val victim = createClient { followRedirects = false }
        val victimLogin = victim.get("$pathPrefix/login")
        val state = Url(victimLogin.headers[HttpHeaders.Location]!!).parameters["state"]!!
        val stateCookie = victimLogin.setCookie().single()
        val victimCallback = victim.get("$pathPrefix/callback?code=test_code&state=$state") {
            header(HttpHeaders.Cookie, "user_session=$plantedId; ${stateCookie.name}=${stateCookie.value}")
        }
        assertEquals(HttpStatusCode.OK, victimCallback.status)
        val rotatedId = victimCallback.setCookie().first { it.name == "user_session" }.value

        assertNotEquals(plantedId, rotatedId, "authenticated session must not be stored under a pre-login session ID")
        assertFailsWith<NoSuchElementException>("planted session ID must be invalidated") { storage.read(plantedId) }

        val replay = victim.get("$pathPrefix/protected") { header(HttpHeaders.Cookie, "user_session=$plantedId") }
        assertEquals(HttpStatusCode.Unauthorized, replay.status)

        val victimAccess = victim.get("$pathPrefix/protected") { header(HttpHeaders.Cookie, "user_session=$rotatedId") }
        assertEquals(HttpStatusCode.OK, victimAccess.status)
    }

    @Test
    fun `oauth callback does not persist session when principal resolution fails`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val scheme = oauth2Session<OAuthPrincipal, OAuthSession>("test-oauth") {
            client = testClient
            settings = testProviderSettings()
            loginPath = "/login"
            callback("/callback") {
                call.respondText("success")
            }
            sessions {
                sessionCreator = { OAuthSession(it.accessToken) }
                validate { null }
            }
            onUnauthorized = {
                call.respondText("failed")
            }
        }
        mockOAuthServices()

        routing {
            install(scheme)
            authenticateWith(scheme.session) {
                get("/protected") { call.respondText(call.principal.token) }
            }
        }

        val authResponse = performOAuthFlow(testClient)
        assertEquals(HttpStatusCode.OK, authResponse.status)
        assertEquals("failed", authResponse.bodyAsText())

        assertEquals(HttpStatusCode.Unauthorized, testClient.get("/protected").status)
    }

    @Test
    fun `nested failure handling invokes the handler once`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val causes = mutableListOf<String>()
        // A logging-only handler: it records the cause but never responds, so the call stays unhandled
        // until processFailure falls through to its own response.
        val failureHandler = UnauthorizedHandler { cause ->
            causes += (cause as? AuthenticationFailedCause.Error)?.message ?: cause.toString()
        }

        val scheme = oauth2Session<OAuthPrincipal, OAuthSession>("test-oauth") {
            client = testClient
            settings = testProviderSettings()
            loginPath = "/login"
            callback("/callback") { call.respondText("success") }
            sessions {
                // Mirrors a session creator that reports a specific cause before giving up,
                // leaving the generic "failed to create session" path to the flow itself.
                sessionCreator = {
                    call.authentication.processFailure(
                        AuthenticationFailedCause.Error("token rejected"),
                        failureHandler
                    )
                    null
                }
                validate { OAuthPrincipal(it.accessToken, "test") }
            }
            onUnauthorized = failureHandler
        }
        mockOAuthServices()

        routing { install(scheme) }

        val response = performOAuthFlow(testClient)

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        // The nested processFailure completes the call, so the flow's own failure path must not run again.
        assertEquals(listOf("token rejected"), causes)
    }

    @Test
    fun `oauth callback propagates session creator exceptions instead of failing authentication`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        var unauthorizedCalls = 0

        val scheme = oauth2Session<OAuthPrincipal, OAuthSession>("test-oauth") {
            client = testClient
            settings = testProviderSettings()
            loginPath = "/login"
            callback("/callback") { call.respondText("success") }
            sessions {
                sessionCreator = { error("session creator failed") }
                validate { OAuthPrincipal(it.accessToken, "test") }
            }
            onUnauthorized = {
                unauthorizedCalls++
                call.respondText("failed")
            }
        }
        mockOAuthServices()

        routing { install(scheme) }

        // Throwing is not a way to reject a callback: the exception reaches the routing pipeline, so applications
        // that want a different response handle it in the creator or with StatusPages.
        val response = performOAuthFlow(testClient)
        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertEquals(0, unauthorizedCalls)
    }

    private fun oauthWithCallbackPath(testClient: HttpClient, loginPath: String, callbackPath: String) =
        oauth2("social") {
            client = testClient
            settings = testProviderSettings()
            this.loginPath = loginPath
            callback(callbackPath) { call.respondText("done") }
        }

    @Test
    fun `login redirect and token request use the substituted callback path`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val scheme = oauthWithCallbackPath(testClient, "/login/{provider}", "/callback/{provider}")
        val redirectUris = mutableListOf<String>()
        mockOAuthServices(redirectUris = redirectUris)
        routing { install(scheme) }

        val response = performOAuthFlow(testClient, loginPath = "/login/google", callbackPath = "/callback/google")

        assertEquals("done", response.bodyAsText())
        assertEquals(List(2) { "http://localhost/callback/google" }, redirectUris)
    }

    @Test
    fun `callback path parameter missing from the login request fails`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val scheme = oauthWithCallbackPath(testClient, "/login", "/callback/{id}")
        mockOAuthServices()
        routing { install(scheme) }

        val response = testClient.get("/login")
        assertEquals(HttpStatusCode.InternalServerError, response.status)
    }

    @Test
    fun `repeated callback path parameter is substituted in order`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        val scheme = oauthWithCallbackPath(testClient, "/login/{x}/b/{x}", "/callback/{x}/b/{x}")
        val redirectUris = mutableListOf<String>()
        mockOAuthServices(redirectUris = redirectUris)
        routing { install(scheme) }
        performOAuthFlow(testClient, loginPath = "/login/1/b/2", callbackPath = "/callback/1/b/2")
        assertEquals(List(2) { "http://localhost/callback/1/b/2" }, redirectUris)
    }

    @Test
    fun `login sets an HttpOnly state cookie named after the settings`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        routing { install(stateCheckedOAuth(testClient)) }

        val browser = createClient { followRedirects = false }
        val login = browser.get("/login")
        val state = Url(login.headers[HttpHeaders.Location]!!).parameters["state"]
        val stateCookie = login.setCookie().single()

        assertEquals("KTOR_OAUTH_STATE_TEST-PROVIDER", stateCookie.name)
        assertEquals(state, stateCookie.value)
        assertTrue(stateCookie.httpOnly)
        assertEquals("Lax", stateCookie.extensions["SameSite"])
    }

    @Test
    fun `callback without the state cookie is rejected`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        routing { install(stateCheckedOAuth(testClient)) }
        mockOAuthServices()

        val browserWithoutCookies = createClient {}
        val params = parseQueryString(browserWithoutCookies.get("/login").bodyAsText())
        val response = browserWithoutCookies.get("/callback?code=${params["code"]!!}&state=${params["state"]!!}")

        assertEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun `callback with a state other than the cookie is rejected`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        routing { install(stateCheckedOAuth(testClient)) }
        mockOAuthServices()

        val params = parseQueryString(testClient.get("/login").bodyAsText())
        val response = testClient.get("/callback?code=${params["code"]!!}&state=forged-state")

        assertEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun `callback state is accepted only once`() = testApplication {
        val testClient = createClient { install(HttpCookies) }
        routing { install(stateCheckedOAuth(testClient)) }
        mockOAuthServices()

        val params = parseQueryString(testClient.get("/login").bodyAsText())
        val callbackUrl = "/callback?code=${params["code"]!!}&state=${params["state"]!!}"

        assertEquals(HttpStatusCode.OK, testClient.get(callbackUrl).status)
        assertEquals(HttpStatusCode.Forbidden, testClient.get(callbackUrl).status)
    }

    @Test
    fun `custom state binding replaces the state cookie`() = testApplication {
        val boundStates = mutableListOf<String>()
        val binding = object : OAuth2StateBinding {
            override suspend fun bind(call: ApplicationCall, state: String) {
                boundStates += state
            }

            override suspend fun verify(call: ApplicationCall, state: String?): Boolean = state in boundStates
        }
        val testClient = createClient { install(HttpCookies) }
        routing { install(stateCheckedOAuth(testClient, testProviderSettings { stateBinding = binding })) }
        mockOAuthServices()

        val browserWithoutCookies = createClient {}
        val response = performOAuthFlow(browserWithoutCookies)

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(1, boundStates.size)
    }

    private fun stateCheckedOAuth(
        testClient: HttpClient,
        settings: OAuthServerSettings.OAuth2ServerSettings = testProviderSettings(),
    ) = oauth2(name = "test-oauth") {
        client = testClient
        this.settings = settings
        loginPath = "/login"
        onUnauthorized = { call.respondText("rejected", status = HttpStatusCode.Forbidden) }
        callback("/callback") { call.respondText("done") }
    }
}

private fun testProviderSettings(
    configure: OAuth2ServerSettingsConfig.() -> Unit = {}
): OAuthServerSettings.OAuth2ServerSettings = oauth2Settings("test-provider") {
    authorizeUrl = "http://oauth.test/authorize"
    accessTokenUrl = "http://oauth.test/token"
    clientId = "test-client-id"
    clientSecret = "test-client-secret"
    configure()
}

private object AcceptAnyState : OAuth2StateBinding {
    override suspend fun bind(call: ApplicationCall, state: String) {}

    override suspend fun verify(call: ApplicationCall, state: String?): Boolean = true
}
