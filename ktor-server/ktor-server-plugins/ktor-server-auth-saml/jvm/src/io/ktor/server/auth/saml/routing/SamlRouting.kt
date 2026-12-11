/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.saml.*
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

internal fun Application.configureSamlRoutes(provider: SamlIdentityProvider) {
    val context = provider.context
    val login = provider.loginHandler
    val logout = provider.logoutHandler
    val session = provider.sessionScheme

    routing {
        session?.let { install(it) }

        get(context.loginPath) { login.startLogin() }

        post(context.assertionConsumerServicePath) { login.handleAssertionConsumerService() }

        context.metadataPath?.let { path ->
            get(path) {
                val text = context.serviceProvider.metadataXml(call)
                call.respondText(text, ContentType.Application.Xml)
            }
        }

        if (logout != null && session != null) {
            val singleLogoutPath = checkNotNull(context.singleLogoutPath)
            get(singleLogoutPath) { logout.handleSingleLogout() }
            post(singleLogoutPath) { logout.handleSingleLogout() }

            authenticateWith(session) {
                post(checkNotNull(context.logoutPath)) {
                    logout.startLogout(call.session)
                }
            }
        }
    }
}

/**
 * Responds with this message: a redirect with [redirectStatus], or the page produced by [postHandler].
 */
internal suspend fun RoutingContext.send(
    message: SamlOutboundMessage,
    postHandler: SamlPostBindingHandler,
    redirectStatus: HttpStatusCode = HttpStatusCode.Found,
) {
    when (message) {
        is SamlOutboundMessage.Redirect -> {
            call.response.headers.append(HttpHeaders.Location, message.redirectUrl)
            call.respond(redirectStatus)
        }

        is SamlOutboundMessage.Post -> postHandler(message.message)
    }
}

internal fun SamlServiceProviderMetadata.metadataXml(call: ApplicationCall): String {
    val assertionConsumerServiceUrl = assertionConsumerService.url(call)
    val singleLogoutUrl = if (singleLogout != null) singleLogoutService.url(call) else null
    return toXml(assertionConsumerServiceUrl, singleLogoutUrl)
}
