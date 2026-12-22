/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.server.netty.cio.*
import io.ktor.utils.io.*
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RequestBodyHandlerTest {
    @Test
    fun `stalled upgraded input releases queued buffers once its reader is cancelled`() {
        val channel = EmbeddedChannel()
        channel.pipeline().addLast("owner", ChannelInboundHandlerAdapter())
        val handler = RequestBodyHandler(channel.pipeline().context("owner")) { true }
        channel.pipeline().addLast(handler)
        val upgradedInput = handler.upgrade()
        val buffers = List(BUFFER_COUNT) { Unpooled.wrappedBuffer(ByteArray(64 * 1024)) }

        buffers.forEach { channel.writeInbound(it) }
        channel.runTasksFor(ROUNDS)
        upgradedInput.cancel(null)
        channel.runTasksFor(ROUNDS)

        assertEquals(List(BUFFER_COUNT) { 0 }, buffers.map { it.refCnt() })
        channel.finishAndReleaseAll()
    }

    @Test
    fun `upgraded input stops reading the socket until its reader asks for more`() {
        val readCounter = ReadCounter()
        val channel = EmbeddedChannel()
        channel.config().isAutoRead = false
        channel.pipeline().addLast(readCounter)
        channel.pipeline().addLast("owner", ChannelInboundHandlerAdapter())
        val handler = RequestBodyHandler(channel.pipeline().context("owner")) { true }
        channel.pipeline().addLast(handler)
        val upgradedInput = handler.upgrade()
        var deliveredBuffers = 0

        fun deliverRequestedReads() {
            repeat(ROUNDS) {
                if (deliveredBuffers < BUFFER_COUNT && readCounter.reads > deliveredBuffers - 1) {
                    channel.writeInbound(Unpooled.wrappedBuffer(ByteArray(BUFFER_SIZE)))
                    deliveredBuffers++
                }
                channel.runTasksFor(1)
            }
        }

        deliverRequestedReads()
        val deliveredWithoutReader = deliveredBuffers

        val consumedBytes = AtomicLong()
        val reader = thread {
            runBlocking {
                val buffer = ByteArray(BUFFER_SIZE)
                while (consumedBytes.get() < BUFFER_COUNT.toLong() * BUFFER_SIZE) {
                    val read = upgradedInput.readAvailable(buffer)
                    if (read < 0) break
                    consumedBytes.addAndGet(read.toLong())
                }
            }
        }
        repeat(BUFFER_COUNT) { deliverRequestedReads() }
        reader.join(5_000)

        assertTrue(deliveredWithoutReader <= 2, "Read $deliveredWithoutReader buffers ahead of the reader")
        assertEquals(BUFFER_COUNT.toLong() * BUFFER_SIZE, consumedBytes.get())
        upgradedInput.cancel(null)
        channel.runTasksFor(ROUNDS)
        channel.finishAndReleaseAll()
    }

    private class ReadCounter : ChannelOutboundHandlerAdapter() {
        @Volatile
        var reads = 0

        override fun read(ctx: ChannelHandlerContext) {
            reads++
            ctx.read()
        }
    }

    private fun EmbeddedChannel.runTasksFor(rounds: Int) {
        repeat(rounds) {
            runPendingTasks()
            runScheduledPendingTasks()
            Thread.sleep(2)
        }
    }

    private companion object {
        private const val BUFFER_COUNT = 40
        private const val BUFFER_SIZE = 64 * 1024
        private const val ROUNDS = 20
    }
}
