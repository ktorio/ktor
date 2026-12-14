/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.sessions

import io.ktor.client.HttpClient
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.ktor.server.sessions.serialization.*
import io.ktor.server.testing.*
import io.ktor.util.date.*
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.*
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

@Suppress("ReplaceSingleLineLet")
class SessionTest {
    private val cookieName = "_S" + Random.nextInt(100)

    private val HttpMessage.cookies: Map<String, Cookie> get() = setCookie().associateBy { it.name }

    @Test
    fun testSessionCreateDelete() = testApplication {
        install(Sessions) {
            cookie<TestUserSession>(cookieName)
        }

        routing {
            get("/0") {
                call.sessions.set(TestUserSession("a", emptyList()))
                call.sessions.clear<TestUserSession>()
                call.respondText("No session")
            }
        }
        assertNull(
            client.get("/0").cookies[cookieName],
            "There should be no session data after setting and clearing"
        )
    }

    @Test
    fun testSessionByValue() = testApplication {
        install(Sessions) {
            cookie<TestUserSession>(cookieName) {
                cookie.domain = "foo.bar"
                cookie.maxAge = 1.hours
            }
        }

        routing {
            get("/0") {
                assertNull(call.sessions.get<TestUserSession>())
                call.respondText("No session")
            }
            get("/1") {
                var session: TestUserSession? = call.sessions.get()
                assertNull(session)

                assertFailsWith(IllegalArgumentException::class) {
                    call.sessions.set(EmptySession()) // bad class
                }

                call.sessions.set(TestUserSession("id1", emptyList()))
                session = call.sessions.get()
                assertNotNull(session)

                call.respondText("ok")
            }
            get("/2") {
                assertEquals(TestUserSession("id1", emptyList()), call.sessions.get())

                call.respondText("ok, ${call.sessions.get<TestUserSession>()?.userId}")
            }
        }

        assertNull(
            client.get("/0").cookies[cookieName],
            "There should be no session set by default"
        )

        var sessionParam: String
        client.get("/1").let { call ->
            val sessionCookie = call.cookies[cookieName]
            assertNotNull(sessionCookie, "No session cookie found")
            sessionParam = sessionCookie.value
            assertEquals("foo.bar", sessionCookie.domain)
            assertEquals(3600, sessionCookie.maxAge)
            assertNotNull(sessionCookie.expires)

            assertEquals(
                TestUserSession("id1", emptyList()),
                defaultSessionSerializer<TestUserSession>().deserialize(sessionParam)
            )
        }

        client.get("/2") {
            header(HttpHeaders.Cookie, "$cookieName=${sessionParam.encodeURLParameter()}")
        }.let { call ->
            assertEquals("ok, id1", call.bodyAsText())
        }
    }

    @Test
    fun testSessionWithEncodedCookie() = testApplication {
        install(Sessions) {
            cookie<TestUserSession>(cookieName, SessionStorageMemory()) {
                cookie.encoding = CookieEncoding.BASE64_ENCODING
            }
        }
        routing {
            get("/1") {
                var session: TestUserSession? = call.sessions.get()
                assertNull(session)

                session = TestUserSession("id1", emptyList())
                call.sessions.set(session)

                session = call.sessions.get()
                assertNotNull(session)

                call.respond("Ok")
            }
            get("/2") {
                val session = call.sessions.get<TestUserSession>()
                assertNotNull(session)
                call.respond(session.userId)
            }
        }
        var sessionParam: String
        client.get("/1").let { call ->
            val sessionCookie = call.cookies[cookieName]

            assertNotNull(sessionCookie, "No session cookie found")
            assertEquals(CookieEncoding.BASE64_ENCODING, sessionCookie.encoding)

            sessionParam = Base64.encode(sessionCookie.value.encodeToByteArray())
        }

        client.get("/2") {
            header(HttpHeaders.Cookie, "$cookieName=$sessionParam")
        }.let { call ->
            assertEquals("id1", call.bodyAsText())
        }
    }

    @Test
    fun testRoutes() = testApplication {
        install(Sessions) {
            cookie<TestUserSession>(cookieName)
        }
        routing {
            route("/") {
                get("/0") {
                    assertNull(call.sessions.get<TestUserSession>())
                    call.respondText("No session")
                }
                get("/1") {
                    var session: TestUserSession? = call.sessions.get()
                    assertNull(session)

                    assertFailsWith(IllegalArgumentException::class) {
                        call.sessions.set(EmptySession()) // bad class
                    }

                    call.sessions.set(TestUserSession("id1", emptyList()))
                    session = call.sessions.get()
                    assertNotNull(session)

                    call.respondText("ok")
                }
                get("/2") {
                    assertEquals(TestUserSession("id1", emptyList()), call.sessions.get())

                    call.respondText("ok, ${call.sessions.get<TestUserSession>()?.userId}")
                }
            }
        }

        client.get("/0").let { call ->
            assertNull(call.cookies[cookieName], "There should be no session set by default")
            assertEquals("No session", call.bodyAsText())
        }

        var sessionParam: String
        client.get("/1").let { call ->
            val sessionCookie = call.cookies[cookieName]
            assertNotNull(sessionCookie, "No session cookie found")
            sessionParam = sessionCookie.value

            assertEquals(
                TestUserSession("id1", emptyList()),
                defaultSessionSerializer<TestUserSession>().deserialize(sessionParam)
            )
            assertEquals("ok", call.bodyAsText())
        }
        client.get("/2") {
            header(HttpHeaders.Cookie, "$cookieName=${sessionParam.encodeURLParameter()}")
        }.let { call ->
            assertEquals("ok, id1", call.bodyAsText())
        }
    }

    @Test
    fun `session id is resolved within the route serving the call`() = testApplication {
        routing {
            route("/a") {
                install(Sessions) {
                    cookie<TestUserSession>(cookieName)
                }
            }

            route("/b") {
                install(Sessions) {
                    cookie<TestUserSession>(cookieName, SessionStorageMemory())
                }
                get("/1") {
                    call.sessions.set(TestUserSession("id1", emptyList()))
                    call.respondText("ok")
                }
                get("/2") {
                    assertEquals(call.sessionId, call.sessionId<TestUserSession>())
                    call.respondText(call.sessionId.orEmpty())
                }
            }
        }

        val sessionId = assertNotNull(client.get("/b/1").cookies[cookieName], "No session cookie found").value
        val response = client.get("/b/2") {
            header(HttpHeaders.Cookie, "$cookieName=$sessionId")
        }
        assertEquals(sessionId, response.bodyAsText())
    }

    @Test
    fun testRoutesIsolation() = testApplication {
        val sessionA = TestUserSession("id1", listOf("a"))
        val sessionB = TestUserSessionB("id2", listOf("b"))
        routing {
            route("/a") {
                install(Sessions) {
                    cookie<TestUserSession>(cookieName)
                }

                get("/1") {
                    call.sessions.set(sessionA)
                    call.respondText("ok")
                }
                get("/2") {
                    assertEquals(sessionA, call.sessions.get())
                    call.respondText("ok, ${call.sessions.get<TestUserSession>()?.userId}")
                }
            }

            route("/b") {
                install(Sessions) {
                    cookie<TestUserSessionB>(cookieName)
                }
                get("/1") {
                    call.sessions.set(sessionB)
                    call.respondText("ok")
                }
                get("/2") {
                    assertEquals(sessionB, call.sessions.get())
                    call.respondText("ok, ${call.sessions.get<TestUserSessionB>()?.userId}")
                }
            }
        }

        var sessionParam: String
        client.get("/a/1").let { call ->
            val sessionCookie = call.cookies[cookieName]
            assertNotNull(sessionCookie, "No session cookie found")
            sessionParam = sessionCookie.value

            assertEquals(sessionA, defaultSessionSerializer<TestUserSession>().deserialize(sessionParam))
            assertEquals("ok", call.bodyAsText())
        }
        client.get("/a/2") {
            header(HttpHeaders.Cookie, "$cookieName=${sessionParam.encodeURLParameter()}")
        }.let { call ->
            assertEquals("ok, id1", call.bodyAsText())
        }

        client.get("/b/1").let { call ->
            val sessionCookie = call.cookies[cookieName]
            assertNotNull(sessionCookie, "No session cookie found")
            sessionParam = sessionCookie.value

            assertEquals(sessionB, defaultSessionSerializer<TestUserSessionB>().deserialize(sessionParam))
            assertEquals("ok", call.bodyAsText())
        }
        client.get("/b/2") {
            header(HttpHeaders.Cookie, "$cookieName=${sessionParam.encodeURLParameter()}")
        }.let { call ->
            assertEquals("ok, id2", call.bodyAsText())
        }
    }

    @Test
    fun testSessionById() {
        val sessionStorage = SessionStorageMemory()

        testApplication {
            install(Sessions) {
                cookie<TestUserSession>(cookieName, sessionStorage)
            }

            routing {
                get("/0") {
                    call.respondText("There should be no session started")
                }
                get("/1") {
                    call.sessions.set(TestUserSession("id2", listOf("item1")))
                    call.respondText("ok")
                }
                get("/2") {
                    val session = call.sessions.get<TestUserSession>()
                    assertEquals("id2", session?.userId)
                    assertEquals(listOf("item1"), session?.cart)

                    call.respondText("ok")
                }
                get("/3") {
                    call.respondText(call.sessions.get<TestUserSession>()?.userId ?: "no session")
                }
            }

            assertNull(
                client.get("/0").cookies[cookieName],
                "There should be no session set by default"
            )

            var sessionId: String
            client.get("/1").let { response ->
                val sessionCookie = response.cookies[cookieName]
                assertNotNull(sessionCookie, "No session id cookie found")
                sessionId = sessionCookie.value
                assertTrue { sessionId.matches("[A-Za-z0-9]+".toRegex()) }
            }
            val serializedSession = sessionStorage.read(sessionId)
            assertNotNull(serializedSession)
            assertEquals("id2", defaultSessionSerializer<TestUserSession>().deserialize(serializedSession).userId)

            client.get("/2") {
                header(HttpHeaders.Cookie, "$cookieName=$sessionId")
            }

            client.get("/3") {
                header(HttpHeaders.Cookie, "$cookieName=bad$sessionId")
            }.let { call ->
                assertEquals("no session", call.bodyAsText())
            }
        }
    }

    @Test
    fun testSessionByIdAccessors() {
        val sessionStorage = SessionStorageMemory()

        testApplication {
            install(Sessions) {
                cookie<TestUserSession>(cookieName, sessionStorage)
            }

            routing {
                get("/0") {
                    assertNull(call.sessionId, "There should be no session set by default")
                    assertNull(call.sessionId<TestUserSession>(), "There should be no session set by default")
                    assertFails {
                        call.sessionId<EmptySession>()
                    }
                    call.respondText("There should be no session started")
                }
            }

            assertEquals("There should be no session started", client.get("/0").bodyAsText())
        }
    }

    @Test
    fun testSessionByIdServer() {
        val sessionStorage = SessionStorageMemory()
        testApplication {
            install(Sessions) {
                cookie<TestUserSession>(cookieName, sessionStorage)
            }
            var serverSessionId = "_invalid"
            routing {
                get("/0") {
                    assertNull(call.sessionId, "There should be no session set by default")
                    assertNull(call.sessionId<TestUserSession>(), "There should be no session set by default")
                    call.respondText("There should be no session started")
                }
                get("/1") {
                    call.sessions.set(TestUserSession("id2", listOf("item1")))
                    call.respondText("ok")
                    serverSessionId = call.sessionId ?: error("No session id found.")
                    assertTrue { serverSessionId.matches("[A-Za-z0-9]+".toRegex()) }
                }
            }

            assertNull(
                client.get("/0").cookies[cookieName],
                "There should be no session set by default"
            )

            client.get("/1").let { response ->
                val sessionCookie = response.cookies[cookieName]
                assertNotNull(sessionCookie, "No session id cookie found")
                val clientSessionId = sessionCookie.value
                assertEquals(serverSessionId, clientSessionId)
            }

            val serializedSession = sessionStorage.read(serverSessionId)
            assertNotNull(serializedSession)
            assertEquals(
                "id2",
                defaultSessionSerializer<TestUserSession>().deserialize(serializedSession).userId
            )
        }
    }

    @Test
    fun testSessionByIdServerWithBackwardCompatibleSerialization() {
        val sessionStorage = SessionStorageMemory()
        testApplication {
            install(Sessions) {
                cookie<TestUserSession>(cookieName, sessionStorage) {
                    serializer = KotlinxBackwardCompatibleSessionSerializer()
                }
            }
            var serverSessionId = "_invalid"
            routing {
                get("/0") {
                    assertNull(call.sessionId, "There should be no session set by default")
                    assertNull(
                        call.sessionId<TestUserSession>(),
                        "There should be no session set by default"
                    )
                    call.respondText("There should be no session started")
                }
                get("/1") {
                    call.sessions.set(TestUserSession("id2", listOf("item1")))
                    call.respondText("ok")
                    serverSessionId = call.sessionId ?: error("No session id found.")
                    assertTrue { serverSessionId.matches("[A-Za-z0-9]+".toRegex()) }
                }
            }

            assertNull(
                client.get("/0").cookies[cookieName],
                "There should be no session set by default"
            )

            client.get("/1").let { response ->
                val sessionCookie = response.cookies[cookieName]
                assertNotNull(sessionCookie, "No session id cookie found")
                val clientSessionId = sessionCookie.value
                assertEquals(serverSessionId, clientSessionId)
            }

            val serializedSession = sessionStorage.read(serverSessionId)
            assertNotNull(serializedSession)
            assertEquals(
                "id2",
                KotlinxBackwardCompatibleSessionSerializer<TestUserSession>().deserialize(serializedSession).userId
            )
        }
    }

    @Test
    fun testSessionByIdCookie() {
        val sessionStorage = SessionStorageMemory()
        var id = 777
        val durationSeconds = 5L

        testApplication {
            install(Sessions) {
                cookie<TestUserSession>(cookieName, sessionStorage) {
                    cookie.maxAge = durationSeconds.seconds
                    identity { (id++).toString() }
                }
            }

            routing {
                get("/1") {
                    call.sessions.set(TestUserSession("id2", emptyList()))
                    call.respondText("ok")
                }
            }

            fun GMTDate.plusAndDiscardMillis() =
                (this + durationSeconds * 1000L).toHttpDate().fromHttpToGmtDate()

            val before = GMTDate()
            client.get("/1").let { call ->
                val sessionCookie = call.cookies[cookieName]
                assertNotNull(sessionCookie, "No session cookie found")
                val after = GMTDate()

                assertEquals(durationSeconds, sessionCookie.maxAge?.toLong())
                assertEquals("777", sessionCookie.value)
                assertNotNull(sessionCookie.expires, "Expires cookie value is not set")
                assertTrue("Expires cookie parameter value should be in the specified dates range") {
                    sessionCookie.expires!! in before.plusAndDiscardMillis()..after.plusAndDiscardMillis()
                }
            }
        }
    }

    @Test
    fun testSessionByInvalidId() = testApplication {
        install(Sessions) {
            cookie<TestUserSession>(cookieName, SessionStorageMemory())
        }

        routing {
            get("/1") {
                call.sessions.set(TestUserSession("id2", listOf("item1")))
                call.respondText("ok")
            }
            get("/2") {
                val session = call.sessions.get<TestUserSession>()
                call.respondText(session?.userId ?: "none")
            }
        }

        val call = client.get("/1") {
            header(HttpHeaders.Cookie, "$cookieName=invalid")
        }
        val sessionId = call.cookies[cookieName]!!.value

        val nextCall = client.get("/1") {
            header(HttpHeaders.Cookie, "$cookieName=$sessionId")
        }
        assertEquals(sessionId, nextCall.cookies[cookieName]!!.value)

        client.get("/2") {
            header(HttpHeaders.Cookie, "$cookieName=invalid2")
        }.let { call2 ->
            // we are sending expired cookie to remove outdated/invalid session id
            assertEquals("none", call2.bodyAsText())
            call2.cookies[cookieName].let { cookie ->
                assertNotNull(cookie, "cookie should be resend (expired)")
                assertEquals(0, cookie.maxAge)
                assertNotNull(cookie.expires)
                assertEquals(1970, cookie.expires!!.year)
            }
        }
    }

    @Test
    fun testHttpSessionCookie() = testApplication {
        // test session cookie in terms of HTTP
        // that should be discarded on client exit

        install(Sessions) {
            cookie<TestUserSession>(cookieName, SessionStorageMemory()) {
                cookie.maxAge = null
            }
        }

        routing {
            get("/set-cookie") {
                call.sessions.set(TestUserSession("id2", listOf("item1")))
                call.respondText("ok")
            }
        }

        client.get("/set-cookie").let { call ->
            assertEquals(HttpStatusCode.OK, call.status)
            val parsedCookies = call.cookies[cookieName]!!
            assertNull(parsedCookies.expires)
            assertEquals(null, parsedCookies.maxAge)
        }
    }

    @Test
    fun settingSessionAfterResponseTest() = testApplication {
        install(Sessions) {
            cookie<TestUserSession>(cookieName)
        }

        routing {
            get("/after-response") {
                call.respondText("OK")
                assertFailsWith<TooLateSessionSetException> {
                    call.sessions.set(TestUserSession("id", emptyList()))
                }
            }
        }

        assertEquals(client.get("/after-response").bodyAsText(), "OK")
    }

    @Test
    fun testSessionLongDuration() = testApplication {
        val transport = SessionTransportCookie(
            "test",
            CookieConfiguration().apply {
                maxAge = (365 * 100).days
            },
            emptyList()
        )

        application {
            val call = TestApplicationCall(this, coroutineContext = Dispatchers.Default)
            transport.send(call, "my-session")
            val cookies = call.response.cookies["test"]
            assertNotNull(cookies)
            assertEquals(Int.MAX_VALUE, cookies.maxAge)
        }
    }

    @Test
    fun testSessionOverflowDuration() = testApplication {
        val transport = SessionTransportCookie(
            "test",
            CookieConfiguration().apply {
                maxAge = Long.MAX_VALUE.seconds
            },
            emptyList()
        )

        application {
            val call = TestApplicationCall(this, coroutineContext = Dispatchers.Default)
            transport.send(call, "my-session")

            val cookies = call.response.cookies["test"]
            assertNotNull(cookies)
            assertEquals(Int.MAX_VALUE, cookies.maxAge)
        }
    }

    @Test
    fun testDuplicateProvidersDiagnostics() = testApplication {
        install(Sessions) {
            cookie<TestUserSession>("name1")

            assertFails("Registering the same provider twice should be prohibited") {
                cookie<TestUserSession>("name1")
            }

            assertFails("Registering provider with the same name should be prohibited") {
                cookie<TestUserSessionB>("name1")
            }

            assertFails("Registering provider with the same type should be prohibited") {
                cookie<TestUserSession>("name2")
            }

            on("Registering another provider should be allowed") {
                cookie<TestUserSessionB>("name2")
            }
        }
    }

    @Test
    fun testMissingSessionsPlugin() = testApplication {
        routing {
            get("/") {
                val cause = assertFailsWith<MissingApplicationPluginException> {
                    call.sessions.get<EmptySession>()
                }
                call.respondText(cause.key.name)
            }
        }
        assertEquals(Sessions.key.name, client.get("/").bodyAsText())
    }

    @Serializable
    data class Token(val secret: Int)

    @Test
    fun secureCookie() = testApplication {
        install(Sessions) {
            cookie<Token>("SESSION") {
                cookie.path = "/token"
                cookie.httpOnly = true
                cookie.extensions["SameSite"] = "strict"
                cookie.maxAgeInSeconds = 1.days.inWholeSeconds
                cookie.secure = true
            }
        }
        routing {
            get("/token") {
                call.sessions.set(Token(42))
                call.respond(HttpStatusCode.OK)
            }
        }

        client.get("https://localhost/token").body<Unit>()
    }

    @Test
    fun testMissingSession() = testApplication {
        application {
            intercept(ApplicationCallPipeline.Monitoring) {
                assertFailsWith<SessionNotYetConfiguredException> {
                    call.sessions.get<EmptySession>()
                }
                call.respondText("OK")
                finish()
            }
        }
        routing {
            get("/") {
            }
        }
        install(Sessions) {
            cookie<TestUserSession>("name1")
        }

        assertEquals("OK", client.get("/").bodyAsText())
    }

    @Test
    fun testSetCookieNotAdded() = testApplication {
        application {
            install(Sessions) {
                cookie<TestUserSession>(cookieName)
            }
            routing {
                post("/0") {
                    call.sessions.set(TestUserSession("id", emptyList()))
                }
                get("/user") {
                    call.respond(HttpStatusCode.OK)
                }
            }
        }

        val setCookieHeader = client.post("/0").headers[HttpHeaders.SetCookie]
        assertNotNull(setCookieHeader)

        val cookie = parseServerSetCookieHeader(setCookieHeader)
        client.get("/1") {
            header(HttpHeaders.Cookie, "$cookieName=${cookie.value}")
            cookie(cookie.name, cookie.value)
        }.apply {
            assertNull(headers[HttpHeaders.SetCookie])
        }
    }

    @Test
    fun testCustomSerializer() = testApplication {
        val expected = TestUserSessionCustom("a", listOf("b", "c", "d"))
        application {
            install(Sessions) {
                cookie<TestUserSessionCustom>(cookieName) {
                    serializer = TestUserSessionCustom.Serializer
                }
            }
            routing {
                get("/session") {
                    call.sessions.set(expected)
                    call.respond(TestUserSessionCustom.serialize(expected))
                }
            }
        }
        client.get("/session").apply {
            assertEquals(HttpStatusCode.OK, status)
            assertEquals(TestUserSessionCustom.serialize(expected), bodyAsText())
        }
    }

    @Test
    fun testCustomSessionIdProvider() = testApplication {
        val sessionStorage = SessionStorageMemory()
        var customIdCounter = 1000

        install(Sessions) {
            cookie<TestUserSession>(cookieName, sessionStorage) {
                identity { call ->
                    val userAgent = call.request.headers["User-Agent"] ?: "unknown"
                    "custom-${customIdCounter++}-${userAgent.take(5)}"
                }
            }
        }
        routing {
            get("/create") {
                call.sessions.set(TestUserSession("user123", listOf("item1")))
                call.respondText("Session created")
            }
            get("/get") {
                val session = call.sessions.get<TestUserSession>()
                call.respondText(session?.userId ?: "no session")
            }
        }

        val sessionId1 = client.get("/create") {
            header("User-Agent", "TestBrowser/1.0")
        }.cookies[cookieName]!!.value
        assertEquals(sessionId1, "custom-1000-TestB")

        val sessionId2 = client.get("/create") {
            header("User-Agent", "MobileBrowser/2.0")
        }.cookies[cookieName]!!.value
        assertEquals(sessionId2, "custom-1001-Mobil")

        client.get("/get") {
            header(HttpHeaders.Cookie, "$cookieName=$sessionId1")
        }.apply {
            assertEquals("user123", bodyAsText())
        }
    }

    @Test
    fun `sendOnlyIfModified cookie session does not resend unchanged value`() = testApplication {
        install(Sessions) {
            cookie<TestUserSession>(cookieName) {
                sendOnlyIfModified = true
            }
        }

        routing {
            get("/set") {
                call.sessions.set(TestUserSession("id1", listOf("a")))
                call.respondText("ok")
            }
            get("/same") {
                call.sessions.set(TestUserSession("id1", listOf("a")))
                call.respondText("ok")
            }
            get("/different") {
                call.sessions.set(TestUserSession("id2", listOf("b")))
                call.respondText("ok")
            }
        }

        // First request: new session → must send Set-Cookie
        val sessionParam = client.get("/set").let { response ->
            val sessionCookie = response.cookies[cookieName]
            assertNotNull(sessionCookie, "New session must send Set-Cookie")
            sessionCookie.value
        }

        // Second request: same value → must NOT send Set-Cookie
        client.get("/same") {
            header(HttpHeaders.Cookie, "$cookieName=${sessionParam.encodeURLParameter()}")
        }.let { response ->
            assertNull(response.cookies[cookieName], "Unchanged session must not resend Set-Cookie")
        }

        // Third request: different value → must send Set-Cookie
        client.get("/different") {
            header(HttpHeaders.Cookie, "$cookieName=${sessionParam.encodeURLParameter()}")
        }.let { response ->
            assertNotNull(response.cookies[cookieName], "Changed session must send Set-Cookie")
        }
    }

    @Test
    fun `sendOnlyIfModified default false still resends unchanged session`() = testApplication {
        install(Sessions) {
            cookie<TestUserSession>(cookieName)
        }

        routing {
            get("/set") {
                call.sessions.set(TestUserSession("id1", listOf("a")))
                call.respondText("ok")
            }
            get("/same") {
                call.sessions.set(TestUserSession("id1", listOf("a")))
                call.respondText("ok")
            }
        }

        val sessionParam = client.get("/set").let { response ->
            val sessionCookie = response.cookies[cookieName]
            assertNotNull(sessionCookie)
            sessionCookie.value
        }

        // Default behavior: resend even if unchanged
        client.get("/same") {
            header(HttpHeaders.Cookie, "$cookieName=${sessionParam.encodeURLParameter()}")
        }.let { response ->
            assertNotNull(response.cookies[cookieName], "Default must resend Set-Cookie even if unchanged")
        }
    }

    @Test
    fun `sendOnlyIfModified with server storage does not rewrite unchanged session`() = testApplication {
        val storage = SessionStorageMemory()
        install(Sessions) {
            cookie<TestUserSession>(cookieName, storage) {
                sendOnlyIfModified = true
            }
        }

        routing {
            get("/set") {
                call.sessions.set(TestUserSession("id1", listOf("a")))
                call.respondText("ok")
            }
            get("/same") {
                call.sessions.set(TestUserSession("id1", listOf("a")))
                call.respondText("ok")
            }
            get("/different") {
                call.sessions.set(TestUserSession("id2", listOf("b")))
                call.respondText("ok")
            }
        }

        val sessionId = client.get("/set").let { response ->
            val sessionCookie = response.cookies[cookieName]
            assertNotNull(sessionCookie, "New session must send Set-Cookie")
            sessionCookie.value
        }

        // Same value → no Set-Cookie
        client.get("/same") {
            header(HttpHeaders.Cookie, "$cookieName=$sessionId")
        }.let { response ->
            assertNull(response.cookies[cookieName], "Unchanged session must not resend Set-Cookie")
        }

        // Different value → Set-Cookie
        client.get("/different") {
            header(HttpHeaders.Cookie, "$cookieName=$sessionId")
        }.let { response ->
            assertNotNull(response.cookies[cookieName], "Changed session must send Set-Cookie")
        }
    }

    @Test
    fun `sendOnlyIfModified header session does not resend unchanged value`() = testApplication {
        val headerName = "X-Session"
        install(Sessions) {
            header<TestUserSession>(headerName) {
                sendOnlyIfModified = true
            }
        }

        routing {
            get("/set") {
                call.sessions.set(TestUserSession("id1", listOf("a")))
                call.respondText("ok")
            }
            get("/same") {
                call.sessions.set(TestUserSession("id1", listOf("a")))
                call.respondText("ok")
            }
            get("/different") {
                call.sessions.set(TestUserSession("id2", listOf("b")))
                call.respondText("ok")
            }
        }

        // First request: new session → must send header
        val sessionValue = client.get("/set").let { response ->
            val header = response.headers[headerName]
            assertNotNull(header, "New session must send header")
            header
        }

        // Same value → no header
        client.get("/same") {
            header(headerName, sessionValue)
        }.let { response ->
            assertNull(response.headers[headerName], "Unchanged session must not resend header")
        }

        // Different value → header sent
        client.get("/different") {
            header(headerName, sessionValue)
        }.let { response ->
            assertNotNull(response.headers[headerName], "Changed session must send header")
        }
    }

    @Test
    fun `sendOnlyIfModified detects in-place mutation of same instance`() = testApplication {
        install(Sessions) {
            cookie<MutableSession>(cookieName) {
                sendOnlyIfModified = true
            }
        }

        routing {
            get("/set") {
                call.sessions.set(MutableSession(mutableListOf("a")))
                call.respondText("ok")
            }
            get("/mutate") {
                val session = call.sessions.get<MutableSession>()!!
                session.items.add("b")
                call.sessions.set(session)
                call.respondText("ok")
            }
        }

        // First request: create session
        val sessionParam = client.get("/set").let { response ->
            val sessionCookie = response.cookies[cookieName]
            assertNotNull(sessionCookie, "New session must send Set-Cookie")
            sessionCookie.value
        }

        // Second request: mutate in-place and re-set the same instance → must send Set-Cookie
        client.get("/mutate") {
            header(HttpHeaders.Cookie, "$cookieName=${sessionParam.encodeURLParameter()}")
        }.let { response ->
            assertNotNull(
                response.cookies[cookieName],
                "In-place mutated session must send Set-Cookie"
            )
        }
    }

    private suspend fun HttpClient.getWithCookie(url: String, cookie: String): HttpResponse =
        get(url) { header(HttpHeaders.Cookie, "$cookieName=$cookie") }

    @Test
    fun testClearSessionById() = testApplication {
        val sessionStorage = SessionStorageMemory()

        install(Sessions) {
            cookie<TestUserSession>(cookieName, sessionStorage)
        }
        routing {
            post("/login/{userId}") {
                val userId = call.parameters["userId"]!!
                call.sessions.set(TestUserSession(userId, emptyList()))
                call.respondText("Logged in as $userId")
            }
            post("/clear-session/{sessionId}") {
                val sessionId = call.parameters["sessionId"]!!
                call.sessions.clear<TestUserSession>(sessionId)
                call.respondText("Session $sessionId cleared")
            }
            get("/check") {
                val session = call.sessions.get<TestUserSession>()
                call.respondText(session?.userId ?: "no session")
            }
        }

        val sessionId1 = client.post("/login/user1").cookies[cookieName]!!.value
        val sessionId2 = client.post("/login/user2").cookies[cookieName]!!.value

        // Verify the session works
        client.getWithCookie("/check", sessionId1)
            .apply { assertEquals("user1", bodyAsText()) }

        client.post("/clear-session/$sessionId1")

        // the first session should be cleared
        client.getWithCookie("/check", sessionId1)
            .apply { assertEquals("no session", bodyAsText()) }

        // the second session should not be affected
        client.getWithCookie("/check", sessionId2)
            .apply { assertEquals("user2", bodyAsText()) }
    }

    @Test
    fun testClearSessionByIdForMultipleDevices() = testApplication {
        val sessionStorage = SessionStorageMemory()
        val userSessions = mutableMapOf<String, MutableSet<String>>()

        install(Sessions) {
            cookie<TestUserSession>(cookieName, sessionStorage)
        }
        routing {
            post("/login/{userId}") {
                val userId = call.parameters["userId"]!!
                call.sessions.set(TestUserSession(userId, emptyList()))
                call.respondText("Login successful")
            }
            get("/session-id") {
                val sessionId = call.sessionId<TestUserSession>()
                if (sessionId != null) {
                    // Track sessions by user
                    val userId = call.sessions.get<TestUserSession>()?.userId
                    if (userId != null) {
                        userSessions.getOrPut(userId) { mutableSetOf() }.add(sessionId)
                    }
                    call.respondText("Session: $sessionId")
                } else {
                    call.respondText("No session")
                }
            }
            post("/login-exclusive/{userId}") {
                val userId = call.parameters["userId"]!!

                // Clear all existing sessions for this user
                userSessions[userId]?.forEach { oldSessionId ->
                    call.sessions.clear<TestUserSession>(oldSessionId)
                }
                userSessions[userId]?.clear()

                // Create a new session
                call.sessions.set(TestUserSession(userId, emptyList()))
                call.respondText("Logged in exclusively")
            }
            get("/exclusive-session-id") {
                val sessionId = call.sessionId<TestUserSession>()
                if (sessionId != null) {
                    val userId = call.sessions.get<TestUserSession>()?.userId
                    if (userId != null) {
                        userSessions.getOrPut(userId) { mutableSetOf() }.add(sessionId)
                    }
                    call.respondText("Exclusive session: $sessionId")
                } else {
                    call.respondText("No session")
                }
            }
            get("/check") {
                val session = call.sessions.get<TestUserSession>()
                call.respondText(session?.userId ?: "no session")
            }
        }

        // User logs in from device 1
        val cookie1 = client.post("/login/alice").cookies[cookieName]!!.value
        client.getWithCookie("/session-id", cookie1)

        // Verify device 1 session works
        client.getWithCookie("/check", cookie1)
            .apply { assertEquals("alice", bodyAsText()) }

        // User logs in from device 2
        val cookie2 = client.post("/login/alice").cookies[cookieName]!!.value
        client.getWithCookie("/session-id", cookie2)

        // Both sessions should work
        client.getWithCookie("/check", cookie1)
            .apply { assertEquals("alice", bodyAsText()) }

        client.getWithCookie("/check", cookie2)
            .apply { assertEquals("alice", bodyAsText()) }

        // User logs in exclusively from device 3 (invalidating all others)
        val cookie3 = client.post("/login-exclusive/alice").cookies[cookieName]!!.value
        client.getWithCookie("/exclusive-session-id", cookie3)

        // Old sessions should be invalid
        client.getWithCookie("/check", cookie1)
            .apply { assertEquals("no session", bodyAsText()) }

        client.getWithCookie("/check", cookie2)
            .apply { assertEquals("no session", bodyAsText()) }

        // New session should work
        client.getWithCookie("/check", cookie3)
            .apply { assertEquals("alice", bodyAsText()) }
    }

    @Test
    fun `scoped session sends Set-Cookie header without explicit respond`() = testApplication {
        routing {
            route("/scoped") {
                install(Sessions) {
                    cookie<TestUserSession>(cookieName)
                }
                get("/set") {
                    call.sessions.set(TestUserSession("id1", emptyList()))
                    call.response.status(HttpStatusCode.OK)
                }
            }
        }
        client.get("/scoped/set").apply {
            assertEquals(HttpStatusCode.OK, status)
            assertNotNull(
                cookies[cookieName],
                "Session cookie should be set even without call.respond()"
            )
        }
    }

    @Test
    fun `session id loaded for one provider is not reused by another provider`() = testApplication {
        val otherCookieName = "other_session"

        install(Sessions) {
            cookie<TestUserSession>(cookieName, SessionStorageMemory())
            cookie<TestUserSessionB>(otherCookieName, SessionStorageMemory())
        }
        routing {
            post("/other") {
                call.sessions.set(TestUserSessionB("attacker", emptyList()))
                call.respondText("ok")
            }
            post("/login") {
                call.sessions.set(TestUserSession("victim", emptyList()))
                call.respondText("ok")
            }
        }

        val otherId = client.post("/other").cookies[otherCookieName]!!.value
        val loginResponse = client.post("/login") { header(HttpHeaders.Cookie, "$otherCookieName=$otherId") }

        assertNotEquals(otherId, loginResponse.cookies[cookieName]!!.value)
    }
}

@Serializable
class EmptySession

@Serializable
data class TestUserSession(val userId: String, val cart: List<String>)

@Serializable
data class TestUserSessionB(val userId: String, val cart: List<String>)

@Serializable
data class MutableSession(val items: MutableList<String>)

// Custom serializer should work without kotlinx-serialization
data class TestUserSessionCustom(val userId: String, val cart: List<String>) {
    companion object Serializer : SessionSerializer<TestUserSessionCustom> {
        override fun serialize(session: TestUserSessionCustom): String =
            session.userId + ";" + session.cart.joinToString(",")

        override fun deserialize(text: String): TestUserSessionCustom =
            TestUserSessionCustom(text.substringBeforeLast(";"), text.substringAfterLast(";").split(","))
    }
}
