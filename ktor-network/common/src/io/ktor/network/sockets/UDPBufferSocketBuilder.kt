/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.network.sockets

import io.ktor.network.selector.*
import io.ktor.utils.io.*

@OptIn(ExperimentalKtorApi::class)
internal expect suspend fun udpConnectBufferReceiver(
    selector: SelectorManager,
    remoteAddress: SocketAddress,
    localAddress: SocketAddress?,
    options: SocketOptions.UDPSocketOptions
): ConnectedDatagramBufferSocket

@OptIn(ExperimentalKtorApi::class)
internal fun ConnectedDatagramSocket.asBufferSocket(
    receiveInto: suspend (ByteArray, Int, Int) -> DatagramReceiveResult
): ConnectedDatagramBufferSocket = ConnectedDatagramBufferSocket(
    bound = BoundDatagramBufferSocket(
        receiver = DatagramBufferReceiver(receiveInto),
        localAddress = { localAddress },
        send = { datagram -> outgoing.send(datagram) },
        close = { close() }
    ),
    remoteAddress = { remoteAddress }
)

internal fun checkDatagramReceiveRange(buffer: ByteArray, offset: Int, length: Int) {
    require(offset in buffer.indices) {
        "offset ($offset) must be within buffer bounds [0, ${buffer.size})"
    }

    val available = buffer.size - offset
    require(length in 1..available) {
        "length ($length) must be between 1 and $available for offset $offset"
    }
}
