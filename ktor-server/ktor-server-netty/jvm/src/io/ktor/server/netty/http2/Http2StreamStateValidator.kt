/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty.http2

import io.netty.buffer.ByteBuf
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.http2.Http2Connection
import io.netty.handler.codec.http2.Http2Error
import io.netty.handler.codec.http2.Http2Exception
import io.netty.handler.codec.http2.Http2FrameLogger
import io.netty.handler.codec.http2.Http2Headers
import io.netty.handler.codec.http2.Http2Stream
import io.netty.handler.logging.LogLevel

internal class Http2StreamStateValidator : Http2FrameLogger(LogLevel.DEBUG) {
    private lateinit var connection: Http2Connection
    private val skippedStreamIdRanges = mutableListOf<StreamIdRange>()
    private val recentlyResetStreamIds = linkedSetOf<Int>()
    private var highestSeenStreamId = 0

    override fun isEnabled(): Boolean = false

    override fun logSettingsAck(direction: Http2FrameLogger.Direction, ctx: ChannelHandlerContext) = Unit

    internal fun attach(connection: Http2Connection) {
        this.connection = connection
        connection.addListener(
            object : Http2Connection.Listener {
                override fun onStreamAdded(stream: Http2Stream) = Unit

                override fun onStreamActive(stream: Http2Stream) = Unit

                override fun onStreamHalfClosed(stream: Http2Stream) = Unit

                override fun onStreamClosed(stream: Http2Stream) {
                    if (!stream.isResetSent) return
                    recentlyResetStreamIds.add(stream.id())
                    while (recentlyResetStreamIds.size > MAX_TRACKED_STREAM_IDS) {
                        recentlyResetStreamIds.remove(recentlyResetStreamIds.first())
                    }
                }

                override fun onStreamRemoved(stream: Http2Stream) = Unit

                override fun onGoAwaySent(lastStreamId: Int, errorCode: Long, debugData: ByteBuf) = Unit

                override fun onGoAwayReceived(lastStreamId: Int, errorCode: Long, debugData: ByteBuf) = Unit
            }
        )
    }

    override fun logHeaders(
        direction: Direction,
        ctx: ChannelHandlerContext,
        streamId: Int,
        headers: Http2Headers,
        padding: Int,
        endStream: Boolean
    ) {
        if (direction == Direction.INBOUND) {
            validateStreamId(streamId)
        }
        super.logHeaders(direction, ctx, streamId, headers, padding, endStream)
    }

    override fun logHeaders(
        direction: Direction,
        ctx: ChannelHandlerContext,
        streamId: Int,
        headers: Http2Headers,
        streamDependency: Int,
        streamWeight: Short,
        exclusive: Boolean,
        padding: Int,
        endStream: Boolean
    ) {
        if (direction == Direction.INBOUND) {
            validateStreamId(streamId)
        }
        super.logHeaders(
            direction,
            ctx,
            streamId,
            headers,
            streamDependency,
            streamWeight,
            exclusive,
            padding,
            endStream
        )
    }

    private fun validateStreamId(streamId: Int) {
        if (streamId <= 0 || streamId % 2 == 0) return

        val streamState = connection.stream(streamId)?.state()
        if (streamState == Http2Stream.State.HALF_CLOSED_REMOTE) {
            throw Http2Exception.streamError(
                streamId,
                Http2Error.STREAM_CLOSED,
                "Received HEADERS on a half-closed remote stream $streamId"
            )
        }

        val isActiveStream = streamState != null && streamState != Http2Stream.State.CLOSED
        if (isActiveStream) {
            if (streamId > highestSeenStreamId) {
                recordSkippedStreamIds(streamId)
                highestSeenStreamId = streamId
            }
            return
        }
        if (connection.goAwaySent()) return

        if (streamId > highestSeenStreamId) {
            recordSkippedStreamIds(streamId)
            highestSeenStreamId = streamId
            return
        }

        if (recentlyResetStreamIds.contains(streamId)) return

        val error = if (skippedStreamIdRanges.any { range -> range.contains(streamId) }) {
            Http2Error.PROTOCOL_ERROR
        } else {
            Http2Error.STREAM_CLOSED
        }
        throw Http2Exception.connectionError(error, "Received HEADERS for a closed stream $streamId")
    }

    private fun recordSkippedStreamIds(streamId: Int) {
        val firstSkippedStreamId = if (highestSeenStreamId == 0) 1 else highestSeenStreamId + 2
        val lastSkippedStreamId = streamId - 2
        if (firstSkippedStreamId > lastSkippedStreamId) return

        skippedStreamIdRanges.add(StreamIdRange(firstSkippedStreamId, lastSkippedStreamId))
        if (skippedStreamIdRanges.size > MAX_TRACKED_GAPS) {
            skippedStreamIdRanges.removeAt(0)
        }
    }

    private class StreamIdRange(private val first: Int, private val last: Int) {
        fun contains(streamId: Int): Boolean = streamId in first..last
    }

    private companion object {
        const val MAX_TRACKED_GAPS = 128
        const val MAX_TRACKED_STREAM_IDS = 128
    }
}
