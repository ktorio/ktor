/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.util

import io.ktor.util.cio.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import kotlinx.io.Buffer
import kotlinx.io.EOFException
import kotlinx.io.InternalIoApi
import kotlinx.io.UnsafeIoApi
import kotlinx.io.unsafe.UnsafeBufferOperations
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.coroutines.CoroutineContext

private const val GZIP_HEADER_SIZE: Int = 10

// GZIP header flags bits
private object GzipHeaderFlags {

    // Is ASCII
    const val FTEXT = 1 shl 0

    // Has header CRC16
    const val FHCRC = 1 shl 1

    // Extra fields present
    const val EXTRA = 1 shl 2

    // File name present
    const val FNAME = 1 shl 3

    // File comment present
    const val FCOMMENT = 1 shl 4
}

private infix fun Int.has(flag: Int) = this and flag != 0

/**
 * Implementation of Deflate [Encoder], using compression level 1 by default.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.util.Deflate)
 */
public val Deflate: Encoder = object : Encoder {
    override fun encode(source: ByteReadChannel, coroutineContext: CoroutineContext): ByteReadChannel =
        source.deflated(gzip = false, coroutineContext = coroutineContext)

    override fun encode(source: ByteWriteChannel, coroutineContext: CoroutineContext): ByteWriteChannel =
        source.deflated(gzip = false, coroutineContext = coroutineContext)

    override fun decode(source: ByteReadChannel, coroutineContext: CoroutineContext): ByteReadChannel =
        inflate(source, gzip = false)
}

/**
 * Creates a Deflate [Encoder] that uses the specified compression [level].
 *
 * Valid compression levels are from 0 (no compression) through 9 (best compression).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.util.Deflate)
 *
 * @param level compression level from 0 (no compression) through 9 (best compression)
 * @return an encoder that produces Deflate data at the requested level
 */
@Suppress("FunctionName")
public fun Deflate(level: Int): Encoder = deflateEncoder(gzip = false, level)

/**
 * Implementation of GZip [Encoder], using compression level 1 by default.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.util.GZip)
 */
public val GZip: Encoder = object : Encoder {
    override fun encode(source: ByteReadChannel, coroutineContext: CoroutineContext): ByteReadChannel =
        source.deflated(gzip = true, coroutineContext = coroutineContext)

    override fun encode(source: ByteWriteChannel, coroutineContext: CoroutineContext): ByteWriteChannel =
        source.deflated(gzip = true, coroutineContext = coroutineContext)

    override fun decode(source: ByteReadChannel, coroutineContext: CoroutineContext): ByteReadChannel =
        inflate(source)
}

/**
 * Creates a GZip [Encoder] that uses the specified compression [level].
 *
 * Valid compression levels are from 0 (no compression) through 9 (best compression).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.util.GZip)
 *
 * @param level compression level from 0 (no compression) through 9 (best compression)
 * @return an encoder that produces GZip data at the requested level
 */
@Suppress("FunctionName")
public fun GZip(level: Int): Encoder = deflateEncoder(gzip = true, level)

private fun deflateEncoder(gzip: Boolean, level: Int): Encoder = object : Encoder {
    override fun encode(source: ByteReadChannel, coroutineContext: CoroutineContext): ByteReadChannel =
        source.deflated(gzip = gzip, level = level, coroutineContext = coroutineContext)

    override fun encode(source: ByteWriteChannel, coroutineContext: CoroutineContext): ByteWriteChannel =
        source.deflated(gzip = gzip, level = level, coroutineContext = coroutineContext)

    override fun decode(source: ByteReadChannel, coroutineContext: CoroutineContext): ByteReadChannel =
        inflate(source, gzip)
}

private fun inflate(
    source: ByteReadChannel,
    gzip: Boolean = true
): ByteReadChannel = InflatingByteReadChannel(source, gzip)

private const val CODEC_BUFFER_SIZE = 64 * 1024

@OptIn(InternalAPI::class, InternalIoApi::class, UnsafeIoApi::class)
private class InflatingByteReadChannel(
    private val source: ByteReadChannel,
    private val gzip: Boolean
) : ByteReadChannel {
    private val buffer = Buffer()
    private val inflater = Inflater(true)
    private val checksum = CRC32()
    private var headerRead = false
    private var complete = false
    private var ended = false
    private var failure: Throwable? = null
    private var totalSize = 0

    override val closedCause: Throwable?
        get() = failure

    override val isClosedForRead: Boolean
        get() = (complete || failure != null) && buffer.size == 0L

    @InternalAPI
    override val readBuffer = buffer

    override suspend fun awaitContent(min: Int): Boolean {
        require(min > 0) { "min should be positive" }
        if (buffer.size >= min) return true
        failure?.let { if (buffer.size == 0L) throw it }
        if (complete) return false

        try {
            if (!headerRead) readHeader()

            while (buffer.size < min && !complete) {
                if (inflater.finished()) {
                    finishStream()
                    break
                }

                val input = source.readBuffer.buffer
                if (input.size > 0L) {
                    UnsafeBufferOperations.readFromHead(input) { array, start, endExclusive ->
                        val remainingBefore = if (inflater.needsInput()) {
                            inflater.setInput(array, start, endExclusive - start)
                            endExclusive - start
                        } else {
                            inflater.remaining
                        }
                        inflatePending(maxOf(min, CODEC_BUFFER_SIZE))
                        remainingBefore - inflater.remaining
                    }
                } else {
                    val previousSize = buffer.size
                    inflatePending(maxOf(min, CODEC_BUFFER_SIZE))
                    if (buffer.size > previousSize || inflater.finished()) {
                        continue
                    }

                    if (source.isClosedForRead || !source.awaitContent()) {
                        source.closedCause?.let { throw it }
                        if (inflater.needsInput() && !inflater.finished()) {
                            throw EOFException("Compressed input is incomplete.")
                        }
                    }
                }
            }
        } catch (cause: Throwable) {
            failure = cause
            endInflater()
            if (buffer.size == 0L) throw cause
        }

        return buffer.size >= min
    }

    override fun cancel(cause: Throwable?) {
        if (complete && buffer.size == 0L) return
        source.cancel(cause)
        failure = cause
        complete = true
        endInflater()
        buffer.clear()
    }

    private suspend fun readHeader() {
        if (gzip) {
            val header = source.readPacket(GZIP_HEADER_SIZE)
            val magic = header.readShortLittleEndian()
            val format = header.readByte()
            val flags = header.readByte().toInt()
            header.discard()

            if (flags and GzipHeaderFlags.EXTRA != 0) {
                val extraLen = source.readShort().toLong()
                source.discardExact(extraLen)
            }

            check(magic == GZIP_MAGIC) { "GZIP magic invalid: $magic" }
            check(format.toInt() == Deflater.DEFLATED) { "Deflater method unsupported: $format." }
            check(!(flags has GzipHeaderFlags.FNAME)) { "Gzip file name not supported" }
            check(!(flags has GzipHeaderFlags.FCOMMENT)) { "Gzip file comment not supported" }

            if (flags has GzipHeaderFlags.FHCRC) source.discardExact(2)
        }
        headerRead = true
    }

    private fun inflatePending(targetSize: Int) {
        while (!inflater.finished() && buffer.size < targetSize) {
            var inflated = 0
            UnsafeBufferOperations.writeToTail(buffer, 1) { array, start, endExclusive ->
                inflated = inflater.inflate(array, start, endExclusive - start)
                if (inflated > 0) {
                    checksum.update(array, start, inflated)
                    totalSize += inflated
                }
                inflated
            }
            if (inflated == 0) {
                check(inflater.needsInput() || inflater.finished()) { "Inflater made no progress." }
                break
            }
        }
    }

    private suspend fun finishStream() {
        if (complete) return
        if (gzip) {
            val trailer = ByteArray(8)
            source.readFully(trailer)
            val expectedChecksum = trailer.readIntLittleEndian(0)
            val expectedSize = trailer.readIntLittleEndian(4)
            check(checksum.value.toInt() == expectedChecksum) { "Gzip checksum invalid." }
            check(totalSize == expectedSize) { "Gzip size invalid. Expected $expectedSize, actual $totalSize" }
        }

        check(source.readBuffer.buffer.size == 0L)
        check(!source.awaitContent())
        source.closedCause?.let { throw it }
        complete = true
        endInflater()
    }

    private fun endInflater() {
        if (ended) return
        ended = true
        inflater.end()
    }
}

private fun ByteArray.readIntLittleEndian(offset: Int): Int =
    (this[offset].toInt() and 0xff) or
        ((this[offset + 1].toInt() and 0xff) shl 8) or
        ((this[offset + 2].toInt() and 0xff) shl 16) or
        ((this[offset + 3].toInt() and 0xff) shl 24)
