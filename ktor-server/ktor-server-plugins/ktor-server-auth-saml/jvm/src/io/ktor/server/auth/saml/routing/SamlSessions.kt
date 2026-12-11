/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.server.application.*
import io.ktor.server.auth.saml.*
import io.ktor.server.auth.saml.protocol.*
import io.ktor.server.sessions.*
import io.ktor.util.*

/**
 * Owns the login session of one identity provider: it is started after a login, ended by the logout of
 * the application, and ended by a logout that the identity provider starts.
 */
internal class SamlSessions(private val name: String, private val index: SamlSessionIndex?) {

    /**
     * Ends the session that this browser had before the login and starts the session of [credential],
     * so a session ID that was known before the login is not kept.
     */
    suspend fun start(call: ApplicationCall, credential: SamlCredential) {
        val provider = call.sessionProvider(name)
        val tracker = provider?.tracker as? SessionTrackerById
        if (tracker != null) {
            val previous = call.sessions.get(name) as? SamlCredential // Sessions are loaded on first access
            val previousId = provider.transport.receive(call)
            if (previous != null && previousId != null) {
                index?.forget(previous.nameId, previousId)
            }
            tracker.clear(call)
        }
        val sessionId = generateSessionId()
        call.attributes.put(NewSessionIdKey, sessionId)
        call.sessions.set(name, credential)
        index?.add(credential, sessionId)
    }

    /** Ends the session of [credential] when the application logs out. */
    suspend fun end(call: ApplicationCall, credential: SamlCredential) {
        val provider = call.sessionProvider(name)
        val sessionId = provider?.transport?.receive(call)
        if (sessionId != null) {
            index?.forget(credential.nameId, sessionId)
        }
        call.sessions.clear(name)
    }

    /**
     * Ends the sessions that the LogoutRequest of the identity provider names.
     */
    suspend fun endByIdentityProvider(call: ApplicationCall, request: LogoutRequestResult) {
        index?.endSessions(request.nameId, request.sessionIndexes)

        val current = call.sessions.get(name) as? SamlCredential ?: return
        val sameSession = request.sessionIndexes.isEmpty() ||
            current.sessionIndex == null ||
            current.sessionIndex in request.sessionIndexes
        if (current.nameId == request.nameId && sameSession) {
            call.sessions.clear(name)
        }
    }
}

private val NewSessionIdKey = AttributeKey<String>("SamlNewSessionId")

internal fun ApplicationCall.newSessionId(): String = attributes.getOrNull(NewSessionIdKey) ?: generateSessionId()

private fun ApplicationCall.sessionProvider(sessionName: String): SessionProvider<*>? =
    application.attributes.getOrNull(SessionProvidersKey)?.firstOrNull { it.name == sessionName }
