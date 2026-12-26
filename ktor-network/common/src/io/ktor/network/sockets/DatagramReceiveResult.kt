/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.network.sockets

import io.ktor.utils.io.ExperimentalKtorApi

/**
 * Result of receiving one UDP datagram into a caller-provided buffer.
 *
 * @property byteCount the number of bytes written, which can be zero for an empty datagram.
 * @property senderAddress the address of the sender.
 */
@ExperimentalKtorApi
public data class DatagramReceiveResult(
    public val byteCount: Int,
    public val senderAddress: SocketAddress
)
