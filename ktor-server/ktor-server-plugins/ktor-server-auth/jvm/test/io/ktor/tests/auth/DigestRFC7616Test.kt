/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.auth

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.auth.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.utils.io.charsets.Charset
import kotlinx.coroutines.test.runTest
import java.security.MessageDigest
import kotlin.test.*
import kotlin.text.Charsets

/**
 * Tests for RFC 7616 (HTTP Digest Access Authentication) support.
 */
@Suppress("DEPRECATION")
class DigestRFC7616Test {

    private fun computeHA1(
        userName: String,
        realm: String,
        password: String,
        algorithm: DigestAlgorithm = DigestAlgorithm.MD5,
        charset: Charset = Charsets.UTF_8
    ): ByteArray {
        return algorithm.toDigester().digest("$userName:$realm:$password".toByteArray(charset))
    }

    private fun digest(algorithm: DigestAlgorithm, data: String, charset: Charset = Charsets.UTF_8): ByteArray {
        return algorithm.toDigester().digest(data.toByteArray(charset))
    }

    private fun computeUserHash(username: String, realm: String, algorithm: DigestAlgorithm): String {
        val digester = algorithm.toDigester()
        digester.update("$username:$realm".toByteArray(Charsets.UTF_8))
        return digester.digest().toHexString()
    }

    private fun createCredential(
        realm: String,
        userName: String,
        digestUri: String,
        nonce: String,
        algorithm: String,
        cnonce: String,
        nc: String = "00000001",
        qop: String = "auth",
        userHash: Boolean = false,
    ) = DigestCredential(
        realm = realm,
        userName = userName,
        digestUri = digestUri,
        nonce = nonce,
        opaque = null,
        nonceCount = nc,
        digestAlgorithm = DigestAlgorithm.from(algorithm)!!,
        response = "",
        cnonce = cnonce,
        qop = qop,
        userHash = userHash,
    )

    private fun buildAuthHeader(
        userName: String,
        realm: String,
        nonce: String,
        uri: String,
        response: String,
        algorithm: String,
        nc: String,
        cnonce: String,
        qop: String = "auth",
        userhash: Boolean? = null
    ): String {
        val userhashPart = if (userhash != null) ", userhash=$userhash" else ""
        return "Digest username=\"$userName\", realm=\"$realm\", " +
            "nonce=\"$nonce\", uri=\"$uri\", " +
            "response=\"$response\", " +
            "algorithm=$algorithm, qop=$qop, nc=$nc, cnonce=\"$cnonce\"$userhashPart"
    }

    private fun ApplicationTestBuilder.setupDigestAuth(
        realm: String = "test",
        algorithms: List<DigestAlgorithm> = listOf(DigestAlgorithm.SHA_256),
        qop: List<DigestQop> = listOf(DigestQop.AUTH),
        users: Map<String, String> = mapOf("user" to "pass"),
        userHashResolver: UserHashResolverFunction? = null,
        strictRfc7616Mode: Boolean = false,
    ) {
        install(Authentication) {
            digest {
                this.realm = realm
                this.algorithms = algorithms
                this.supportedQop = qop
                if (strictRfc7616Mode) strictRfc7616Mode()
                userHashResolver?.let { resolver -> this.userHashResolver(resolver) }
                digestProvider { userName, providerRealm, algorithm ->
                    users[userName]?.let { password ->
                        computeHA1(userName, providerRealm, password, algorithm)
                    }
                }
            }
        }
        routing {
            authenticate {
                get("/") { call.respondText("OK") }
                get("/resource") { call.respondText("OK") }
                post("/api/data") { call.respondText("OK") }
            }
        }
    }

    @Test
    fun testRFC7616TestVectors() {
        // RFC 7616 Section 3.9.1 test vector
        val realm = "http-auth@example.org"
        val userName = "Mufasa"
        val password = "CircleOfLife"
        val nonce = "dcd98b7102dd2f0e8b11d0f600bfb0c093"
        val cnonce = "0a4f113b"

        // Test SHA-256 HA1
        val ha1Sha256 = digest(DigestAlgorithm.SHA_256, "$userName:$realm:$password")
        assertEquals("4e4b0731c5b9505beb5a6778cae26063644cebafe6969275be09e7bca2b4da6e", ha1Sha256.toHexString())

        // Test SHA-256 response
        val credentialSha256 = createCredential(realm, userName, "/dir/index.html", nonce, "SHA-256", cnonce)
        assertEquals(
            "1065210cae09a9f712a625aae28b6119cbb2bb852820f94706624b43328c7b0d",
            credentialSha256.expectedDigest(HttpMethod.Get, ha1Sha256).toHexString()
        )

        // Test SHA-512-256 produces the correct length
        val ha1Sha512 = digest(DigestAlgorithm.SHA_512_256, "$userName:$realm:$password")
        val credentialSha512 = createCredential(realm, userName, "/dir/index.html", nonce, "SHA-512-256", cnonce)
        assertEquals(64, credentialSha512.expectedDigest(HttpMethod.Get, ha1Sha512).toHexString().length)

        // Test MD5 legacy compatibility (RFC 2617)
        val realmMd5 = "testrealm@host.com"
        val passwordMd5 = "Circle Of Life"
        val ha1Md5 = digest(DigestAlgorithm.MD5, "$userName:$realmMd5:$passwordMd5", Charsets.ISO_8859_1)
        val credentialMd5 = createCredential(realmMd5, userName, "/dir/index.html", nonce, "MD5", cnonce)
        assertEquals(
            "6629fae49393a05397450978507c4ef1",
            credentialMd5.expectedDigest(HttpMethod.Get, ha1Md5).toHexString()
        )
    }

    @Test
    fun testSessionAlgorithms() {
        val userName = "Mufasa"
        val realm = "http-auth@example.org"
        val password = "CircleOfLife"
        val nonce = "7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v"
        val cnonce = "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ"

        // Test SHA-256-sess
        val baseHa1Sha256 = digest(DigestAlgorithm.SHA_256, "$userName:$realm:$password")
        val sessionHa1Sha256 = digest(DigestAlgorithm.SHA_256, "${baseHa1Sha256.toHexString()}:$nonce:$cnonce")
        val credentialSha256Sess = createCredential(realm, userName, "/", nonce, "SHA-256-sess", cnonce)
        val ha2Sha256 = digest(DigestAlgorithm.SHA_256, "GET:/")
        val expectedSha256 = digest(
            DigestAlgorithm.SHA_256,
            "${sessionHa1Sha256.toHexString()}:$nonce:00000001:$cnonce:auth:${ha2Sha256.toHexString()}"
        )
        assertEquals(
            expectedSha256.toHexString(),
            credentialSha256Sess.expectedDigest(HttpMethod.Get, baseHa1Sha256).toHexString()
        )

        // Test MD5-sess
        val realmMd5 = "testrealm@host.com"
        val passwordMd5 = "Circle Of Life"
        val nonceMd5 = "dcd98b7102dd2f0e8b11d0f600bfb0c093"
        val cnonceMd5 = "0a4f113b"
        val baseHa1Md5 = digest(DigestAlgorithm.MD5, "$userName:$realmMd5:$passwordMd5", Charsets.ISO_8859_1)
        val sessionHa1Md5 = digest(
            DigestAlgorithm.MD5,
            "${baseHa1Md5.toHexString()}:$nonceMd5:$cnonceMd5",
            Charsets.ISO_8859_1
        )
        val credentialMd5Sess = createCredential(realmMd5, userName, "/dir/index.html", nonceMd5, "MD5-sess", cnonceMd5)
        val ha2Md5 = digest(DigestAlgorithm.MD5, "GET:/dir/index.html", Charsets.ISO_8859_1)
        val expectedMd5 = digest(
            DigestAlgorithm.MD5,
            "${sessionHa1Md5.toHexString()}:$nonceMd5:00000001:$cnonceMd5:auth:${ha2Md5.toHexString()}",
            Charsets.ISO_8859_1
        )
        assertEquals(
            expectedMd5.toHexString(),
            credentialMd5Sess.expectedDigest(HttpMethod.Get, baseHa1Md5).toHexString()
        )
    }

    @Test
    fun testQopAuthInt() {
        val realm = "api@example.org"
        val entityBody = """{"key": "value"}"""
        val algorithm = DigestAlgorithm.SHA_256

        val ha1 = digest(algorithm, "user:$realm:pass")
        val entityBodyHash = algorithm.toDigester().apply { update(entityBody.toByteArray()) }.digest()
        val ha2 = digest(algorithm, "POST:/api/data:${entityBodyHash.toHexString()}")
        val expectedResponse = digest(
            algorithm,
            "${ha1.toHexString()}:abc123:00000001:xyz789:auth-int:${ha2.toHexString()}"
        )

        val credential = DigestCredential(
            realm = realm, userName = "user", digestUri = "/api/data", nonce = "abc123",
            opaque = null, nonceCount = "00000001", digestAlgorithm = DigestAlgorithm.SHA_256,
            response = expectedResponse.toHexString(), cnonce = "xyz789", qop = "auth-int"
        )

        assertEquals(
            credential.response,
            credential.expectedDigest(HttpMethod.Post, ha1, entityBodyHash).toHexString()
        )
    }

    @Test
    fun testQopInChallenge() = testApplication {
        setupDigestAuth(qop = listOf(DigestQop.AUTH, DigestQop.AUTH_INT))

        val response = client.get("/")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val wwwAuth = response.headers[HttpHeaders.WWWAuthenticate]!!
        assertTrue(wwwAuth.contains("qop="))
        assertTrue(wwwAuth.contains("auth"))
        assertTrue(wwwAuth.contains("auth-int"))
    }

    @Test
    fun testComputeUserHash() {
        val username = "Mufasa"
        val realm = "http-auth@example.org"
        val algorithm = DigestAlgorithm.SHA_256

        val userhash = computeUserHash(username, realm, algorithm)
        val expected = digest(algorithm, "$username:$realm").toHexString()

        assertEquals(expected, userhash)
        assertEquals(64, userhash.length)
    }

    @Test
    fun testUserhashAuthentication() = testApplication {
        val users = mapOf("Mufasa" to "CircleOfLife")
        val realm = "http-auth@example.org"

        setupDigestAuth(
            realm = realm,
            users = users,
            userHashResolver = { userhash: String, resolverRealm: String, algorithm: DigestAlgorithm ->
                users.keys.find { computeUserHash(it, resolverRealm, algorithm) == userhash }
            }
        )

        val nonce = "testnonce"
        val cnonce = "testcnonce"
        val userhash = computeUserHash("Mufasa", realm, DigestAlgorithm.SHA_256)
        val ha1 = computeHA1("Mufasa", realm, "CircleOfLife", DigestAlgorithm.SHA_256)
        val credential = createCredential(realm, userhash, "/", nonce, "SHA-256", cnonce, userHash = true)
        val response = credential.expectedDigest(HttpMethod.Get, ha1).toHexString()

        // Test successful userhash authentication
        val authResponse = client.get("/") {
            header(
                HttpHeaders.Authorization,
                buildAuthHeader(userhash, realm, nonce, "/", response, "SHA-256", "00000001", cnonce, userhash = true)
            )
        }
        assertEquals(HttpStatusCode.OK, authResponse.status)

        // Test unknown user fails
        val fakeUserhash = computeUserHash("bob", realm, DigestAlgorithm.SHA_256)
        val failResponse = client.get("/") {
            header(
                HttpHeaders.Authorization,
                buildAuthHeader(
                    fakeUserhash,
                    realm,
                    "testnonce",
                    "/",
                    "fake",
                    "SHA-256",
                    "00000001",
                    "testcnonce",
                    userhash = true
                )
            )
        }
        assertEquals(HttpStatusCode.Unauthorized, failResponse.status)
    }

    @Test
    fun testUserhashWithoutResolverFails() = testApplication {
        setupDigestAuth()

        val userhash = computeUserHash("user", "test", DigestAlgorithm.SHA_256)
        val response = client.get("/") {
            header(
                HttpHeaders.Authorization,
                buildAuthHeader(
                    userhash,
                    "test",
                    "testnonce",
                    "/",
                    "fake",
                    "SHA-256",
                    "00000001",
                    "testcnonce",
                    userhash = true
                )
            )
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun testUserhashAdvertisedInChallenge() = testApplication {
        setupDigestAuth(userHashResolver = { _, _, _ -> "userhash" })

        val response = client.get("/")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(response.headers[HttpHeaders.WWWAuthenticate]!!.contains("userhash=true"))
    }

    // ==================== Multiple Algorithm Tests ====================

    @Test
    fun testMultipleAlgorithmChallenges() = testApplication {
        setupDigestAuth(algorithms = listOf(DigestAlgorithm.SHA_256, DigestAlgorithm.MD5))

        val response = client.get("/")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val challenges = response.headers.getAll(HttpHeaders.WWWAuthenticate)!!
        assertEquals(2, challenges.size)
        assertTrue(challenges.any { it.contains("algorithm=SHA-256") })
        assertTrue(challenges.any { it.contains("algorithm=MD5") })
    }

    @Test
    fun testChallengeHeaderSyntax() = testApplication {
        setupDigestAuth()

        val response = client.get("/")
        val wwwAuth = response.headers[HttpHeaders.WWWAuthenticate]!!

        assertTrue(wwwAuth.contains("algorithm=SHA-256"), "algorithm should be unquoted")
        assertFalse(wwwAuth.contains("algorithm=\"SHA-256\""), "algorithm should not be quoted")
        assertTrue(wwwAuth.contains("qop=\"auth\""), "qop should be quoted per RFC 7616")
    }

    @Test
    fun testAuthenticationInfoHeader() = testApplication {
        setupDigestAuth(algorithms = listOf(DigestAlgorithm.MD5))

        val nonce = "testnonce"
        val cnonce = "testcnonce"
        val nc = "00000001"
        val ha1 = computeHA1("user", "test", "pass", DigestAlgorithm.MD5)
        val credential = createCredential("test", "user", "/", nonce, "MD5", cnonce)
        val response = credential.expectedDigest(HttpMethod.Get, ha1).toHexString()

        val authResponse = client.get("/") {
            header(HttpHeaders.Authorization, buildAuthHeader("user", "test", nonce, "/", response, "MD5", nc, cnonce))
        }

        assertEquals(HttpStatusCode.OK, authResponse.status)
        val authInfo = authResponse.headers["Authentication-Info"]!!
        assertTrue(authInfo.contains("rspauth="))
        assertTrue(authInfo.contains("nextnonce="))
        assertTrue(authInfo.contains("qop=auth"))
        assertTrue(authInfo.contains("nc=$nc"))
        assertTrue(authInfo.contains("cnonce=\"$cnonce\""))

        // Verify rspauth value
        val ha2ForRspauth = digest(DigestAlgorithm.MD5, ":/", Charsets.ISO_8859_1).toHexString()
        val expectedRspauth =
            digest(
                DigestAlgorithm.MD5,
                "${ha1.toHexString()}:$nonce:$nc:$cnonce:auth:$ha2ForRspauth",
                Charsets.ISO_8859_1
            ).toHexString()
        assertTrue(authInfo.contains("rspauth=\"$expectedRspauth\""))
    }

    @Test
    fun testAuthenticationInfoWithSessionAlgorithm() = testApplication {
        setupDigestAuth(algorithms = listOf(DigestAlgorithm.MD5_SESS))

        val nonce = "sessnonce"
        val cnonce = "sesscnonce"
        val nc = "00000001"
        val baseHa1 = computeHA1("user", "test", "pass", DigestAlgorithm.MD5)
        val digester = MessageDigest.getInstance("MD5")

        fun md5(data: String) = digester.apply {
            reset()
            update(data.toByteArray(Charsets.ISO_8859_1))
        }.digest()

        val sessionHa1 = md5("${baseHa1.toHexString()}:$nonce:$cnonce")
        val ha2 = md5("GET:/")
        val response = md5("${sessionHa1.toHexString()}:$nonce:$nc:$cnonce:auth:${ha2.toHexString()}").toHexString()

        val authResponse = client.get("/") {
            header(
                HttpHeaders.Authorization,
                buildAuthHeader("user", "test", nonce, "/", response, "MD5-sess", nc, cnonce)
            )
        }

        assertEquals(HttpStatusCode.OK, authResponse.status)
        val authInfo = authResponse.headers["Authentication-Info"]!!
        assertTrue(authInfo.contains("rspauth="))

        val expectedRspauth =
            md5("${sessionHa1.toHexString()}:$nonce:$nc:$cnonce:auth:${md5(":/").toHexString()}").toHexString()
        assertTrue(authInfo.contains("rspauth=\"$expectedRspauth\""))
    }

    @Test
    fun `server sends one WWW-Authenticate header per algorithm`() = testApplication {
        setupDigestAuth(algorithms = listOf(DigestAlgorithm.SHA_512_256, DigestAlgorithm.MD5))

        val response = client.get("/")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val headers = assertNotNull(response.headers.getAll(HttpHeaders.WWWAuthenticate))
        assertEquals(2, headers.size)
    }

    @Test
    fun `server accepts lowercase charset parameter in Authorization header`() = testApplication {
        setupDigestAuth(algorithms = listOf(DigestAlgorithm.MD5))

        val challenge = client.get("/")
        assertEquals(HttpStatusCode.Unauthorized, challenge.status)
        val nonce = Regex("""nonce="([^"]+)"""").find(challenge.headers[HttpHeaders.WWWAuthenticate]!!)!!.groupValues[1]

        val ha1 = computeHA1("user", "test", "pass", DigestAlgorithm.MD5)
        val credential = createCredential("test", "user", "/", nonce, "MD5", "testcnonce")
        val response = credential.expectedDigest(HttpMethod.Get, ha1).toHexString()

        val authResponse = client.get("/") {
            val authorization = buildAuthHeader("user", "test", nonce, "/", response, "MD5", "00000001", "testcnonce") +
                ", charset=utf-8"
            header(HttpHeaders.Authorization, authorization)
        }
        assertEquals(HttpStatusCode.OK, authResponse.status)
    }

    @Test
    fun testCharsetUTF8InChallenge() = testApplication {
        setupDigestAuth()

        val response = client.get("/")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(response.headers[HttpHeaders.WWWAuthenticate]!!.contains("charset=UTF-8"))
    }

    @Test
    fun testStrictMode() {
        val config = DigestAuthenticationProvider.Config(name = "digest-auth", description = null).apply {
            strictRfc7616Mode()
        }
        assertEquals(1, config.algorithms.size)
        assertContains(config.algorithms, DigestAlgorithm.SHA_512_256)
        assertEquals(config.charset, Charsets.UTF_8)
    }

    @Test
    fun testDigestAlgorithmEnum() {
        // Parsing
        assertEquals(DigestAlgorithm.MD5, DigestAlgorithm.from("MD5"))
        assertEquals(DigestAlgorithm.MD5_SESS, DigestAlgorithm.from("MD5-sess"))
        assertEquals(DigestAlgorithm.SHA_256, DigestAlgorithm.from("SHA-256"))
        assertEquals(DigestAlgorithm.SHA_256_SESS, DigestAlgorithm.from("SHA-256-sess"))
        assertEquals(DigestAlgorithm.SHA_512_256, DigestAlgorithm.from("SHA-512-256"))
        assertEquals(DigestAlgorithm.SHA_512_256_SESS, DigestAlgorithm.from("SHA-512-256-sess"))
        assertNull(DigestAlgorithm.from("unknown"))

        // Properties
        assertTrue(DigestAlgorithm.MD5_SESS.isSession)
        assertTrue(DigestAlgorithm.SHA_256_SESS.isSession)
        assertFalse(DigestAlgorithm.MD5.isSession)
        assertFalse(DigestAlgorithm.SHA_256.isSession)
        assertEquals("MD5", DigestAlgorithm.MD5.hashName)
        assertEquals("MD5", DigestAlgorithm.MD5_SESS.hashName)
        assertEquals("SHA-256", DigestAlgorithm.SHA_256.hashName)
        assertEquals("SHA-512/256", DigestAlgorithm.SHA_512_256.hashName)
    }

    @Test
    fun testDigestQopEnum() {
        assertEquals(DigestQop.AUTH, DigestQop.from("auth"))
        assertEquals(DigestQop.AUTH_INT, DigestQop.from("auth-int"))
        assertNull(DigestQop.from("unknown"))
    }

    @Test
    fun testCredentialComputeHA1() {
        val baseDigest = computeHA1("user", "realm", "pass", DigestAlgorithm.MD5)

        // Non-session: returns base digest unchanged
        val credential = createCredential("realm", "user", "/", "nonce", "MD5", "cnonce")
        assertContentEquals(baseDigest, credential.computeHA1(baseDigest))

        // Session: returns H(baseDigest:nonce:cnonce)
        val credentialSess = createCredential("realm", "user", "/", "nonce", "MD5-sess", "cnonce")
        val digester = MessageDigest.getInstance("MD5")
        digester.update("${baseDigest.toHexString()}:nonce:cnonce".toByteArray(Charsets.ISO_8859_1))
        assertContentEquals(digester.digest(), credentialSess.computeHA1(baseDigest))
    }

    @Test
    fun testBuildAuthenticationInfoHeader() {
        val ha1 = computeHA1("user", "realm", "pass", DigestAlgorithm.MD5)
        val credential = createCredential("realm", "user", "/path", "nonce", "MD5", "cnonce")
        val authInfo = credential.buildAuthenticationInfoHeader(ha1, "nextnonce", null)

        assertTrue(authInfo.contains("rspauth=\""))
        assertTrue(authInfo.contains("qop=auth"))
        assertTrue(authInfo.contains("nc=00000001"))
        assertTrue(authInfo.contains("cnonce=\"cnonce\""))
        assertTrue(authInfo.contains("nextnonce=\"nextnonce\""))

        val ha2 = digest(DigestAlgorithm.MD5, ":/path", Charsets.ISO_8859_1).toHexString()
        val rspauthInput = "${ha1.toHexString()}:nonce:00000001:cnonce:auth:$ha2"
        val expectedRspauth = digest(DigestAlgorithm.MD5, rspauthInput, Charsets.ISO_8859_1).toHexString()
        assertTrue(authInfo.contains("rspauth=\"$expectedRspauth\""))
    }

    @Test
    fun testIntegrationSHA256() = testApplication {
        val realm = "http-auth@example.org"
        setupDigestAuth(
            realm = realm,
            algorithms = listOf(DigestAlgorithm.SHA_256, DigestAlgorithm.MD5),
            users = mapOf("Mufasa" to "CircleOfLife")
        )

        val response = client.get("/") {
            header(
                HttpHeaders.Authorization,
                "Digest username=\"Mufasa\", realm=\"$realm\", " +
                    "nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\", uri=\"/\", " +
                    "response=\"4ca7fe3a9a741248f4c17e5c36560060f4f36077a7d6a815912661679ddcc67d\", " +
                    "algorithm=SHA-256, qop=auth, nc=00000001, cnonce=\"0a4f113b\""
            )
        }

        assertEquals(HttpStatusCode.OK, response.status)
    }

    private val completeParameters = mapOf(
        "username" to "\"user\"",
        "realm" to "\"test\"",
        "nonce" to "\"testnonce\"",
        "uri" to "\"/\"",
        "response" to "\"00\"",
        "algorithm" to "SHA-256",
        "qop" to "auth",
        "nc" to "00000001",
        "cnonce" to "\"testcnonce\"",
    )

    private fun digestHeader(parameters: Map<String, String>): String =
        parameters.entries.joinToString(prefix = "Digest ") { (name, value) -> "$name=$value" }

    @Test
    fun `malformed Digest header is rejected with a challenge`() = testApplication {
        setupDigestAuth()
        routing {
            authenticate(optional = true) {
                get("/optional") { call.respondText("OK") }
            }
        }

        val requiredParameters = listOf("nc", "cnonce", "username", "realm", "nonce", "uri", "response")
        val incompleteHeaders = requiredParameters.map { digestHeader(completeParameters - it) }
        val invalidHeaders = listOf(
            digestHeader(completeParameters + ("algorithm" to "UNKNOWN")),
            digestHeader(completeParameters + ("charset" to "ISO-8859-1")),
            digestHeader(completeParameters + ("username*" to "UTF-8''%zz")),
            "Digest dG9rZW4=",
        )

        for (authorization in incompleteHeaders + invalidHeaders) {
            for (path in listOf("/", "/optional")) {
                val response = client.get(path) { header(HttpHeaders.Authorization, authorization) }
                assertEquals(HttpStatusCode.Unauthorized, response.status, "$authorization at $path")
                assertNotNull(response.headers[HttpHeaders.WWWAuthenticate], "$authorization at $path")
            }
        }
    }

    @Test
    fun `request without qop is authenticated without nc and cnonce`() = testApplication {
        setupDigestAuth()

        val ha1 = computeHA1("user", "test", "pass", DigestAlgorithm.SHA_256).toHexString()
        val ha2 = digest(DigestAlgorithm.SHA_256, "GET:/").toHexString()
        val digestResponse = digest(DigestAlgorithm.SHA_256, "$ha1:testnonce:$ha2").toHexString()
        val parameters = completeParameters - "qop" - "nc" - "cnonce" + ("response" to "\"$digestResponse\"")

        val response = client.get("/") { header(HttpHeaders.Authorization, digestHeader(parameters)) }

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `encoded username parameter is decoded`() = testApplication {
        val userName = "Jäsøn Doe"
        setupDigestAuth(users = mapOf(userName to "pass"))

        val ha1 = computeHA1(userName, "test", "pass", DigestAlgorithm.SHA_256)
        val credential = createCredential("test", userName, "/", "testnonce", "SHA-256", "testcnonce")
        val digestResponse = credential.expectedDigest(HttpMethod.Get, ha1).toHexString()
        val encodedUserName = "username*" to "UTF-8''J%C3%A4s%C3%B8n%20Doe"
        val parameters = completeParameters - "username" + encodedUserName + ("response" to "\"$digestResponse\"")

        val response = client.get("/") { header(HttpHeaders.Authorization, digestHeader(parameters)) }

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `credential without data required by qop cannot be verified`() = runTest {
        val userDigest = computeHA1("user", "test", "pass", DigestAlgorithm.SHA_256)
        val credential = createCredential("test", "user", "/", "testnonce", "SHA-256", "testcnonce")
        val incompleteCredentials = listOf(
            credential.copy(nonceCount = null),
            credential.copy(cnonce = null),
            credential.copy(qop = "auth-int"),
        )

        for (incomplete in incompleteCredentials) {
            assertFalse(incomplete.verifier(HttpMethod.Get) { _, _ -> userDigest })
            assertFailsWith<IllegalArgumentException> { incomplete.expectedDigest(HttpMethod.Get, userDigest) }
        }
    }

    @Test
    fun `verifier accepts session algorithm credential`() = runTest {
        val userDigest = computeHA1("user", "test", "pass", DigestAlgorithm.SHA_256)
        val credential = createCredential("test", "user", "/", "testnonce", "SHA-256-sess", "testcnonce")
        val digestResponse = credential.expectedDigest(HttpMethod.Get, userDigest).toHexString()

        assertTrue(credential.copy(response = digestResponse).verifier(HttpMethod.Get) { _, _ -> userDigest })
    }

    private suspend fun ApplicationTestBuilder.postWithBodyIntegrity(): HttpStatusCode {
        val ha1 = computeHA1("user", "test", "pass", DigestAlgorithm.SHA_256)
        val bodyHash = digest(DigestAlgorithm.SHA_256, "body")
        val credential =
            createCredential("test", "user", "/api/data", "testnonce", "SHA-256", "testcnonce", qop = "auth-int")
        val digestResponse = credential.expectedDigest(HttpMethod.Post, ha1, bodyHash).toHexString()
        val authorization = buildAuthHeader(
            "user", "test", "testnonce", "/api/data", digestResponse, "SHA-256", "00000001", "testcnonce", "auth-int"
        )
        val response = client.post("/api/data") {
            header(HttpHeaders.Authorization, authorization)
            setBody("body")
        }
        return response.status
    }

    @Test
    fun `failure to receive the body is not hidden by auth-int verification`() = testApplication {
        setupDigestAuth(qop = listOf(DigestQop.AUTH_INT))
        application {
            receivePipeline.intercept(ApplicationReceivePipeline.Before) { throw PayloadTooLargeException(1) }
        }

        assertEquals(HttpStatusCode.PayloadTooLarge, postWithBodyIntegrity())
    }

    @Test
    fun `several digest providers verify the same body with auth-int`() = testApplication {
        val passwords = mapOf("first" to "other", "second" to "pass")
        install(Authentication) {
            for ((providerName, password) in passwords) {
                digest(providerName) {
                    realm = "test"
                    algorithms = listOf(DigestAlgorithm.SHA_256)
                    supportedQop = listOf(DigestQop.AUTH_INT)
                    digestProvider { userName, realm, algorithm -> computeHA1(userName, realm, password, algorithm) }
                }
            }
        }
        routing {
            authenticate("first", "second") {
                post("/api/data") { call.respondText("OK") }
            }
        }

        assertEquals(HttpStatusCode.OK, postWithBodyIntegrity())
    }
}
