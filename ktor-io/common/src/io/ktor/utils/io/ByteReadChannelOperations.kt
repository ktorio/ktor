/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io

import io.ktor.utils.io.charsets.*
import io.ktor.utils.io.core.*
import kotlinx.coroutines.*
import kotlinx.io.*
import kotlinx.io.Buffer
import kotlinx.io.bytestring.ByteString
import kotlinx.io.unsafe.UnsafeBufferOperations
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.min

@OptIn(InternalAPI::class)
public val ByteWriteChannel.availableForWrite: Int
    get() = CHANNEL_MAX_SIZE - writeBuffer.size

/**
 * Suspends the channel until it is exhausted or gets closed.
 * If the read buffer is empty, it suspends until there are bytes available in the channel.
 * Once the channel is exhausted or closed, this function returns.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.exhausted)
 *
 * @return `true` if the channel is exhausted, `false` if EOF is reached or an error occurred.
 */
@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.exhausted(): Boolean {
    if (readBuffer.exhausted()) awaitContent()
    return readBuffer.exhausted()
}

public suspend fun ByteReadChannel.toByteArray(): ByteArray {
    return readBuffer().readBytes()
}

@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readByte(): Byte {
    val currentBuffer = readBuffer
    if (currentBuffer.exhausted() && !awaitContent()) {
        throw EOFException("Not enough data available")
    }
    return currentBuffer.readByte()
}

@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readShort(): Short {
    awaitUntilReadable(Short.SIZE_BYTES)
    return readBuffer.readShort()
}

@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readInt(): Int {
    awaitUntilReadable(Int.SIZE_BYTES)
    return readBuffer.readInt()
}

/**
 * Reads a 32-bit floating-point value from the current [ByteReadChannel].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readFloat)
 */
@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readFloat(): Float {
    awaitUntilReadable(Float.SIZE_BYTES)
    return readBuffer.readFloat()
}

@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readLong(): Long {
    awaitUntilReadable(Long.SIZE_BYTES)
    return readBuffer.readLong()
}

/**
 * Reads a 32-bit floating-point value from the current [ByteReadChannel].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readDouble)
 */
@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readDouble(): Double {
    awaitUntilReadable(Double.SIZE_BYTES)
    return readBuffer.readDouble()
}

private suspend fun ByteReadChannel.awaitUntilReadable(numberOfBytes: Int) {
    if (!awaitContent(numberOfBytes)) {
        throw EOFException("Not enough data available")
    }
}

/**
 * Reads the entire channel to an in-memory [Buffer].
 * This function suspends until data becomes available or the channel is closed.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readBuffer)
 *
 * @return the entire contents of the [ByteReadChannel]
 */
@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readBuffer(): Buffer {
    val result = Buffer()
    while (!isClosedForRead) {
        if (readBuffer.exhausted()) awaitContent()
        result.transferFrom(readBuffer)
    }

    rethrowCloseCauseIfNeeded()
    return result
}

/**
 * Reads data from the current [ByteReadChannel] into a new [Buffer] up to the specified maximum number of bytes.
 * This function suspends until data becomes available or the channel is closed.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readBuffer)
 *
 * @param max The maximum number of bytes to read from the channel.
 * @return A [Buffer] containing the data read from the channel.
 */
@Deprecated("Use Long parameter", ReplaceWith("readBuffer(max.toLong())"), DeprecationLevel.WARNING)
public suspend fun ByteReadChannel.readBuffer(max: Int): Buffer =
    readBuffer(max.toLong())

/**
 * Reads data from the current [ByteReadChannel] into a new [Buffer] up to the specified maximum number of bytes.
 * This function suspends until data becomes available or the channel is closed.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readBuffer)
 *
 * @param max The maximum number of bytes to read from the channel.
 * @return A [Buffer] containing the data read from the channel.
 */
@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readBuffer(max: Long): Buffer {
    val result = Buffer()
    var remaining = max

    while (remaining > 0 && !isClosedForRead) {
        if (readBuffer.exhausted()) awaitContent()

        val size = minOf(remaining, readBuffer.remaining)
        result.write(readBuffer, size)
        remaining -= size
    }

    return result
}

@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.copyAndClose(channel: ByteWriteChannel): Long {
    var result = 0L
    try {
        while (!isClosedForRead) {
            result += readBuffer.transferTo(channel.writeBuffer)
            channel.flush()
            awaitContent()
        }

        closedCause?.let { throw it }
    } catch (cause: Throwable) {
        cancel(cause)
        channel.close(cause)
        throw cause
    } finally {
        channel.flushAndClose()
    }

    return result
}

@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.copyTo(channel: ByteWriteChannel): Long {
    var result = 0L
    try {
        while (!isClosedForRead) {
            result += readBuffer.transferTo(channel.writeBuffer)
            channel.flush()
            awaitContent()
        }
    } catch (cause: Throwable) {
        cancel(cause)
        channel.close(cause)
        throw cause
    } finally {
        channel.flush()
    }

    return result
}

/**
 * Reads bytes from this [ByteReadChannel] and writes them to the specified [sink].
 * If an exception is thrown, the channel and sink are closed.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readTo)
 *
 * @param sink the destination to write bytes to
 * @param limit the maximum number of bytes to transfer, defaults to [Long.MAX_VALUE]
 * @return the number of bytes transferred
 * @throws IOException if the channel is closed with an error
 */
@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readTo(sink: RawSink, limit: Long = Long.MAX_VALUE): Long {
    var remaining = limit
    try {
        while (!isClosedForRead && remaining > 0) {
            if (readBuffer.exhausted()) awaitContent()
            val byteCount = minOf(remaining, readBuffer.remaining)
            readBuffer.readTo(sink, byteCount)
            remaining -= byteCount
            sink.flush()
        }
    } catch (cause: Throwable) {
        cancel(cause)
        sink.close()
        throw cause
    }

    rethrowCloseCauseIfNeeded()
    return limit - remaining
}

@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.copyTo(channel: ByteWriteChannel, limit: Long): Long {
    var remaining = limit
    try {
        while (!isClosedForRead && remaining > 0) {
            if (readBuffer.exhausted()) awaitContent()
            val count = minOf(remaining, readBuffer.remaining)
            readBuffer.readTo(channel.writeBuffer, count)
            remaining -= count
            channel.flush()
        }
    } catch (cause: Throwable) {
        cancel(cause)
        channel.close(cause)
        throw cause
    } finally {
        channel.flush()
    }

    return limit - remaining
}

public suspend fun ByteReadChannel.readByteArray(count: Int): ByteArray = buildPacket {
    while (size < count) {
        val packet = readPacket(count - size)
        writePacket(packet)
    }
}.readByteArray()

@Deprecated("Use readBuffer()", ReplaceWith("readBuffer()"), DeprecationLevel.WARNING)
public suspend fun ByteReadChannel.readRemaining(): Source =
    readBuffer()

@Deprecated("Use readBuffer(Long)", ReplaceWith("readBuffer(max)"), DeprecationLevel.WARNING)
public suspend fun ByteReadChannel.readRemaining(max: Long): Source =
    readBuffer(max)

/**
 * Reads all available bytes to [buffer] and returns immediately or suspends if no bytes available
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readAvailable)
 *
 * @return number of bytes were read or `-1` if the channel has been closed
 */
@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readAvailable(
    buffer: ByteArray,
    offset: Int = 0,
    length: Int = buffer.size - offset
): Int {
    if (isClosedForRead) return -1
    if (readBuffer.exhausted()) awaitContent()
    if (isClosedForRead) return -1

    return readBuffer.readAvailable(buffer, offset, length)
}

/**
 * Invokes [block] if it is possible to read at least [min] byte
 * providing buffer to it so lambda can read from the buffer
 * up to [Buffer.remaining] bytes. If there are no [min] bytes available then the invocation returns -1.
 *
 * Warning: it is not guaranteed that all of available bytes will be represented as a single byte buffer
 * eg: it could be 4 bytes available for read but the provided byte buffer could have only 2 available bytes:
 * in this case you have to invoke read again (with decreased [min] accordingly).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readAvailable)
 *
 * @param min amount of bytes available for read, should be positive
 * @param block to be invoked when at least [min] bytes available
 *
 * @return number of consumed bytes or -1 if the block wasn't executed.
 */
@OptIn(InternalAPI::class, InternalIoApi::class)
public fun ByteReadChannel.readAvailable(min: Int, block: (Buffer) -> Int): Int {
    require(min > 0) { "min should be positive" }
    require(min <= CHANNEL_MAX_SIZE) { "Min($min) shouldn't be greater than $CHANNEL_MAX_SIZE" }

    if (availableForRead < min) return -1
    return block(readBuffer.buffer)
}

public class ReaderScope(
    public val channel: ByteReadChannel,
    override val coroutineContext: CoroutineContext
) : CoroutineScope

public class ReaderJob internal constructor(
    public val channel: ByteWriteChannel,
    public override val job: Job
) : ChannelJob {
    /**
     * To avoid the risk of concurrent write operations, we cancel the nested job before
     * performing `flushAndClose` on the [ByteWriteChannel].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.ReaderJob.flushAndClose)
     */
    @InternalAPI
    public suspend fun flushAndClose() {
        job.cancelChildren()
        job.children.forEach {
            it.cancel() // Children may appear at this point so we cancel them before joining
            it.join()
        }
        channel.flushAndClose()
    }
}

public fun CoroutineScope.reader(
    coroutineContext: CoroutineContext = EmptyCoroutineContext,
    autoFlush: Boolean = false,
    block: suspend ReaderScope.() -> Unit
): ReaderJob = reader(coroutineContext, ByteChannel(autoFlush), block)

@OptIn(InternalCoroutinesApi::class)
public fun CoroutineScope.reader(
    coroutineContext: CoroutineContext,
    channel: ByteChannel,
    block: suspend ReaderScope.() -> Unit
): ReaderJob {
    val job = launch(coroutineContext) {
        val nested = Job(this.coroutineContext.job)
        try {
            block(ReaderScope(channel, this.coroutineContext + nested))
            nested.complete()

            if (this.coroutineContext.job.isCancelled) {
                channel.cancel(this.coroutineContext.job.getCancellationException())
            }
        } catch (cause: Throwable) {
            nested.cancel("Exception thrown while reading from channel", cause)
            channel.close(cause)
        } finally {
            nested.join()
        }
    }.apply {
        invokeOnCompletion {
            if (it != null && !channel.isClosedForRead) {
                channel.cancel(it)
            }
        }
    }

    return ReaderJob(channel.onClose { job.join() }, job)
}

/**
 * Reads a packet of [packet] bytes from the channel.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readPacket)
 *
 * @throws EOFException if the channel is closed before the packet is fully read.
 */
@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readPacket(packet: Int): Source {
    val result = Buffer()
    while (result.size < packet) {
        if (readBuffer.exhausted()) awaitContent()
        if (isClosedForRead) break

        if (readBuffer.remaining > packet - result.size) {
            readBuffer.readTo(result, packet - result.size)
        } else {
            readBuffer.transferTo(result)
        }
    }

    if (result.size < packet) {
        throw EOFException("Not enough data available, required $packet bytes but only ${result.size} available")
    }
    return result
}

public suspend fun ByteReadChannel.discardExact(value: Long) {
    if (discard(value) < value) throw EOFException("Unable to discard $value bytes")
}

@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.discard(max: Long = Long.MAX_VALUE): Long {
    var remaining = max
    while (remaining > 0 && !isClosedForRead) {
        if (availableForRead == 0) {
            awaitContent()
        }
        val count = minOf(remaining, readBuffer.remaining)
        readBuffer.discard(count)

        remaining -= count
    }

    return max - remaining
}

private const val CR: Byte = '\r'.code.toByte()
private const val LF: Byte = '\n'.code.toByte()

/**
 * Reads a UTF-8-encoded line from the `ByteReadChannel`.
 * It recognizes CR, LF, and CRLF as line delimiters.
 *
 * ## Deprecation
 *
 * This function is deprecated. Use [readLineStrict] or [readLine] instead.
 *
 * Use [readLineStrict] when:
 * - You need to limit the line length and throw [TooLongLineException] when the limit is exceeded.
 * - You expect every line to end with an explicit line delimiter. [EOFException] will be thrown if the channel
 *   is exhausted after reading line content but before a line delimiter is found.
 *
 * Use [readLine] when:
 * - You do not need to limit line length.
 * - An explicit line delimiter at the end of the channel is not mandatory.
 *
 * Compared to `readUTF8Line`, the new functions differ in the following ways:
 * - They recognize LF and CRLF as line delimiters by default, which provides better performance.
 *   To keep current behavior and recognize all line delimiters (CR, LF, and CRLF), specify [LineEnding.Lenient].
 * - [readLineStrict] accepts [Long] instead of [Int] as a limit parameter.
 *
 * The direct equivalent of `readUTF8Line` would be:
 * ```
 * // Before
 * val line = channel.readUTF8Line(max = 1024)
 *
 * // After
 * val buffer = StringBuilder()
 * val success = try {
 *     channel.readLineStrictTo(buffer, limit = 1024, lineEnding = LineEnding.Lenient) >= 0
 * } catch (_: EOFException) {
 *     true
 * }
 * val line = if (success) buffer.toString() else null
 * ```
 * However, we recommend using the default line-ending behavior ([LineEnding.Default]) and
 * do not ignore unexpected end-of-input:
 * ```
 * val line = channel.readLineStrict(limit = 1024)
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readUTF8Line)
 *
 * @param max the maximum number of bytes in the UTF-8-encoded line, excluding the line delimiter.
 * Defaults to [Int.MAX_VALUE].
 * @return the decoded line, or `null` if the channel is exhausted before a line can be read
 * @throws TooLongLineException if the line exceeds [max]
 */
@Suppress("DEPRECATION")
@Deprecated("Use readLineStrict or readLine instead. See deprecation notes for more details.")
public suspend fun ByteReadChannel.readUTF8Line(max: Int = Int.MAX_VALUE): String? {
    val result = StringBuilder()
    val completed = readUTF8LineTo(result, max)
    return if (!completed) null else result.toString()
}

/**
 * Reads a UTF-8-encoded line and appends its decoded characters to [out].
 * It recognizes CR, LF, and CRLF as line delimiters.
 *
 * **Important**: This function consumes the bytes that form the line content from the channel and appends their
 * decoded characters to [out] even if it fails to complete.
 *
 * ## Deprecation
 *
 * This function is deprecated. Use [readLineStrictTo] or [readLineTo] instead.
 *
 * Use [readLineStrictTo] when:
 * - You need to limit the line length and throw [TooLongLineException] when the limit is exceeded.
 * - You expect every line to end with an explicit line delimiter. [EOFException] will be thrown if the channel
 *   is exhausted after reading line content but before a line delimiter is found.
 *
 * Use [readLineTo] when:
 * - You do not need to limit line length.
 * - An explicit line delimiter at the end of the channel is not mandatory.
 *
 * Compared to `readUTF8LineTo`, the new functions differ in the following ways:
 * - They recognize LF and CRLF as line delimiters by default, which provides better performance.
 *   To keep current behavior and recognize all line delimiters (CR, LF, and CRLF), specify [LineEnding.Lenient].
 * - They return the number of bytes read for the line content, or `-1` if the channel is exhausted before a line
 *   can be read, instead of returning [Boolean].
 * - [readLineStrictTo] accepts [Long] instead of [Int] as a limit parameter.
 *
 * The direct equivalent of `readUTF8LineTo` would be:
 * ```
 * // Before
 * val success = channel.readUTF8LineTo(out, max = 1024)
 *
 * // After
 * val success = try {
 *     channel.readLineStrictTo(out, limit = 1024, lineEnding = LineEnding.Lenient) >= 0
 * } catch (_: EOFException) {
 *     true
 * }
 * ```
 * However, we recommend using the default line-ending behavior ([LineEnding.Default]) and
 * do not ignore unexpected end-of-input:
 * ```
 * val success = channel.readLineStrictTo(out, limit = 1024) >= 0
 * ```
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readUTF8LineTo)
 *
 * @param out the destination to append the decoded line to; the line delimiter is not appended
 * @param max the maximum number of bytes in the UTF-8-encoded line, excluding the line delimiter.
 * Defaults to [Int.MAX_VALUE].
 *
 * @return `true` if a line was read, including an empty line terminated by a line delimiter; `false` if the
 * channel was exhausted before a line could be read
 * @throws TooLongLineException if the line exceeds [max]
 */
@Suppress("DEPRECATION")
@OptIn(InternalAPI::class)
@Deprecated("Use readLineStrictTo or readLineTo instead. See deprecation notes for more details.")
public suspend fun ByteReadChannel.readUTF8LineTo(out: Appendable, max: Int = Int.MAX_VALUE): Boolean {
    return readUTF8LineTo(out, max, lineEnding = LineEndingMode.Any)
}

/**
 * Reads a UTF-8-encoded line and appends its decoded characters to [out].
 * It recognizes the specified line delimiters. CR, LF, and CRLF are recognized by default.
 *
 * **Important**: This function consumes the bytes that form the line content from the channel and appends their
 * decoded characters to [out] even if it fails to complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readUTF8LineTo)
 *
 * @param out the destination to append the decoded line to; the line delimiter is not appended
 * @param max the maximum number of bytes in the UTF-8-encoded line, excluding the line delimiter.
 * Defaults to [Int.MAX_VALUE].
 * @param lineEnding line-ending mode
 *
 * @return `true` if a line was read, including an empty line terminated by a line delimiter; `false` if the
 * channel was exhausted before a line could be read
 * @throws TooLongLineException if the line exceeds [max]
 */
@Suppress("DEPRECATION")
@Deprecated("Use readLineStrictTo instead.")
@InternalAPI
public suspend fun ByteReadChannel.readUTF8LineTo(
    out: Appendable,
    max: Int = Int.MAX_VALUE,
    lineEnding: LineEndingMode = LineEndingMode.Any,
): Boolean {
    return try {
        readLineStrictTo(
            out,
            limit = max.toLong(),
            lineEnding = if (LineEndingMode.CR in lineEnding) LineEnding.Lenient else LineEnding.Default
        ) >= 0
    } catch (cause: EOFException) {
        if (cause.message?.startsWith("Unexpected end of stream after reading") == true) return true
        throw cause
    }
}

/**
 * Reads a UTF-8-encoded line and returns its decoded text.
 *
 * Reads and decodes bytes until a line delimiter is found or the channel is exhausted. If content has been read,
 * channel exhaustion also terminates the line; a trailing line delimiter is not required. Line delimiter bytes are
 * not included in the decoded line.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readLine)
 *
 * @param lineEnding line-ending mode. Accepts LF and CRLF by default.
 *
 * @return the decoded line, or `null` if the channel is exhausted before a line can be read
 */
public suspend fun ByteReadChannel.readLine(
    lineEnding: LineEnding = LineEnding.Default,
): String? {
    val result = LineAccumulator()
    return if (readLineTo(result, lineEnding) >= 0) result.toString() else null
}

/**
 * Reads a UTF-8-encoded line and appends its decoded characters to [out].
 *
 * Reads and decodes bytes until a line delimiter is found or the channel is exhausted. If content has been read,
 * channel exhaustion also terminates the line; a trailing line delimiter is not required. Line delimiter bytes are
 * not included in the decoded line.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readLineTo)
 *
 * @param out the destination to append the decoded line to; the line delimiter is not appended
 * @param lineEnding line-ending mode. Accepts LF and CRLF by default.
 *
 * @return the number of bytes read for the line content, or `-1` if the channel is exhausted before a line can
 * be read
 */
public suspend fun ByteReadChannel.readLineTo(
    out: Appendable,
    lineEnding: LineEnding = LineEnding.Default
): Long {
    return internalReadLineTo(
        out,
        limit = Long.MAX_VALUE,
        lenientLineEnding = lineEnding == LineEnding.Lenient,
        throwOnIncompleteLine = false,
    )
}

/**
 * Reads a UTF-8-encoded line and returns its decoded text.
 * Throws an exception if the line exceeds [limit] or is not terminated by a line delimiter.
 *
 * The [limit] counts bytes in the UTF-8-encoded line, not decoded characters.
 * Line delimiter bytes are not included in the decoded line nor counted towards the [limit].
 * Therefore, this function may read up to `limit + 2` bytes when the line ends with CRLF after [limit] bytes.
 *
 * **Important**: This function consumes bytes from the channel even if it fails to complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readLineStrict)
 *
 * @param limit the maximum number of bytes in the UTF-8-encoded line, excluding the line delimiter.
 * Defaults to [Long.MAX_VALUE].
 * @param lineEnding line-ending mode. Accepts LF and CRLF by default.
 *
 * @return the decoded line, or `null` if the channel is exhausted before a line can be read
 * @throws TooLongLineException if the line exceeds [limit]
 * @throws EOFException if the channel is exhausted after reading line content but before a line delimiter is found
 */
public suspend fun ByteReadChannel.readLineStrict(
    limit: Long = Long.MAX_VALUE,
    lineEnding: LineEnding = LineEnding.Default,
): String? {
    val result = LineAccumulator()
    return if (readLineStrictTo(result, limit, lineEnding) >= 0) result.toString() else null
}

/**
 * Reads a UTF-8-encoded line and appends its decoded characters to [out].
 * Throws an exception if the line exceeds [limit] or is not terminated by a line delimiter.
 *
 * The [limit] counts bytes in the UTF-8-encoded line, not decoded characters.
 * Line delimiter bytes are not included in the decoded line nor counted towards the [limit].
 * Therefore, this function may read up to `limit + 2` bytes when the line ends with CRLF after [limit] bytes.
 *
 * **Important**: This function consumes the bytes that form the line content from the channel and appends their
 * decoded characters to [out] even if it fails to complete.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readLineStrictTo)
 *
 * @param out the destination to append the decoded line to; the line delimiter is not appended
 * @param limit the maximum number of bytes in the UTF-8-encoded line, excluding the line delimiter.
 * Defaults to [Long.MAX_VALUE].
 * @param lineEnding line-ending mode. Accepts LF and CRLF by default.
 *
 * @return the number of bytes read for the line content, or `-1` if the channel is exhausted before a line can
 * be read
 * @throws TooLongLineException if the line exceeds [limit]
 * @throws EOFException if the channel is exhausted after reading line content but before a line delimiter is found
 */
public suspend fun ByteReadChannel.readLineStrictTo(
    out: Appendable,
    limit: Long = Long.MAX_VALUE,
    lineEnding: LineEnding = LineEnding.Default,
): Long {
    require(limit >= 0) { "Limit ($limit) should be non-negative" }

    return internalReadLineTo(
        out,
        limit,
        lenientLineEnding = lineEnding == LineEnding.Lenient,
        throwOnIncompleteLine = true
    )
}

@OptIn(InternalAPI::class, InternalIoApi::class)
private suspend fun ByteReadChannel.internalReadLineTo(
    out: Appendable,
    limit: Long,
    lenientLineEnding: Boolean,
    throwOnIncompleteLine: Boolean,
): Long {
    val readBuffer = readBuffer // Get readBuffer once per line
    if (readBuffer.exhausted()) awaitContent()
    if (isClosedForRead) return -1

    var consumed = 0L
    var outBuffer: Buffer? = null

    fun bufferBytes(count: Long) {
        if (count > 0L) {
            if (outBuffer == null) {
                outBuffer = Buffer()
            }

            outBuffer.write(readBuffer, count)
            consumed += count
        }
    }

    fun appendOrBuffer(count: Long) {
        if (outBuffer == null) {
            if (count > 0L) {
                out.append(readBuffer.readString(count))
                consumed += count
            }
        } else {
            bufferBytes(count)
        }
    }

    fun Source.scanForSoleCr(lfIndex: Long, limitLeft: Long): Long {
        // Don't scan for CR in default mode
        if (!lenientLineEnding) return -1L

        val endIndex = when (lfIndex) {
            // Subtract 1 from remaining to ignore the last byte,
            // when RC might be part of a CRLF sequence split into two buffers
            -1L -> minOf(limitLeft, remaining - 1)

            0L -> 0

            // Subtract 1 from lfIndex to ignore the case when CR is part of the CRLF sequence
            else -> lfIndex - 1
        }
        return indexOf(CR, endIndex = endIndex)
    }

    // Should be called only if buffer[0] = CR
    suspend fun Source.discardCrlfOrCr(): Boolean {
        if ((remaining >= 2 || awaitContent(min = 2)) && buffer[1] == LF) {
            discard(2)
            return true
        }

        if (lenientLineEnding) {
            discard(1)
            return true
        }

        return false
    }

    try {
        while (consumed < limit && !isClosedForRead) {
            val limitLeft = limit - consumed
            val lfIndex = readBuffer.indexOf(LF, endIndex = limitLeft)
            val crIndex = readBuffer.scanForSoleCr(lfIndex, limitLeft)

            // Sole CR in the buffer
            if (crIndex >= 0) {
                appendOrBuffer(crIndex)
                readBuffer.discard(1)

                return consumed
            }

            // Fast path. LF or CRLF in the buffer
            if (lfIndex == 0L) {
                readBuffer.discard(1)
                return consumed
            }
            if (lfIndex > 0) {
                val isCrlf = if (readBuffer.buffer[lfIndex - 1] == CR) 1L else 0L
                appendOrBuffer(lfIndex - isCrlf)
                readBuffer.discard(1 + isCrlf)
                return consumed
            }

            val count = minOf(limitLeft, readBuffer.remaining)
            // Check for the corner case when the last byte in the buffer is CR, and LF is in the next buffer
            if (readBuffer.buffer[count - 1] == CR) {
                appendOrBuffer(count - 1)

                if (readBuffer.discardCrlfOrCr()) {
                    return consumed
                } else {
                    bufferBytes(1)
                }
            } else {
                // No new line separator
                bufferBytes(count)
            }

            if (consumed < limit && readBuffer.remaining == 0L && !awaitContent()) break
        }

        if (consumed == 0L && isClosedForRead) return -1

        check(consumed <= limit) {
            "Consumed bytes exceed the limit: $consumed > $limit. It's an implementation bug, please report it."
        }
        if (consumed == limit) {
            // We can't read data anymore
            if (limit == Long.MAX_VALUE) throw TooLongLineException("Max line length exceeded")
            // There is no more data
            if (readBuffer.remaining == 0L && !awaitContent()) throwEndOfStreamException(consumed)

            // Corner case: line ending is right after the limit
            when (readBuffer.buffer[0]) {
                LF -> {
                    readBuffer.discard(1)
                    return consumed
                }

                CR -> if (readBuffer.discardCrlfOrCr()) {
                    return consumed
                }
            }

            throwTooLongLineException(limit)
        }

        if (throwOnIncompleteLine) throwEndOfStreamException(consumed)
        return consumed
    } finally {
        if (outBuffer != null) out.append(outBuffer.readString())
    }
}

private fun throwTooLongLineException(limit: Long): Nothing {
    throw TooLongLineException("Line exceeds limit of $limit bytes")
}

private fun throwEndOfStreamException(consumed: Long): Nothing {
    throw EOFException("Unexpected end of stream after reading $consumed bytes")
}

@OptIn(InternalAPI::class, UnsafeIoApi::class, InternalIoApi::class)
public suspend inline fun ByteReadChannel.read(crossinline block: suspend (ByteArray, Int, Int) -> Int): Int {
    if (isClosedForRead) return -1
    if (readBuffer.exhausted()) awaitContent()
    if (isClosedForRead) return -1

    var result: Int
    UnsafeBufferOperations.readFromHead(readBuffer.buffer) { array, start, endExclusive ->
        result = block(array, start, endExclusive)
        result
    }

    return result
}

@OptIn(InternalAPI::class, InternalIoApi::class)
public val ByteReadChannel.availableForRead: Int
    get() = readBuffer.buffer.size.toInt()

/**
 * Reads bytes from [start] to [end] into the provided [out] buffer, or fails
 * if the channel has been closed.
 *
 * Suspension occurs when there are not enough bytes available in the channel.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readFully)
 *
 * @param out the buffer to write to
 * @param start the index to start writing at
 * @param end the index to write until
 */
@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.readFully(out: ByteArray, start: Int = 0, end: Int = out.size) {
    if (end > start && isClosedForRead) throw EOFException("Channel is already closed")
    var offset = start
    while (offset < end) {
        if (readBuffer.exhausted()) awaitContent()
        if (isClosedForRead) throw EOFException("Channel is already closed")

        val count = min(end - offset, readBuffer.remaining.toInt())
        readBuffer.readTo(out, offset, offset + count)
        offset += count
    }
}

@InternalAPI
public fun ByteReadChannel.rethrowCloseCauseIfNeeded() {
    closedCause?.let { throw it }
}

@InternalAPI
public fun ByteWriteChannel.rethrowCloseCauseIfNeeded() {
    closedCause?.let { throw it }
}

@InternalAPI
public fun ByteChannel.rethrowCloseCauseIfNeeded() {
    closedCause?.let { throw it }
}

/**
 * Reads bytes from the ByteReadChannel until a specified sequence of bytes is encountered or the specified limit is reached.
 *
 * This uses the KMP algorithm for finding the string match using a partial match table.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.readUntil)
 *
 * @see [Knuth–Morris–Pratt algorithm](https://en.wikipedia.org/wiki/Knuth%E2%80%93Morris%E2%80%93Pratt_algorithm)
 * @param matchString The sequence of bytes to look for.
 * @param writeChannel The channel to write the read bytes to.
 * @param limit The maximum number of bytes to read before throwing an exception.
 * @param ignoreMissing Whether to ignore the missing byteString and return the count of read bytes upon reaching the end of input.
 * @return The number of bytes read, not including the search string.
 * @throws IOException If the limit is exceeded or the byteString is not found and ignoreMissing is false.
 */
public suspend fun ByteReadChannel.readUntil(
    matchString: ByteString,
    writeChannel: ByteWriteChannel,
    limit: Long = Long.MAX_VALUE,
    ignoreMissing: Boolean = false,
): Long {
    return ByteChannelScanner(
        channel = this,
        matchString = matchString,
        writeChannel = writeChannel,
        limit = limit,
    ).findNext(ignoreMissing)
}

/**
 * Skips the specified [byteString] in the ByteReadChannel if it is found at the current position.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.skipIfFound)
 *
 * @param byteString The ByteString to look for and skip if found.
 * @return Returns `true` if the byteString was found and skipped, otherwise returns `false`.
 */
public suspend fun ByteReadChannel.skipIfFound(byteString: ByteString): Boolean {
    if (peek(byteString.size) == byteString) {
        discard(byteString.size.toLong())
        return true
    }
    return false
}

/**
 * Retrieves, but does not consume, up to the specified number of bytes from the current position in this
 * [ByteReadChannel].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.peek)
 *
 * @param count The number of bytes to peek.
 * @return A [ByteString] containing the bytes that were peeked, or null if unable to peek the specified number of bytes.
 */
@OptIn(InternalAPI::class)
public suspend fun ByteReadChannel.peek(count: Int): ByteString? {
    if (isClosedForRead) return null
    if (!awaitContent(count)) return null
    return readBuffer.peek().readByteString(count)
}

/**
 * Collects the decoded parts of a line.
 * A line decoded in one part is returned as is, without copying it through a [StringBuilder].
 */
private class LineAccumulator : Appendable {
    private var first: String? = null
    private var builder: StringBuilder? = null

    override fun append(value: CharSequence?): Appendable = apply {
        val part = value.toString() // null should be appended as "null" by contract
        when (val head = first) {
            null -> first = part

            else -> {
                builder?.append(part) ?: StringBuilder(head.length + part.length).apply {
                    builder = append(head).append(part)
                }
            }
        }
    }

    override fun append(value: CharSequence?, startIndex: Int, endIndex: Int): Appendable =
        append(value?.subSequence(startIndex, endIndex))

    override fun append(value: Char): Appendable =
        builder?.append(value) ?: append(value.toString())

    override fun toString(): String = builder?.toString() ?: first.orEmpty()
}
