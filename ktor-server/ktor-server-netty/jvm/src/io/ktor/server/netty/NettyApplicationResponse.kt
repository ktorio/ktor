/*
* Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.server.netty

import io.ktor.http.*
import io.ktor.http.HttpHeaders
import io.ktor.http.content.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.request.*
import io.ktor.utils.io.*
import io.netty.channel.*
import io.netty.handler.codec.http.*
import java.io.File
import java.nio.file.FileSystems
import java.util.concurrent.CancellationException
import kotlin.coroutines.*

public abstract class NettyApplicationResponse(
    call: NettyApplicationCall,
    protected val context: ChannelHandlerContext,
    protected val engineContext: CoroutineContext,
    protected val userContext: CoroutineContext
) : BaseApplicationResponse(call) {

    /**
     * Promise set success when the response is ready to read or failed if a response is cancelled
     */
    internal val responseReady: ChannelPromise = context.newPromise()

    public lateinit var responseMessage: Any

    @Volatile
    protected var responseMessageSent: Boolean = false

    internal var responseChannel: ByteReadChannel = ByteReadChannel.Empty

    internal var responseFile: File? = null

    private val canRespond: Boolean
        get() = !responseMessageSent && context.channel().isActive

    override suspend fun respondOutgoingContent(content: OutgoingContent) {
        val file = zeroCopyFileOrNull(content)
        if (file != null) {
            respondFromFile(content, file)
            return
        }
        try {
            super.respondOutgoingContent(content)
        } catch (t: Throwable) {
            val out = responseChannel as? ByteWriteChannel
            out?.close(t)
            throw t
        } finally {
            val out = responseChannel as? ByteWriteChannel
            out?.flushAndClose()
        }
    }

    internal open fun canSendFileRegion(): Boolean = false

    private fun zeroCopyFileOrNull(content: OutgoingContent): File? {
        val file = when (content) {
            is LocalFileContent -> content.file
            is LocalPathContent if content.path.fileSystem == FileSystems.getDefault() -> content.path.toFile()
            else -> return null
        }
        if (call.request.httpMethod == HttpMethod.Head) return null
        val status = content.status ?: status()
        if (status != null && status != HttpStatusCode.OK) return null
        if (!canSendFileRegion()) return null
        return file.takeIf { it.isFile && it.length() > 0 }
    }

    @OptIn(InternalAPI::class)
    private fun respondFromFile(content: OutgoingContent, file: File) {
        commitHeaders(content)
        if (!canRespond) {
            cancelIfChannelNotActive()
            isSent = true
            return
        }
        responseFile = file
        responseMessage = responseMessage(chunked = false, last = false)
        responseReady.setSuccess()
        responseMessageSent = true
        isSent = true
    }

    override suspend fun respondFromBytes(bytes: ByteArray) {
        // Note that it shouldn't set HttpHeaders.ContentLength even if we know it here,
        // because it should've been set by commitHeaders earlier
        val chunked = headers[HttpHeaders.TransferEncoding] == "chunked"

        if (!canRespond) {
            cancelIfChannelNotActive()
            return
        }

        val message = responseMessage(chunked, bytes)
        responseChannel = when (message) {
            is LastHttpContent -> ByteReadChannel.Empty
            else -> ByteReadChannel(bytes)
        }
        responseMessage = message
        responseReady.setSuccess()
        responseMessageSent = true
    }

    override suspend fun responseChannel(): ByteWriteChannel {
        val channel = ByteChannel()
        val chunked = headers[HttpHeaders.TransferEncoding] == "chunked"
        if (!sendResponse(chunked, content = channel)) {
            val cause = CancellationException("Response was cancelled")
            channel.cancel(cause)
            throw cause
        }

        return channel
    }

    override suspend fun respondNoContent(content: OutgoingContent.NoContent) {
        respondFromBytes(EmptyByteArray)
    }

    protected abstract fun responseMessage(chunked: Boolean, last: Boolean): Any

    /**
     * Returns http response object with [data] content
     */
    protected open fun responseMessage(chunked: Boolean, data: ByteArray): Any = responseMessage(chunked, true)

    /**
     * Returns http trailer message
     */
    internal open fun prepareTrailerMessage(): Any? {
        return null
    }

    internal fun sendResponse(chunked: Boolean = true, content: ByteReadChannel): Boolean {
        if (!canRespond) {
            cancelIfChannelNotActive()
            return false
        }

        responseChannel = content
        responseMessage = when {
            content.isClosedForRead -> {
                responseMessage(chunked = false, data = EmptyByteArray)
            }

            else -> {
                responseMessage(chunked, last = false)
            }
        }
        responseReady.setSuccess()
        responseMessageSent = true
        return true
    }

    internal fun ensureResponseSent() {
        sendResponse(content = ByteReadChannel.Empty)
    }

    /**
     * Marks the call as answered when the response was completed at the channel level without going
     * through [respondOutgoingContent] — either because an internal response was sent directly
     * (for example, the built-in 400 for a malformed request or the built-in 408 for a read timeout),
     * or because the response was given up on entirely (see [cancel]).
     * If not called, the response will not be marked as sent, and a later failure could try to respond again and hit
     * the "already completed" guard in [io.ktor.server.netty.http1.NettyHttp1ApplicationResponse].
     */
    internal fun markAsSent() {
        responseMessageSent = true
        @OptIn(InternalAPI::class)
        isSent = true
    }

    internal fun close() {
        val existingChannel = responseChannel
        if (existingChannel is ByteWriteChannel) {
            existingChannel.close(cause = null)
            responseChannel = ByteReadChannel.Empty
        }

        ensureResponseSent()
        // we don't need to suspendAwait() here as it handled in NettyApplicationCall
        // while close only does flush() and doesn't terminate connection
    }

    private fun cancelIfChannelNotActive() {
        if (!context.channel().isActive) {
            cancel()
        }
    }

    public fun cancel() {
        if (!responseMessageSent) {
            responseChannel = ByteReadChannel.Empty
            responseReady.tryFailure(CancellationException("Response was cancelled"))
            markAsSent()
        }
    }

    public companion object {
        private val EmptyByteArray = ByteArray(0)

        public val responseStatusCache: Array<HttpResponseStatus?> = HttpStatusCode.allStatusCodes
            .associateBy { it.value }.let { codes ->
                Array(1000) {
                    if (it in codes.keys) HttpResponseStatus(it, codes[it]!!.description) else null
                }
            }
    }
}
