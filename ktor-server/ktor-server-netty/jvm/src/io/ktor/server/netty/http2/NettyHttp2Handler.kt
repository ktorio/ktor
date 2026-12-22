/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty.http2

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.*
import io.ktor.server.netty.*
import io.ktor.server.netty.NettyApplicationCallHandler.CallHandlerCoroutineName
import io.ktor.server.netty.cio.*
import io.ktor.server.response.*
import io.ktor.util.pipeline.*
import io.ktor.utils.io.*
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.codec.http2.*
import io.netty.util.AttributeKey
import io.netty.util.ReferenceCountUtil
import io.netty.util.concurrent.EventExecutor
import kotlinx.coroutines.*
import java.lang.reflect.Field
import java.nio.channels.ClosedChannelException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

@ChannelHandler.Sharable
internal class NettyHttp2Handler(
    private val enginePipeline: EnginePipeline,
    private val application: Application,
    private val resolveCallExecutor: (ChannelHandlerContext) -> EventExecutor,
    private val userCoroutineContext: CoroutineContext,
    private val runningLimit: Int,
    private val loadLimiter: NettyLoadLimiter = NettyLoadLimiter(0, 0, 0),
    private val overloadQueueTimeout: Duration = Duration.ZERO,
    private val maxPendingStreams: Int = DEFAULT_MAX_PENDING_STREAMS
) : ChannelInboundHandlerAdapter() {
    // Parent [Job] for per-call [Job]s. Cached to avoid re-running `userCoroutineContext[Job]` per request.
    private val parentJob: Job? = userCoroutineContext[Job]

    private val handlerJob = SupervisorJob(parentJob)

    // Connection-stable portion of the per-call coroutine context. Cached at construction so each
    // request only needs to combine it with the per-stream dispatcher and the per-call [Job].
    private val staticCallContext: CoroutineContext = userCoroutineContext + CallHandlerCoroutineName + handlerJob

    // Engine context exposed on the [NettyHttp2ApplicationCall]. Constant per handler instance.
    private val callEngineContext: CoroutineContext = handlerJob + Dispatchers.Unconfined

    private val state = NettyHttpHandlerState(runningLimit, ::drainPending)
    private lateinit var responseWriter: NettyHttpResponsePipeline
    private val pendingStreams = ArrayDeque<PendingHttp2Stream>()
    private var callPermitWaiter: NettyLoadLimiter.CallWaiter? = null
    private var isWaitingForCallPermit = false
    private var hasReservedCallPermit = false
    private var isParentReadPaused = false

    private class PendingHttp2Stream(
        val context: ChannelHandlerContext,
        val headers: Http2Headers,
        var isEndStream: Boolean
    ) {
        val dataFrames = ArrayDeque<Http2DataFrame>()
        var bufferedDataBytes = 0L
        var timeout: ScheduledFuture<*>? = null
    }

    internal fun hasActiveCalls(): Boolean = state.activeRequests.value > 0

    override fun channelRead(context: ChannelHandlerContext, message: Any) {
        when (message) {
            is Http2HeadersFrame -> {
                state.isChannelReadCompleted.compareAndSet(expect = true, update = false)
                val call = context.applicationCall
                if (call != null) {
                    if (message.isEndStream) closeRequestContent(call)
                } else {
                    val pendingStream = pendingStreamOrNull(context)
                    if (pendingStream != null) {
                        pendingStream.isEndStream = pendingStream.isEndStream || message.isEndStream
                    } else {
                        startOrQueueHttp2(context, message.headers(), message.isEndStream)
                    }
                }
            }

            is Http2DataFrame -> {
                val pendingStream = pendingStreamOrNull(context)
                if (pendingStream != null) {
                    val frameBytes = message.content().readableBytes().toLong()
                    if (pendingStream.bufferedDataBytes + frameBytes > MAX_PENDING_STREAM_DATA_BYTES) {
                        message.release()
                        rejectPendingStream(pendingStream)
                        if (pendingStreams.isEmpty()) cancelCallPermitWaiter()
                        drainPending(context)
                    } else {
                        pendingStream.bufferedDataBytes += frameBytes
                        pendingStream.dataFrames.addLast(message)
                    }
                    return
                }
                val eof = message.isEndStream
                val request = context.applicationCall?.request
                if (request == null || !request.offerContent(message)) {
                    message.release()
                } else {
                    if (eof) {
                        request.closeContent()
                        state.isCurrentRequestFullyRead.compareAndSet(expect = false, update = true)
                    } else {
                        state.isCurrentRequestFullyRead.compareAndSet(expect = true, update = false)
                    }
                }
            }

            is Http2ResetFrame -> {
                cancelPendingStream(context)
                val call = context.applicationCall
                if (call != null) {
                    call.onConnectionClosed()
                    cancelCall(call, resetCancellation(message.errorCode()))
                    call.releaseCallPermit(loadLimiter)
                    call.releaseActiveRequestSlot(state, context)
                }
                context.close()
            }

            else -> context.fireChannelRead(message)
        }
    }

    override fun channelActive(context: ChannelHandlerContext) {
        responseWriter = NettyHttpResponsePipeline(
            context = context,
            httpHandlerState = state,
            coroutineContext = handlerJob,
            onFailure = { responseWriter.flushIfNeeded() }
        )

        // Append a tail sink that consumes NettyHttp2ApplicationCall messages forwarded by this handler
        // via fireChannelRead(call). This prevents Netty's tail handler from logging
        // "Discarded inbound message" warnings for calls that pass through any user-added
        // channelPipelineConfig handlers. The call lifecycle is driven by startHttp2, so the sink
        // only needs to drop the call without further action.
        if (context.pipeline().get(NettyHttp2ApplicationCallSink::class.java) == null) {
            context.pipeline().addLast(NettyHttp2ApplicationCallSink)
        }
        context.fireChannelActive()
    }

    override fun channelInactive(context: ChannelHandlerContext) {
        cancelPendingStream(context)
        onStreamClose(context)
        context.fireChannelInactive()
    }

    private fun onStreamClose(context: ChannelHandlerContext) {
        val call = context.applicationCall ?: return
        context.applicationCall = null
        call.onConnectionClosed()
        if (call.lastResponseWrite?.isSuccess != true) {
            cancelCall(call, java.util.concurrent.CancellationException("HTTP/2 stream closed"))
            call.releaseActiveRequestSlot(state, context)
        }
        call.releaseCallPermit(loadLimiter)
    }

    override fun channelReadComplete(context: ChannelHandlerContext) {
        state.isChannelReadCompleted.compareAndSet(expect = false, update = true)
        responseWriter.flushIfNeeded()
        context.fireChannelReadComplete()
    }

    @Suppress("OverridingDeprecatedMember")
    override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
        ctx.close()
    }

    private fun startOrQueueHttp2(context: ChannelHandlerContext, headers: Http2Headers, isEndStream: Boolean) {
        val activeCalls = state.activeRequests.value
        val hasCallPermit = if (pendingStreams.isEmpty() && activeCalls < runningLimit) {
            tryAcquireCallPermit()
        } else {
            false
        }
        if (
            pendingStreams.isNotEmpty() || activeCalls >= runningLimit || !hasCallPermit
        ) {
            if (pendingStreams.size >= maxPendingStreams) {
                sendServiceUnavailable(context)
                return
            }
            val pendingStream = PendingHttp2Stream(context, headers, isEndStream)
            pendingStream.timeout = context.executor().schedule(
                { onPendingStreamTimeout(pendingStream) },
                overloadQueueTimeout.inWholeNanoseconds,
                TimeUnit.NANOSECONDS
            )
            pendingStreams.addLast(pendingStream)
            context.channel().config().isAutoRead = false
            pauseParentReads(context)
            drainPending(context)
            return
        }

        state.activeRequests.incrementAndGet()
        startHttp2(context, headers, isEndStream, ArrayDeque())
    }

    private fun drainPending(context: ChannelHandlerContext) {
        while (true) {
            val pendingStream = pendingStreams.firstOrNull()
            if (pendingStream == null) {
                if (hasReservedCallPermit) {
                    hasReservedCallPermit = false
                    loadLimiter.releaseCall()
                }
                cancelCallPermitWaiter()
                resumeParentReads(context)
                return
            }
            if (state.activeRequests.value >= runningLimit) {
                pauseParentReads(pendingStream.context)
                return
            }
            if (!tryAcquireCallPermit()) {
                if (!waitForCallPermit(pendingStream.context.executor())) {
                    pendingStreams.removeFirst()
                    rejectPendingStream(pendingStream)
                    continue
                }
                pauseParentReads(pendingStream.context)
                return
            }

            pendingStreams.removeFirst()
            pendingStream.timeout?.cancel(false)
            pendingStream.context.channel().config().isAutoRead = true
            pendingStream.context.read()
            resumeParentReads(pendingStream.context)
            state.activeRequests.incrementAndGet()
            startHttp2(
                pendingStream.context,
                pendingStream.headers,
                pendingStream.isEndStream,
                pendingStream.dataFrames
            )
        }
    }

    private fun tryAcquireCallPermit(): Boolean {
        if (hasReservedCallPermit) {
            hasReservedCallPermit = false
            return true
        }
        return loadLimiter.tryAcquireCall()
    }

    private fun waitForCallPermit(executor: EventExecutor): Boolean {
        if (isWaitingForCallPermit) return true
        isWaitingForCallPermit = true
        val waiter = loadLimiter.awaitCall(
            executor,
            Runnable {
                if (!isWaitingForCallPermit) {
                    loadLimiter.releaseCall()
                    return@Runnable
                }
                isWaitingForCallPermit = false
                callPermitWaiter = null
                if (pendingStreams.isEmpty()) {
                    loadLimiter.releaseCall()
                    return@Runnable
                }
                hasReservedCallPermit = true
                drainPending(pendingStreams.first().context)
            }
        )
        if (waiter == null) {
            isWaitingForCallPermit = false
            return false
        }
        if (isWaitingForCallPermit) callPermitWaiter = waiter
        return true
    }

    private fun cancelCallPermitWaiter() {
        if (!isWaitingForCallPermit) return
        isWaitingForCallPermit = false
        callPermitWaiter?.let(loadLimiter::cancelCallWaiter)
        callPermitWaiter = null
    }

    private fun pauseParentReads(context: ChannelHandlerContext) {
        val parentChannel = context.channel().parent() ?: return
        if (!isParentReadPaused) {
            isParentReadPaused = true
            parentChannel.config().isAutoRead = false
        }
    }

    private fun resumeParentReads(context: ChannelHandlerContext) {
        if (!isParentReadPaused) return
        val parentChannel = context.channel().parent() ?: return
        isParentReadPaused = false
        parentChannel.config().isAutoRead = true
        parentChannel.read()
    }

    private fun pendingStreamOrNull(context: ChannelHandlerContext): PendingHttp2Stream? =
        pendingStreams.firstOrNull { it.context.channel() === context.channel() }

    private fun onPendingStreamTimeout(pendingStream: PendingHttp2Stream) {
        if (!pendingStreams.remove(pendingStream)) return
        pendingStream.timeout = null
        rejectPendingStream(pendingStream)
        if (pendingStreams.isEmpty()) cancelCallPermitWaiter()
        drainPending(pendingStream.context)
    }

    private fun cancelPendingStream(context: ChannelHandlerContext) {
        val pendingStream = pendingStreamOrNull(context) ?: return
        pendingStreams.remove(pendingStream)
        pendingStream.timeout?.cancel(false)
        releasePendingDataFrames(pendingStream.dataFrames)
        if (pendingStreams.isEmpty()) cancelCallPermitWaiter()
        drainPending(context)
    }

    private fun rejectPendingStream(pendingStream: PendingHttp2Stream) {
        pendingStreams.remove(pendingStream)
        pendingStream.timeout?.cancel(false)
        releasePendingDataFrames(pendingStream.dataFrames)
        sendServiceUnavailable(pendingStream.context)
    }

    private fun releasePendingDataFrames(dataFrames: ArrayDeque<Http2DataFrame>) {
        while (dataFrames.isNotEmpty()) {
            ReferenceCountUtil.release(dataFrames.removeFirst())
        }
    }

    private fun sendServiceUnavailable(context: ChannelHandlerContext) {
        val headers = DefaultHttp2Headers()
            .status(HttpStatusCode.ServiceUnavailable.value.toString())
            .set("retry-after", "1")
        context.writeAndFlush(DefaultHttp2HeadersFrame(headers, true))
            .addListener(ChannelFutureListener.CLOSE)
    }

    private fun closeRequestContent(call: NettyHttp2ApplicationCall) {
        call.request.closeContent()
        state.isCurrentRequestFullyRead.compareAndSet(expect = false, update = true)
    }

    private fun resetCancellation(errorCode: Long): java.util.concurrent.CancellationException {
        val cancellation = java.util.concurrent.CancellationException("HTTP/2 stream was reset")
        if (errorCode != 0L) cancellation.initCause(Http2ClosedChannelException(errorCode))
        return cancellation
    }

    private fun cancelCall(call: NettyHttp2ApplicationCall, cause: java.util.concurrent.CancellationException) {
        call.coroutineContext[Job]?.cancel(cause)
        call.request.closeContent()
    }

    private fun startHttp2(
        context: ChannelHandlerContext,
        headers: Http2Headers,
        isEndStream: Boolean,
        dataFrames: ArrayDeque<Http2DataFrame>
    ) {
        val callExecutor = resolveCallExecutor(context)
        // The request coroutine is both the call's Job and the coroutine running the pipeline (one object per
        // call). It is attached to handlerJob right away, so it must be completed on every exit path below.
        val callCoroutine = NettyRequestCoroutine(
            staticCallContext + NettyDispatcher.CurrentContext(context, callExecutor)
        )
        var hasResponseSlot = false
        val call = try {
            NettyHttp2ApplicationCall(
                application = application,
                context = context,
                headers = headers,
                handler = this@NettyHttp2Handler,
                engineContext = callEngineContext,
                coroutineContext = callCoroutine.context
            )
        } catch (cause: Throwable) {
            state.activeRequests.decrementAndGet()
            loadLimiter.releaseCall()
            drainPending(context)
            callCoroutine.resumeWith(Result.failure(cause))
            throw cause
        }
        callCoroutine.invokeOnCompletion { call.releaseCallPermit(loadLimiter) }
        context.applicationCall = call

        try {
            // Fire channel read for custom handlers added to the pipeline
            context.fireChannelRead(call)

            // Reserve response slot synchronously on the I/O thread for proper ordering
            responseWriter.processResponse(call)
            hasResponseSlot = true

            while (dataFrames.isNotEmpty()) {
                val dataFrame = dataFrames.removeFirst()
                if (!call.request.offerContent(dataFrame)) {
                    dataFrame.release()
                }
                if (dataFrame.isEndStream) closeRequestContent(call)
            }
            if (isEndStream) closeRequestContent(call)

            // Defer coroutine start to the next event loop tick so that channelRead returns and Netty can
            // deliver subsequent Http2DataFrame messages. Without this, the coroutine runs on the event loop,
            // blocking data frame delivery and causing EOFException.
            // Dispatching to the call executor also ensures user handler code does not run on the I/O worker
            // event loop. When resolveCallExecutor is pinned directly to context.executor() (shareWorkGroup),
            // calls that never suspend skip that hop entirely and run on the I/O thread instead; calls that do
            // suspend still resume on that same thread via NettyDispatcher.
            callCoroutine.launchOn(callExecutor) {
                try {
                    enginePipeline.execute(call)
                } catch (error: Throwable) {
                    handleFailure(call, error)
                }
            }
        } catch (cause: Throwable) {
            releasePendingDataFrames(dataFrames)
            if (!hasResponseSlot) {
                state.activeRequests.decrementAndGet()
                drainPending(context)
            }
            callCoroutine.resumeWith(Result.failure(cause.asCallCompletion()))
            throw cause
        }
    }

    @UseHttp2Push
    internal fun startHttp2PushPromise(context: ChannelHandlerContext, builder: ResponsePushBuilder) {
        val channel = context.channel() as Http2StreamChannel
        val streamId = channel.stream().id()
        val codec = channel.parent().pipeline().get(Http2MultiplexCodec::class.java)!!
        val connection = codec.connection()

        if (!connection.remote().allowPushTo()) {
            return
        }

        val rootContext = channel.parent().pipeline().lastContext()

        val promisedStreamId = connection.local().incrementAndGetNextStreamId()
        val headers = DefaultHttp2Headers().apply {
            val url = builder.url.build()

            method(builder.method.value)
            authority(url.hostWithPort)
            scheme(url.protocol.name)
            path(url.encodedPathAndQuery)
        }

        val bs = Http2StreamChannelBootstrap(channel.parent()).handler(this)
        val child = bs.open().get()

        child.setId(promisedStreamId)

        val promise = rootContext.newPromise()
        val childStream = connection.local().createStream(promisedStreamId, false)
        if (!child.stream().setStreamAndProperty(codec, childStream)) {
            childStream.close()
            child.close()
            return
        }

        codec.encoder().frameWriter().writePushPromise(rootContext, streamId, promisedStreamId, headers, 0, promise)
        if (promise.isSuccess) {
            if (tryAcquireCallPermit()) {
                state.activeRequests.incrementAndGet()
                startHttp2(child.pipeline().firstContext(), headers, false, ArrayDeque())
            } else {
                child.close()
            }
        } else {
            promise.addListener { future ->
                future.get()
                if (tryAcquireCallPermit()) {
                    state.activeRequests.incrementAndGet()
                    startHttp2(child.pipeline().firstContext(), headers, false, ArrayDeque())
                } else {
                    child.close()
                }
            }
        }
    }

    // TODO: avoid reflection access once Netty provides API, see https://github.com/netty/netty/issues/7603
    private fun Http2StreamChannel.setId(streamId: Int) {
        val stream = stream()!!
        stream.idField.setInt(stream, streamId)
    }

    private val streamKeyField: Field? by lazy {
        try {
            Http2FrameCodec::class.javaObjectType.getDeclaredField("streamKey")
                .also { it.isAccessible = true }
        } catch (_: Throwable) {
            null
        }
    }

    private fun Http2FrameStream.setStreamAndProperty(codec: Http2FrameCodec, childStream: Http2Stream): Boolean {
        val streamKey = streamKeyField?.get(codec) as? Http2Connection.PropertyKey ?: return false

        val function = javaClass.declaredMethods
            .firstOrNull { it.name == "setStreamAndProperty" }
            ?.also { it.isAccessible = true } ?: return false

        try {
            function.invoke(this, streamKey, childStream)
        } catch (_: Throwable) {
            return false
        }

        return true
    }

    private val Http2FrameStream.idField: Field
        get() = javaClass.findIdField()

    private tailrec fun Class<*>.findIdField(): Field {
        val idField = try {
            getDeclaredField("id")
        } catch (_: NoSuchFieldException) {
            null
        }
        if (idField != null) {
            idField.isAccessible = true
            return idField
        }

        val superclass = superclass ?: throw NoSuchFieldException("id field not found")
        return superclass.findIdField()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private class Http2ClosedChannelException(
        val errorCode: Long
    ) : ClosedChannelException(), CopyableThrowable<Http2ClosedChannelException> {
        override val message: String
            get() = "Got close frame with code $errorCode"

        override fun createCopy(): Http2ClosedChannelException = Http2ClosedChannelException(errorCode).also {
            it.initCause(this)
        }
    }

    internal fun onConnectionClose() {
        cancelCallPermitWaiter()
        pendingStreams.forEach { pendingStream ->
            pendingStream.timeout?.cancel(false)
            releasePendingDataFrames(pendingStream.dataFrames)
            pendingStream.context.close()
        }
        pendingStreams.clear()
        if (hasReservedCallPermit) {
            hasReservedCallPermit = false
            loadLimiter.releaseCall()
        }
        handlerJob.complete()
    }

    companion object {
        private const val DEFAULT_MAX_PENDING_STREAMS = 100
        private const val MAX_PENDING_STREAM_DATA_BYTES = 64 * 1024L
        private val ApplicationCallKey = AttributeKey.valueOf<NettyHttp2ApplicationCall>("ktor.ApplicationCall")

        private var ChannelHandlerContext.applicationCall: NettyHttp2ApplicationCall?
            get() = channel().attr(ApplicationCallKey).get()
            set(newValue) {
                channel().attr(ApplicationCallKey).set(newValue)
            }
    }
}

/**
 * A no-op tail handler that swallows [NettyHttp2ApplicationCall] messages forwarded by
 * [NettyHttp2Handler.startHttp2] via [ChannelHandlerContext.fireChannelRead]. Its sole purpose is to
 * prevent Netty's default tail handler from logging a "Discarded inbound message ... at the tail of the
 * pipeline" warning. Non-call messages are propagated unchanged so they can reach Netty's tail and be
 * released/handled normally.
 */
@ChannelHandler.Sharable
internal object NettyHttp2ApplicationCallSink : ChannelInboundHandlerAdapter() {
    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        if (msg is NettyHttp2ApplicationCall) return
        ctx.fireChannelRead(msg)
    }
}

/**
 * A no-op tail handler installed on the HTTP/2 *connection* (parent) pipeline that swallows
 * connection-level [Http2Frame] messages (e.g. SETTINGS, PING, GOAWAY) which Netty's
 * [Http2MultiplexCodec] forwards down the parent pipeline after handling them.
 *
 * Without this sink, those frames reach Netty's default tail handler and trigger
 * "Discarded inbound message ... at the tail of the pipeline" warnings. Non-frame messages are
 * propagated unchanged so they can reach Netty's tail and be released/handled normally.
 */
@ChannelHandler.Sharable
internal object NettyHttp2ConnectionSink : ChannelInboundHandlerAdapter() {
    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        if (msg is Http2Frame) {
            ReferenceCountUtil.release(msg)
            return
        }
        ctx.fireChannelRead(msg)
    }
}
