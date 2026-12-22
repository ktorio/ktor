/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.websocket

import io.ktor.utils.io.InternalAPI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(InternalAPI::class)
class WebSocketDefaultLimitsTest {
    @Test
    fun `incoming and outgoing frame channels are bounded and suspend`() {
        val channelsConfig = WebSocketChannelsConfig()

        assertEquals(64, channelsConfig.incoming.capacity)
        assertEquals(ChannelOverflow.SUSPEND, channelsConfig.incoming.onOverflow)
        assertEquals(64, channelsConfig.outgoing.capacity)
        assertEquals(ChannelOverflow.SUSPEND, channelsConfig.outgoing.onOverflow)
    }

    @Test
    fun `pinger pong queue stays bounded and drops excess pongs`() {
        val pongs = createPongChannel()

        repeat(1_000) { index ->
            assertTrue(pongs.trySend(Frame.Pong(byteArrayOf(index.toByte()))).isSuccess)
        }

        repeat(8) {
            assertTrue(pongs.tryReceive().isSuccess)
        }
        assertFalse(pongs.tryReceive().isSuccess)
    }
}
