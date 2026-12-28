/*
 * Copyright 2014-2020 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.testing.suites

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.junit.*
import io.ktor.network.tls.*
import io.ktor.network.tls.certificates.*
import io.ktor.server.engine.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.*
import kotlinx.coroutines.debug.junit5.*
import org.junit.jupiter.api.extension.*
import kotlin.test.*
import kotlin.test.Test

/**
 * This tests uses a CA, which creates server and client certificates.
 */
@ExtendWith(RetrySupport::class)
abstract class ClientCertTestSuite<Engine : ApplicationEngine, Configuration : ApplicationEngine.Configuration>(
    val engine: ApplicationEngineFactory<Engine, Configuration>
) {
    open fun sslConnectorBuilder(): EngineSSLConnectorBuilder = EngineSSLConnectorBuilder(
        keyAlias = "mykey",
        keyStore = ca.generateCertificate(
            keyType = KeyType.Server,
            algorithm = TEST_CERTIFICATE_ALGORITHM,
            keySizeInBits = TEST_CERTIFICATE_KEY_SIZE
        ),
        keyStorePassword = { "changeit".toCharArray() },
        privateKeyPassword = { "changeit".toCharArray() },
    ).apply {
        trustStore = ca.trustStore()
        port = 0
    }

    companion object {
        // Avoid SHA-1 and 1024-bit keys, which are rejected by current JDK TLS security policies.
        private const val TEST_CERTIFICATE_ALGORITHM = "SHA256withRSA"
        private const val TEST_CERTIFICATE_KEY_SIZE = 2048

        val ca = generateCertificate(
            keyType = KeyType.CA,
            algorithm = TEST_CERTIFICATE_ALGORITHM,
            keySizeInBits = TEST_CERTIFICATE_KEY_SIZE
        )
    }

    @RetryableTest(2)
    @CoroutinesTimeout(60 * 1000, cancelOnTimeout = true)
    @Test
    open fun `Server requesting Client Certificate from CIO Client`() {
        val clientKeys = ca.generateCertificate(
            keyType = KeyType.Client,
            algorithm = TEST_CERTIFICATE_ALGORITHM,
            keySizeInBits = TEST_CERTIFICATE_KEY_SIZE
        )

        val client = HttpClient(CIO) {
            engine {
                https {
                    trustManager = ca.trustStore().trustManagers.first()
                    addKeyStore(clientKeys, "changeit".toCharArray() as CharArray?)
                }
            }
        }

        runBlocking {
            launch {
                val server = embeddedServer(factory = engine, connectors = arrayOf(sslConnectorBuilder())) {
                    routing {
                        get {
                            call.respondText { "Hello World" }
                        }
                    }
                }
                server.start(wait = false)

                val port = server.engine.resolvedConnectors().first().port

                assertEquals("Hello World", client.get("https://localhost:$port").body())
                server.stop(50, 1000)
            }
        }
    }
}
