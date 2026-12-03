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
import org.slf4j.Logger

/**
 * Registers the routes of [provider] at the routing root: login, assertion consumer service, metadata,
 * and, when logout is enabled, logout and Single Logout.
 */
internal fun Application.configureSamlRoutes(provider: SamlIdentityProvider) {
    val context = provider.context
    val login = provider.loginHandler
    val logout = provider.logoutHandler
    val session = provider.sessionScheme

    routing {
        session?.let { install(it) }

        get(context.loginPath) {
            login.startLogin()
        }

        post(context.assertionConsumerServicePath) {
            when (val outcome = login.processAssertionConsumerService()) {
                is SamlAcsOutcome.Success -> {
                    if (session != null) {
                        val sessionId = call.startNewSession(session.name)
                        session.setSession(outcome.credential)
                        provider.sessionIndex?.add(outcome.credential, sessionId)
                    }
                    val onAuthenticated = context.config.onAuthenticated
                    if (onAuthenticated != null) {
                        onAuthenticated(outcome.credential)
                    } else {
                        call.respondRedirect(login.defaultRedirectTarget(outcome.relayState))
                    }
                }

                SamlAcsOutcome.Missing -> login.fail(AuthenticationFailedCause.NoCredentials)

                is SamlAcsOutcome.Rejected -> login.fail(outcome.cause)
            }
        }

        context.metadataPath?.let { path ->
            get(path) {
                call.respondText(context.serviceProvider.toXml(), ContentType.Application.Xml)
            }
        }

        if (logout != null && session != null) {
            val singleLogoutPath = checkNotNull(context.singleLogoutPath)
            get(singleLogoutPath) { logout.handleSingleLogout() }
            post(singleLogoutPath) { logout.handleSingleLogout() }

            authenticateWith(session) {
                post(checkNotNull(context.logoutPath)) {
                    val credential = call.session
                    call.clearSession()
                    logout.startLogout(credential)
                }
            }
        }
    }
}

/**
 * Validates a route path: it must start with `/` and must not include a query or a fragment.
 */
internal fun samlRoutePath(path: String): String {
    require(path.startsWith("/") && '?' !in path && '#' !in path) {
        "SAML route path must start with '/' and must not include a query or a fragment, but was $path"
    }
    return path
}

/**
 * Logs a rejected message in one line. The stack trace is logged at debug level only, because anyone can send
 * invalid messages to these endpoints.
 */
internal fun Logger.warnRejected(what: String, cause: SamlValidationException, hint: String = "") {
    warn("$what rejected: ${cause.message}$hint")
    debug("$what rejected", cause)
}
