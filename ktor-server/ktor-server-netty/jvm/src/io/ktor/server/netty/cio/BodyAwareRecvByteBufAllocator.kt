/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty.cio

import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufAllocator
import io.netty.channel.AdaptiveRecvByteBufAllocator
import io.netty.channel.Channel
import io.netty.channel.MaxMessagesRecvByteBufAllocator
import io.netty.channel.RecvByteBufAllocator

/**
 * Wraps a connection's [AdaptiveRecvByteBufAllocator] so that socket reads stay at most [CAPPED_READ_BYTES] while
 * [isReadCapped] is set. HTTP/1 sets it while a request body is not yet requested by its reader, so a connection
 * whose call waits before reading its body holds only a small read instead of a full adaptive read.
 * Accessed only from the channel's event loop.
 */
internal class BodyAwareRecvByteBufAllocator(
    private val delegate: AdaptiveRecvByteBufAllocator
) : MaxMessagesRecvByteBufAllocator by delegate {
    var isReadCapped: Boolean = false

    override fun newHandle(): RecvByteBufAllocator.Handle {
        val handle = delegate.newHandle() as RecvByteBufAllocator.ExtendedHandle
        return CappedHandle(handle)
    }

    private inner class CappedHandle(
        private val handle: RecvByteBufAllocator.ExtendedHandle
    ) : RecvByteBufAllocator.ExtendedHandle by handle {
        override fun allocate(alloc: ByteBufAllocator): ByteBuf = alloc.ioBuffer(guess())

        override fun guess(): Int {
            val adaptiveGuess = handle.guess()
            return if (isReadCapped) minOf(adaptiveGuess, CAPPED_READ_BYTES) else adaptiveGuess
        }
    }

    companion object {
        private const val CAPPED_READ_BYTES = 4 * 1024

        /**
         * Installs the allocator on [channel] when it uses the default adaptive allocator; a custom allocator is kept.
         */
        fun installOn(channel: Channel) {
            val config = channel.config()
            val allocator: RecvByteBufAllocator = config.getRecvByteBufAllocator()
            if (allocator.javaClass != AdaptiveRecvByteBufAllocator::class.java) return
            config.setRecvByteBufAllocator(BodyAwareRecvByteBufAllocator(allocator as AdaptiveRecvByteBufAllocator))
        }

        fun of(channel: Channel): BodyAwareRecvByteBufAllocator? =
            channel.config().getRecvByteBufAllocator<RecvByteBufAllocator>() as? BodyAwareRecvByteBufAllocator
    }
}
