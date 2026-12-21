/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.engine

import kotlin.test.*

class HostHeaderValidationTest {

    @Test
    fun testValidHostHeaders() {
        listOf(
            "example.com",
            "example.com:8080",
            "localhost",
            "127.0.0.1",
            "127.0.0.1:8080",
            "foo_bar",
            "foo%20bar",
            "[::1]",
            "[::1]:8080",
            "[::192.0.2.1]",
            "[::ffff:192.0.2.1]",
            "[::ffff:192.0.2.1]:8080",
            "[fe80::1%25eth0]",
            "[fe80::1%25eth0]:8080",
            "[::1%eth0]",
            "[v1.foo]",
            "[v1.a:b]"
        ).forEach { host ->
            assertTrue(isValidHostHeader(host), "Expected a valid Host header: $host")
        }
    }

    @Test
    fun testInvalidHostHeaders() {
        listOf(
            "",
            "example.com:",
            "example.com:abc",
            "example.com:0",
            "example.com:65536",
            ":8080",
            "example.com|evil",
            "foo%zz",
            "foo%2",
            "user@example.com",
            "example.com/path",
            "a,b",
            "[::1",
            "[::gg]",
            "[:::]",
            "[::1]extra",
            "[::1]:abc",
            "::1",
            "[1:2:3:4:5:6:7]",
            "[1:2:3:4:5:6:7:8:9]",
            "[1:2:3:4:5:6:7:8::]",
            "[::ffff:999.0.0.1]",
            "[192.0.2.1::]",
            "[1:2:3:4:5:192.0.2.1::]",
            "[::1%]",
            "[::1%25]",
            "[::1%25eth%zz]",
            "[::1%foo|bar]",
            "[%::1]",
            "[v.foo]",
            "[v1.]"
        ).forEach { host ->
            assertFalse(isValidHostHeader(host), "Expected an invalid Host header: $host")
        }
    }
}
