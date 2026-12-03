/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.server.application.*
import io.ktor.server.auth.saml.*
import io.ktor.server.sessions.*
import io.ktor.util.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.security.MessageDigest
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Remembers which application sessions belong to which identity provider session, so a logout started at
 * the identity provider can end them without the session cookie: the request may arrive from another browser,
 * or as a cross-site `POST`, which browsers send without `SameSite=Lax` cookies.
 *
 * The entries of a user are kept in the session [storage], under a key derived from the NameID.
 * They are read, changed, and written back, so two logins of one user that reach different application
 * instances at the same moment can lose one entry; that session then ends only by its own expiry.
 */
internal class SamlSessionIndex(
    private val providerName: String,
    private val storage: SessionStorage,
    private val clock: Clock = Clock.System,
) {
    private val mutex = Mutex()

    suspend fun add(credential: SamlCredential, sessionId: String): Unit = mutex.withLock {
        val key = keyOf(credential.nameId)
        val now = clock.now()
        val current = read(key).filter { it.expiresAt == null || it.expiresAt > now }
        val entry = Entry(sessionId, credential.sessionIndex, credential.sessionExpiresAt)
        write(key, (current + entry).takeLast(MAX_SESSIONS_PER_USER))
    }

    /**
     * Ends the sessions of [nameId] that belong to one of [sessionIndexes], or all its sessions when the list
     * is empty, as a LogoutRequest without `SessionIndex` asks for.
     *
     * @return the number of sessions that were ended.
     */
    suspend fun endSessions(nameId: String, sessionIndexes: List<String>): Int =
        remove(nameId, sessionIndexes, endSessions = true)

    /** Forgets the entries of a session that the application has ended itself. */
    suspend fun forget(nameId: String, sessionIndex: String) {
        remove(nameId, listOf(sessionIndex), endSessions = false)
    }

    private suspend fun remove(
        nameId: String,
        sessionIndexes: List<String>,
        endSessions: Boolean,
    ): Int = mutex.withLock {
        val key = keyOf(nameId)
        val (removed, kept) = read(key).partition { entry ->
            sessionIndexes.isEmpty() || entry.sessionIndex == null || entry.sessionIndex in sessionIndexes
        }
        if (removed.isEmpty()) return@withLock 0
        if (endSessions) removed.forEach { invalidate(it.sessionId) }
        if (kept.isEmpty()) invalidate(key) else write(key, kept)
        removed.size
    }

    private suspend fun write(key: String, entries: List<Entry>) {
        storage.write(key, SamlSessionFormat.encodeToString(ListSerializer, entries))
    }

    private suspend fun read(key: String): List<Entry> = try {
        SamlSessionFormat.decodeFromString(ListSerializer, storage.read(key))
    } catch (_: NoSuchElementException) {
        emptyList()
    } catch (_: SerializationException) {
        emptyList()
    }

    private suspend fun invalidate(id: String) {
        try {
            storage.invalidate(id)
        } catch (_: NoSuchElementException) {
            // Already gone
        }
    }

    /** A key that every [SessionStorage] accepts as a session ID and that does not reveal the NameID. */
    private fun keyOf(nameId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$providerName\n$nameId".toByteArray())
        return "saml" + digest.toHexString()
    }

    @Serializable
    private class Entry(val sessionId: String, val sessionIndex: String?, val expiresAt: Instant?)

    private companion object {
        const val MAX_SESSIONS_PER_USER = 50
        val ListSerializer = kotlinx.serialization.builtins.ListSerializer(Entry.serializer())
    }
}

private val NewSessionIdKey = AttributeKey<String>("SamlNewSessionId")

/**
 * Ends the session that this browser had before the login and chooses the ID of the next one,
 * so a session ID that was known before the login is not kept, and the new ID can be put in the [SamlSessionIndex].
 */
internal suspend fun ApplicationCall.startNewSession(sessionName: String): String {
    val provider = application.attributes.getOrNull(SessionProvidersKey)?.firstOrNull { it.name == sessionName }
    val tracker = provider?.tracker as? SessionTrackerById
    if (tracker != null) {
        // Sessions are loaded on first access; without it, the tracker does not know the ID to discard.
        sessions.get(sessionName)
        tracker.clear(this)
    }
    return generateSessionId().also { attributes.put(NewSessionIdKey, it) }
}

/** The session ID chosen by [startNewSession], or a new one when the session is set by other code. */
internal fun ApplicationCall.newSessionId(): String = attributes.getOrNull(NewSessionIdKey) ?: generateSessionId()
