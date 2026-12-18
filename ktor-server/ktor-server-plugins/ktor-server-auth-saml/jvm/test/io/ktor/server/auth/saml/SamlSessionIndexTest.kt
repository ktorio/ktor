/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.auth.saml

import io.ktor.server.auth.saml.routing.*
import io.ktor.server.sessions.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class SamlSessionIndexTest {
    private val storage = SessionStorageMemory()
    private val index = SamlSessionIndex("okta", storage, maxSessionsPerUser = 4)

    @Test
    fun `sessions of the named session index are ended`() = runTest {
        login("alice", sessionIndex = "idp-1", sessionId = "a1")
        login("alice", sessionIndex = "idp-2", sessionId = "a2")
        login("bob", sessionIndex = "idp-3", sessionId = "b1")

        assertEquals(1, index.endSessions("alice", listOf("idp-1")))

        assertFalse(exists("a1"))
        assertTrue(exists("a2"))
        assertTrue(exists("b1"))
        assertEquals(0, index.endSessions("alice", listOf("idp-1")), "The entry is removed with the session")
    }

    @Test
    fun `all sessions of the user are ended without a session index`() = runTest {
        login("alice", sessionIndex = "idp-1", sessionId = "a1")
        login("alice", sessionIndex = "idp-2", sessionId = "a2")

        assertEquals(2, index.endSessions("alice", emptyList()))

        assertFalse(exists("a1"))
        assertFalse(exists("a2"))
    }

    @Test
    fun `forgetting a session keeps the other sessions of the user indexed`() = runTest {
        login("alice", sessionIndex = "idp-1", sessionId = "a1")
        login("alice", sessionIndex = "idp-1", sessionId = "a2")
        login("alice", sessionIndex = null, sessionId = "a3")
        login("alice", sessionIndex = null, sessionId = "a4")

        index.forget("alice", "a1")
        index.forget("alice", "a3")

        assertTrue(exists("a1"))
        assertEquals(2, index.endSessions("alice", listOf("idp-1")))
        assertFalse(exists("a2"))
        assertFalse(exists("a4"))
        assertEquals(0, index.endSessions("alice", emptyList()))
    }

    @Test
    fun `sessions over the limit are ended starting with the oldest`() = runTest {
        for (i in 1..5) {
            login("alice", sessionIndex = "idp-$i", sessionId = "a$i")
        }

        assertFalse(exists("a1"))
        for (i in 2..5) {
            assertTrue(exists("a$i"))
        }
        assertEquals(4, index.endSessions("alice", emptyList()))
    }

    @Test
    fun `providers do not share entries`() = runTest {
        login("alice", sessionIndex = "idp-1", sessionId = "a1")

        assertEquals(0, SamlSessionIndex("azure", storage, maxSessionsPerUser = 4).endSessions("alice", emptyList()))
        assertTrue(exists("a1"))
    }

    private suspend fun login(nameId: String, sessionIndex: String?, sessionId: String) {
        storage.write(sessionId, "session of $nameId")
        val credential = SamlCredential(nameId, sessionIndex, issuer = null, attributes = emptyMap())
        index.add(credential, sessionId)
    }

    private suspend fun exists(sessionId: String): Boolean = try {
        storage.read(sessionId)
        true
    } catch (_: NoSuchElementException) {
        false
    }
}
