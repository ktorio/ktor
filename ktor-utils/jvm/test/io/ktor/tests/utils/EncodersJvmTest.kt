/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.utils

import io.ktor.test.*
import io.ktor.util.*
import io.ktor.util.cio.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.io.EOFException
import kotlinx.io.readByteArray
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class EncodersJvmTest {

    @Test
    fun `malformed gzip fails`() = runTest(timeout = 1.seconds) {
        val magic = byteArrayOf(0x1f, 0x8b.toByte())
        val deflateMethod = byteArrayOf(0x08)
        val flags = byteArrayOf(0x00)
        val timestamp = ByteArray(4)
        val extraFlags = byteArrayOf(0x00)
        val operatingSystem = byteArrayOf(0xff.toByte())
        val incompleteDeflateStream = byteArrayOf(0x01, 0x00, 0x00)
        val malformedGzip = magic + deflateMethod + flags + timestamp + extraFlags + operatingSystem +
            incompleteDeflateStream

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
    fun `deflate decoder drains pending output before treating EOF as incomplete`() = runTest(timeout = 1.seconds) {
        val bytes = ByteArray(65_537) { (it % 31).toByte() }

        assertContentEquals(bytes, Deflate.decodeBytes(deflate(bytes)))
    }

    @Test
    fun `deflate decoder drains pending output before awaiting more input`() = runTest(timeout = 5.seconds) {
        val bytes = ByteArray(65_537) { (it % 31).toByte() }
        val source = ByteChannel()
        val continueWriting = CompletableDeferred<Unit>()
        val writer = launch {
            source.writeFully(deflate(bytes))
            source.flush()

            continueWriting.await()
            source.close()
        }
        val decoded = Deflate.decode(source as ByteReadChannel, currentCoroutineContext())
        val actual = ByteArray(bytes.size)
        var offset = 0

        while (offset < actual.size) {
            assertTrue(decoded.awaitContent(1))
            val read = decoded.readAvailable(actual, offset, actual.size - offset)
            assertTrue(read > 0)
            offset += read
        }

        assertContentEquals(bytes, actual)
        assertTrue(writer.isActive)

        continueWriting.complete(Unit)
        writer.join()
        assertFalse(decoded.awaitContent(1))
    }

    @Test
    fun `gzip and deflate support custom compression levels`() = runTest(timeout = 5.seconds) {
        val bytes = Random(4).nextBytes(ByteArray(32 * 1024))

        val gzip = GZip(level = 9)
        assertContentEquals(bytes, gzip.decodeBytes(gzip.encodeBytes(bytes)))
        assertContentEquals(GZip(level = 1).encodeBytes(bytes), GZip.encodeBytes(bytes))

        val deflate = Deflate(level = 9)
        assertContentEquals(bytes, deflate.decodeBytes(deflate.encodeBytes(bytes)))
        assertContentEquals(Deflate(level = 1).encodeBytes(bytes), Deflate.encodeBytes(bytes))
    }

    @Test
    fun `gzip and deflate streams interoperate with the JDK`() = runTest(timeout = 5.seconds) {
        val inputs = listOf(
            ByteArray(256 * 1024) { (it % 31).toByte() },
            Random(1).nextBytes(ByteArray(256 * 1024))
        )

        for (bytes in inputs) {
            val gzipEncoded = GZip.encodeBytes(bytes)
            assertContentEquals(bytes, GZIPInputStream(ByteArrayInputStream(gzipEncoded)).readBytes())
            assertContentEquals(bytes, GZip.decodeBytes(gzip(bytes)))

            val deflateEncoded = Deflate.encodeBytes(bytes)
            assertContentEquals(
                bytes,
                InflaterInputStream(ByteArrayInputStream(deflateEncoded), Inflater(true)).readBytes()
            )
            assertContentEquals(bytes, Deflate.decodeBytes(deflate(bytes)))
        }
    }

    @Test
    fun `gzip handles input arriving in small chunks`() = runTest(timeout = 5.seconds) {
        val bytes = Random(2).nextBytes(ByteArray(8 * 1024))
        val source = ByteChannel()
        val writer = launch {
            for (offset in bytes.indices step 17) {
                source.writeFully(bytes, offset, minOf(offset + 17, bytes.size))
                yield()
            }
            source.close()
        }

        val compressed = GZip.encode(source as ByteReadChannel, currentCoroutineContext()).readBuffer().readByteArray()
        writer.join()

        assertContentEquals(bytes, GZIPInputStream(ByteArrayInputStream(compressed)).readBytes())
    }

    @Test
    fun `gzip decoder returns available data before the stream is complete`() = runTest(timeout = 5.seconds) {
        val bytes = byteArrayOf(1, 2, 3)
        val source = ByteChannel()
        val continueWriting = CompletableDeferred<Unit>()
        val writer = launch {
            source.writeFully(gzip(bytes))
            source.flush()

            continueWriting.await()
            source.close()
        }
        val decoded = GZip.decode(source as ByteReadChannel, currentCoroutineContext())

        assertTrue(decoded.awaitContent(1))
        val actual = ByteArray(bytes.size)
        assertEquals(bytes.size, decoded.readAvailable(actual))
        assertContentEquals(bytes, actual)
        assertTrue(writer.isActive)

        continueWriting.complete(Unit)
        writer.join()
        assertFalse(decoded.awaitContent(1))
    }

    @Test
    fun `write channel encoder finishes synchronously after chunked writes`() = runTest(timeout = 5.seconds) {
        val bytes = Random(3).nextBytes(ByteArray(128 * 1024))
        val destination = ByteChannel(autoFlush = true)
        val encoded = GZip.encode(destination as ByteWriteChannel, currentCoroutineContext())

        for (offset in bytes.indices step 257) {
            encoded.writeFully(bytes, offset, minOf(offset + 257, bytes.size))
        }
        encoded.flushAndClose()
        destination.close()

        val compressed = destination.readBuffer().readByteArray()
        assertContentEquals(bytes, GZIPInputStream(ByteArrayInputStream(compressed)).readBytes())
    }

    @Test
    fun `write channel encoder flushAndClose is idempotent after successful close`() = runTest(timeout = 1.seconds) {
        val bytes = Random(4).nextBytes(ByteArray(1024))
        val destination = ByteChannel()
        val encoded = GZip.encode(destination as ByteWriteChannel, currentCoroutineContext())

        encoded.writeFully(bytes)
        encoded.flushAndClose()
        encoded.flushAndClose()
        destination.close()

        val compressed = destination.readBuffer().readByteArray()
        assertContentEquals(GZip.encodeBytes(bytes), compressed)
        assertContentEquals(bytes, GZIPInputStream(ByteArrayInputStream(compressed)).readBytes())
    }

    @Test
    fun `write channel encoder repeated flushAndClose rethrows close failure`() = runTest(timeout = 1.seconds) {
        val failure = IOException("close failed")
        val destination = ByteChannel()
        destination.cancel(failure)
        val encoded = GZip.encode(destination as ByteWriteChannel, currentCoroutineContext())

        val firstFailure = assertFailsWith<IOException> { encoded.flushAndClose() }
        val secondFailure = assertFailsWith<IOException> { encoded.flushAndClose() }

        assertSame(failure, firstFailure.cause)
        assertSame(firstFailure, secondFailure)
    }

    @Test
    fun `empty streams and invalid gzip checksum are handled`() = runTest(timeout = 1.seconds) {
        assertContentEquals(ByteArray(0), GZip.decodeBytes(GZip.encodeBytes(ByteArray(0))))
        assertContentEquals(ByteArray(0), Deflate.decodeBytes(Deflate.encodeBytes(ByteArray(0))))

        val invalidGzip = GZip.encodeBytes(byteArrayOf(1, 2, 3)).also {
            it[it.lastIndex - 4] =
                (it[it.lastIndex - 4] + 1).toByte()
        }
        val failure = assertFails { GZip.decodeBytes(invalidGzip) }
        assertEquals("Gzip checksum invalid.", failure.message)
    }

    @Test
    fun `encoding does not create a worker coroutine`() = runTest(timeout = 1.seconds) {
        val job = currentCoroutineContext().job
        assertEquals(0, job.children.count())

        GZip.encode(ByteReadChannel(byteArrayOf(1)), currentCoroutineContext())

        assertEquals(0, job.children.count())
    }

    @Test
    fun `gzip optional header fields are skipped`() = runTest {
        val extraFieldContentLongerThan255Bytes = ByteArray(300) { 1 }
        val extraField = byteArrayOf(0x2c, 0x01) + extraFieldContentLongerThan255Bytes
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

private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().use { output ->
    GZIPOutputStream(output).use { it.write(bytes) }
    output.toByteArray()
}

private fun deflate(bytes: ByteArray): ByteArray = ByteArrayOutputStream().use { output ->
    DeflaterOutputStream(output, Deflater(Deflater.DEFAULT_COMPRESSION, true)).use { it.write(bytes) }
    output.toByteArray()
}
