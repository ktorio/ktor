/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.server.netty.cio

import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import io.netty.buffer.*
import io.netty.channel.*
import io.netty.handler.codec.http.*
import io.netty.handler.timeout.*
import io.netty.util.*
import kotlinx.atomicfu.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.io.Source
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.coroutines.*

internal class RequestBodyHandler(
    val context: ChannelHandlerContext,
    private val hasActiveCalls: () -> Boolean
) : ChannelInboundHandlerAdapter(), CoroutineScope {
    private val handlerJob = CompletableDeferred<Nothing>()
    private val buffersInProcessingCount = atomic(0)

    private val queue = Channel<Any>(Channel.UNLIMITED)

    private var bytesSinceReadDemand = 0L
    private var hasOpenBody = false
    private val readAllocator = BodyAwareRecvByteBufAllocator.of(context.channel())

    private object Upgrade

    private object ReadDemand

    private class RequestBodyChannel(
        val writeChannel: ByteChannel,
        val readChannel: CountedByteReadChannel
    ) {
        var writtenBytes: Long = 0
        var unflushedBytes: Int = 0
        var drainedAfterCallCompletionBytes: Long = 0

        val unreadBytes: Long
            get() = writtenBytes - readChannel.totalBytesRead
    }

    override val coroutineContext: CoroutineContext get() = handlerJob

    private val job = launch(context.executor().asCoroutineDispatcher(), start = CoroutineStart.LAZY) {
        var current: RequestBodyChannel? = null
        var upgraded = false

        try {
            while (true) {
                var event = queue.tryReceive().getOrNull()
                if (event == null) {
                    current?.flush()
                    event = queue.receiveCatching().getOrNull()
                }

                event ?: break

                when (event) {
                    is ByteBufHolder -> {
                        val channel = current ?: error("No current channel but received a byte buf")
                        val length = event.content().readableBytes()
                        processContent(
                            channel,
                            event,
                            shouldEnforceUnreadLimit = !upgraded
                        )

                        if (!upgraded && event is LastHttpContent) {
                            current.writeChannel.flushAndClose()
                            current = null
                            hasOpenBody = false
                            bytesSinceReadDemand = 0
                            readAllocator?.isReadCapped = true
                        }
                        requestMoreEvents(upgraded, length)
                    }

                    is ByteBuf -> {
                        val channel = current ?: error("No current channel but received a byte buf")
                        val length = event.readableBytes()
                        processContent(
                            channel,
                            event,
                            shouldEnforceUnreadLimit = !upgraded
                        )
                        requestMoreEvents(upgraded, length)
                    }

                    is ReadDemand -> {
                        bytesSinceReadDemand = 0
                        val channel = current
                        val isCallActive = hasActiveCalls()
                        if (!upgraded && channel != null && !isCallActive) {
                            if (channel.unreadBytes > MAX_UNREAD_REQUEST_BODY_SIZE) closeUnreadRequest()
                        }
                        val isBodyRequested = channel != null && isCallActive
                        if (upgraded || isBodyRequested) readAllocator?.isReadCapped = false
                        if (buffersInProcessingCount.value == 0) context.read()
                    }

                    is RequestBodyChannel -> {
                        current?.writeChannel?.flushAndClose()
                        current = event
                        bytesSinceReadDemand = BODY_READ_AHEAD_BYTES
                    }

                    is Upgrade -> {
                        upgraded = true
                    }
                }
            }
        } catch (t: Throwable) {
            queue.close(t)
            current?.writeChannel?.close(t)
        } finally {
            current?.writeChannel?.flushAndClose()
            queue.close()
            consumeAndReleaseQueue()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun upgrade(): ByteReadChannel {
        val result = queue.trySend(Upgrade)
        if (result.isSuccess) return newChannel()

        if (queue.isClosedForSend) {
            throw CancellationException("HTTP pipeline has been terminated.", result.exceptionOrNull())
        }
        throw IllegalStateException(
            "Unable to start request processing: failed to offer " +
                "$Upgrade to the HTTP pipeline queue. " +
                "Queue closed: ${queue.isClosedForSend}"
        )
    }

    /**
     * Resumes reading after the connection's calls have completed, so a request body left unread is drained
     * or the connection is closed.
     */
    fun onCallsCompleted() {
        if (hasOpenBody) queue.trySend(ReadDemand)
    }

    fun newChannel(): ByteReadChannel {
        hasOpenBody = true
        readAllocator?.isReadCapped = true
        val writeChannel = ByteChannel()
        val source = DemandReadChannel(writeChannel) { queue.trySend(ReadDemand) }
        val readChannel = source.counted()
        val requestBodyChannel = RequestBodyChannel(writeChannel, readChannel)
        tryOfferChannelOrToken(requestBodyChannel)
        return readChannel
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun tryOfferChannelOrToken(token: Any) {
        val result = queue.trySend(token)
        if (result.isSuccess) return

        if (queue.isClosedForSend) {
            throw CancellationException("HTTP pipeline has been terminated.", result.exceptionOrNull())
        }

        throw IllegalStateException(
            "Unable to start request processing: failed to offer " +
                "$token to the HTTP pipeline queue. " +
                "Queue closed: ${queue.isClosedForSend}"
        )
    }

    fun close() {
        queue.close()
    }

    override fun channelRead(context: ChannelHandlerContext, msg: Any?) {
        when (msg) {
            is ByteBufHolder -> handleBytesRead(msg)
            is ByteBuf -> handleBytesRead(msg)
            else -> context.fireChannelRead(msg)
        }
    }

    private suspend fun processContent(
        current: RequestBodyChannel,
        event: ByteBufHolder,
        shouldEnforceUnreadLimit: Boolean
    ) {
        try {
            val buf = event.content()
            copy(buf, current, shouldEnforceUnreadLimit)
        } finally {
            event.release()
        }
    }

    private suspend fun processContent(
        current: RequestBodyChannel,
        buf: ByteBuf,
        shouldEnforceUnreadLimit: Boolean
    ) {
        try {
            copy(buf, current, shouldEnforceUnreadLimit)
        } finally {
            buf.release()
        }
    }

    /**
     * Asks for the next socket read once all received buffers are processed. A request body is not read from the
     * socket until its reader asks for data, and then only [BODY_READ_AHEAD_BYTES] ahead of it; the next
     * [ReadDemand] resumes reading. A body left unread by completed calls keeps being read so it can be drained.
     */
    private fun requestMoreEvents(isUpgraded: Boolean, processedBytes: Int) {
        bytesSinceReadDemand += processedBytes
        if (buffersInProcessingCount.decrementAndGet() != 0) return
        val isReaderPending = isUpgraded || hasActiveCalls()
        if (isReaderPending && bytesSinceReadDemand >= BODY_READ_AHEAD_BYTES) return
        context.read()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun consumeAndReleaseQueue() {
        while (!queue.isEmpty) {
            val e = try {
                queue.tryReceive().getOrNull()
            } catch (t: Throwable) {
                null
            } ?: break

            when (e) {
                is RequestBodyChannel -> e.writeChannel.close()

                is ReferenceCounted -> e.release()

                else -> {
                }
            }
        }
    }

    private suspend fun copy(
        buf: ByteBuf,
        dst: RequestBodyChannel,
        shouldEnforceUnreadLimit: Boolean
    ) {
        val length = buf.readableBytes()
        if (length == 0) return

        val isCallActive = hasActiveCalls()
        val totalBufferedBytes = dst.unreadBytes + length
        if (shouldEnforceUnreadLimit && !isCallActive) {
            dst.drainedAfterCallCompletionBytes += length
            if (dst.drainedAfterCallCompletionBytes > MAX_UNREAD_REQUEST_BODY_SIZE) closeUnreadRequest()
            if (totalBufferedBytes > MAX_UNREAD_REQUEST_BODY_SIZE) closeUnreadRequest()
        }
        val buffer = buf.internalNioBuffer(buf.readerIndex(), length)
        dst.writtenBytes += length
        dst.write(buffer)
    }

    @OptIn(InternalAPI::class)
    private suspend fun RequestBodyChannel.write(buffer: ByteBuffer) {
        unflushedBytes += buffer.remaining()
        writeChannel.writeBuffer.writeByteBuffer(buffer)
        if (unflushedBytes >= FLUSH_THRESHOLD_BYTES) flush()
    }

    private suspend fun RequestBodyChannel.flush() {
        unflushedBytes = 0
        writeChannel.flush()
    }

    private fun closeUnreadRequest(): Nothing {
        context.close()
        throw IOException("Unread request body exceeded the buffer limit")
    }

    private fun handleBytesRead(content: ReferenceCounted) {
        buffersInProcessingCount.incrementAndGet()
        if (!queue.trySend(content).isSuccess) {
            content.release()
            throw IllegalStateException("Unable to process received buffer: queue offer failed")
        }
    }

    @Suppress("OverridingDeprecatedMember")
    override fun exceptionCaught(ctx: ChannelHandlerContext?, cause: Throwable) {
        when (cause) {
            is ReadTimeoutException -> {
                ctx?.fireExceptionCaught(cause)
            }

            else -> {
                handlerJob.completeExceptionally(cause)
                queue.close(cause)
            }
        }
    }

    override fun handlerRemoved(ctx: ChannelHandlerContext?) {
        readAllocator?.isReadCapped = false
        if (queue.close() && job.isCompleted) {
            consumeAndReleaseQueue()
            handlerJob.cancel()
        }
    }

    override fun handlerAdded(ctx: ChannelHandlerContext?) {
        job.start()
    }

    private companion object {
        private const val MAX_UNREAD_REQUEST_BODY_SIZE = 64 * 1024L
        private const val FLUSH_THRESHOLD_BYTES = 64 * 1024
        private const val BODY_READ_AHEAD_BYTES = 64 * 1024L
    }
}

/**
 * Reads a request body or an upgraded connection's input and calls [onReadDemand] whenever the reader runs out of
 * buffered bytes.
 */
private class DemandReadChannel(
    private val delegate: ByteChannel,
    private val onReadDemand: () -> Unit
) : ByteReadChannel {
    override val closedCause: Throwable?
        get() = delegate.closedCause

    override val isClosedForRead: Boolean
        get() = delegate.isClosedForRead

    @InternalAPI
    override val readBuffer: Source
        get() = delegate.readBuffer

    override suspend fun awaitContent(min: Int): Boolean {
        if (delegate.availableForRead < min) onReadDemand()
        return delegate.awaitContent(min)
    }

    override fun cancel(cause: Throwable?) {
        delegate.cancel(cause)
    }
}
