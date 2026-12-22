/*
* Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.server.netty

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.netty.http1.*
import io.ktor.utils.io.*
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpVersion
import kotlinx.coroutines.CoroutineName

/**
 * Contains shared constants and helper functions for Netty call handling.
 */
internal object NettyApplicationCallHandler {
    internal val CallHandlerCoroutineName = CoroutineName("call-handler")
}

internal fun NettyHttp1ApplicationRequest.isValid(): Boolean {
    if (httpRequest.decoderResult().isFailure) {
        return false
    }

    if (!headers.contains(HttpHeaders.TransferEncoding)) return true

    val encodings = headers.getAll(HttpHeaders.TransferEncoding) ?: return true
    return encodings.hasValidTransferEncoding()
}

internal fun ChannelHandlerContext.respond400BadRequestHttp1(activeCalls: Collection<NettyHttp1ApplicationCall>) {
    activeCalls.forEach { it.response.markAsSent() }
    writeAndFlush(BAD_REQUEST_RESPONSE.copy()).addListener(ChannelFutureListener.CLOSE)
}

internal fun ChannelHandlerContext.respond400BadRequestHttp1() {
    writeAndFlush(BAD_REQUEST_RESPONSE.copy()).addListener(ChannelFutureListener.CLOSE)
}

internal fun ChannelHandlerContext.respond408RequestTimeoutHttp1(activeCalls: Collection<NettyHttp1ApplicationCall>) {
    // markAsSent() is required here: the call's engine pipeline may still be running and can reach
    // NettyApplicationCall.finish() -> ensureResponseSent() after this raw 408 is written
    activeCalls.forEach { it.response.markAsSent() }
    writeAndFlush(REQUEST_TIMEOUT_RESPONSE.copy()).addListener(ChannelFutureListener.CLOSE)
}

internal fun ChannelHandlerContext.respond431RequestHeaderFieldsTooLargeHttp1(
    activeCalls: Collection<NettyHttp1ApplicationCall>
) {
    activeCalls.forEach { it.response.markAsSent() }
    writeAndFlush(REQUEST_HEADER_FIELDS_TOO_LARGE_RESPONSE.copy()).addListener(ChannelFutureListener.CLOSE)
}

internal fun NettyHttp1ApplicationCall.respondError400BadRequest() {
    logCause()
    response.status(HttpStatusCode.BadRequest)
    response.headers.append(HttpHeaders.ContentLength, "0", safeOnly = false)
    response.headers.append(HttpHeaders.Connection, "close", safeOnly = false)
    response.sendResponse(chunked = false, ByteReadChannel.Empty)
    response.markAsSent()
    finishedEvent.addListener { finished ->
        if (finished.isSuccess) closeAfterLastResponseWrite()
    }
    finish()
}

private fun NettyHttp1ApplicationCall.closeAfterLastResponseWrite() {
    val lastWrite = lastResponseWrite
    if (lastWrite == null) {
        context.close()
        return
    }
    lastWrite.addListener(ChannelFutureListener.CLOSE)
}

private fun NettyHttp1ApplicationCall.logCause() {
    if (application.log.isTraceEnabled) {
        val cause = failureCause ?: return
        application.log.trace("Failed to decode request", cause)
    }
}

private val NettyHttp1ApplicationCall.failureCause: Throwable?
    get() = httpRequest.decoderResult()?.cause()

private val BAD_REQUEST_RESPONSE = createErrorResponse(HttpResponseStatus.BAD_REQUEST)
private val REQUEST_TIMEOUT_RESPONSE = createErrorResponse(HttpResponseStatus.REQUEST_TIMEOUT)
private val REQUEST_HEADER_FIELDS_TOO_LARGE_RESPONSE =
    createErrorResponse(HttpResponseStatus.REQUEST_HEADER_FIELDS_TOO_LARGE)

private fun createErrorResponse(status: HttpResponseStatus): DefaultFullHttpResponse {
    val response = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status)
    response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0)
    response.headers().set(HttpHeaderNames.CONNECTION, "close")
    return response
}
