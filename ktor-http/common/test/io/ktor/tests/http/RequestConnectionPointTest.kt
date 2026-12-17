/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.http

import io.ktor.http.*
import kotlin.test.Test
import kotlin.test.assertEquals

class RequestConnectionPointTest {
    @Suppress("DEPRECATION_ERROR")
    @Test
    fun deprecatedHostAndPortDefaultToServerValues() {
        val point = object : RequestConnectionPoint {
            override val scheme: String = "https"
            override val version: String = "HTTP/1.1"
            override val localPort: Int = 8080
            override val serverPort: Int = 443
            override val localHost: String = "localhost"
            override val serverHost: String = "example.com"
            override val localAddress: String = "127.0.0.1"
            override val uri: String = "/"
            override val method: HttpMethod = HttpMethod.Get
            override val remoteHost: String = "client.example.com"
            override val remotePort: Int = 12345
            override val remoteAddress: String = "192.0.2.1"
        }

        assertEquals("example.com", point.host)
        assertEquals(443, point.port)
    }
}
