/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.client.*
import io.ktor.client.plugins.cookies.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration

/**
 * Shared setup of the SAML integration tests.
 *
 * The application is addressed over HTTPS: the state cookie is `Secure`, so a client returns it only then.
 */
internal object SamlTestApp {
    const val PROVIDER = "saml-auth"
    const val BASE_URL = "https://localhost"
    const val SP_ENTITY_ID = "https://sp.example.com"
    const val IDP_ENTITY_ID = "https://idp.example.com"
    const val IDP_SSO_URL = "https://idp.example.com/sso"
    const val IDP_SLO_URL = "https://idp.example.com/slo"

    const val LOGIN_URL = "$BASE_URL/saml/$PROVIDER/login"
    const val ACS_URL = "$BASE_URL/saml/$PROVIDER/acs"
    const val SLO_URL = "$BASE_URL/saml/$PROVIDER/slo"
    const val LOGOUT_URL = "$BASE_URL/saml/$PROVIDER/logout"
    const val METADATA_URL = "$BASE_URL/saml/$PROVIDER/metadata"
    const val PROTECTED_URL = "$BASE_URL/protected"

    val idpCredentials: SamlTestUtils.TestCredentials get() = SamlTestUtils.sharedIdpCredentials
    val spCredentials: SamlTestUtils.TestCredentials get() = SamlTestUtils.sharedSpCredentials

    val stateEncryptionKey: AuthenticationStateEncryptionKey by lazy {
        AuthenticationStateEncryptionKey.of(ByteArray(AuthenticationStateEncryptionKey.KEY_SIZE) { it.toByte() })
    }

    private val RequestIdRegex = Regex("ID=\"([^\"]+)\"")

    /** Extracts the ID of the request carried by a redirect to the IdP. */
    fun requestIdOf(redirectLocation: String): String {
        val samlRequest = assertNotNull(Url(redirectLocation).parameters["SAMLRequest"])
        return requestIdOfXml(samlRequest.decodeRedirectSamlMessage())
    }

    fun requestIdOfXml(xml: String): String = assertNotNull(RequestIdRegex.find(xml)).groupValues[1]

    fun encodedResponse(
        nameId: String = "user@example.com",
        inResponseTo: String? = null,
        sessionIndex: String = "_session123",
        sign: Boolean = true,
        signResponse: Boolean = false,
        audience: String = SP_ENTITY_ID,
        recipient: String = ACS_URL,
    ): String {
        val assertion = SamlTestUtils.createTestAssertion(
            nameId = nameId,
            issuerEntityId = IDP_ENTITY_ID,
            audienceEntityId = audience,
            recipientUrl = recipient,
            inResponseTo = inResponseTo,
            sessionIndex = sessionIndex,
        )
        if (sign) SamlTestUtils.signAssertion(assertion, idpCredentials.credential)
        val response = SamlTestUtils.createTestResponse(
            assertion = assertion,
            issuerEntityId = IDP_ENTITY_ID,
            inResponseTo = inResponseTo,
        )
        if (signResponse) SamlTestUtils.signResponse(response, idpCredentials.credential)
        return SamlTestUtils.encodeResponseToBase64(response)
    }
}

/**
 * Installs [Saml] with one provider that accepts IdP-initiated responses, so a test can log in by posting
 * a response. [configure] runs after the defaults and can override them.
 */
internal fun ApplicationTestBuilder.installSaml(
    name: String = SamlTestApp.PROVIDER,
    configure: SamlIdentityProviderConfig.() -> Unit = {},
) {
    application {
        val saml = install(Saml) { metadataRefreshInterval = Duration.ZERO }
        val provider = saml.identityProvider(name) {
            serviceProvider {
                entityId = SamlTestApp.SP_ENTITY_ID
                signingCredential = SamlKey(SamlTestApp.spCredentials.credential)
            }
            metadata(
                SamlIdentityProviderMetadata(
                    entityId = SamlTestApp.IDP_ENTITY_ID,
                    singleSignOnRedirectUrl = SamlTestApp.IDP_SSO_URL,
                    singleSignOnPostUrl = SamlTestApp.IDP_SSO_URL,
                    singleLogoutRedirectUrl = SamlTestApp.IDP_SLO_URL,
                    singleLogoutPostUrl = SamlTestApp.IDP_SLO_URL,
                    signingCredentials = listOf(SamlTestApp.idpCredentials.credential),
                )
            )
            stateEncryptionKey = SamlTestApp.stateEncryptionKey
            allowIdentityProviderInitiatedSingleSignOn = true
            requireDestination = false
            onAuthenticated { credential -> call.respondText("Callback, ${credential.nameId}") }
            configure()
        }
        val session = provider.sessionScheme ?: return@application
        routing {
            authenticateWith(session) {
                get("/protected") { call.respondText("Hello, ${call.principal.nameId}") }
            }
        }
    }
}

/** A client that keeps cookies like one browser and does not follow redirects. */
internal fun ApplicationTestBuilder.browser(): HttpClient = createClient {
    followRedirects = false
    install(HttpCookies)
}

internal suspend fun HttpClient.postSamlResponse(
    base64Response: String,
    relayState: String? = null,
    url: String = SamlTestApp.ACS_URL,
): HttpResponse = post(url) {
    contentType(ContentType.Application.FormUrlEncoded)
    setBody(
        buildString {
            append("SAMLResponse=").append(base64Response.encodeURLParameter())
            if (relayState != null) append("&RelayState=").append(relayState.encodeURLParameter())
        }
    )
}

/** Logs in by posting an IdP-initiated response. */
internal suspend fun HttpClient.logIn(nameId: String = "user@example.com", sessionIndex: String = "_session123") {
    val response = postSamlResponse(SamlTestApp.encodedResponse(nameId, sessionIndex = sessionIndex))
    assertEquals(HttpStatusCode.OK, response.status, "Login should succeed")
}
