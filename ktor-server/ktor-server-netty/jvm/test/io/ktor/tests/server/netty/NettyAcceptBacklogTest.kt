/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.tests.server.netty

import io.ktor.server.netty.*
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class NettyAcceptBacklogTest {

    @Test
    fun `sheds only after the accept queue stays backed up for the configured time`() {
        val backlog = NettyAcceptBacklog(500.milliseconds)

        backlog.onAcceptPassComplete(isQueueBackedUp = true, nowNanos = 0)
        assertFalse(backlog.isShedding)
        backlog.onAcceptPassComplete(isQueueBackedUp = true, nowNanos = 400.milliseconds.inWholeNanoseconds)
        assertFalse(backlog.isShedding)
        backlog.onAcceptPassComplete(isQueueBackedUp = true, nowNanos = 500.milliseconds.inWholeNanoseconds)
        assertTrue(backlog.isShedding)
    }

    @Test
    fun `stops shedding as soon as an accept pass drains the queue`() {
        val backlog = NettyAcceptBacklog(500.milliseconds)
        backlog.onAcceptPassComplete(isQueueBackedUp = true, nowNanos = 0)
        backlog.onAcceptPassComplete(isQueueBackedUp = true, nowNanos = 600.milliseconds.inWholeNanoseconds)

        backlog.onAcceptPassComplete(isQueueBackedUp = false, nowNanos = 700.milliseconds.inWholeNanoseconds)
        assertFalse(backlog.isShedding)
        backlog.onAcceptPassComplete(isQueueBackedUp = true, nowNanos = 800.milliseconds.inWholeNanoseconds)
        assertFalse(backlog.isShedding)
    }

    @Test
    fun `shed connection is answered with 503 and closed after its request arrives`() {
        val channel = EmbeddedChannel(NettyOverloadRejectHandler())
        val request = Unpooled.copiedBuffer("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n", Charsets.US_ASCII)

        channel.writeInbound(request)
        val response = channel.readOutbound<ByteBuf>()
        val responseText = response.toString(Charsets.US_ASCII)
        response.release()

        assertContains(responseText, "HTTP/1.1 503 Service Unavailable")
        assertContains(responseText, "Connection: close")
        assertFalse(channel.isOpen)
        channel.finishAndReleaseAll()
    }
}
