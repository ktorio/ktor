/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.server.netty.cio

import io.ktor.http.*
import io.ktor.server.netty.*
import io.ktor.util.cio.*
import io.ktor.utils.io.*
import io.netty.channel.Channel
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import io.netty.channel.DefaultFileRegion
import io.netty.handler.codec.http.FullHttpResponse
import io.netty.handler.codec.http.HttpResponse
import io.netty.handler.codec.http.HttpUtil
import io.netty.handler.codec.http2.Http2HeadersFrame
import io.netty.handler.codec.http2.Http2StreamChannel
import io.netty.handler.codec.http3.Http3HeadersFrame
import io.netty.util.AttributeKey
import kotlinx.atomicfu.AtomicBoolean
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.io.readAtMostTo
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext

private const val UNFLUSHED_LIMIT = 65536

// Matches the default HTTP/2 max frame size, so each write is a single contiguous buffer that fills one frame.
// Smaller writes get coalesced by Netty into CompositeByteBufs, whose nioBuffer() copies into heap arrays.
internal const val READ_CHUNK_SIZE = 16384
private val http2FlushCoalescerKey =
    AttributeKey.valueOf<Http2FlushCoalescer>("ktor.netty.http2.flushCoalescer")

/**
 * Contains methods for handling HTTP responses with Netty.
 *
 * The pipeline serializes response writes in request order and flushes pending writes once the
 * channel read cycle is complete.
 *
 * @property context Netty channel context used to write, flush, read from, and close the channel.
 * @property httpHandlerState Shared state used to coordinate request counters, read-completion state,
 *                            and back-pressure decisions for the handler.
 * @property coroutineContext Coroutine context used to launch response body writer coroutines.
 * @property onFailure Optional action invoked after a failed call's counters are decremented. For HTTP/2, this is
 *                     used to trigger [flushIfNeeded] on the most-recently-created pipeline (which may differ from
 *                     `this` due to the shared-handler-per-stream design), so that any of its pending writes are
 *                     flushed regardless of thread-scheduling order.
 */
internal class NettyHttpResponsePipeline(
    private val context: ChannelHandlerContext,
    private val httpHandlerState: NettyHttpHandlerState,
    override var coroutineContext: CoroutineContext,
    private val onFailure: (() -> Unit)? = null
) : CoroutineScope {
    /**
     * True if there is unflushed written data in channel
     */
    private val isDataNotFlushed: AtomicBoolean = atomic(false)

    /**
     * Represents promise which is marked as success when the last read request is handled.
     * Marked as fail when last read request is failed.
     * Default value is success on purpose to start first request handle
     */
    private var previousCallHandled: ChannelPromise = context.newPromise().also {
        it.setSuccess()
    }

    /** Flush if all is true:
     * - there is some unflushed data
     * - nothing to read from the channel
     *
     * Flushing never reorders already-written data (Netty's outbound buffer is FIFO), so it is always safe
     * to flush as soon as the current read cycle is done, regardless of how many other requests on this
     * connection are still being computed or written.
     */
    internal fun flushIfNeeded() {
        if (isDataNotFlushed.value && httpHandlerState.isChannelReadCompleted.value) {
            context.flushCoalesced()
            isDataNotFlushed.compareAndSet(expect = true, update = false)
        }
    }

    internal fun processResponse(call: NettyApplicationCall) {
        call.previousCallFinished = previousCallHandled
        call.finishedEvent = context.newPromise()
        previousCallHandled = call.finishedEvent

        call.initResponseWriteJob()

        processElement(call)
    }

    private fun processElement(call: NettyApplicationCall) = setOnResponseReadyHandler(call) {
        try {
            handleRequestMessage(call)
        } catch (actualException: Throwable) {
            respondWithFailure(call, actualException)
        } finally {
            // On the failure path above, responseWriteJob is already cancelled by respondWithFailure;
            // completing it here again is then a no-op. On the (overwhelmingly common) success path,
            // this is the actual completion signal, so it goes through complete()'s fast path rather
            // than cancel()'s always-slow-path Finishing/exception-aggregation machinery.
            call.completeResponseWriteJob()
        }
    }

    /**
     * Process [call] with [block] when the response is ready and previous call is successfully processed.
     * [call] won't be processed with [block] if previous call is failed.
     */
    private fun setOnResponseReadyHandler(call: NettyApplicationCall, block: () -> Unit) {
        call.response.responseReady.addListener responseFlag@{ responseFlagResult ->
            call.previousCallFinished.addListener waitPreviousCall@{ previousCallResult ->
                if (!previousCallResult.isSuccess) {
                    respondWithFailure(call, previousCallResult.cause())
                    return@waitPreviousCall
                }
                if (!responseFlagResult.isSuccess) {
                    respondWithFailure(call, responseFlagResult.cause())
                    return@waitPreviousCall
                }
                block.invoke()
            }
        }
    }

    private fun respondWithFailure(call: NettyApplicationCall, actualException: Throwable) {
        val t = when {
            actualException is IOException && actualException !is ChannelIOException ->
                ChannelWriteException(exception = actualException)

            else -> actualException
        }

        call.releaseActiveRequestSlot(httpHandlerState, context)

        flushIfNeeded()
        onFailure?.invoke()
        call.response.responseChannel.cancel(t)
        call.responseWriteJob.cancel()
        call.response.cancel()
        call.dispose()
        call.finishedEvent.setFailure(t)
        context.close()
    }

    private fun respondWithUpgrade(call: NettyApplicationCall, responseMessage: Any): ChannelFuture {
        val future = context.write(responseMessage)
        call.upgrade(context)
        call.isByteBufferContent = true

        context.flushCoalesced()
        isDataNotFlushed.compareAndSet(expect = true, update = false)
        return future
    }

    /**
     * Writes the [lastMessage] to the channel, schedules flush and close the channel if needed
     */
    private fun handleLastResponseMessage(
        call: NettyApplicationCall,
        lastMessage: Any?,
        lastFuture: ChannelFuture
    ) {
        val prepareForClose = call.isContextCloseRequired() &&
            (!call.request.keepAlive || call.response.isUpgradeResponse())

        val lastMessageFuture = if (lastMessage != null) {
            val future = context.write(lastMessage)
            isDataNotFlushed.compareAndSet(expect = false, update = true)
            future
        } else {
            null
        }

        val lastResponseWrite = lastMessageFuture ?: lastFuture
        call.lastResponseWrite = lastResponseWrite
        call.releaseActiveRequestSlot(httpHandlerState, context)
        call.finishedEvent.setSuccess()

        if (prepareForClose) {
            close(call, lastResponseWrite)
            return
        }
        scheduleFlush()
    }

    fun close(call: NettyApplicationCall, lastFuture: ChannelFuture) {
        if (context.channel() is Http2StreamChannel) {
            context.flushCoalesced()
        } else {
            call.flushBeforeClose(context, lastFuture)
        }
        isDataNotFlushed.compareAndSet(expect = true, update = false)
        lastFuture.addListener {
            context.close()
        }
    }

    private fun scheduleFlush() {
        context.executor().execute {
            flushIfNeeded()
        }
    }

    /**
     * Gets the request message and decides how it should be handled
     */
    private fun handleRequestMessage(call: NettyApplicationCall) {
        val responseMessage = call.response.responseMessage
        val response = call.response

        val requestMessageFuture = if (response.isUpgradeResponse()) {
            respondWithUpgrade(call, responseMessage)
        } else {
            respondWithHeader(responseMessage)
        }

        if (responseMessage is FullHttpResponse) {
            return handleLastResponseMessage(call, null, requestMessageFuture)
        } else if (responseMessage is Http2HeadersFrame && responseMessage.isEndStream) {
            return handleLastResponseMessage(call, null, requestMessageFuture)
        }

        val responseFile = response.responseFile
        if (responseFile != null && responseMessage is HttpResponse) {
            return respondWithFile(call, response, responseFile, responseMessage)
        }

        val responseChannel = response.responseChannel
        val bodySize = when {
            responseChannel === ByteReadChannel.Empty -> 0
            responseMessage is HttpResponse -> responseMessage.headers().getInt("Content-Length", -1)
            responseMessage is Http2HeadersFrame -> responseMessage.headers().getInt("content-length", -1)
            responseMessage is Http3HeadersFrame -> responseMessage.headers().getInt("content-length", -1)
            else -> -1
        }

        launch(context.executor().asCoroutineDispatcher(), start = CoroutineStart.UNDISPATCHED) {
            respondWithBodyAndTrailerMessage(
                call,
                response,
                bodySize,
                requestMessageFuture
            )
        }
    }

    private fun respondWithFile(
        call: NettyApplicationCall,
        response: NettyApplicationResponse,
        file: File,
        responseMessage: HttpResponse
    ) {
        val length = HttpUtil.getContentLength(responseMessage, file.length())
        val future = context.write(DefaultFileRegion(file, 0, length))
        isDataNotFlushed.compareAndSet(expect = false, update = true)
        val lastMessage = response.prepareTrailerMessage() ?: call.prepareEndOfStreamMessage(false)
        handleLastResponseMessage(call, lastMessage, future)
    }

    /**
     * Writes response header to the channel and makes a flush
     * if client is waiting for the response header
     */
    private fun respondWithHeader(responseMessage: Any): ChannelFuture {
        return if (isHeaderFlushNeeded()) {
            val future = context.writeAndFlushCoalesced(responseMessage)
            isDataNotFlushed.compareAndSet(expect = true, update = false)
            future
        } else {
            val future = context.write(responseMessage)
            isDataNotFlushed.compareAndSet(expect = false, update = true)
            future
        }
    }

    /**
     * True if client is waiting for response header, false otherwise
     */
    private fun isHeaderFlushNeeded(): Boolean {
        val activeRequestsValue = httpHandlerState.activeRequests.value
        return httpHandlerState.isChannelReadCompleted.value &&
            !httpHandlerState.isCurrentRequestFullyRead.value &&
            activeRequestsValue == 1L
    }

    /**
     * Writes response body of size [bodySize] and trailer message to the channel and makes flush if needed
     */
    private suspend fun respondWithBodyAndTrailerMessage(
        call: NettyApplicationCall,
        response: NettyApplicationResponse,
        bodySize: Int,
        requestMessageFuture: ChannelFuture
    ) {
        try {
            when (bodySize) {
                0 -> respondWithEmptyBody(call, requestMessageFuture)
                in 1..65536 -> respondWithSmallBody(call, response, bodySize)
                -1 -> respondBodyWithFlushOnLimitOrEmptyChannel(call, response, requestMessageFuture)
                else -> respondBodyWithFlushOnLimit(call, response, requestMessageFuture)
            }
        } catch (actualException: Throwable) {
            respondWithFailure(call, actualException)
        }
    }

    /**
     * Writes trailer message to the channel and makes flush if needed when response body is empty.
     */
    private fun respondWithEmptyBody(call: NettyApplicationCall, lastFuture: ChannelFuture) {
        return handleLastResponseMessage(call, call.prepareEndOfStreamMessage(false), lastFuture)
    }

    /**
     * Writes body and trailer message to the channel if response body size is up to 65536 bytes.
     * Makes flush if needed.
     */
    private suspend fun respondWithSmallBody(
        call: NettyApplicationCall,
        response: NettyApplicationResponse,
        size: Int
    ) {
        val buffer = context.alloc().ioBuffer(size)
        val channel = response.responseChannel
        val start = buffer.writerIndex()
        try {
            channel.readFully(buffer.nioBuffer(start, buffer.writableBytes()))
            buffer.writerIndex(start + size)
        } catch (e: Exception) {
            buffer.release()
            throw e
        }

        val future = context.write(call.prepareMessage(buffer, true))
        isDataNotFlushed.compareAndSet(expect = false, update = true)

        val lastMessage = response.prepareTrailerMessage() ?: call.prepareEndOfStreamMessage(true)

        handleLastResponseMessage(call, lastMessage, future)
    }

    /**
     * Writes body and trailer message to the channel if body size is more than 65536 bytes.
     * Makes flush only when limit of written bytes is reached.
     */
    private suspend fun respondBodyWithFlushOnLimit(
        call: NettyApplicationCall,
        response: NettyApplicationResponse,
        requestMessageFuture: ChannelFuture
    ) = respondWithBigBody(call, response, requestMessageFuture) { _, unflushedBytes ->
        unflushedBytes >= UNFLUSHED_LIMIT
    }

    /**
     * Writes body and trailer message to the channel if body size is unknown.
     * Makes flush when there is nothing to read from the response channel or
     * limit of written bytes is reached.
     */
    private suspend fun respondBodyWithFlushOnLimitOrEmptyChannel(
        call: NettyApplicationCall,
        response: NettyApplicationResponse,
        requestMessageFuture: ChannelFuture
    ) = respondWithBigBody(call, response, requestMessageFuture) { channel, unflushedBytes ->
        unflushedBytes >= UNFLUSHED_LIMIT || channel.availableForRead == 0
    }

    @OptIn(InternalAPI::class)
    private suspend fun respondWithBigBody(
        call: NettyApplicationCall,
        response: NettyApplicationResponse,
        requestMessageFuture: ChannelFuture,
        shouldFlush: ShouldFlush
    ) {
        val channel = response.responseChannel
        val isUpgrade = response.isUpgradeResponse()

        var unflushedBytes = 0
        var lastFuture: ChannelFuture = requestMessageFuture

        while (!channel.isClosedForRead) {
            if (channel.availableForRead == 0) {
                channel.awaitContent()
                continue
            }

            val buf = context.alloc().ioBuffer(minOf(channel.availableForRead, READ_CHUNK_SIZE))
            val idx = buf.writerIndex()
            val rc = try {
                var total = 0
                while (buf.writableBytes() > 0 && !channel.readBuffer.exhausted()) {
                    val read = channel.readBuffer.readAtMostTo(
                        buf.internalNioBuffer(idx + total, buf.writableBytes())
                    )
                    if (read <= 0) break
                    total += read
                    buf.writerIndex(idx + total)
                }
                total
            } catch (cause: Throwable) {
                buf.release()
                throw cause
            }
            if (rc <= 0) {
                buf.release()
                continue
            }
            unflushedBytes += rc

            val responseMessage = call.prepareMessage(buf, false)
            if (shouldFlush.invoke(channel, unflushedBytes)) {
                if (!isUpgrade) context.read()
                val future = context.writeAndFlushCoalesced(responseMessage)
                isDataNotFlushed.compareAndSet(expect = true, update = false)
                lastFuture = future
                future.suspendAwait()
                unflushedBytes = 0
            } else {
                lastFuture = context.write(responseMessage)
                isDataNotFlushed.compareAndSet(expect = false, update = true)
            }
        }

        val lastMessage = response.prepareTrailerMessage() ?: call.prepareEndOfStreamMessage(false)
        handleLastResponseMessage(call, lastMessage, lastFuture)
    }
}

private fun ChannelHandlerContext.flushCoalesced() {
    val streamChannel = channel() as? Http2StreamChannel
    if (streamChannel == null) {
        flush()
        return
    }

    val parent = streamChannel.parent()
    val attribute = parent.attr(http2FlushCoalescerKey)
    val coalescer = attribute.get() ?: attribute.setIfAbsent(Http2FlushCoalescer(parent)) ?: attribute.get()!!
    coalescer.flush()
}

private fun ChannelHandlerContext.writeAndFlushCoalesced(message: Any): ChannelFuture {
    if (channel() !is Http2StreamChannel) return writeAndFlush(message)

    val future = write(message)
    flushCoalesced()
    return future
}

private class Http2FlushCoalescer(private val parent: Channel) : Runnable {
    private var flushScheduled = false

    fun flush() {
        if (flushScheduled) return
        flushScheduled = true
        parent.eventLoop().execute(this)
    }

    override fun run() {
        flushScheduled = false
        parent.flush()
    }
}

private fun NettyApplicationResponse.isUpgradeResponse() =
    status()?.value == HttpStatusCode.SwitchingProtocols.value

public class NettyResponsePipelineException(message: String) : Exception(message)

internal fun interface ShouldFlush {
    fun invoke(channel: ByteReadChannel, unflushedBytes: Int): Boolean
}
