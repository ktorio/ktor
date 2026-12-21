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
import kotlin.coroutines.CoroutineContext

@ChannelHandler.Sharable
internal class NettyHttp2Handler(
    private val enginePipeline: EnginePipeline,
    private val application: Application,
    private val resolveCallExecutor: (ChannelHandlerContext) -> EventExecutor,
    private val userCoroutineContext: CoroutineContext,
    runningLimit: Int
) : ChannelInboundHandlerAdapter() {
    // Parent [Job] for per-call [Job]s. Cached to avoid re-running `userCoroutineContext[Job]` per request.
    private val parentJob: Job? = userCoroutineContext[Job]

    private val handlerJob = SupervisorJob(parentJob)

    // Connection-stable portion of the per-call coroutine context. Cached at construction so each
    // request only needs to combine it with the per-stream dispatcher and the per-call [Job].
    private val staticCallContext: CoroutineContext = userCoroutineContext + CallHandlerCoroutineName + handlerJob

    // Engine context exposed on the [NettyHttp2ApplicationCall]. Constant per handler instance.
    private val callEngineContext: CoroutineContext = handlerJob + Dispatchers.Unconfined

    private val state = NettyHttpHandlerState(runningLimit)
    private lateinit var responseWriter: NettyHttpResponsePipeline

    override fun channelRead(context: ChannelHandlerContext, message: Any) {
        when (message) {
            is Http2HeadersFrame -> {
                state.isChannelReadCompleted.compareAndSet(expect = true, update = false)
                if (context.applicationCall == null) {
                    state.activeRequests.incrementAndGet()
                    startHttp2(context, message.headers())
                }
                if (message.isEndStream) {
                    context.applicationCall?.request?.apply {
                        closeContent()
                        state.isCurrentRequestFullyRead.compareAndSet(expect = false, update = true)
                    }
                }
            }

            is Http2DataFrame -> {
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
                handleReset(context, message)
            }

            else -> context.fireChannelRead(message)
        }
    }

    override fun userEventTriggered(context: ChannelHandlerContext, event: Any) {
        when (event) {
            is Http2ResetFrame -> handleReset(context, event)
            else -> context.fireUserEventTriggered(event)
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
        onStreamClose(context)
        context.fireChannelInactive()
    }

    private fun onStreamClose(context: ChannelHandlerContext) {
        val call = context.applicationCall ?: return
        context.applicationCall = null
        call.onConnectionClosed()
    }

    private fun handleReset(context: ChannelHandlerContext, frame: Http2ResetFrame) {
        val cause = if (frame.errorCode() == 0L) null else Http2ClosedChannelException(frame.errorCode())
        context.applicationCall?.request?.closeContent(cause)
    }

    override fun channelReadComplete(context: ChannelHandlerContext) {
        state.isChannelReadCompleted.compareAndSet(expect = false, update = true)
        responseWriter.flushIfNeeded()
        context.fireChannelReadComplete()
    }

    @Suppress("OverridingDeprecatedMember")
    override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
        if (Http2CodecUtil.getEmbeddedHttp2Exception(cause) != null) {
            ctx.applicationCall?.request?.closeContent(cause)
            ctx.fireExceptionCaught(cause)
            return
        }
        ctx.close()
    }

    private fun startHttp2(context: ChannelHandlerContext, headers: Http2Headers) {
        val callExecutor = resolveCallExecutor(context)
        // The request coroutine is both the call's Job and the coroutine running the pipeline (one object per
        // call). It is attached to handlerJob right away, so it must be completed on every exit path below.
        val callCoroutine = NettyRequestCoroutine(
            staticCallContext + NettyDispatcher.CurrentContext(context, callExecutor)
        )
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
            callCoroutine.resumeWith(Result.failure(cause))
            throw cause
        }
        context.applicationCall = call

        try {
            // Fire channel read for custom handlers added to the pipeline
            context.fireChannelRead(call)

            // Reserve response slot synchronously on the I/O thread for proper ordering
            responseWriter.processResponse(call)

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
            callCoroutine.resumeWith(Result.failure(cause.asCallCompletion()))
            throw cause
        }
    }

    @UseHttp2Push
    internal fun startHttp2PushPromise(context: ChannelHandlerContext, builder: ResponsePushBuilder) {
        val channel = context.channel() as Http2StreamChannel
        val streamId = channel.stream().id()
        val codec = checkNotNull(channel.parent().pipeline().get(Http2FrameCodec::class.java)) {
            "HTTP/2 frame codec is missing from the parent channel pipeline"
        }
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
            startHttp2(child.pipeline().firstContext(), headers)
        } else {
            promise.addListener { future ->
                future.get()
                startHttp2(child.pipeline().firstContext(), headers)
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
        handlerJob.complete()
    }

    companion object {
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
 * [Http2FrameCodec] forwards down the parent pipeline after handling them.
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
