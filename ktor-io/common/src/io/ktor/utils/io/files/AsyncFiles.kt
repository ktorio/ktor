/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.files

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ExperimentalKtorApi
import io.ktor.utils.io.RawSourceChannel
import io.ktor.utils.io.ioDispatcher
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path

/**
 * Opens [path] in this file system and returns a channel that reads its contents.
 *
 * @param path the file to read.
 * @return a channel that provides the file contents.
 */
@ExperimentalKtorApi
public fun FileSystem.byteReadChannel(path: Path): ByteReadChannel =
    if (supportsAsyncFileIo()) {
        byteReadChannelNative(path)
    } else {
        RawSourceChannel(source(path), ioDispatcher())
    }

/**
 * Opens [path] in this file system and returns a channel that reads the specified inclusive range.
 *
 * @param path the file to read.
 * @param range the inclusive byte range to read. A range that extends past the end of the file is truncated.
 * @return a channel that provides the selected file contents.
 */
@ExperimentalKtorApi
public fun FileSystem.byteReadChannel(path: Path, range: LongRange): ByteReadChannel {
    require(range.first >= 0L) { "Range start must not be negative: ${range.first}" }
    return if (supportsAsyncFileIo()) {
        byteReadChannelNative(path, range)
    } else {
        byteReadChannelFallback(path, range)
    }
}

internal fun FileSystem.byteReadChannelFallback(path: Path, range: LongRange): ByteReadChannel =
    RawSourceChannel(RangedSource(source(path), range), ioDispatcher())

private class RangedSource(
    private val source: RawSource,
    range: LongRange
) : RawSource {
    private val discardBuffer = Buffer()
    private var skipRemaining = range.first
    private var bytesRemaining = range.remainingBytes()

    override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        if (byteCount == 0L) return 0L
        if (bytesRemaining == 0L) return -1L

        while (skipRemaining > 0L) {
            val skipped = source.readAtMostTo(discardBuffer, minOf(skipRemaining, SKIP_BUFFER_SIZE))
            if (skipped <= 0L) return skipped
            discardBuffer.clear()
            skipRemaining -= skipped
        }

        val read = source.readAtMostTo(sink, minOf(byteCount, bytesRemaining))
        if (read > 0L) bytesRemaining -= read
        return read
    }

    override fun close() {
        source.close()
    }

    private fun LongRange.remainingBytes(): Long {
        if (isEmpty()) return 0L
        val difference = last - first
        return if (difference == Long.MAX_VALUE) Long.MAX_VALUE else difference + 1L
    }

    private companion object {
        const val SKIP_BUFFER_SIZE = 8 * 1024L
    }
}

internal expect fun FileSystem.supportsAsyncFileIo(): Boolean

internal expect fun FileSystem.byteReadChannelNative(path: Path): ByteReadChannel

internal expect fun FileSystem.byteReadChannelNative(path: Path, range: LongRange): ByteReadChannel
