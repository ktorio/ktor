/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.websocket

import io.ktor.util.*
import io.ktor.util.cio.*
import io.ktor.utils.io.*
import io.ktor.utils.io.pool.*
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import kotlin.coroutines.CoroutineContext

/**
 * Class that continuously reads a [byteChannel] and
 * converts into Websocket [Frame] exposing them in [incoming].
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.websocket.WebSocketReader)
 *
 * @param maxFrameSize maximum frame size that could be read
 */
@OptIn(InternalAPI::class)
public class WebSocketReader(
    private val byteChannel: ByteReadChannel,
    override val coroutineContext: CoroutineContext,
    public var maxFrameSize: Long,
    pool: ObjectPool<ByteBuffer> = KtorDefaultPool,
    queueConfig: ChannelConfig = ChannelConfig.UNLIMITED
) : CoroutineScope {

    @Deprecated("Maintained for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(byteChannel: ByteReadChannel, coroutineContext: CoroutineContext, maxFrameSize: Long) :
        this(byteChannel, coroutineContext, maxFrameSize)

    private var state = State.HEADER
    private val frameParser = FrameParser()
    private val collector = SimpleFrameCollector()

    private val queue = Channel.from<Frame>(queueConfig)
    private val budget = coroutineContext[FragmentBudgetElement]?.budget
    private var reservedFrameBytes = 0L
    private var unreservedFrameBytes = 0L

    private val allowedReservedBits = coroutineContext[AllowedReservedBitsElement]

    @Volatile
    private var isRsv1Allowed = allowedReservedBits?.isRsv1Allowed ?: true

    @Volatile
    private var isRsv2Allowed = allowedReservedBits?.isRsv2Allowed ?: true

    @Volatile
    private var isRsv3Allowed = allowedReservedBits?.isRsv3Allowed ?: true

    init {
        launch(CoroutineName("ws-reader"), start = CoroutineStart.ATOMIC) {
            val buffer = pool.borrow()
            try {
                readLoop(buffer)
            } catch (_: ClosedChannelException) {
            } catch (e: kotlinx.coroutines.CancellationException) {
                queue.cancel(cause = e)
            } catch (e: IOException) {
                queue.cancel(cause = kotlin.coroutines.cancellation.CancellationException(cause = e))
            } catch (cause: FrameTooBigException) {
                // Bypass exception via queue to prevent cancellation and handle it on the top level.
                queue.close(cause)
            } catch (cause: ProtocolViolationException) {
                // same as above
                queue.close(cause)
            } catch (_: ChannelOverflowException) {
                // The queue is already closed with this cause. Rethrowing would cancel the session before the
                // consumer reads it, so the incoming channel would be closed without the cause.
            } catch (cause: Throwable) {
                throw cause
            } finally {
                pool.recycle(buffer)
                releaseFrameBytes()
                queue.close()
            }
        }
    }

    /**
     * Channel receiving Websocket's [Frame] objects read from [byteChannel].
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.websocket.WebSocketReader.incoming)
     */
    public val incoming: ReceiveChannel<Frame> get() = queue

    internal fun restrictReservedBits(isRsv1Allowed: Boolean, isRsv2Allowed: Boolean, isRsv3Allowed: Boolean) {
        this.isRsv1Allowed = isRsv1Allowed
        this.isRsv2Allowed = isRsv2Allowed
        this.isRsv3Allowed = isRsv3Allowed
    }

    private suspend fun readLoop(buffer: ByteBuffer) {
        buffer.clear()

        while (state != State.CLOSED) {
            if (byteChannel.readAvailable(buffer) == -1) {
                state = State.CLOSED
                break
            }

            buffer.flip()
            parseLoop(buffer)
            buffer.compact()
        }
    }

    private suspend fun parseLoop(buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            when (state) {
                State.HEADER -> {
                    frameParser.frame(buffer)

                    if (frameParser.bodyReady) {
                        state = State.BODY
                        checkReservedBits()
                        if (frameParser.length > Int.MAX_VALUE || frameParser.length > maxFrameSize) {
                            throw FrameTooBigException(frameParser.length)
                        }

                        unreservedFrameBytes = frameParser.length
                        reserveFrameBytes(buffer)
                        collector.start(frameParser.length.toInt(), buffer)
                        handleFrameIfProduced()
                    } else {
                        return
                    }
                }

                State.BODY -> {
                    reserveFrameBytes(buffer)
                    collector.handle(buffer)

                    handleFrameIfProduced()
                }

                State.CLOSED -> return
            }
        }
    }

    private suspend fun handleFrameIfProduced() {
        if (!collector.hasRemaining) {
            state = if (frameParser.frameType == FrameType.CLOSE) State.CLOSED else State.HEADER

            val frame = with(frameParser) {
                Frame.byType(fin, frameType, collector.take(maskKey).moveToByteArray(), rsv1, rsv2, rsv3)
            }

            releaseFrameBytes()
            queue.send(frame)
            frameParser.bodyComplete()
        }
    }

    private fun checkReservedBits() {
        val hasUnexpectedRsv1 = frameParser.rsv1 && !isRsv1Allowed
        val hasUnexpectedRsv2 = frameParser.rsv2 && !isRsv2Allowed
        val hasUnexpectedRsv3 = frameParser.rsv3 && !isRsv3Allowed
        if (hasUnexpectedRsv1 || hasUnexpectedRsv2 || hasUnexpectedRsv3) {
            throw ProtocolViolationException("A frame has an RSV bit that no negotiated extension uses")
        }
    }

    private fun reserveFrameBytes(buffer: ByteBuffer) {
        val budget = budget ?: return
        val bytes = minOf(buffer.remaining().toLong(), unreservedFrameBytes)
        if (bytes == 0L) return
        if (!budget.tryReserve(bytes)) throw FrameTooBigException(frameParser.length)
        reservedFrameBytes += bytes
        unreservedFrameBytes -= bytes
    }

    private fun releaseFrameBytes() {
        budget?.release(reservedFrameBytes)
        reservedFrameBytes = 0
        unreservedFrameBytes = 0
    }

    private enum class State {
        HEADER,
        BODY,
        CLOSED
    }
}
