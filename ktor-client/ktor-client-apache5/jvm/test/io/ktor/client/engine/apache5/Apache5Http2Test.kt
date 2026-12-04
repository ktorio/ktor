/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.apache5

import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.test.base.*
import io.ktor.client.tests.*
import org.apache.hc.client5.http.config.TlsConfig
import org.apache.hc.core5.http2.HttpVersionPolicy
import kotlin.test.Test
import kotlin.test.assertEquals

class Apache5Http2Test : Http2Test<Apache5EngineConfig>(Apache5) {
    override fun Apache5EngineConfig.enableHttp2() {
        // Keep the Ktor-managed connection manager, so the engine timeouts are applied
        configureConnectionManager {
            // Apache leases an HTTP/2 connection to a single exchange unless multiplexing is enabled
            setMessageMultiplexing(true)
            setDefaultTlsConfig(
                TlsConfig.custom()
                    // Forcing HTTP/2 is required for h2c
                    .setVersionPolicy(HttpVersionPolicy.FORCE_HTTP_2)
                    .build()
            )
        }
    }

    @Test
    fun `plugin socket timeout larger than engine socket timeout is respected`() = testClient {
        configureClient {
            engine { socketTimeout = 500 }
            install(HttpTimeout) { socketTimeoutMillis = 5_000 }
        }

        test { client ->
            assertEquals("Text", client.get("/timeout/with-delay?delay=1500").bodyAsText())
        }
    }

    @Test
    fun `engine socket timeout applies without the plugin`() = testClient {
        configureClient {
            engine { socketTimeout = 500 }
        }

        test { client ->
            assertSocketTimeout {
                client.get("/timeout/with-delay?delay=2000").bodyAsText()
            }
        }
    }
}
