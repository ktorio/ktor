/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.jvm.javaio

import io.ktor.utils.io.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CopyToOutputStreamTest {

    @Test
    fun `copies the whole channel without a limit`() = runTest {
        val data = ByteArray(100) { it.toByte() }
        val out = ByteArrayOutputStream()

        val copied = ByteReadChannel(data).copyTo(out)

        assertEquals(100, copied)
        assertContentEquals(data, out.toByteArray())
    }

    @Test
    fun `copies only up to the limit`() = runTest {
        val data = ByteArray(100) { it.toByte() }
        val channel = ByteReadChannel(data)
        val out = ByteArrayOutputStream()

        val copied = channel.copyTo(out, limit = 10)

        assertEquals(10, copied)
        assertContentEquals(data.copyOfRange(0, 10), out.toByteArray())
        assertContentEquals(data.copyOfRange(10, 100), channel.toByteArray())
    }

    @Test
    fun `copies nothing with a zero limit`() = runTest {
        val channel = ByteReadChannel(ByteArray(10) { it.toByte() })
        val out = ByteArrayOutputStream()

        val copied = channel.copyTo(out, limit = 0)

        assertEquals(0, copied)
        assertEquals(0, out.size())
        assertEquals(10, channel.toByteArray().size)
    }

    @Test
    fun `copies the whole channel when the limit is larger`() = runTest {
        val data = ByteArray(10) { it.toByte() }
        val out = ByteArrayOutputStream()

        val copied = ByteReadChannel(data).copyTo(out, limit = 1000)

        assertEquals(10, copied)
        assertContentEquals(data, out.toByteArray())
    }

    @Test
    fun `stops at the limit across several chunks`() = runTest {
        val channel = ByteChannel()
        launch {
            repeat(5) { chunk ->
                channel.writeByteArray(ByteArray(10) { (chunk * 10 + it).toByte() })
                channel.flush()
            }
            channel.flushAndClose()
        }
        val out = ByteArrayOutputStream()

        val copied = channel.copyTo(out, limit = 25)

        assertEquals(25, copied)
        assertContentEquals(ByteArray(25) { it.toByte() }, out.toByteArray())
        assertContentEquals(ByteArray(25) { (25 + it).toByte() }, channel.toByteArray())
    }

    @Test
    fun `rejects a negative limit`() = runTest {
        assertFailsWith<IllegalArgumentException> {
            ByteReadChannel(ByteArray(1)).copyTo(ByteArrayOutputStream(), limit = -1)
        }
    }
}
