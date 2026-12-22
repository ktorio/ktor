/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.websocket

import io.ktor.utils.io.InternalAPI
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(InternalAPI::class)
class WebSocketDefaultLimitsTest {
    @Test
    fun `shared frame channel defaults stay unbounded for client engines`() {
        val channelsConfig = WebSocketChannelsConfig()

        assertFalse(channelsConfig.incoming.canSuspend)
        assertFalse(channelsConfig.outgoing.canSuspend)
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
