/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.util

import io.ktor.util.cio.*
import io.ktor.utils.io.*
import io.ktor.utils.io.bits.*
import io.ktor.utils.io.pool.*
import kotlinx.coroutines.Dispatchers
import kotlinx.io.Buffer
import kotlinx.io.InternalIoApi
import kotlinx.io.Sink
import kotlinx.io.UnsafeIoApi
import kotlinx.io.unsafe.UnsafeBufferOperations
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Checksum
import java.util.zip.Deflater
import kotlin.coroutines.CoroutineContext

internal const val GZIP_MAGIC: Short = 0x8b1f.toShort()
internal fun Checksum.updateKeepPosition(buffer: ByteBuffer) {
    require(buffer.hasArray()) { "buffer need to be array-backed" }
    update(buffer.array(), buffer.arrayOffset() + buffer.position(), buffer.remaining())
}

private suspend fun ByteWriteChannel.putGzipTrailer(crc: Checksum, deflater: Deflater) {
    writeInt(crc.value.toInt().reverseByteOrder())
    writeInt(deflater.totalIn.reverseByteOrder())
}

private const val DEFLATE_BUFFER_SIZE = 64 * 1024
internal const val DEFAULT_DEFLATE_LEVEL = 1

/**
 * Does deflate compression as the returned channel is read, optionally writing a GZIP header and trailer when [gzip]
 * is `true`.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.util.deflated)
 */
@Suppress("UNUSED_PARAMETER")
public fun ByteReadChannel.deflated(
    gzip: Boolean = true,
    pool: ObjectPool<ByteBuffer> = KtorDefaultPool,
    coroutineContext: CoroutineContext = Dispatchers.Unconfined
): ByteReadChannel = deflated(gzip, DEFAULT_DEFLATE_LEVEL, pool, coroutineContext)

/**
 * Does deflate compression as the returned channel is read, using the specified compression [level].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.util.deflated)
 *
 * @param gzip whether to write the GZIP header and trailer
 * @param level compression level from 0 (no compression) through 9 (best compression)
 * @param pool retained for compatibility with the default overload
 * @param coroutineContext retained for compatibility with the default overload
 * @return a channel that provides the compressed bytes
 */
@Suppress("UNUSED_PARAMETER")
public fun ByteReadChannel.deflated(
    gzip: Boolean,
    level: Int,
    pool: ObjectPool<ByteBuffer> = KtorDefaultPool,
    coroutineContext: CoroutineContext = Dispatchers.Unconfined
): ByteReadChannel {
    require(level in Deflater.NO_COMPRESSION..Deflater.BEST_COMPRESSION) {
        "Compression level should be between ${Deflater.NO_COMPRESSION} and ${Deflater.BEST_COMPRESSION}: $level"
    }
    return DeflatingByteReadChannel(this, gzip, level)
}

/**
 * Does deflate compression when the returned channel is flushed, optionally writing a GZIP header and trailer when
 * [gzip] is `true`.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.util.deflated)
 */
@Suppress("UNUSED_PARAMETER")
public fun ByteWriteChannel.deflated(
    gzip: Boolean = true,
    pool: ObjectPool<ByteBuffer> = KtorDefaultPool,
    coroutineContext: CoroutineContext = Dispatchers.Unconfined
): ByteWriteChannel = deflated(gzip, DEFAULT_DEFLATE_LEVEL, pool, coroutineContext)

/**
 * Does deflate compression when the returned channel is flushed, using the specified compression [level].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.util.deflated)
 *
 * @param gzip whether to write the GZIP header and trailer
 * @param level compression level from 0 (no compression) through 9 (best compression)
 * @param pool retained for compatibility with the default overload
 * @param coroutineContext retained for compatibility with the default overload
 * @return a channel that accepts bytes and writes their compressed form to the destination
 */
@Suppress("UNUSED_PARAMETER")
public fun ByteWriteChannel.deflated(
    gzip: Boolean,
    level: Int,
    pool: ObjectPool<ByteBuffer> = KtorDefaultPool,
    coroutineContext: CoroutineContext = Dispatchers.Unconfined
): ByteWriteChannel {
    require(level in Deflater.NO_COMPRESSION..Deflater.BEST_COMPRESSION) {
        "Compression level should be between ${Deflater.NO_COMPRESSION} and ${Deflater.BEST_COMPRESSION}: $level"
    }
    return DeflatingByteWriteChannel(this, gzip, level)
}

@OptIn(InternalAPI::class, InternalIoApi::class, UnsafeIoApi::class)
private class DeflatingByteReadChannel(
    private val source: ByteReadChannel,
    private val gzip: Boolean,
    level: Int
) : ByteReadChannel {
    private val buffer = Buffer()
    private val deflater = Deflater(level, true)
    private val checksum = CRC32()
    private var headerWritten = false
    private var complete = false
    private var ended = false
    private var failure: Throwable? = null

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
            writeHeader()
            while (buffer.size < min && !complete) {
                val input = source.readBuffer.buffer
                if (input.size > 0L) {
                    deflateInput(input)
                } else if (source.isClosedForRead) {
                    source.closedCause?.let { throw it }
                    finish()
                } else if (!source.awaitContent()) {
                    source.closedCause?.let { throw it }
                    finish()
                }
            }
        } catch (cause: Throwable) {
            failure = cause
            endDeflater()
            if (buffer.size == 0L) throw cause
        }

        return buffer.size >= min
    }

    override fun cancel(cause: Throwable?) {
        if (complete && buffer.size == 0L) return
        source.cancel(cause)
        failure = cause
        complete = true
        endDeflater()
        buffer.clear()
    }

    private fun writeHeader() {
        if (headerWritten) return
        if (gzip) buffer.write(byteArrayOf(0x1f, 0x8b.toByte(), Deflater.DEFLATED.toByte(), 0, 0, 0, 0, 0, 0, 0))
        headerWritten = true
    }

    private fun deflateInput(input: Buffer) {
        UnsafeBufferOperations.readFromHead(input) { array, start, endExclusive ->
            checksum.update(array, start, endExclusive - start)
            deflater.setInput(array, start, endExclusive - start)
            deflater.deflateAvailable(buffer, finishing = false)
            endExclusive - start
        }
    }

    private fun finish() {
        deflater.finish()
        deflater.deflateAvailable(buffer, finishing = true)
        if (gzip) {
            buffer.writeInt(checksum.value.toInt().reverseByteOrder())
            buffer.writeInt(deflater.totalIn.reverseByteOrder())
        }
        complete = true
        endDeflater()
    }

    private fun endDeflater() {
        if (ended) return
        ended = true
        deflater.end()
    }
}

@OptIn(InternalAPI::class, InternalIoApi::class, UnsafeIoApi::class)
private class DeflatingByteWriteChannel(
    private val destination: ByteWriteChannel,
    private val gzip: Boolean,
    level: Int
) : ByteWriteChannel {
    private val input = Buffer()
    private val deflater = Deflater(level, true)
    private val checksum = CRC32()
    private var headerWritten = false
    private var closed = false
    private var completed = false
    private var ended = false
    private var failure: Throwable? = null

    override val autoFlush: Boolean = true

    override val isClosedForWrite: Boolean
        get() = closed

    override val closedCause: Throwable?
        get() = failure

    @InternalAPI
    override val writeBuffer: Sink
        get() {
            checkOpen()
            return input
        }

    override suspend fun flush() {
        checkOpen()
        try {
            writeHeader()
            deflateInput()
            destination.flush()
        } catch (cause: Throwable) {
            cancel(cause)
            throw cause
        }
    }

    override suspend fun flushAndClose() {
        if (completed) return
        checkOpen()
        try {
            writeHeader()
            deflateInput()
            deflater.finish()
            deflater.deflateAvailable(destination.writeBuffer.buffer, finishing = true)
            if (gzip) destination.putGzipTrailer(checksum, deflater)
            destination.flush()
            closed = true
            endDeflater()
            completed = true
        } catch (cause: Throwable) {
            cancel(cause)
            throw cause
        }
    }

    override fun cancel(cause: Throwable?) {
        if (closed) return
        failure = cause
        closed = true
        input.clear()
        destination.cancel(cause)
        endDeflater()
    }

    private fun writeHeader() {
        if (headerWritten) return
        if (gzip) {
            destination.writeBuffer.write(
                byteArrayOf(0x1f, 0x8b.toByte(), Deflater.DEFLATED.toByte(), 0, 0, 0, 0, 0, 0, 0)
            )
        }
        headerWritten = true
    }

    private suspend fun deflateInput() {
        val source = input
        while (source.size > 0L) {
            UnsafeBufferOperations.readFromHead(source) { array, start, endExclusive ->
                checksum.update(array, start, endExclusive - start)
                deflater.setInput(array, start, endExclusive - start)
                deflater.deflateAvailable(destination.writeBuffer.buffer, finishing = false)
                endExclusive - start
            }
            if (destination.writeBuffer.buffer.size >= DEFLATE_BUFFER_SIZE) destination.flush()
        }
    }

    private fun checkOpen() {
        if (closed) failure?.let { throw it } ?: throw IllegalStateException("Channel is closed for write")
        val cause = destination.closedCause
        if (cause != null) {
            failure = cause
            closed = true
            input.clear()
            endDeflater()
            throw cause
        }
        if (destination.isClosedForWrite) {
            val closedCause = IllegalStateException("Destination channel is closed for write")
            cancel(closedCause)
            throw closedCause
        }
    }

    private fun endDeflater() {
        if (ended) return
        ended = true
        deflater.end()
    }
}

@OptIn(InternalIoApi::class, UnsafeIoApi::class)
private fun Deflater.deflateAvailable(output: Buffer, finishing: Boolean) {
    while (if (finishing) !finished() else !needsInput()) {
        var written = 0
        UnsafeBufferOperations.writeToTail(output, 1) { array, start, endExclusive ->
            written = deflate(array, start, endExclusive - start)
            written
        }
        check(written > 0 || needsInput() || finished()) { "Deflater made no progress." }
    }
}
