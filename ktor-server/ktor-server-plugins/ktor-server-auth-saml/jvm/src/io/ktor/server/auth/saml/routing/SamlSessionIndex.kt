/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml.routing

import io.ktor.server.auth.saml.*
import io.ktor.server.sessions.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import java.security.MessageDigest
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Maps users to their application sessions, so the identity provider can end them with a logout request
 * that has no session cookie: it may come from another browser or as a cross-site `POST`.
 */
internal class SamlSessionIndex(
    private val providerName: String,
    private val storage: SessionStorage,
    private val maxSessionsPerUser: Int,
    private val clock: Clock = Clock.System,
) {
    private val mutex = Mutex()
    private val logger = samlProviderLogger(providerName)

    suspend fun add(credential: SamlCredential, sessionId: String): Unit = mutex.withLock {
        val key = keyOf(credential.nameId)
        val now = clock.now()
        val current = read(key).filter { it.expiresAt == null || it.expiresAt > now }
        val entry = Entry(
            sessionId = sessionId,
            sessionIndex = credential.sessionIndex,
            expiresAt = credential.sessionExpiresAt,
        )
        val entries = current + entry
        val evictedCount = (entries.size - maxSessionsPerUser).coerceAtLeast(0)
        entries.take(evictedCount).forEach { invalidate(it.sessionId) }
        write(key, entries.drop(evictedCount))
    }

    /**
     * Ends the sessions of [nameId] that belong to one of [sessionIndexes], or all its sessions when the list
     * is empty, as a LogoutRequest without `SessionIndex` asks for.
     *
     * @return the number of sessions that were ended.
     */
    suspend fun endSessions(nameId: String, sessionIndexes: List<String>): Int = mutex.withLock {
        val key = keyOf(nameId)
        val (removed, kept) = read(key).partition { entry ->
            sessionIndexes.isEmpty() || entry.sessionIndex == null || entry.sessionIndex in sessionIndexes
        }
        if (removed.isEmpty()) return@withLock 0
        removed.forEach { invalidate(it.sessionId) }
        save(key, kept)
        removed.size
    }

    /** Forgets the entry of the session [sessionId], which the application has ended itself. */
    suspend fun forget(nameId: String, sessionId: String): Unit = mutex.withLock {
        val key = keyOf(nameId)
        val entries = read(key)
        val kept = entries.filter { it.sessionId != sessionId }
        if (kept.size != entries.size) save(key, kept)
    }

    private suspend fun save(key: String, entries: List<Entry>) {
        if (entries.isEmpty()) invalidate(key) else write(key, entries)
    }

    private suspend fun write(key: String, entries: List<Entry>) {
        storage.write(key, SamlSessionFormat.encodeToString(listSerializer, entries))
    }

    private suspend fun read(key: String): List<Entry> = try {
        SamlSessionFormat.decodeFromString(listSerializer, storage.read(key))
    } catch (_: NoSuchElementException) {
        emptyList()
    } catch (cause: SerializationException) {
        logger.debug("The SAML session index entry of a user cannot be read and is discarded", cause)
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
        val input = "$providerName\n$nameId".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(input)
        return "saml" + digest.toHexString()
    }

    @Serializable
    private class Entry(val sessionId: String, val sessionIndex: String?, val expiresAt: Instant?)

    private companion object {
        val listSerializer = ListSerializer(Entry.serializer())
    }
}
