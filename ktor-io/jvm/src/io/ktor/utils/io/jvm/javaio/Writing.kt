/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.utils.io.jvm.javaio

import io.ktor.utils.io.*
import kotlinx.io.InternalIoApi
import kotlinx.io.readTo
import java.io.OutputStream

/**
 * Copies up to [limit] bytes from [this] byte channel to [out] stream suspending on read channel
 * and blocking on output
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.utils.io.jvm.javaio.copyTo)
 *
 * @return number of bytes copied
 */
@OptIn(InternalAPI::class, InternalIoApi::class)
public suspend fun ByteReadChannel.copyTo(out: OutputStream, limit: Long = Long.MAX_VALUE): Long {
    require(limit >= 0) { "Limit shouldn't be negative: $limit" }
    var result = 0L
    while (result < limit && !isClosedForRead) {
        if (readBuffer.exhausted()) awaitContent()
        val count = minOf(limit - result, readBuffer.buffer.size)
        readBuffer.buffer.readTo(out, count)
        result += count
    }

    return result
}
