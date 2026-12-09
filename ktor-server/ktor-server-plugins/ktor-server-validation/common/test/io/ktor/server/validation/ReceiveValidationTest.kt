/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.validation

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlin.test.*

class ReceiveValidationTest {
    private val nonBlank = validator<String> { ensure(it.isNotBlank(), at = "body") { "must not be blank" } }
    private val length = validator<String, Int> { value ->
        ensure(value.isNotBlank(), at = "body") { "must not be blank" }
        build { value.length }
    }

    @Test
    fun `receive returns the checked value`() = testApplication {
        routing {
            post("/") {
                call.respondText(call.receive(length).toString())
            }
        }

        assertEquals("3", client.post("/") { setBody("abc") }.bodyAsText())
    }

    @Test
    fun `invalid body is answered with 400 by default`() = testApplication {
        routing {
            post("/") {
                call.respondText(call.receive(nonBlank))
            }
        }

        val response = client.post("/") { setBody(" ") }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }
}
