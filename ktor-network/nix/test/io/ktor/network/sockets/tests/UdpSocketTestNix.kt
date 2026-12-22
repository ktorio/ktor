/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.network.sockets.tests

import io.ktor.network.selector.*
import io.ktor.network.sockets.*
import io.ktor.test.dispatcher.*
import io.ktor.utils.io.core.*
import io.ktor.utils.io.errors.*
import kotlinx.coroutines.*
import platform.posix.*
import kotlin.test.*

class UdpSocketTestNix {

    @Test
    fun testSendOnBrokenSocketFails() = testSockets { selector ->
        val udp = aSocket(selector).udp()
        udp.bind(InetSocketAddress("127.0.0.1", 0)).use { server ->
            val remoteAddress = server.localAddress
            udp.connect(remoteAddress).use { client ->
                // Simulates a socket that iOS reclaimed from a suspended app. Sending must fail with an exception
                // instead of SIGPIPE killing the process. (Some platforms don't raise SIGPIPE for UDP at all.)
                shutdown((client as DatagramSocketNative).descriptor, SHUT_WR)
                assertFailsWith<PosixException> {
                    client.send(Datagram(buildPacket { writeText("ping") }, remoteAddress))
                }
            }
        }
    }

    @Ignore
    @Test
    fun testDescriptorClose() = testSuspend {
        val selector = SelectorManager()
        val socket = aSocket(selector)
            .udp()
            .bind(InetSocketAddress("127.0.0.1", 8002))
        val descriptor = (socket as DatagramSocketNative).descriptor

        socket.close()
        selector.close()

        socket.awaitClosed()

        val isDescriptorValid = fcntl(descriptor, F_GETFL) != -1 || errno != EBADF
        check(!isDescriptorValid) { "Descriptor was not closed" }
    }
}
