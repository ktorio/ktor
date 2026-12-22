/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.websocket

import io.ktor.util.cio.*
import io.ktor.utils.io.*
import io.ktor.utils.io.pool.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import java.nio.ByteBuffer
import kotlin.coroutines.CoroutineContext
import kotlin.properties.Delegates

@Suppress("FunctionName")
@Deprecated("Maintained for binary compatibility", level = DeprecationLevel.HIDDEN)
public fun RawWebSocket(
    input: ByteReadChannel,
    output: ByteWriteChannel,
    maxFrameSize: Long = Int.MAX_VALUE.toLong(),
    masking: Boolean = false,
    coroutineContext: CoroutineContext
): WebSocketSession = RawWebSocket(
    input,
    output,
    maxFrameSize,
    masking,
    coroutineContext,
    WebSocketChannelsConfig.UNLIMITED
)

/**
 * Creates a RAW web socket session from connection
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.websocket.RawWebSocket)
 *
 * @param input is a [ByteReadChannel] of connection
 * @param output is a [ByteWriteChannel] of connection
 * @param maxFrameSize is an initial [maxFrameSize] value for [WebSocketSession]
 * @param masking is an initial [masking] value for [WebSocketSession]
 * @param coroutineContext is a [CoroutineContext] to execute reading/writing from/to connection
 * @param channelsConfig is a [WebSocketChannelsConfig] for the incoming and outgoing [Frame] queues
 */
@Suppress("FunctionName")
public actual fun RawWebSocket(
    input: ByteReadChannel,
    output: ByteWriteChannel,
    maxFrameSize: Long,
    masking: Boolean,
    coroutineContext: CoroutineContext,
    channelsConfig: WebSocketChannelsConfig
): WebSocketSession = RawWebSocketJvm(
    input,
    output,
    maxFrameSize,
    masking,
    coroutineContext,
    channelsConfig,
)

@OptIn(InternalAPI::class)
internal class RawWebSocketJvm(
    input: ByteReadChannel,
    output: ByteWriteChannel,
    maxFrameSize: Long = Int.MAX_VALUE.toLong(),
    masking: Boolean = false,
    coroutineContext: CoroutineContext,
    channelsConfig: WebSocketChannelsConfig,
    pool: ObjectPool<ByteBuffer> = KtorDefaultPool,
) : WebSocketSession, ReservedBitsRestriction {
    private val socketJob: CompletableJob = Job(coroutineContext[Job])
    override val coroutineContext: CoroutineContext = coroutineContext + socketJob + CoroutineName("raw-ws")

    private val filtered = Channel.from<Frame>(channelsConfig.incoming)
    override val incoming: ReceiveChannel<Frame> get() = filtered
    override val outgoing: SendChannel<Frame> get() = writer.outgoing

    override val extensions: List<WebSocketExtension<*>>
        get() = emptyList()

    override var maxFrameSize: Long by Delegates.observable(maxFrameSize) { _, _, newValue ->
        reader.maxFrameSize = newValue
    }

    override var masking: Boolean by Delegates.observable(masking) { _, _, newValue ->
        writer.masking = newValue
    }

    internal val writer: WebSocketWriter =
        WebSocketWriter(
            writeChannel = output,
            coroutineContext = this.coroutineContext,
            masking = masking,
            pool = pool,
            queueConfig = channelsConfig.outgoing
        )

    internal val reader: WebSocketReader =
        WebSocketReader(input, this.coroutineContext, maxFrameSize, pool, queueConfig = channelsConfig.incoming)

    override fun restrictReservedBits(isRsv1Allowed: Boolean, isRsv2Allowed: Boolean, isRsv3Allowed: Boolean) {
        reader.restrictReservedBits(isRsv1Allowed, isRsv2Allowed, isRsv3Allowed)
    }

    init {
        launch {
            try {
                for (frame in reader.incoming) {
                    filtered.send(frame)
                }
            } catch (cause: FrameTooBigException) {
                val reason = CloseReason.truncated(CloseReason.Codes.TOO_BIG, cause.message)
                outgoing.trySend(Frame.Close(reason))
                filtered.close(cause)
            } catch (cause: ProtocolViolationException) {
                val reason = CloseReason.truncated(CloseReason.Codes.PROTOCOL_ERROR, cause.message)
                outgoing.trySend(Frame.Close(reason))
                filtered.close(cause)
            } catch (cause: CancellationException) {
                reader.incoming.cancel(cause)
            } catch (cause: Throwable) {
                filtered.close(cause)
            } finally {
                filtered.close()
            }
        }

        socketJob.complete()
    }

    override suspend fun flush(): Unit = writer.flush()

    @Deprecated(
        "Use cancel() instead.",
        ReplaceWith("cancel()", "kotlinx.coroutines.cancel"),
        level = DeprecationLevel.ERROR
    )
    override fun terminate() {
        outgoing.close()
        socketJob.complete()
    }
}
