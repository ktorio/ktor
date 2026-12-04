/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.network.sockets

import io.ktor.utils.io.*

/**
 * Receives UDP datagrams into caller-provided byte arrays.
 *
 * @property receiveInto a suspending function taking a buffer, offset, and positive length. It returns the number of
 * bytes copied and the sender address. Excess bytes in the datagram are discarded.
 */
@ExperimentalKtorApi
public data class DatagramBufferReceiver(
    public val receiveInto: suspend (ByteArray, Int, Int) -> DatagramReceiveResult,
)

/**
 * A bound UDP socket that receives into caller-provided buffers.
 *
 * @property receiver receives datagrams from the socket.
 * @property localAddress returns the address to which the socket is bound.
 * @property send sends a datagram.
 * @property close closes the socket.
 */
@ExperimentalKtorApi
public data class BoundDatagramBufferSocket(
    public val receiver: DatagramBufferReceiver,
    public val localAddress: () -> SocketAddress,
    public val send: suspend (Datagram) -> Unit,
    public val close: () -> Unit,
)

/**
 * A caller-buffer UDP socket connected to a remote peer.
 *
 * @property bound the socket's receive, send, and lifecycle operations.
 * @property remoteAddress returns the address of the remote peer.
 */
@ExperimentalKtorApi
public data class ConnectedDatagramBufferSocket(
    public val bound: BoundDatagramBufferSocket,
    public val remoteAddress: () -> SocketAddress
)
