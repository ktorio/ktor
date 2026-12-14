/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.files

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AsyncFileBackendTest {
    @Test
    fun `parses supported backend names case insensitively`() {
        assertEquals(AsyncFileBackend.AUTO, AsyncFileBackend.parse(null))
        assertEquals(AsyncFileBackend.IO_URING, AsyncFileBackend.parse("io_uring"))
        assertEquals(AsyncFileBackend.EPOLL, AsyncFileBackend.parse("EPOLL"))
        assertEquals(AsyncFileBackend.KQUEUE, AsyncFileBackend.parse("kqueue"))
        assertEquals(AsyncFileBackend.NONE, AsyncFileBackend.parse("none"))
    }

    @Test
    fun `rejects unsupported backend names`() {
        assertFailsWith<IllegalArgumentException> { AsyncFileBackend.parse("unknown") }
    }
}
