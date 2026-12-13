/*
 * Copyright 2014-2023 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty

import io.netty.channel.*
import io.netty.channel.epoll.*
import io.netty.channel.kqueue.*
import io.netty.channel.nio.*
import io.netty.channel.socket.*
import io.netty.util.concurrent.*
import java.util.Spliterator
import java.util.function.Consumer
import kotlin.reflect.*

/**
 * Transparently allows for the creation of [EventLoopGroup]'s utilising the optimal implementation for
 * a given operating system, subject to availability, or falling back to NIO if none is available.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.netty.EventLoopGroupProxy)
 */
public class EventLoopGroupProxy(
    public val channel: KClass<out ServerSocketChannel>,
    private val group: EventLoopGroup
) : EventLoopGroup by group {
    override fun ticker(): Ticker? {
        return group.ticker()
    }

    override fun forEach(action: Consumer<in EventExecutor>) {
        group.forEach(action)
    }

    override fun spliterator(): Spliterator<EventExecutor> {
        return group.spliterator()
    }

    public companion object {

        public fun create(parallelism: Int): EventLoopGroupProxy {
            val threadFactory = DefaultThreadFactory(EventLoopGroupProxy::class.java, true)
            val channelClass = getChannelClass()
            val ioHandlerFactory = when {
                KQueue.isAvailable() -> KQueueIoHandler.newFactory()
                Epoll.isAvailable() -> EpollIoHandler.newFactory()
                else -> NioIoHandler.newFactory()
            }

            return EventLoopGroupProxy(
                channelClass,
                MultiThreadIoEventLoopGroup(
                    parallelism,
                    threadFactory,
                    ioHandlerFactory
                )
            )
        }
    }
}
