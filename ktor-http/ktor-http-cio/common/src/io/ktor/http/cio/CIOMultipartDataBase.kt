/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.http.cio

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.*
import kotlinx.io.IOException
import kotlin.coroutines.*

/**
 * Multipart parsing exceeded the configured part-count limit.
 *
 * @property maxPartCount the configured maximum number of parts.
 */
@InternalAPI
public class MultipartPartCountLimitException(
    public val maxPartCount: Int
) : IOException("Multipart part count exceeds the limit of $maxPartCount")

/**
 * Multipart parsing exceeded the configured total body-size limit.
 *
 * @property maxTotalSize the configured maximum body size in bytes.
 */
@InternalAPI
public class MultipartBodySizeLimitException(
    public val maxTotalSize: Long
) : IOException("Multipart request body exceeds the limit of $maxTotalSize bytes")

/**
 * Represents a multipart data object that does parse and convert parts to ktor's [PartData]
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.http.cio.CIOMultipartDataBase)
 */
@InternalAPI
public class CIOMultipartDataBase private constructor(
    override val coroutineContext: CoroutineContext,
    channel: ByteReadChannel,
    contentType: CharSequence,
    contentLength: Long?,
    formFieldLimit: Long,
    private val limits: MultipartLimits
) : MultiPartData, CoroutineScope {
    private class MultipartLimits(
        val maxPartCount: Int,
        val maxTotalSize: Long
    )

    public constructor(
        coroutineContext: CoroutineContext,
        channel: ByteReadChannel,
        contentType: CharSequence,
        contentLength: Long?,
        formFieldLimit: Long = 65536
    ) : this(
        coroutineContext,
        channel,
        contentType,
        contentLength,
        formFieldLimit,
        MultipartLimits(Int.MAX_VALUE, Long.MAX_VALUE)
    )

    /**
     * Creates multipart data with server-selected part-count and total body-size limits.
     *
     * @param coroutineContext coroutine context used to parse multipart data.
     * @param channel request body channel.
     * @param contentType request content type.
     * @param contentLength declared request body size, if available.
     * @param formFieldLimit maximum size of a form field in bytes.
     * @param maxPartCount maximum number of parts accepted; `0` and [Int.MAX_VALUE] disable the limit.
     * @param maxTotalSize maximum total body size in bytes; `0` and [Int.MAX_VALUE] disable the limit.
     * @throws MultipartPartCountLimitException when the part count exceeds [maxPartCount].
     * @throws MultipartBodySizeLimitException when the total body exceeds [maxTotalSize].
     */
    public constructor(
        coroutineContext: CoroutineContext,
        channel: ByteReadChannel,
        contentType: CharSequence,
        contentLength: Long?,
        formFieldLimit: Long,
        maxPartCount: Int,
        maxTotalSize: Long
    ) : this(
        coroutineContext,
        channel,
        contentType,
        contentLength,
        formFieldLimit,
        MultipartLimits(maxPartCount, maxTotalSize)
    )

    // keep a reference to the previous part, so that we can
    // close the body if the next is retrieved without reading
    private var previousPart: PartData? = null

    private val events: ReceiveChannel<MultipartEvent> =
        parseMultipartWithLimits(
            channel,
            contentType,
            contentLength,
            formFieldLimit,
            limits.maxPartCount,
            limits.maxTotalSize
        )

    init {
        require(limits.maxPartCount >= 0)
        require(limits.maxTotalSize >= 0)
    }

    override suspend fun readPart(): PartData? {
        previousPart?.release()

        while (true) {
            val event = events.tryReceive().getOrNull() ?: break
            eventToData(event)?.let {
                previousPart = it
                return it
            }
        }

        return readPartSuspend()
    }

    private suspend fun readPartSuspend(): PartData? {
        try {
            while (true) {
                val event = events.receive()
                eventToData(event)?.let { return it }
            }
        } catch (_: ClosedReceiveChannelException) {
            return null
        }
    }

    private suspend fun eventToData(event: MultipartEvent): PartData? {
        return try {
            when (event) {
                is MultipartEvent.MultipartPart -> partToData(event)

                else -> {
                    event.releaseSuspend()
                    null
                }
            }
        } catch (cause: Throwable) {
            event.releaseSuspend()
            throw cause
        }
    }

    private suspend fun partToData(part: MultipartEvent.MultipartPart): PartData {
        val rawHeaders = part.headers.await()
        // Snapshot headers into a non-pooled instance so that PartData remains
        // valid after MultipartPart.releaseSuspend() recycles the pooled HttpHeadersMap.
        val partHeaders = rawHeaders.snapshot()

        val contentDisposition = partHeaders[HttpHeaders.ContentDisposition]?.let { ContentDisposition.parse(it) }
        val filename = contentDisposition?.parameter("filename")

        val body = part.body
        if (filename == null) {
            val packet = body.readBuffer()
            packet.use {
                @Suppress("DEPRECATION")
                return PartData.FormItem(it.readText(), part::release, partHeaders, part::releaseSuspend)
            }
        }

        @Suppress("DEPRECATION")
        return PartData.FileItem(
            { part.body },
            part::release,
            partHeaders,
            part::releaseSuspend
        )
    }
}
