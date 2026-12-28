/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.auth

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.cookies.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.ktor.server.testing.*
import io.ktor.test.*
import io.ktor.util.*
import io.ktor.utils.io.charsets.*
import io.ktor.utils.io.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

class OAuth2Test {

    private fun ApplicationTestBuilder.noRedirectsClient() = createClient { followRedirects = false }

    private val DefaultSettings = OAuthServerSettings.OAuth2ServerSettings(
        name = "oauth2",
        authorizeUrl = "https://login-server-com/authorize",
        accessTokenUrl = "https://login-server-com/oauth/access_token",
        clientId = "clientId1",
        clientSecret = "clientSecret1"
    )

    private val DefaultSettingsWithScopes = OAuthServerSettings.OAuth2ServerSettings(
        name = "oauth2",
        authorizeUrl = "https://login-server-com/authorize",
        accessTokenUrl = "https://login-server-com/oauth/access_token",
        clientId = "clientId1",
        clientSecret = "clientSecret1",
        defaultScopes = listOf("http://example.com/scope1", "http://example.com/scope2")
    )

    private val DefaultSettingsWithExtraParameters = OAuthServerSettings.OAuth2ServerSettings(
        name = "oauth2",
        authorizeUrl = "https://login-server-com/authorize",
        accessTokenUrl = "https://login-server-com/oauth/access_token",
        clientId = "clientId1",
        clientSecret = "clientSecret1",
        extraAuthParameters = listOf("a" to "a1", "a" to "a2", "b" to "b1"),
    )

    private val DefaultSettingsWithInterceptor = OAuthServerSettings.OAuth2ServerSettings(
        name = "oauth2",
        authorizeUrl = "https://login-server-com/authorize",
        accessTokenUrl = "https://login-server-com/oauth/access_token",
        clientId = "clientId1",
        clientSecret = "clientSecret1",
        authorizeUrlInterceptor = {
            parameters.append("custom", "value1")
        }
    )

    private val DefaultSettingsWithMethodPost = OAuthServerSettings.OAuth2ServerSettings(
        name = "oauth2",
        authorizeUrl = "https://login-server-com/authorize",
        accessTokenUrl = "https://login-server-com/oauth/access_token",
        clientId = "clientId1",
        clientSecret = "clientSecret1",
        requestMethod = HttpMethod.Post
    )

    // Started only by the tests that use it; tearDown() closes the client once startup has finished
    private val testClientDelegate = lazy { createTestOAuth2Server() }
    private val testClient by testClientDelegate

    private fun createTestOAuth2Server() = createOAuth2Server(
        object : OAuth2Server {
            override fun requestToken(
                clientId: String,
                clientSecret: String,
                grantType: String,
                state: String?,
                code: String?,
                redirectUri: String?,
                userName: String?,
                password: String?
            ): OAuthAccessTokenResponse.OAuth2 {
                if (clientId != "clientId1") {
                    throw OAuth2Exception.InvalidGrant("Wrong clientId $clientId")
                }
                if (clientSecret != "clientSecret1") {
                    throw OAuth2Exception.InvalidGrant("Wrong client secret $clientSecret")
                }
                when (grantType) {
                    OAuthGrantTypes.AuthorizationCode -> {
                        if (state != "state1" && state != null) {
                            throw OAuth2Exception.InvalidGrant("Wrong state $state")
                        }
                        if (code != "code1" && code != "code2") {
                            throw OAuth2Exception.InvalidGrant("Wrong code $code")
                        }
                        if (((code == "code1") && (state == null)) || ((code == "code2") && (state != null))) {
                            throw OAuth2Exception.InvalidGrant("Wrong code $code or state $state")
                        }
                        if (redirectUri != "http://localhost/login") {
                            throw OAuth2Exception.InvalidGrant("Wrong redirect $redirectUri")
                        }
                        if (userName != null || password != null) {
                            throw OAuth2Exception.UnknownException(
                                "User/password shouldn't be specified for authorization_code grant type.",
                                "none"
                            )
                        }

                        return OAuthAccessTokenResponse.OAuth2(
                            "accessToken1",
                            "type",
                            Long.MAX_VALUE,
                            null,
                            when (state) {
                                null -> parametersOf("noState", "Had no state")
                                else -> Parameters.Empty
                            },
                            state
                        )
                    }

                    OAuthGrantTypes.Password -> {
                        if (userName != "user1") {
                            throw OAuth2Exception.InvalidGrant("Wrong username $userName")
                        }
                        if (password != "password1") {
                            throw OAuth2Exception.InvalidGrant("Wrong password $password")
                        }
                        if (state != null || code != null) {
                            throw OAuth2Exception.UnknownException(
                                "State/code shouldn't be specified for password grant type.",
                                "none"
                            )
                        }

                        return OAuthAccessTokenResponse.OAuth2("accessToken1", "type", Long.MAX_VALUE, null)
                    }

                    else -> {
                        throw OAuth2Exception.UnsupportedGrantType(grantType)
                    }
                }
            }
        }
    )

    val failures = ArrayList<Throwable>()
    suspend fun Application.module(settings: OAuthServerSettings.OAuth2ServerSettings = DefaultSettings) {
        val testClient = testClient.await()

        install(Authentication) {
            oauth("login") {
                client = testClient
                providerLookup = { settings }
                urlProvider = { "http://localhost/login" }
            }
            basic("resource") {
                realm = "oauth2"
                validate {
                    try {
                        verifyWithOAuth2(it, testClient, settings)
                    } catch (_: OAuth2Exception) {
                        null
                    }
                }
            }
        }
        routing {
            authenticate("login") {
                route("/login") {
                    handle {
                        @Suppress("DEPRECATION_ERROR")
                        val principal = call.authentication.principal as? OAuthAccessTokenResponse.OAuth2
                        call.respondText("Hej, $principal")
                    }
                }
            }
            authenticate("resource") {
                get("/resource") {
                    call.respondText("ok")
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @AfterTest
    fun tearDown() {
        if (testClientDelegate.isInitialized()) {
            testClient.invokeOnCompletion { cause ->
                if (cause == null) testClient.getCompleted().close()
            }
        }
    }

    @Test
    fun testRedirect() = testApplication {
        application { module() }
        val result = noRedirectsClient().get("/login")

        assertEquals(HttpStatusCode.Found, result.status)

        val url = Url(
            result.headers[HttpHeaders.Location]
                ?: throw IllegalStateException("No location header in the response")
        )
        assertEquals("/authorize", url.encodedPath)
        assertEquals("login-server-com", url.host)

        val query = url.parameters
        assertEquals("clientId1", query[OAuth2RequestParameters.ClientId])
        assertEquals("code", query[OAuth2RequestParameters.ResponseType])
        assertNotNull(query[OAuth2RequestParameters.State])
        assertEquals("http://localhost/login", query[OAuth2RequestParameters.RedirectUri])
    }

    @Test
    fun testRedirectWithScopes() = testApplication {
        application { module(DefaultSettingsWithScopes) }
        val result = noRedirectsClient().get("/login")

        assertEquals(HttpStatusCode.Found, result.status)

        val url = Url(
            result.headers[HttpHeaders.Location]
                ?: throw IllegalStateException("No location header in the response")
        )
        assertEquals("/authorize", url.encodedPath)
        assertEquals("login-server-com", url.host)

        val query = url.parameters
        assertEquals("clientId1", query[OAuth2RequestParameters.ClientId])
        assertEquals("code", query[OAuth2RequestParameters.ResponseType])
        assertNotNull(query[OAuth2RequestParameters.State])
        assertEquals("http://localhost/login", query[OAuth2RequestParameters.RedirectUri])
        assertEquals("http://example.com/scope1 http://example.com/scope2", query[OAuth2RequestParameters.Scope])
    }

    @Test
    fun testRedirectWithExtraParameters() = testApplication {
        application { module(DefaultSettingsWithExtraParameters) }
        val result = noRedirectsClient().get("/login")

        assertEquals(HttpStatusCode.Found, result.status)

        val url = Url(
            result.headers[HttpHeaders.Location]
                ?: throw IllegalStateException("No location header in the response")
        )
        assertEquals("/authorize", url.encodedPath)
        assertEquals("login-server-com", url.host)

        val query = url.parameters
        assertEquals("clientId1", query[OAuth2RequestParameters.ClientId])
        assertEquals("code", query[OAuth2RequestParameters.ResponseType])
        assertNotNull(query[OAuth2RequestParameters.State])
        assertEquals("http://localhost/login", query[OAuth2RequestParameters.RedirectUri])
        assertEquals(listOf("a1", "a2"), query.getAll("a"))
        assertEquals(listOf("b1"), query.getAll("b"))
    }

    @Test
    fun testRedirectCustomizedByInterceptor() = testApplication {
        application { module(DefaultSettingsWithInterceptor) }
        val result = noRedirectsClient().get("/login")

        assertEquals(HttpStatusCode.Found, result.status)

        val url = Url(
            result.headers[HttpHeaders.Location]
                ?: throw IllegalStateException("No location header in the response")
        )
        assertEquals("/authorize", url.encodedPath)
        assertEquals("login-server-com", url.host)

        val query = url.parameters
        assertEquals("clientId1", query[OAuth2RequestParameters.ClientId])
        assertEquals("code", query[OAuth2RequestParameters.ResponseType])
        assertNotNull(query[OAuth2RequestParameters.State])
        assertEquals("http://localhost/login", query[OAuth2RequestParameters.RedirectUri])
        assertEquals("value1", query["custom"])
    }

    @Test
    fun `oauth2Settings builds the redirect from scopes and parameters and interceptor`() = testApplication {
        val settings = oauth2Settings("oauth2") {
            authorizeUrl = "https://login-server-com/authorize"
            accessTokenUrl = "https://login-server-com/oauth/access_token"
            clientId = "clientId1"
            clientSecret = "clientSecret1"
            scope("http://example.com/scope1", description = "First scope")
            scope("http://example.com/scope2")
            authorizeParameter("a", "a1")
            authorizeParameter("a", "a2")
            interceptAuthorizeUrl { parameters.append("custom", "value1") }
        }
        application { module(settings) }
        val result = noRedirectsClient().get("/login")

        assertEquals(HttpStatusCode.Found, result.status)
        val location = assertNotNull(result.headers[HttpHeaders.Location])
        val query = Url(location).parameters
        assertEquals("clientId1", query[OAuth2RequestParameters.ClientId])
        assertEquals("http://example.com/scope1 http://example.com/scope2", query[OAuth2RequestParameters.Scope])
        assertEquals(listOf("a1", "a2"), query.getAll("a"))
        assertEquals("value1", query["custom"])
        assertEquals(mapOf("http://example.com/scope1" to "First scope"), settings.defaultScopeDescriptions)
    }

    @Test
    fun `oauth2Settings rejects missing required values`() {
        val missingSecret = assertFailsWith<IllegalArgumentException> {
            oauth2Settings("provider") {
                authorizeUrl = "https://login-server-com/authorize"
                accessTokenUrl = "https://login-server-com/oauth/access_token"
                clientId = "clientId1"
            }
        }
        assertEquals("OAuth2 settings 'provider' require clientSecret", missingSecret.message)
    }

    @Test
    fun `oauth2Settings maps token request encoding and client authentication`() {
        fun settings(configure: OAuth2ServerSettingsConfig.() -> Unit) = oauth2Settings("provider") {
            authorizeUrl = "https://login-server-com/authorize"
            accessTokenUrl = "https://login-server-com/oauth/access_token"
            clientId = "clientId1"
            clientSecret = "clientSecret1"
            configure()
        }

        val defaults = settings {}
        assertEquals(HttpMethod.Post, defaults.requestMethod)
        assertFalse(defaults.passParamsInURL)
        assertFalse(defaults.accessTokenRequiresBasicAuth)

        val postQueryWithBasic = settings {
            tokenRequestEncoding = OAuth2TokenRequestEncoding.PostQuery
            clientAuthentication = OAuth2ClientAuthentication.Basic
        }
        assertEquals(HttpMethod.Post, postQueryWithBasic.requestMethod)
        assertTrue(postQueryWithBasic.passParamsInURL)
        assertTrue(postQueryWithBasic.accessTokenRequiresBasicAuth)

        val query = settings { tokenRequestEncoding = OAuth2TokenRequestEncoding.Query }
        assertEquals(HttpMethod.Get, query.requestMethod)
        assertFalse(query.passParamsInURL)
    }

    @Test
    fun testRedirectWithMultipleProviders() = testApplication {
        val testClient = testClient.await()

        suspend fun resolveProvider(providerId: String): OAuthServerSettings.OAuth2ServerSettings {
            delay(5.milliseconds)
            return when (providerId) {
                "provider1" -> OAuthServerSettings.OAuth2ServerSettings(
                    name = "provider1-oauth2",
                    authorizeUrl = "http://provider1-com/authorize",
                    accessTokenUrl = "http://provider1-com/access_token",
                    clientId = "provider1-id",
                    clientSecret = "provider1-secret",
                    requestMethod = HttpMethod.Post
                )

                "provider2" -> OAuthServerSettings.OAuth2ServerSettings(
                    name = "provider2-oauth2",
                    authorizeUrl = "http://provider2-com/authorize",
                    accessTokenUrl = "http://provider2-com/access_token",
                    clientId = "provider2-id",
                    clientSecret = "provider2-secret",
                    requestMethod = HttpMethod.Post
                )

                else -> error("Unsupported provider ID: $providerId")
            }
        }

        install(Authentication) {
            oauth("login") {
                client = testClient
                providerLookup = {
                    val providerId = parameters["provider"] ?: error("Missing provider ID")
                    resolveProvider(providerId)
                }
                urlProvider = {
                    delay(5.milliseconds)
                    "http://localhost/login/${parameters["provider"]}"
                }
            }
        }

        routing {
            authenticate("login") {
                get("/login/{provider}") {
                    val providerId = call.parameters["provider"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                    call.respondText("OAuth config applied for provider: $providerId")
                }
            }
        }

        coroutineScope {
            repeat(50) { index ->
                launch {
                    val provider = if (index % 2 == 0) "provider1" else "provider2"
                    val result = noRedirectsClient().get("/login/$provider")
                    assertEquals(HttpStatusCode.Found, result.status)
                    val url = Url(
                        result.headers[HttpHeaders.Location]
                            ?: throw IllegalStateException("No location header in the response")
                    )
                    assertEquals("/authorize", url.encodedPath)
                    assertEquals("$provider-com", url.host)

                    val query = url.parameters
                    assertEquals("$provider-id", query[OAuth2RequestParameters.ClientId])
                    assertEquals("code", query[OAuth2RequestParameters.ResponseType])
                    assertNotNull(query[OAuth2RequestParameters.State])
                    assertEquals("http://localhost/login/$provider", query[OAuth2RequestParameters.RedirectUri])
                }
            }
        }
    }

    @Test
    fun testFallback() = testApplication {
        val errorMessage = "Invalid response!"
        install(Authentication) {
            oauth("login") {
                client = this@testApplication.client
                urlProvider = { "http://localhost/login" }
                providerLookup = {
                    OAuthServerSettings.OAuth2ServerSettings(
                        name = "oauth2",
                        authorizeUrl = "http://localhost/authorize",
                        accessTokenUrl = "http://localhost/access_token",
                        clientId = "clientId1",
                        clientSecret = "clientSecret1",
                        requestMethod = HttpMethod.Post,
                        passParamsInURL = true
                    )
                }
                fallback = { cause ->
                    if (cause is OAuth2RedirectError) {
                        respondRedirect("/login-after-fallback")
                    } else if (cause.message.contains(errorMessage)) {
                        respond(HttpStatusCode.Forbidden, cause.message)
                    } else {
                        response.header("Auth-Fallback", "Unknown error")
                    }
                }
            }
        }

        routing {
            post("/authorize") {
                call.respondText("error=authorizeError", ContentType.Application.FormUrlEncoded)
            }
            post("/access_token") {
                if (call.request.queryParameters[OAuth2RequestParameters.Code] == "code") {
                    call.respondText("error=$errorMessage", ContentType.Application.FormUrlEncoded)
                } else {
                    call.respondText("error=error", ContentType.Application.FormUrlEncoded)
                }
            }
            authenticate("login") {
                get("/login") { }
            }
            get("/login-after-fallback") {
                call.respondText("Redirected after fallback")
            }
        }

        // exception during redirect, for example, user denied access
        client.get("/login?error=ERROR").apply {
            assertEquals(status, HttpStatusCode.OK)
            assertEquals("Redirected after fallback", bodyAsText())
        }

        // exception during token request
        client.get("/login?code=code&state=state").apply {
            assertEquals(status, HttpStatusCode.Forbidden)
            assertTrue { bodyAsText().contains(errorMessage) }
        }

        // Unauthorized if not handled by fallback
        client.get("/login?code=invalid&state=invalid").apply {
            assertEquals(status, HttpStatusCode.Unauthorized)
        }
    }

    @Test
    fun testFallbackCalledOnInvalidGrant() = testApplication {
        var fallbackCalled = false
        install(Authentication) {
            oauth("login") {
                client = this@testApplication.client
                urlProvider = { "http://localhost/login" }
                settings = OAuthServerSettings.OAuth2ServerSettings(
                    name = "oauth2",
                    authorizeUrl = "http://localhost/authorize",
                    accessTokenUrl = "http://localhost/access_token",
                    clientId = "clientId1",
                    clientSecret = "clientSecret1",
                    requestMethod = HttpMethod.Post,
                    passParamsInURL = true
                )
                fallback = { _ ->
                    fallbackCalled = true
                    respond(HttpStatusCode.Forbidden, "Invalid grant")
                }
            }
        }

        routing {
            post("/access_token") {
                call.respondText(
                    "error=invalid_grant&error_description=Token+has+expired",
                    ContentType.Application.FormUrlEncoded
                )
            }
            authenticate("login") {
                get("/login") { }
            }
        }

        noRedirectsClient().get("/login?code=code&state=state").apply {
            assertEquals(HttpStatusCode.Forbidden, status)
            assertTrue(fallbackCalled, "Fallback should be called when OAuth2Exception.InvalidGrant is thrown")
        }
    }

    @Test
    fun testRequestToken() = testApplication {
        application { module() }
        val result = client.get(
            "/login?" + listOf(
                OAuth2RequestParameters.Code to "code1",
                OAuth2RequestParameters.State to "state1"
            ).formUrlEncode()
        )

        assertEquals(HttpStatusCode.OK, result.status)
    }

    @Test
    fun testRequestTokenWithMultipleProviders() = testApplication {
        val testClient = testClient.await()

        suspend fun resolveProvider(providerId: String): OAuthServerSettings.OAuth2ServerSettings {
            delay(5.milliseconds)
            return when (providerId) {
                "provider1" -> OAuthServerSettings.OAuth2ServerSettings(
                    name = "provider1-oauth2",
                    authorizeUrl = "http://provider1-com/authorize",
                    accessTokenUrl = "http://provider1-com/oauth/access_token",
                    clientId = "clientId1",
                    clientSecret = "clientSecret1",
                    requestMethod = HttpMethod.Post
                )

                "provider2" -> OAuthServerSettings.OAuth2ServerSettings(
                    name = "provider2-oauth2",
                    authorizeUrl = "http://provider2-com/authorize",
                    accessTokenUrl = "http://provider2-com/oauth/access_token",
                    clientId = "clientId1",
                    clientSecret = "clientSecret1",
                    requestMethod = HttpMethod.Post
                )

                else -> error("Unsupported provider ID: $providerId")
            }
        }

        install(Authentication) {
            oauth("login") {
                client = testClient
                providerLookup = {
                    val providerId = parameters["provider"] ?: error("Missing provider ID")
                    resolveProvider(providerId)
                }
                urlProvider = { "http://localhost/login" }
            }

            basic("resource") {
                realm = "oauth2"
                validate { }
            }
        }
        routing {
            authenticate("login") {
                route("/login/{provider}") {
                    handle {
                        val providerId = call.parameters["provider"]
                        call.respondText("OAuth config applied for provider: $providerId")
                    }
                }
            }
            authenticate("resource") {
                get("/resource/{provider}") {
                    call.respondText("ok")
                }
            }
        }

        coroutineScope {
            repeat(50) { index ->
                launch {
                    val provider = if (index % 2 == 0) "provider1" else "provider2"
                    val result = client.get(
                        "/login/$provider?" + listOf(
                            OAuth2RequestParameters.Code to "code1",
                            OAuth2RequestParameters.State to "state1"
                        ).formUrlEncode()
                    )

                    assertEquals(HttpStatusCode.OK, result.status)
                    assertTrue(result.bodyAsText().contains(provider), "Expected response to contain: $provider")
                }
            }
        }
    }

    @Test
    fun testRequestTokenMethodPost() = testApplication {
        application { module(DefaultSettingsWithMethodPost) }
        val result = client.get(
            "/login?" + listOf(
                OAuth2RequestParameters.Code to "code1",
                OAuth2RequestParameters.State to "state1"
            ).formUrlEncode()
        )

        assertEquals(HttpStatusCode.OK, result.status)
    }

    @Test
    fun testRequestTokenFormPost() = testApplication {
        application { module() }
        val result = client.post("/login") {
            header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
            setBody(
                listOf(
                    OAuth2RequestParameters.Code to "code1",
                    OAuth2RequestParameters.State to "state1"
                ).formUrlEncode()
            )
        }

        assertEquals(HttpStatusCode.OK, result.status)
    }

    @Test
    fun testRequestTokenBadCode() = testApplication {
        application { module() }
        val call = noRedirectsClient().get(
            "/login?" + listOf(
                OAuth2RequestParameters.Code to "code2",
                OAuth2RequestParameters.State to "state1"
            ).formUrlEncode()
        )

        assertEquals(HttpStatusCode.Found, call.status)
        assertNotNull(call.headers[HttpHeaders.Location])
        assertTrue { call.headers[HttpHeaders.Location]!!.startsWith("https://login-server-com/authorize") }
    }

    @Test
    fun testRequestTokenErrorRedirect() = testApplication {
        application {
            module()
            intercept(ApplicationCallPipeline.Call) {
                assertTrue {
                    call.authentication.allFailures.all {
                        it is OAuth2RedirectError && it.error == "access_denied"
                    }
                }
            }
        }
        val call = noRedirectsClient().get(
            "/login?" + listOf(
                OAuth2RequestParameters.Error to "access_denied",
                OAuth2RequestParameters.ErrorDescription to "User denied access"
            ).formUrlEncode()
        )

        assertEquals(HttpStatusCode.Unauthorized, call.status)
    }

    @Test
    fun testResourceOwnerPasswordCredentials() = testApplication {
        application { module() }
        assertWWWAuthenticateHeaderExist(handleRequestWithBasic("/resource", "user", "pass"))

        handleRequestWithBasic("/resource", "user1", "password1").let { result ->
            assertFailures()
            assertEquals("ok", result.bodyAsText())
        }
    }

    @Test
    fun testParamsInURL() = retryTest(retries = 3) {
        testApplication {
            install(Authentication) {
                oauth("login") {
                    client = this@testApplication.client
                    urlProvider = { "http://localhost/login" }
                    providerLookup = {
                        OAuthServerSettings.OAuth2ServerSettings(
                            name = "oauth2",
                            authorizeUrl = "http://localhost/authorize",
                            accessTokenUrl = "http://localhost/oauth/access_token",
                            clientId = "clientId1",
                            clientSecret = "clientSecret1",
                            requestMethod = HttpMethod.Post,
                            passParamsInURL = true
                        )
                    }
                }
            }
            routing {
                post("/oauth/access_token") {
                    // If these fail, you will see '401 Unauthorized' in test logs.
                    assertEquals("mow", call.request.queryParameters[OAuth2RequestParameters.Code], "Code is in URL")
                    assertEquals("wow", call.request.queryParameters[OAuth2RequestParameters.State], "State is in URL")
                    call.respondText("access_token=a_token", ContentType.Application.FormUrlEncoded)
                }
                authenticate("login") {
                    get("/login") {
                        call.respond("We're in.")
                    }
                }
            }

            client.get("/login?code=mow&state=wow").also {
                // Usually 401 here means, that tests above failed.
                assertEquals(it.status, HttpStatusCode.OK)
                assertEquals("We're in.", it.bodyAsText())
            }
        }
    }

    @Test
    fun testExtraTokenParams() = testApplication {
        install(Authentication) {
            oauth("login") {
                client = this@testApplication.client
                urlProvider = { "http://localhost/login" }
                providerLookup = {
                    OAuthServerSettings.OAuth2ServerSettings(
                        name = "oauth2",
                        authorizeUrl = "http://localhost/authorize",
                        accessTokenUrl = "http://localhost/oauth/access_token",
                        clientId = "clientId1",
                        clientSecret = "clientSecret1",
                        requestMethod = HttpMethod.Post,
                        extraTokenParameters = listOf("a" to "a1", "a" to "a2", "b" to "b1")
                    )
                }
            }
        }
        routing {
            post("/oauth/access_token") {
                val parameters = call.receiveParameters()
                assertEquals(listOf("a1", "a2"), parameters.getAll("a"))
                assertEquals(listOf("b1"), parameters.getAll("b"))
                call.respondText("access_token=a_token", ContentType.Application.FormUrlEncoded)
            }
            authenticate("login") {
                get("/login") {
                    call.respond("We're in.")
                }
            }
        }

        client.get("/login?code=code&state=state").also {
            // Usually 401 here means, that tests above failed.
            assertEquals(it.status, HttpStatusCode.OK)
            assertEquals("We're in.", it.bodyAsText())
        }
    }

    @Test
    fun testDynamicExtraTokenParams() = testApplication {
        var tokenRequestParameters = Parameters.Empty

        install(Authentication) {
            oauth("login") {
                client = this@testApplication.client
                urlProvider = { "http://localhost/login" }
                settings = OAuthServerSettings.OAuth2ServerSettings(
                    name = "oauth2",
                    authorizeUrl = "http://localhost/authorize",
                    accessTokenUrl = "http://localhost/oauth/access_token",
                    clientId = "clientId1",
                    clientSecret = "clientSecret1",
                    requestMethod = HttpMethod.Post,
                    extraTokenParameters = listOf("static" to "value"),
                    extraTokenParametersProvider = { call, callback ->
                        listOf(
                            "dynamic" to call.request.queryParameters["dynamic"]!!,
                            "callback_code" to callback.token,
                            "callback_state" to callback.state
                        )
                    }
                )
            }
        }
        routing {
            post("/oauth/access_token") {
                tokenRequestParameters = call.receiveParameters()
                call.respondText("access_token=a_token", ContentType.Application.FormUrlEncoded)
            }
            authenticate("login") {
                get("/login") {
                    call.respond("We're in.")
                }
            }
        }

        client.get("/login?code=code&state=state&dynamic=request-value").also {
            assertEquals(HttpStatusCode.OK, it.status)
            assertEquals("We're in.", it.bodyAsText())
        }

        assertEquals("value", tokenRequestParameters["static"])
        assertEquals("request-value", tokenRequestParameters["dynamic"])
        assertEquals("code", tokenRequestParameters["callback_code"])
        assertEquals("state", tokenRequestParameters["callback_state"])
    }

    @Test
    fun testStateVerifierPreventsTokenRequest() = testApplication {
        var tokenEndpointRequests = 0

        install(Authentication) {
            oauth("login") {
                client = this@testApplication.client
                urlProvider = { "http://localhost/login" }
                settings = OAuthServerSettings.OAuth2ServerSettings(
                    name = "oauth2",
                    authorizeUrl = "http://localhost/authorize",
                    accessTokenUrl = "http://localhost/oauth/access_token",
                    clientId = "clientId1",
                    clientSecret = "clientSecret1",
                    requestMethod = HttpMethod.Post,
                    verifyState = { call, state ->
                        call.request.queryParameters["allow"] == "true" && state == "state"
                    }
                )
            }
        }
        routing {
            post("/oauth/access_token") {
                tokenEndpointRequests++
                call.respondText("access_token=a_token", ContentType.Application.FormUrlEncoded)
            }
            authenticate("login") {
                get("/login") {
                    call.respond("We're in.")
                }
            }
        }

        client.get("/login?code=code&state=state").also {
            assertEquals(HttpStatusCode.Unauthorized, it.status)
        }
        assertEquals(0, tokenEndpointRequests)
    }

    @Test
    fun testDynamicExtraTokenParamsSkippedWhenStateInvalid() = testApplication {
        var extraTokenParametersProviderInvoked = false
        var tokenEndpointRequests = 0

        install(Authentication) {
            oauth("login") {
                client = this@testApplication.client
                urlProvider = { "http://localhost/login" }
                settings = OAuthServerSettings.OAuth2ServerSettings(
                    name = "oauth2",
                    authorizeUrl = "http://localhost/authorize",
                    accessTokenUrl = "http://localhost/oauth/access_token",
                    clientId = "clientId1",
                    clientSecret = "clientSecret1",
                    requestMethod = HttpMethod.Post,
                    verifyState = { _, state -> state == "valid-state" },
                    extraTokenParametersProvider = { _, _ ->
                        extraTokenParametersProviderInvoked = true
                        listOf("dynamic" to "value")
                    }
                )
            }
        }
        routing {
            post("/oauth/access_token") {
                tokenEndpointRequests++
                call.respondText("access_token=a_token", ContentType.Application.FormUrlEncoded)
            }
            authenticate("login") {
                get("/login") {
                    call.respond("We're in.")
                }
            }
        }

        client.get("/login?code=code&state=invalid-state").also {
            assertEquals(HttpStatusCode.Unauthorized, it.status)
        }
        assertFalse(extraTokenParametersProviderInvoked)
        assertEquals(0, tokenEndpointRequests)
    }

    @Test
    fun testFailedNonce() = retryTest(retries = 3) {
        testApplication {
            var tokenEndpointRequests = 0

            install(Authentication) {
                oauth("login") {
                    client = this@testApplication.client
                    urlProvider = { "http://localhost/login" }
                    providerLookup = {
                        OAuthServerSettings.OAuth2ServerSettings(
                            name = "oauth2",
                            authorizeUrl = "http://localhost/authorize",
                            accessTokenUrl = "http://localhost/oauth/access_token",
                            clientId = "clientId1",
                            clientSecret = "clientSecret1",
                            requestMethod = HttpMethod.Post,
                            nonceManager = object : NonceManager {
                                override suspend fun newNonce(): String = "some_nonce"
                                override suspend fun verifyNonce(nonce: String): Boolean = false
                            }
                        )
                    }
                }
            }
            routing {
                post("/oauth/access_token") {
                    tokenEndpointRequests++
                    call.respondText("access_token=a_token", ContentType.Application.FormUrlEncoded)
                }
                authenticate("login") {
                    get("/login") {
                        call.respond("We're in.")
                    }
                }
            }

            val authorizeResponse = noRedirectsClient().get("/login")
            val redirectUrl = Url(authorizeResponse.headers[HttpHeaders.Location]!!)
            val state = redirectUrl.parameters["state"]!!
            assertEquals("some_nonce", state)
            val failedNonceResponse = client.get("/login?code=some_code&state=$state")
            assertEquals(HttpStatusCode.Unauthorized, failedNonceResponse.status)
            assertEquals(0, tokenEndpointRequests)
        }
    }

    @Test
    fun testApplicationState() = testApplication {
        @Serializable
        class UserSession(val token: String)

        val client = createClient {
            install(HttpCookies)
        }
        val redirects = mutableMapOf<String, String>()
        externalServices {
            hosts("http://oauth.com") {
                routing {
                    post("/oauth/access_token") {
                        call.respondText("access_token=a_token", ContentType.Application.FormUrlEncoded)
                    }
                    get("/oauth/authorize") {
                        val state = call.parameters["state"]!!
                        call.respondText("code=code&state=$state", ContentType.Application.FormUrlEncoded)
                    }
                }
            }
        }
        install(Sessions) {
            cookie<UserSession>("user_session")
        }
        install(Authentication) {
            oauth("login") {
                this@oauth.client = client
                urlProvider = { "http://localhost/login" }
                providerLookup = {
                    OAuthServerSettings.OAuth2ServerSettings(
                        name = "oauth2",
                        authorizeUrl = "http://oauth.com/oauth/authorize",
                        accessTokenUrl = "http://oauth.com/oauth/access_token",
                        clientId = "clientId1",
                        clientSecret = "clientSecret1",
                        requestMethod = HttpMethod.Post,
                        onStateCreated = { call, state ->
                            redirects[state] = call.request.queryParameters["redirectUrl"]!!
                        }
                    )
                }
            }
        }
        routing {
            authenticate("login") {
                get("login") {
                    val state = call.principal<OAuthAccessTokenResponse.OAuth2>()!!.state!!
                    call.sessions.set(UserSession(state))
                    val redirect = redirects[state]!!
                    call.respondRedirect(redirect)
                }
            }
            get("{path}") {
                val session = call.sessions.get<UserSession>()
                if (session == null) {
                    val redirectUrl = URLBuilder("http://localhost/login").run {
                        parameters.append("redirectUrl", call.request.uri)
                        build()
                    }
                    call.respondRedirect(redirectUrl)
                    return@get
                }
                call.respond(call.parameters["path"]!!)
            }
        }
        val request1Auth = client.get("/some-url").body<String>().let { parseQueryString(it) }
        val code1 = request1Auth["code"]!!
        val state1 = request1Auth["state"]!!
        val response1 = client.get("/login?code=$code1&state=$state1")
        assertEquals("some-url", response1.bodyAsText())
    }

    @Test
    fun formRequestBodyCanBeReceivedInRouteHandler() = retryTest(retries = 3) {
        testApplication {
            application {
                install(Authentication) {
                    oauth {
                        urlProvider = { "http://localhost:8080/callback" }
                        providerLookup = {
                            OAuthServerSettings.OAuth2ServerSettings(
                                name = "dummy",
                                authorizeUrl = "localhost",
                                accessTokenUrl = "localhost",
                                clientId = "clientId",
                                clientSecret = "clientSecret"
                            )
                        }
                        client = this@testApplication.client
                    }
                }

                routing {
                    route("/oauth") {
                        authenticate(optional = true) {
                            post {
                                call.respond(call.receiveText())
                            }
                        }
                    }
                }
            }

            client.post("/oauth") {
                setBody(TextContent(listOf("foo" to "bar").formUrlEncode(), ContentType.Application.FormUrlEncoded))
            }.let { response ->
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("foo=bar", response.bodyAsText())
            }
        }
    }

    private fun assertFailures() {
        failures.forEach {
            throw it
        }
    }
}

private suspend fun ApplicationTestBuilder.handleRequestWithBasic(url: String, user: String, pass: String) =
    client.get(url) {
        val up = "$user:$pass"
        val encoded = Base64.encode(up.toByteArray(Charsets.ISO_8859_1))
        header(HttpHeaders.Authorization, "Basic $encoded")
    }

private fun assertWWWAuthenticateHeaderExist(response: HttpResponse) {
    assertNotNull(response.headers[HttpHeaders.WWWAuthenticate])
    val header =
        parseAuthorizationHeader(response.headers[HttpHeaders.WWWAuthenticate]!!) as HttpAuthHeader.Parameterized

    assertEquals(AuthScheme.Basic, header.authScheme)
    assertEquals("oauth2", header.parameter(HttpAuthHeader.Parameters.Realm))
}

internal interface OAuth2Server {
    fun requestToken(
        clientId: String,
        clientSecret: String,
        grantType: String,
        state: String?,
        code: String?,
        redirectUri: String?,
        userName: String?,
        password: String?
    ): OAuthAccessTokenResponse.OAuth2
}

internal fun createOAuth2Server(server: OAuth2Server): Deferred<HttpClient> {
    val environment = createTestEnvironment {}
    val props = serverConfig(environment) {
        module {
            routing {
                route("/oauth/access_token") {
                    handle {
                        val formData = runCatching { call.receive<Parameters?>() }.getOrNull() ?: Parameters.Empty

                        val values = call.parameters + formData

                        val basicCredentials = call.request.headers[HttpHeaders.Authorization]
                            ?.takeIf { it.startsWith("Basic ") }
                            ?.removePrefix("Basic ")
                            ?.let { Base64.decode(source = it).decodeToString() }
                            ?.split(":", limit = 2)
                            ?.takeIf { it.size == 2 }
                        val clientId = values[OAuth2RequestParameters.ClientId]
                            ?: basicCredentials?.get(0)
                            ?: throw IllegalArgumentException("No parameter client_id specified")
                        val clientSecret = values[OAuth2RequestParameters.ClientSecret]
                            ?: basicCredentials?.get(1)
                            ?: throw IllegalArgumentException("No parameter client_secret specified")
                        val grantType = values.requireParameter(OAuth2RequestParameters.GrantType)
                        val state = values[OAuth2RequestParameters.State]
                        val code = values[OAuth2RequestParameters.Code]
                        val redirectUri = values[OAuth2RequestParameters.RedirectUri]
                        val username = values[OAuth2RequestParameters.UserName]
                        val password = values[OAuth2RequestParameters.Password]
                        val badContentType = values["badContentType"] == "true"
                        val respondStatus = values["respondHttpStatus"]

                        val obj = try {
                            val tokens = server.requestToken(
                                clientId,
                                clientSecret,
                                grantType,
                                state,
                                code,
                                redirectUri,
                                username,
                                password
                            )

                            val jsonMap = buildMap {
                                put(OAuth2ResponseParameters.AccessToken, JsonPrimitive(tokens.accessToken))
                                put(OAuth2ResponseParameters.TokenType, JsonPrimitive(tokens.tokenType))
                                put(OAuth2ResponseParameters.ExpiresIn, JsonPrimitive(tokens.expiresIn))
                                put(OAuth2ResponseParameters.RefreshToken, JsonPrimitive(tokens.refreshToken))
                                for (extraParam in tokens.extraParameters.flattenEntries()) {
                                    put(extraParam.first, JsonPrimitive(extraParam.second))
                                }
                                put("NOT_PRIMITIVE", JsonObject(mapOf("test" to JsonPrimitive("value"))))
                            }
                            JsonObject(jsonMap)
                        } catch (cause: OAuth2Exception) {
                            val jsonMap = buildMap<String, JsonElement> {
                                put(OAuth2ResponseParameters.Error, JsonPrimitive(cause.errorCode ?: "?"))
                                put(OAuth2ResponseParameters.ErrorDescription, JsonPrimitive(cause.message))
                            }
                            JsonObject(jsonMap)
                        } catch (t: Throwable) {
                            val jsonMap = buildMap<String, JsonElement> {
                                // in fact we should provide code here, good enough for testing
                                put(OAuth2ResponseParameters.Error, JsonPrimitive(1))
                                put(OAuth2ResponseParameters.ErrorDescription, JsonPrimitive(t.message))
                            }
                            JsonObject(jsonMap)
                        }

                        val contentType = when {
                            badContentType -> ContentType.Text.Plain
                            else -> ContentType.Application.Json
                        }

                        val status = respondStatus?.let { HttpStatusCode.fromValue(it.toInt()) } ?: HttpStatusCode.OK
                        call.respondText(Json.encodeToString(JsonObject.serializer(), obj), contentType, status)
                    }
                }
            }
        }
    }
    return EmbeddedServer(props, TestEngine).let { server ->
        server.application.async {
            server.startSuspend()
            server.engine.client.config {
                expectSuccess = false
            }
        }
    }
}

internal fun Parameters.requireParameter(name: String) = get(name)
    ?: throw IllegalArgumentException("No parameter $name specified")
