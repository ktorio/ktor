/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.websocket

import io.ktor.utils.io.*
import kotlin.coroutines.CoroutineContext

internal interface ReservedBitsRestriction {
    fun restrictReservedBits(isRsv1Allowed: Boolean, isRsv2Allowed: Boolean, isRsv3Allowed: Boolean)
}

/**
 * Returns a coroutine context element that makes WebSocket frame readers started in that context reject a frame with
 * a reserved bit that is not allowed as soon as the frame header arrives, before the payload is read.
 *
 * Use it when the negotiated extensions are known before the session starts reading, so that the first frames are
 * checked too.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.websocket.allowedReservedBits)
 */
@InternalAPI
public fun allowedReservedBits(
    isRsv1Allowed: Boolean,
    isRsv2Allowed: Boolean,
    isRsv3Allowed: Boolean
): CoroutineContext = AllowedReservedBitsElement(isRsv1Allowed, isRsv2Allowed, isRsv3Allowed)

internal class AllowedReservedBitsElement(
    val isRsv1Allowed: Boolean,
    val isRsv2Allowed: Boolean,
    val isRsv3Allowed: Boolean
) : CoroutineContext.Element {
    override val key: CoroutineContext.Key<*> get() = Key

    companion object Key : CoroutineContext.Key<AllowedReservedBitsElement>
}
