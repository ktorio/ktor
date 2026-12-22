/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty

import io.netty.buffer.Unpooled
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.MaxMessagesRecvByteBufAllocator
import io.netty.channel.RecvByteBufAllocator
import io.netty.util.ReferenceCountUtil
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

internal class NettyAcceptBacklog(shedDelay: Duration) : ChannelInboundHandlerAdapter() {
    private val shedDelayNanos = shedDelay.inWholeNanoseconds
    private var acceptedInPass = 0
    private var hasBacklog = false
    private var backlogSinceNanos = 0L
    private var normalAcceptsPerPass = 0

    @Volatile
    internal var isShedding: Boolean = false
        private set

    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        acceptedInPass++
        ctx.fireChannelRead(msg)
    }

    override fun channelReadComplete(ctx: ChannelHandlerContext) {
        val allocator: RecvByteBufAllocator = ctx.channel().config().getRecvByteBufAllocator()
        val acceptLimiter = allocator as? MaxMessagesRecvByteBufAllocator
        val maxAcceptedPerPass = acceptLimiter?.maxMessagesPerRead() ?: Int.MAX_VALUE
        val isQueueBackedUp = acceptedInPass >= maxAcceptedPerPass
        onAcceptPassComplete(isQueueBackedUp, System.nanoTime())
        acceptedInPass = 0
        acceptLimiter?.let(::adjustAcceptsPerPass)
        ctx.fireChannelReadComplete()
    }

    private fun adjustAcceptsPerPass(acceptLimiter: MaxMessagesRecvByteBufAllocator) {
        if (normalAcceptsPerPass == 0) normalAcceptsPerPass = acceptLimiter.maxMessagesPerRead()
        val acceptsPerPass = when {
            isShedding -> maxOf(normalAcceptsPerPass, SHEDDING_ACCEPTS_PER_PASS)
            else -> normalAcceptsPerPass
        }
        if (acceptLimiter.maxMessagesPerRead() != acceptsPerPass) acceptLimiter.maxMessagesPerRead(acceptsPerPass)
    }

    internal fun onAcceptPassComplete(isQueueBackedUp: Boolean, nowNanos: Long) {
        if (!isQueueBackedUp) {
            hasBacklog = false
            isShedding = false
            return
        }
        if (!hasBacklog) {
            hasBacklog = true
            backlogSinceNanos = nowNanos
        }
        isShedding = nowNanos - backlogSinceNanos >= shedDelayNanos
    }

    private companion object {
        private const val SHEDDING_ACCEPTS_PER_PASS = 512
    }
}

internal class NettyOverloadRejectHandler : ChannelInboundHandlerAdapter() {
    private var hasResponded = false

    override fun channelActive(ctx: ChannelHandlerContext) {
        ctx.executor().schedule({ ctx.close() }, SILENT_CONNECTION_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        ctx.fireChannelActive()
    }

    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        // Responding only after the request arrives keeps the close from resetting the connection over unread input.
        ReferenceCountUtil.release(msg)
        if (hasResponded) return
        hasResponded = true
        val response = Unpooled.wrappedBuffer(SERVICE_UNAVAILABLE_RESPONSE)
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE)
    }

    @Suppress("OverridingDeprecatedMember")
    override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
        ctx.close()
    }

    private companion object {
        private const val SILENT_CONNECTION_TIMEOUT_MILLIS = 1_000L
        private val SERVICE_UNAVAILABLE_RESPONSE = (
            "HTTP/1.1 503 Service Unavailable\r\n" +
                "Content-Length: 0\r\n" +
                "Retry-After: 1\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
    }
}
