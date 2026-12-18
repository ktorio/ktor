/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io

import io.ktor.utils.io.core.*
import kotlinx.io.*

public fun ByteWriteChannel.counted(): CountedByteWriteChannel = CountedByteWriteChannel(this)

public class CountedByteWriteChannel(private val delegate: ByteWriteChannel) : ByteWriteChannel {
    @OptIn(InternalAPI::class)
    private var initial = delegate.writeBuffer.size
    private var flushedCount = 0

    public override val autoFlush: Boolean
        get() = delegate.autoFlush

    @OptIn(InternalAPI::class)
    public val totalBytesWritten: Long
        get() {
            // Bytes still buffered in a closed channel will never be written, and its buffer can't be accessed
            val pending = if (delegate.isClosedForWrite) 0 else writeBuffer.size - initial
            return (flushedCount + pending).toLong()
        }

    override val isClosedForWrite: Boolean
        get() = delegate.isClosedForWrite
    override val closedCause: Throwable?
        get() = delegate.closedCause

    @InternalAPI
    override val writeBuffer: Sink
        get() = delegate.writeBuffer

    @OptIn(InternalAPI::class)
    override suspend fun flush() {
        flushedCount += writeBuffer.size
        delegate.flush()
        initial = if (delegate.isClosedForWrite) 0 else writeBuffer.size
    }

    override suspend fun flushAndClose() {
        delegate.flushAndClose()
    }

    override fun cancel(cause: Throwable?) {
        delegate.cancel(cause)
    }
}
