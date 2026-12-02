/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.cio

import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.config.*
import io.ktor.server.engine.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.runBlocking
import java.net.Socket
import kotlin.test.*

private const val MISSING_HOST_REQUEST = "GET / HTTP/1.1\r\nConnection: close\r\n\r\n"

class StrictHostHeaderConfigTest {

    @Test
    fun testStrictHostHeaderIsEnabledByDefault() = runBlocking {
        assertStatus(configValue = null, request = MISSING_HOST_REQUEST, expectedStatus = 400)
    }

    @Test
    fun testStrictHostHeaderCanBeDisabled() = runBlocking {
        assertStatus(configValue = "false", request = MISSING_HOST_REQUEST, expectedStatus = 200)
    }

    @Test
    fun testEmptyHostHeaderIsRejectedForOptionsAsterisk() = runBlocking {
        assertStatus(
            configValue = null,
            request = "OPTIONS * HTTP/1.1\r\nHost:\r\nConnection: close\r\n\r\n",
            expectedStatus = 400
        )
    }

    @Test
    fun testDuplicateHostHeaderIsRejectedWhenStrictValidationIsDisabled() = runBlocking {
        assertStatus(
            configValue = "false",
            request = "GET / HTTP/1.1\r\nHost: first\r\nHost: second\r\nConnection: close\r\n\r\n",
            expectedStatus = 400
        )
    }

    private suspend fun assertStatus(configValue: String?, request: String, expectedStatus: Int) {
        val environment = applicationEnvironment {
            if (configValue != null) {
                config = MapApplicationConfig("ktor.deployment.strictHostHeader" to configValue)
            }
        }

        val server = embeddedServer(
            CIO,
            environment = environment,
            configure = {
                connector { port = 0 }
                shutdownGracePeriod = 100
                shutdownTimeout = 100
            }
        ) {
            routing {
                get("/") {
                    call.respondText("Hello, world!")
                }
            }
        }

        try {
            server.start(wait = false)
            val port = server.engine.resolvedConnectors().first().port
            val status = requestStatus(port, request)
            assertEquals(expectedStatus, status)
        } finally {
            server.stop(100L, 500L)
        }
    }

    private fun requestStatus(port: Int, request: String): Int? {
        Socket("127.0.0.1", port).use { socket ->
            socket.getOutputStream().apply {
                write(request.toByteArray())
                flush()
            }

            return socket.getInputStream().bufferedReader()
                .readLine()
                ?.trim()
                ?.split(' ')
                ?.getOrNull(1)
                ?.toIntOrNull()
        }
    }
}
