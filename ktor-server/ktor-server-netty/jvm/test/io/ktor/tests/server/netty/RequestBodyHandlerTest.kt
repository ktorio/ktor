/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.server.netty.cio.*
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import kotlin.test.Test
import kotlin.test.assertEquals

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

    private fun EmbeddedChannel.runTasksFor(rounds: Int) {
        repeat(rounds) {
            runPendingTasks()
            runScheduledPendingTasks()
            Thread.sleep(2)
        }
    }

    private companion object {
        private const val BUFFER_COUNT = 40
        private const val ROUNDS = 20
    }
}
