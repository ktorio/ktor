/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.auth

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.utils.*
import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.test.dispatcher.*
import io.ktor.utils.io.ConnectionClosedException
import io.ktor.utils.io.ExperimentalKtorApi
import kotlinx.coroutines.*
import kotlin.io.encoding.Base64
import kotlin.test.*

class OAuthPushedAuthorizationRequestTest {
    @Test
    fun `pushes the completed authorization request before redirecting`() = testApplication {
        val requestUri = "https://refs.example/requests/a%2Fb?value=one+two&v=2"
        var stateCreated: String? = null
        var interceptorCalls = 0
        var pushedParameters = Parameters.Empty
        configureOAuth(
            settings(
                pushedAuthorizationRequestUrl = "$ParUrl?tenant=example",
                onStateCreated = { _, state -> stateCreated = state },
                authorizeUrlInterceptor = {
                    interceptorCalls++
                    assertEquals(stateCreated, parameters["state"])
                    parameters.append("code_challenge", "challenge")
                    parameters.append("code_challenge_method", "S256")
                }
            )
        )
        parEndpoint {
            assertEquals(ContentType.Application.FormUrlEncoded, call.request.contentType().withoutParameters())
            assertNull(call.request.headers["X-Token-Only"])
            assertEquals(parametersOf("tenant", "example"), call.request.queryParameters)
            pushedParameters = call.receiveParameters()
            call.respondPar(requestUri)
        }

        val response = noRedirectsClient().get("/login")
        assertEquals(HttpStatusCode.Found, response.status)
        val redirect = Url(assertNotNull(response.headers[HttpHeaders.Location]))
        assertEquals(Url(Provider).host, redirect.host)
        assertEquals("/authorize", redirect.encodedPath)
        assertEquals(
            parametersOf("client_id" to listOf("client"), "request_uri" to listOf(requestUri)),
            redirect.parameters
        )
        assertEquals(1, interceptorCalls)
        assertEquals("client", pushedParameters["client_id"])
        assertEquals("secret", pushedParameters["client_secret"])
        assertEquals("code", pushedParameters["response_type"])
        assertEquals("https://application.test/callback", pushedParameters["redirect_uri"])
        assertEquals("profile email", pushedParameters["scope"])
        assertEquals(stateCreated, pushedParameters["state"])
        assertEquals("challenge", pushedParameters["code_challenge"])
        assertEquals("S256", pushedParameters["code_challenge_method"])
        assertEquals(listOf("https://api.one", "https://api.two"), pushedParameters.getAll("resource"))
        assertNull(pushedParameters["grant_type"])
        assertNull(pushedParameters["token_only"])
        assertNull(pushedParameters["request_uri"])
        assertNull(pushedParameters["tenant"])
    }

    @Test
    fun `PAR and the token exchange use the same form encoded Basic credentials`() = testApplication {
        val clientId = "client: é"
        val credentials = "client%3A+%C3%A9:s%3Ae%2Bcret"
        val authorization = "Basic ${Base64.encode(credentials.encodeToByteArray())}"
        var state: String? = null
        configureOAuth(
            settings(
                clientId = clientId,
                clientSecret = "s:e+cret",
                basicAuth = true,
                verifyState = { _, callbackState -> callbackState == state }
            )
        )
        externalServices {
            hosts(Provider) {
                routing {
                    post("/par") {
                        assertEquals(authorization, call.request.headers[HttpHeaders.Authorization])
                        val parameters = call.receiveParameters()
                        assertEquals(clientId, parameters["client_id"])
                        assertNull(parameters["client_secret"])
                        state = assertNotNull(parameters["state"])
                        call.respondPar()
                    }
                    post("/token") {
                        assertEquals(authorization, call.request.headers[HttpHeaders.Authorization])
                        val parameters = call.receiveParameters()
                        assertEquals(clientId, parameters["client_id"])
                        assertNull(parameters["client_secret"])
                        assertEquals("authorization_code", parameters["grant_type"])
                        assertEquals("code", parameters["code"])
                        call.respondText("""{"access_token":"token"}""", ContentType.Application.Json)
                    }
                }
            }
        }

        val browser = noRedirectsClient()
        assertEquals(HttpStatusCode.Found, browser.get("/login").status)
        val callback = browser.get("/callback") {
            url {
                parameters.append("code", "code")
                parameters.append("state", assertNotNull(state))
            }
        }
        assertEquals(HttpStatusCode.OK, callback.status)
        assertEquals("authenticated", callback.bodyAsText())
    }

    @Test
    fun `redirect preserves the encoded endpoint query without exposing pushed values`() = testApplication {
        val endpointQuery = "tenant=two%20words&route=%2fexample"
        configureOAuth(
            settings(
                authorizeUrl = "$Provider/authorize?$endpointQuery",
                authorizeUrlInterceptor = {
                    parameters.append("resource", "https://api.private")
                    parameters.append("login_hint", "user@example.test")
                }
            )
        )
        parEndpoint {
            val parameters = call.receiveParameters()
            assertNull(parameters["tenant"])
            assertNull(parameters["route"])
            assertEquals("user@example.test", parameters["login_hint"])
            assertEquals(
                listOf("https://api.one", "https://api.two", "https://api.private"),
                parameters.getAll("resource")
            )
            call.respondPar()
        }

        val redirect = Url(assertNotNull(noRedirectsClient().get("/login").headers[HttpHeaders.Location]))
        assertContains(redirect.encodedQuery, endpointQuery)
        assertEquals("client", redirect.parameters["client_id"])
        assertEquals(RequestUri, redirect.parameters["request_uri"])
        assertEquals(setOf("tenant", "route", "client_id", "request_uri"), redirect.parameters.names())
    }

    @Test
    fun `invalid grant retries authorization with a fresh pushed request`() = testApplication {
        var pushes = 0
        var tokenFailures = 0
        val states = mutableSetOf<String>()
        configureOAuth(
            settings(verifyState = { _, state -> state != null && state in states }),
            failureHandler = {
                assertIs<OAuth2InvalidGrantError>(it)
                tokenFailures++
            }
        )
        externalServices {
            hosts(Provider) {
                routing {
                    post("/par") {
                        states += assertNotNull(call.receiveParameters()["state"])
                        call.respondPar("$RequestUri-${++pushes}")
                    }
                    post("/token") {
                        call.respondText(
                            """{"error":"invalid_grant"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.BadRequest
                        )
                    }
                }
            }
        }

        val browser = noRedirectsClient()
        val first = Url(assertNotNull(browser.get("/login").headers[HttpHeaders.Location]))
        val retry = browser.get("/callback") {
            url {
                parameters.append("code", "code")
                parameters.append("state", states.single())
            }
        }
        assertEquals(HttpStatusCode.Found, retry.status)
        val second = Url(assertNotNull(retry.headers[HttpHeaders.Location]))
        assertEquals("$RequestUri-1", first.parameters["request_uri"])
        assertEquals(
            parametersOf("client_id" to listOf("client"), "request_uri" to listOf("$RequestUri-2")),
            second.parameters
        )
        assertEquals(1, tokenFailures)
        assertEquals(2, pushes)
        assertEquals(2, states.size)
    }

    @Test
    fun `PAR sends client assertion parameters without an empty client secret`() = testApplication {
        val assertionType = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
        configureOAuth(
            settings(
                clientSecret = "",
                authorizeUrlInterceptor = {
                    parameters.append("client_assertion_type", assertionType)
                    parameters.append("client_assertion", "assertion")
                }
            )
        )
        parEndpoint {
            val parameters = call.receiveParameters()
            assertNull(call.request.headers[HttpHeaders.Authorization])
            assertNull(parameters["client_secret"])
            assertEquals(assertionType, parameters["client_assertion_type"])
            assertEquals("assertion", parameters["client_assertion"])
            call.respondPar()
        }

        assertEquals(HttpStatusCode.Found, noRedirectsClient().get("/login").status)
    }

    @OptIn(ExperimentalKtorApi::class)
    @Test
    fun `typed OAuth flow resolves PAR settings and completes the callback`() = testApplication {
        var pushes = 0
        var pushedParameters = Parameters.Empty
        val oauthClient = noRedirectsClient()
        val clientId = "client: +%&="
        val clientSecret = "secret: +=&%"
        val oauthSettings = settings(
            clientId = clientId,
            clientSecret = clientSecret,
            verifyState = { _, state -> state == pushedParameters["state"] },
            extraTokenParametersProvider = { _, callback ->
                assertEquals(pushedParameters["state"], callback.state)
                listOf("code_verifier" to "verifier")
            }
        )
        val flow = oauth2("oauth") {
            client = oauthClient
            providerLookup = {
                yield()
                oauthSettings
            }
            loginPath = "/login"
            callback("/callback") { token -> call.respondText(token.accessToken) }
        }
        routing { install(flow) }
        externalServices {
            hosts(Provider) {
                routing {
                    post("/par") {
                        pushes++
                        pushedParameters = call.receiveParameters()
                        assertEquals(clientId, pushedParameters["client_id"])
                        assertEquals(clientSecret, pushedParameters["client_secret"])
                        assertNull(pushedParameters["code_verifier"])
                        call.respondPar()
                    }
                    post("/token") {
                        assertTrue(call.request.queryParameters.isEmpty())
                        assertEquals(
                            ContentType.Application.FormUrlEncoded,
                            call.request.contentType().withoutParameters()
                        )
                        val parameters = call.receiveParameters()
                        assertEquals(clientId, parameters["client_id"])
                        assertEquals(clientSecret, parameters["client_secret"])
                        assertEquals("code", parameters["code"])
                        assertEquals("verifier", parameters["code_verifier"])
                        assertEquals(pushedParameters["state"], parameters["state"])
                        assertEquals(pushedParameters["redirect_uri"], parameters["redirect_uri"])
                        call.respondText(
                            """{"access_token":"token","token_type":"Bearer"}""",
                            ContentType.Application.Json
                        )
                    }
                }
            }
        }

        val browser = noRedirectsClient()
        val response = browser.get("/login")
        assertEquals(HttpStatusCode.Found, response.status)
        val redirect = Url(assertNotNull(response.headers[HttpHeaders.Location]))
        assertEquals(
            parametersOf("client_id" to listOf(clientId), "request_uri" to listOf(RequestUri)),
            redirect.parameters
        )
        assertEquals("/callback", Url(assertNotNull(pushedParameters["redirect_uri"])).encodedPath)

        val callback = browser.get("/callback") {
            url {
                parameters.append("code", "code")
                parameters.append("state", assertNotNull(pushedParameters["state"]))
            }
        }
        assertEquals(HttpStatusCode.OK, callback.status)
        assertEquals("token", callback.bodyAsText())
        assertEquals(1, pushes)
    }

    @OptIn(ExperimentalKtorApi::class)
    @Test
    fun `typed OAuth flow forwards PAR errors to onUnauthorized`() = testApplication {
        val oauthClient = noRedirectsClient()
        val oauthSettings = settings()
        val flow = oauth2("oauth") {
            client = oauthClient
            settings = oauthSettings
            loginPath = "/login"
            callback("/callback") { call.respondText("authenticated") }
            onUnauthorized = { cause ->
                val failure = assertIs<AuthenticationFailedCause.Error>(cause)
                call.respondText(failure.message, status = HttpStatusCode.BadGateway)
            }
        }
        routing { install(flow) }
        parEndpoint {
            call.respondText(
                """{"error":"invalid_request"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest
            )
        }

        val response = noRedirectsClient().get("/login")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertContains(response.bodyAsText(), "invalid_request")
        assertNull(response.headers[HttpHeaders.Location])
    }

    @Test
    fun `disabled PAR keeps the ordinary authorization redirect`() = testApplication {
        val oauthSettings = settings(
            pushedAuthorizationRequestUrl = null,
            authorizeUrl = "$Provider/authorize?tenant=example",
            authorizeUrlInterceptor = { parameters.append("login_hint", "user@example.test") }
        )
        assertEquals(HttpMethod.Get, oauthSettings.requestMethod)
        configureOAuth(oauthSettings, oauthClient = client)

        val redirect = Url(assertNotNull(noRedirectsClient().get("/login").headers[HttpHeaders.Location]))
        assertEquals("example", redirect.parameters["tenant"])
        assertEquals("user@example.test", redirect.parameters["login_hint"])
        assertEquals("code", redirect.parameters["response_type"])
        assertNotNull(redirect.parameters["state"])
        assertEquals("profile email", redirect.parameters["scope"])
        assertNull(redirect.parameters["request_uri"])
    }

    @Test
    fun `OAuth errors reach fallback even when the HTTP client expects success`() = testApplication {
        val failures = mutableListOf<AuthenticationFailedCause.Error>()
        configureOAuth(
            settings(),
            oauthClient = createClient {
                expectSuccess = true
                followRedirects = false
            },
            failureHandler = {
                failures += it
                respond(HttpStatusCode.BadGateway)
            }
        )
        parEndpoint {
            call.respondText(
                """{"error":"invalid_request","error_description":"Unsupported scope"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest
            )
        }

        val response = noRedirectsClient().get("/login")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertNull(response.headers[HttpHeaders.Location])
        assertEquals(1, failures.size)
        val message = failures.single().message
        assertContains(message, "Failed to push OAuth2 authorization request")
        assertContains(message, "error code = invalid_request")
        assertContains(message, "Unsupported scope")
    }

    @Test
    fun `PAR failure leaves other challenges available when fallback does not respond`() = testApplication {
        val oauthClient = noRedirectsClient()
        var failed = false
        application {
            install(Authentication) {
                oauth("oauth") {
                    client = oauthClient
                    settings = settings()
                    urlProvider = { "https://application.test/callback" }
                    fallback = { failed = true }
                }
                basic("basic") {
                    realm = "alternative"
                    validate { null }
                }
            }
        }
        routing {
            authenticate("oauth", "basic") {
                get("/login") { call.respondText("authenticated") }
            }
        }
        parEndpoint {
            call.respondText("""{"error":"invalid_request"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
        }

        val response = noRedirectsClient().get("/login")
        assertTrue(failed)
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val header = assertNotNull(response.headers[HttpHeaders.WWWAuthenticate])
        val challenge = assertIs<HttpAuthHeader.Parameterized>(parseAuthorizationHeader(header))
        assertEquals(AuthScheme.Basic, challenge.authScheme)
        assertEquals("alternative", challenge.parameter("realm"))
    }

    @Test
    fun `PAR failure stops other challenges when fallback responds`() = testApplication {
        val oauthClient = noRedirectsClient()
        var otherChallengeQueued = false
        var otherChallengeRan = false
        application {
            install(Authentication) {
                oauth("oauth") {
                    client = oauthClient
                    settings = settings()
                    urlProvider = { "https://application.test/callback" }
                    fallback = { respondText("PAR failed", status = HttpStatusCode.BadGateway) }
                }
                provider("alternative") {
                    authenticate { context ->
                        context.challenge("alternative", AuthenticationFailedCause.NoCredentials) { _, _ ->
                            otherChallengeRan = true
                        }
                        otherChallengeQueued = true
                    }
                }
            }
        }
        routing {
            authenticate("oauth", "alternative") {
                get("/login") { call.respondText("authenticated") }
            }
        }
        parEndpoint {
            call.respondText("""{"error":"invalid_request"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
        }

        val response = noRedirectsClient().get("/login")
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("PAR failed", response.bodyAsText())
        assertTrue(otherChallengeQueued)
        assertFalse(otherChallengeRan, "The next challenge ran after the PAR fallback responded")
    }

    @Test
    fun `rejects unsuccessful or malformed PAR responses`() = runTestWithRealTime {
        fun json(body: String, status: HttpStatusCode = HttpStatusCode.Created): TextContent =
            TextContent(body, ContentType.Application.Json, status)

        val successBody = """{"request_uri":"$RequestUri","expires_in":60}"""
        val responses = listOf(
            json(successBody, HttpStatusCode.OK) to "201 Created",
            json("{}", HttpStatusCode.TooManyRequests) to "429",
            json("""{"error":"invalid_grant"}""", HttpStatusCode.BadRequest) to "invalid_grant",
            json("{}") to "request_uri",
            json("""{"request_uri":"   ","expires_in":60}""") to "request_uri",
            json("""{"request_uri":123,"expires_in":60}""") to "request_uri",
            json("""{"request_uri":"relative-reference","expires_in":60}""") to "request_uri",
            json("""{"request_uri":"urn:example:contains space","expires_in":60}""") to "request_uri",
            json("""{"request_uri":"urn:example:%ZZ","expires_in":60}""") to "request_uri",
            json("""{"request_uri":"$RequestUri"}""") to "expires_in",
            json("""{"request_uri":"$RequestUri","expires_in":0}""") to "expires_in",
            json("""{"request_uri":"$RequestUri","expires_in":"60"}""") to "expires_in",
            json("""{"request_uri":"$RequestUri","expires_in":1.5}""") to "expires_in",
            json("not json") to "JSON",
            TextContent(successBody, ContentType.Text.Plain, HttpStatusCode.Created) to "non-JSON"
        )
        for ((parResponse, expectedError) in responses) {
            runTestApplication {
                var pushes = 0
                var failure: AuthenticationFailedCause.Error? = null
                configureOAuth(
                    settings(),
                    failureHandler = { failure = it }
                )
                parEndpoint {
                    pushes++
                    call.respond(parResponse)
                }

                val response = noRedirectsClient().get("/login")
                assertEquals(HttpStatusCode.Unauthorized, response.status, parResponse.text)
                assertNull(response.headers[HttpHeaders.Location], parResponse.text)
                assertEquals(1, pushes, parResponse.text)
                assertContains(assertNotNull(failure).message, expectedError, message = parResponse.text)
            }
        }
    }

    @Test
    fun `PAR rejects a redirect enabled client at startup`() = runTestWithRealTime {
        val failure = assertFailsWith<IllegalArgumentException> {
            runTestApplication { configureOAuth(settings(), oauthClient = client) }
        }
        assertContains(failure.message.orEmpty(), "followRedirects = false")
    }

    @Test
    fun `authorization interceptor errors keep their HTTP status with PAR`() = testApplication {
        configureOAuth(settings(authorizeUrlInterceptor = { throw BadRequestException("Invalid login hint") }))

        assertEquals(HttpStatusCode.BadRequest, noRedirectsClient().get("/login").status)
    }

    @Test
    fun `a PAR redirect fails without a second request`() = testApplication {
        var pushes = 0
        var redirectedRequests = 0
        var failure: AuthenticationFailedCause.Error? = null
        configureOAuth(settings(), failureHandler = { failure = it })
        externalServices {
            hosts(Provider) {
                routing {
                    post("/par") {
                        pushes++
                        call.response.header(HttpHeaders.Location, "$Provider/redirected")
                        call.respond(HttpStatusCode.TemporaryRedirect)
                    }
                    route("/redirected") {
                        handle {
                            redirectedRequests++
                            call.respondPar()
                        }
                    }
                }
            }
        }

        val response = noRedirectsClient().get("/login")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertNull(response.headers[HttpHeaders.Location])
        assertContains(assertNotNull(failure).message, "307")
        assertEquals(1, pushes)
        assertEquals(0, redirectedRequests)
    }

    @Test
    fun `rejects invalid authorization parameters before pushing`() = runTestWithRealTime {
        val interceptors: List<URLBuilder.(ApplicationRequest) -> Unit> = listOf(
            { parameters.append("request_uri", "urn:old") },
            { parameters.remove("client_id") },
            { parameters["client_id"] = "other" },
            { parameters.append("client_id", "client") },
            { parameters.append("client_secret", "conflicting-secret") },
            { parameters.append("client_assertion", "conflicting-assertion") },
            { parameters.append("client_assertion_type", "conflicting-assertion-type") }
        )
        for (interceptor in interceptors) {
            runTestApplication {
                var pushes = 0
                configureOAuth(settings(authorizeUrlInterceptor = interceptor))
                parEndpoint {
                    pushes++
                    call.respondPar()
                }

                val response = noRedirectsClient().get("/login")
                assertEquals(HttpStatusCode.InternalServerError, response.status)
                assertNull(response.headers[HttpHeaders.Location])
                assertEquals(0, pushes)
            }
        }
    }

    @Test
    fun `cancellation is not converted to an authentication failure`() = testApplication {
        val closed = ConnectionClosedException()
        val cancellation = CancellationException("Cancelled PAR", closed)
        var fallbackCalled = false
        val oauthClient = noRedirectsClient()
        oauthClient.plugin(HttpSend).intercept {
            currentCoroutineContext().cancel(cancellation)
            throw cancellation
        }
        val provider = OAuthAuthenticationProvider.Config("oauth", null).apply {
            client = oauthClient
            settings = settings()
            urlProvider = { "https://application.test/callback" }
            fallback = { fallbackCalled = true }
        }.build()
        routing {
            get("/probe") {
                val context = AuthenticationContext(call)
                provider.onAuthenticate(context)
                val failure = assertFailsWith<CancellationException> {
                    coroutineScope { context.executeChallenges(call) }
                }
                assertIs<ConnectionClosedException>(failure.unwrapCancellationException())
                assertFalse(fallbackCalled)
                assertTrue(context.allErrors.isEmpty())
                call.respond(HttpStatusCode.OK)
            }
        }

        assertEquals(HttpStatusCode.OK, noRedirectsClient().get("/probe").status)
    }

    @Test
    fun `a PAR request timeout reaches fallback while the call is active`() = testApplication {
        val oauthClient = noRedirectsClient()
        oauthClient.plugin(HttpSend).intercept {
            throw CancellationException("PAR request timed out", HttpRequestTimeoutException(ParUrl, 1_000))
        }
        configureOAuth(
            settings(),
            oauthClient = oauthClient,
            failureHandler = { respondText("PAR timed out", status = HttpStatusCode.GatewayTimeout) }
        )

        val response = noRedirectsClient().get("/login")
        assertEquals(HttpStatusCode.GatewayTimeout, response.status)
        assertEquals("PAR timed out", response.bodyAsText())
    }

    @Test
    fun `PAR settings require an absolute HTTPS PAR endpoint URL`() {
        for (url in listOf("http://provider.test/par", "https://")) {
            val failure = assertFailsWith<IllegalArgumentException> {
                settings(pushedAuthorizationRequestUrl = url)
            }
            assertContains(failure.message.orEmpty(), "absolute HTTPS PAR endpoint URL")
        }
        assertFailsWith<URLParserException> {
            settings(pushedAuthorizationRequestUrl = "https://provider.test:invalid/par")
        }
    }

    @Test
    fun `retains the settings constructor with a trailing token parameter provider`() {
        val settings = OAuthServerSettings.OAuth2ServerSettings(
            name = "provider",
            authorizeUrl = "$Provider/authorize",
            accessTokenUrl = "$Provider/token",
            clientId = "client",
            clientSecret = "secret",
            verifyState = { _, _ -> true }
        ) { _, callback -> listOf("callback_code" to callback.token) }

        assertNull(settings.pushedAuthorizationRequestUrl)
        assertEquals(HttpMethod.Get, settings.requestMethod)
    }

    @Test
    fun `PAR settings require a token form POST over HTTPS`() {
        fun invalidTokenSettings(
            method: HttpMethod = HttpMethod.Post,
            passParamsInURL: Boolean = false,
            tokenUrl: String = "$Provider/token"
        ): IllegalArgumentException = assertFailsWith {
            OAuthServerSettings.OAuth2ServerSettings(
                name = "provider",
                authorizeUrl = "$Provider/authorize",
                accessTokenUrl = tokenUrl,
                pushedAuthorizationRequestUrl = ParUrl,
                requestMethod = method,
                clientId = "client",
                clientSecret = "secret",
                passParamsInURL = passParamsInURL,
                verifyState = { _, _ -> false }
            )
        }

        assertContains(invalidTokenSettings(method = HttpMethod.Get).message.orEmpty(), "form POST")
        assertContains(invalidTokenSettings(passParamsInURL = true).message.orEmpty(), "form POST")
        assertContains(
            invalidTokenSettings(tokenUrl = "http://provider.test/token").message.orEmpty(),
            "absolute HTTPS"
        )
        assertContains(invalidTokenSettings(tokenUrl = "https://").message.orEmpty(), "absolute HTTPS")
    }

    @Test
    fun `a PAR callback rejected by the state verifier skips the token request`() = testApplication {
        var pushedState: String? = null
        var checkedState: String? = null
        var tokenRequests = 0
        val oauthClient = noRedirectsClient()
        oauthClient.plugin(HttpSend).intercept { request ->
            if (request.url.encodedPath == "/token") tokenRequests++
            execute(request)
        }
        configureOAuth(
            settings(verifyState = { _, state ->
                checkedState = state
                false
            }),
            oauthClient = oauthClient
        )
        parEndpoint {
            pushedState = call.receiveParameters()["state"]
            call.respondPar()
        }

        val browser = noRedirectsClient()
        assertEquals(HttpStatusCode.Found, browser.get("/login").status)
        val callback = browser.get("/callback") {
            url {
                parameters.append("code", "code")
                parameters.append("state", assertNotNull(pushedState))
            }
        }

        assertEquals(HttpStatusCode.Unauthorized, callback.status)
        assertEquals(assertNotNull(pushedState), checkedState)
        assertEquals(0, tokenRequests)
    }

    private fun settings(
        pushedAuthorizationRequestUrl: String? = ParUrl,
        authorizeUrl: String = "$Provider/authorize",
        clientId: String = "client",
        clientSecret: String = "secret",
        basicAuth: Boolean = false,
        onStateCreated: suspend (ApplicationCall, String) -> Unit = { _, _ -> },
        authorizeUrlInterceptor: URLBuilder.(ApplicationRequest) -> Unit = {},
        verifyState: suspend (ApplicationCall, String?) -> Boolean = { _, _ -> false },
        extraTokenParametersProvider: suspend (
            ApplicationCall,
            OAuthCallback.TokenSingle
        ) -> List<Pair<String, String>> = { _, _ -> emptyList() }
    ) = OAuthServerSettings.OAuth2ServerSettings(
        name = "provider",
        authorizeUrl = authorizeUrl,
        accessTokenUrl = "$Provider/token",
        clientId = clientId,
        clientSecret = clientSecret,
        defaultScopes = listOf("profile", "email"),
        accessTokenRequiresBasicAuth = basicAuth,
        extraAuthParameters = listOf("resource" to "https://api.one", "resource" to "https://api.two"),
        extraTokenParameters = listOf("token_only" to "value"),
        accessTokenInterceptor = { header("X-Token-Only", "value") },
        onStateCreated = onStateCreated,
        authorizeUrlInterceptor = authorizeUrlInterceptor,
        pushedAuthorizationRequestUrl = pushedAuthorizationRequestUrl,
        verifyState = verifyState,
        extraTokenParametersProvider = extraTokenParametersProvider
    )

    private fun ApplicationTestBuilder.configureOAuth(
        settings: OAuthServerSettings.OAuth2ServerSettings,
        oauthClient: HttpClient = noRedirectsClient(),
        failureHandler: suspend ApplicationCall.(AuthenticationFailedCause.Error) -> Unit = {}
    ) {
        application {
            install(Authentication) {
                oauth("oauth") {
                    client = oauthClient
                    this.settings = settings
                    urlProvider = { "https://application.test/callback" }
                    fallback = failureHandler
                }
            }
        }
        routing {
            authenticate("oauth") {
                get("/login") { call.respondText("authenticated") }
                get("/callback") { call.respondText("authenticated") }
            }
        }
    }

    private fun ApplicationTestBuilder.noRedirectsClient(): HttpClient = createClient { followRedirects = false }

    private fun ApplicationTestBuilder.parEndpoint(handler: RoutingHandler) {
        externalServices {
            hosts(Provider) {
                routing { post("/par", handler) }
            }
        }
    }

    private suspend fun ApplicationCall.respondPar(requestUri: String = RequestUri) {
        respondText(
            """{"request_uri":"$requestUri","expires_in":60}""",
            ContentType.Application.Json,
            HttpStatusCode.Created
        )
    }

    private companion object {
        const val Provider = "https://provider.test"
        const val ParUrl = "$Provider/par"
        const val RequestUri = "urn:example:reference"
    }
}
