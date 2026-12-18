/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.network.sockets.tests

import io.ktor.network.sockets.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import kotlinx.coroutines.*
import kotlin.test.*
import kotlin.use

@OptIn(ExperimentalKtorApi::class)
class DatagramBufferSocketJvmTest {
    @Test
    fun `connected buffer socket receives a truncated datagram after cancellation`() = testSockets { selector ->
        aSocket(selector).udp().bind("127.0.0.1", 0).use { peer ->
            val options = SocketOptions.create().peer().udp()
            val socket = udpConnectBufferReceiver(selector, peer.localAddress, null, options)
            try {
                assertEquals(DatagramReceiveMode.CHANNEL, options.receiveMode)
                val receiver = socket.bound.receiver
                val buffer = ByteArray(5) { -1 }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    receiver.receiveInto(buffer, 1, 2)
                }.cancelAndJoin()

                peer.send(
                    Datagram(
                        buildPacket { writeFully(byteArrayOf(21, 22, 23)) },
                        socket.bound.localAddress()
                    )
                )

                val result = receiver.receiveInto(buffer, 1, 2)
                assertEquals(2, result.byteCount)
                assertEquals(peer.localAddress, result.senderAddress)
                assertContentEquals(byteArrayOf(-1, 21, 22, -1, -1), buffer)
            } finally {
                socket.bound.close()
            }
        }
    }
}
