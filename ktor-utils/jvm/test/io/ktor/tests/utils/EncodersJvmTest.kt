/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.utils

import io.ktor.test.*
import io.ktor.util.*
import io.ktor.util.cio.*
import io.ktor.utils.io.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.EOFException
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class EncodersJvmTest {

    @Test
    fun `malformed gzip fails`() = runTest(timeout = 1.seconds) {
        @Suppress("ktlint:standard:no-multi-spaces")
        val malformedGzip = byteArrayOf(
            0x1f, 0x8b.toByte(),    // Magic
            0x08,                   // Deflate method
            0x00,                   // Flags
            0x00, 0x00, 0x00, 0x00, // Timestamp
            0x00,                   // Extra flags
            0xff.toByte(),          // OS
            // Incomplete deflate stream
            0x01, 0x00, 0x00,
        )

        val failure = assertFails("Malformed gzip should fail") { GZip.decodeBytes(malformedGzip) }
        assertEquals("Compressed input is incomplete.", failure.message)
    }

    @Test
    fun `deflate with full output buffer`() = runTest(timeout = 1.seconds) {
        val bytes = ByteArray(DEFAULT_BUFFER_SIZE + 1) { 1 }
        val compressed = Deflate.encodeBytes(bytes)
        val decoded = Deflate.decodeBytes(compressed)

        assertContentEquals(bytes, decoded)
    }

    @Test
    fun `gzip optional header fields are skipped`() = runTest {
        // Longer than 255 bytes, so both bytes of the length are significant
        val extra = ByteArray(300) { 1 }
        val extraField = byteArrayOf(0x2c, 0x01) + extra
        val maxExtraField = byteArrayOf(0xff.toByte(), 0xff.toByte()) + ByteArray(0xffff) { 1 }
        val nameField = "hello.txt".encodeToByteArray() + 0
        val commentField = "a comment".encodeToByteArray() + 0
        val headerCrc = byteArrayOf(0x12, 0x34)

        assertGzipDecoded("FHCRC", flags = 0x02, headerCrc)
        assertGzipDecoded("FEXTRA", flags = 0x04, extraField)
        assertGzipDecoded("FEXTRA of the maximum length", flags = 0x04, maxExtraField)
        assertGzipDecoded("FNAME", flags = 0x08, nameField)
        assertGzipDecoded("empty FNAME", flags = 0x08, byteArrayOf(0))
        assertGzipDecoded("FCOMMENT", flags = 0x10, commentField)
        assertGzipDecoded("all fields", flags = 0x1e, extraField + nameField + commentField + headerCrc)
    }

    @OptIn(InternalAPI::class)
    @Test
    fun `gzip header with unterminated file name fails`() = runTest {
        val header = gzipWithOptionalFields(flags = 0x08, fields = byteArrayOf()).copyOf(10)
        val truncated = header + "hello".encodeToByteArray()
        // The channel wraps any failure into ClosedByteChannelException, so check the root cause
        val truncatedFailure = assertFails { GZip.decodeBytes(truncated) }
        assertEquals("Not enough data available", truncatedFailure.message)
        assertIs<EOFException>(truncatedFailure.rootCause)

        val tooLong = gzipWithOptionalFields(flags = 0x08, fields = ByteArray(100_000) { 1 } + 0)
        val tooLongFailure = assertFails { GZip.decodeBytes(tooLong) }
        assertEquals("Gzip file name is longer than 65535 bytes", tooLongFailure.message)
        assertIs<IOException>(tooLongFailure.rootCause)
    }

    private suspend fun assertGzipDecoded(description: String, flags: Int, fields: ByteArray) {
        val decoded = GZip.decodeBytes(gzipWithOptionalFields(flags, fields))
        assertEquals("hello world", decoded.decodeToString(), description)
    }

    private suspend fun gzipWithOptionalFields(flags: Int, fields: ByteArray): ByteArray {
        val gzip = GZip.encodeBytes("hello world".encodeToByteArray())
        gzip[3] = flags.toByte()
        return gzip.copyOfRange(0, 10) + fields + gzip.copyOfRange(10, gzip.size)
    }
}

private suspend fun Encoder.encodeBytes(bytes: ByteArray): ByteArray =
    encode(ByteReadChannel(bytes), currentCoroutineContext()).readBuffer().readByteArray()

private suspend fun Encoder.decodeBytes(bytes: ByteArray): ByteArray =
    decode(ByteReadChannel(bytes), currentCoroutineContext()).readBuffer().readByteArray()
