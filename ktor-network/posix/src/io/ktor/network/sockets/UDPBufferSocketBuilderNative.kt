/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.network.sockets

import io.ktor.network.selector.*
import io.ktor.utils.io.*

@OptIn(ExperimentalKtorApi::class)
internal actual suspend fun udpConnectBufferReceiver(
    selector: SelectorManager,
    remoteAddress: SocketAddress,
    localAddress: SocketAddress?,
    options: SocketOptions.UDPSocketOptions
): ConnectedDatagramBufferSocket {
    val receiveOptions = options.copy().apply { receiveMode = DatagramReceiveMode.CALLER_BUFFER }
    val socket = udpConnect(selector, remoteAddress, localAddress, receiveOptions) as DatagramSocketNative
    return socket.asBufferSocket(socket::receiveInto)
}
