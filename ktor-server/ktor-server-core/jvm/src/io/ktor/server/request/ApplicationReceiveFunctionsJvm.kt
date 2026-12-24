/*
 * Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.request

import io.ktor.server.application.*
import java.io.*

/**
 * Receives stream content for this call.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.request.receiveStream)
 *
 * @return instance of [InputStream] to read incoming bytes for this call.
 * @throws ContentTransformationException when content cannot be transformed to the [InputStream].
 */
@Suppress("NOTHING_TO_INLINE")
public suspend inline fun ApplicationCall.receiveStream(): InputStream = receive()

@PublishedApi
internal actual val DEFAULT_FORM_FIELD_LIMIT: Long
    get() = System.getProperty("io.ktor.server.request.formFieldLimit")?.toLongOrNull() ?: (50 * 1024 * 1024L)

internal actual val DEFAULT_MAX_BUFFERED_REQUEST_BODY_SIZE: Long
    get() = System.getProperty("io.ktor.server.request.maxBufferedRequestBodySize")
        ?.toLongOrNull()?.takeIf { it >= 0 }
        ?: 50 * 1024 * 1024L

private const val MIN_DEFAULT_CONCURRENT_BUFFERED_RECEIVES = 64L
private const val HEAP_BYTES_PER_DEFAULT_BUFFERED_RECEIVE = 4L * 1024 * 1024

internal actual val DEFAULT_MAX_CONCURRENT_BUFFERED_RECEIVES: Int
    get() = System.getProperty("io.ktor.server.request.maxConcurrentBufferedReceives")
        ?.toIntOrNull()?.takeIf { it >= 0 }
        ?: defaultMaxConcurrentBufferedReceives()

private fun defaultMaxConcurrentBufferedReceives(): Int {
    val maxHeapBytes = Runtime.getRuntime().maxMemory()
    val receivesByHeap = when (maxHeapBytes) {
        Long.MAX_VALUE -> MIN_DEFAULT_CONCURRENT_BUFFERED_RECEIVES
        else -> maxHeapBytes / HEAP_BYTES_PER_DEFAULT_BUFFERED_RECEIVE
    }
    val receives = maxOf(MIN_DEFAULT_CONCURRENT_BUFFERED_RECEIVES, receivesByHeap)
    return receives.coerceAtMost(Int.MAX_VALUE - 1L).toInt()
}
