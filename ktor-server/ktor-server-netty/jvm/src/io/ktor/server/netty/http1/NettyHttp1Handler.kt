/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty.http1

import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.netty.NettyApplicationCallHandler.CallHandlerCoroutineName
import io.ktor.server.netty.NettyDispatcher.CurrentContext
import io.ktor.server.netty.NettyRequestCoroutine
import io.ktor.server.netty.cio.*
import io.ktor.util.logging.debug
import io.ktor.util.pipeline.*
import io.ktor.utils.io.*
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.codec.http.*
import io.netty.handler.timeout.ReadTimeoutException
import io.netty.handler.timeout.WriteTimeoutException
import io.netty.util.ReferenceCountUtil
import io.netty.util.concurrent.EventExecutor
import kotlinx.coroutines.*
import java.io.IOException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

internal class NettyHttp1Handler(
    private val applicationProvider: () -> Application,
    private val enginePipeline: EnginePipeline,
    private val environment: ApplicationEnvironment,
    private val resolveCallExecutor: (ChannelHandlerContext) -> EventExecutor,
    private val engineContext: CoroutineContext,
    private val userContext: CoroutineContext,
    private val runningLimit: Int,
    private val loadLimiter: NettyLoadLimiter,
    private val overloadQueueTimeout: Duration,
    private val maxHeaderCount: Int = 128
) : ChannelInboundHandlerAdapter() {
    private var skipEmpty = false
    private var isChunkedRequestBody = false
    private var requestBodyChunkCount = 0
    private var requestBodyChunkBytes = 0L
    private var isDiscardingInput = false

    private lateinit var responseWriter: NettyHttpResponsePipeline

    private val state = NettyHttpHandlerState(runningLimit, onCapacityAvailable = ::drainPending)

    private lateinit var handlerJob: CompletableJob

    // Decoded messages that arrived while activeRequests >= runningLimit.
    // Netty's HTTP codec can decode and deliver many complete pipelined HttpRequest from a single read
    // so the only way to make runningLimit an actual hard cap is to buffer messages here instead of dispatching them,
    // and replay them in order once a slot frees up. Access is confined to this channel's event loop.
    private val pendingMessages = ArrayDeque<Any>()
    private var waitingCallPermit: NettyLoadLimiter.CallWaiter? = null
    private var callPermitTimeout: ScheduledFuture<*>? = null
    private var isWaitingForCallPermit = false
    private var hasReservedCallPermit = false
    private var callAwaitingRequestBody: NettyHttp1ApplicationCall? = null

    internal fun hasActiveCalls(): Boolean = state.activeRequests.value > 0

    private var activated = false

    // Per-channel cache of the connection-stable portion of the per-call coroutine context.
    // The dispatcher, user context, application context, and coroutine name are reused across
    // all requests on this connection, so we build them once and combine only with the per-call
    // [Job] on each request.
    private var channelApplication: Application? = null
    private var channelCoroutineContext: CoroutineContext = EmptyCoroutineContext

    override fun channelActive(context: ChannelHandlerContext) {
        // channelActive may be fired more than once on this handler (for example, when the pipeline is
        // reconfigured during an HTTP/2 cleartext upgrade or via an explicit fireChannelActive call
        // after adding the handler). Guard against re-adding the body handler and the tail sink, which
        // must be present exactly once per pipeline.
        if (activated) {
            context.fireChannelActive()
            return
        }
        activated = true
        val application = applicationProvider()
        handlerJob = SupervisorJob(application.coroutineContext[Job])
        channelApplication = application
        responseWriter = NettyHttpResponsePipeline(
            context = context,
            httpHandlerState = state,
            coroutineContext = handlerJob
        )

        context.channel().config().isAutoRead = false
        context.channel().read()
        context.pipeline().apply {
            addLast(RequestBodyHandler(context, ::hasActiveCalls))
            // Append a tail sink that consumes NettyHttp1ApplicationCall messages forwarded by this handler
            // via fireChannelRead(call). This prevents Netty's tail handler from logging
            // "Discarded inbound message" warnings for calls that pass through any user-added
            // channelPipelineConfig handlers. The call lifecycle is driven by handleRequest, so the sink
            // only needs to drop the call without further action.
            addLast(NettyHttp1ApplicationCallSink)
        }
        context.fireChannelActive()
    }

    override fun channelRead(context: ChannelHandlerContext, message: Any) {
        if (isDiscardingInput) {
            ReferenceCountUtil.release(message)
            return
        }
        // Malformed chunk framing leaves the connection in an unknown framing state (request smuggling risk),
        // so it is answered with 400 and closed instead of being passed on as a (truncated) body.
        if (message is HttpContent && message !is HttpRequest && message.decoderResult().isFailure) {
            rejectRequestBody(context, message)
            return
        }
        if (message is HttpContent && message !is HttpRequest && isTinyChunkFlood(message)) {
            isDiscardingInput = true
            rejectRequestBody(context, message)
            return
        }
        if (message is HttpRequest && message.decoderResult().isFailure && !hasActiveCalls() &&
            pendingMessages.isEmpty()
        ) {
            ReferenceCountUtil.release(message)
            context.respond400BadRequestHttp1()
            return
        }
        if (
            message is HttpRequest && maxHeaderCount > 0 && maxHeaderCount < Int.MAX_VALUE &&
            message.headers().size() > maxHeaderCount
        ) {
            ReferenceCountUtil.release(message)
            val calls = handlerJob.children.mapNotNull { (it as? NettyRequestCoroutine)?.http1Call }.toList()
            context.respond431RequestHeaderFieldsTooLargeHttp1(calls)
            handlerJob.children.forEach { it.cancel(REQUEST_HEADER_LIMIT_REACHED) }
            return
        }
        // These flags track the state of the *live* physical read cycle currently in progress, so they must
        // only be touched here, for messages as they are actually decoded - never from drainPending, which
        // replays messages decoded during a past, already-completed read cycle.
        if (message is LastHttpContent) {
            state.isCurrentRequestFullyRead.compareAndSet(expect = false, update = true)
        }
        if (message is HttpRequest) {
            isChunkedRequestBody = HttpUtil.isTransferEncodingChunked(message)
            requestBodyChunkCount = 0
            requestBodyChunkBytes = 0
            if (message !is LastHttpContent) {
                state.isCurrentRequestFullyRead.compareAndSet(expect = true, update = false)
            }
            state.isChannelReadCompleted.compareAndSet(expect = true, update = false)
        }

        // A pipelined connection can have several complete requests (and their body content) decoded from
        // one physical read. HTTP/1.1 requests on a connection never interleave on the wire, so once one
        // message has been deferred, every message after it - whether it's the rest of that request's body
        // or the start of the next pipelined request - must stay queued in order until we catch up.
        if (pendingMessages.isNotEmpty()) {
            enqueuePending(context, message)
            return
        }
        dispatchOrDefer(context, message)
    }

    private fun isTinyChunkFlood(content: HttpContent): Boolean {
        if (!isChunkedRequestBody) return false
        requestBodyChunkCount++
        requestBodyChunkBytes += content.content().readableBytes()
        val minimumBytes = requestBodyChunkCount.toLong() * MIN_AVERAGE_REQUEST_CHUNK_BYTES
        return requestBodyChunkCount > TINY_REQUEST_CHUNK_ALLOWANCE && requestBodyChunkBytes < minimumBytes
    }

    private fun rejectRequestBody(context: ChannelHandlerContext, content: HttpContent) {
        ReferenceCountUtil.release(content)
        val calls = handlerJob.children.mapNotNull { (it as? NettyRequestCoroutine)?.http1Call }.toList()
        if (calls.isEmpty()) {
            context.respond400BadRequestHttp1()
        } else {
            context.respond400BadRequestHttp1(calls)
        }
        handlerJob.children.forEach { it.cancel(REQUEST_DECODER_FAILURE) }
    }

    private fun dispatchOrDefer(context: ChannelHandlerContext, message: Any) {
        if (message is HttpRequest && state.activeRequests.value >= runningLimit) {
            enqueuePending(context, message)
            return
        }
        if (message is HttpRequest && !acquireCallPermit()) {
            if (!enqueuePending(context, message)) return
            waitForCallPermit(context)
            return
        }
        dispatchMessage(context, message)
    }

    private fun dispatchMessage(context: ChannelHandlerContext, message: Any) {
        when (message) {
            is HttpRequest -> {
                state.activeRequests.incrementAndGet()

                handleRequest(context, message)
                callReadIfNeeded(context)
            }

            is LastHttpContent if !message.content().isReadable && skipEmpty -> {
                skipEmpty = false
                message.release()
                resumeCallPermitAfterRequestBody()
                callReadIfNeeded(context)
            }

            is LastHttpContent -> {
                resumeCallPermitAfterRequestBody()
                context.fireChannelRead(message)
            }

            else -> {
                context.fireChannelRead(message)
            }
        }
    }

    private fun resumeCallPermitAfterRequestBody() {
        val call = callAwaitingRequestBody ?: return
        callAwaitingRequestBody = null
        call.resumeCallPermit(loadLimiter)
    }

    private fun suspendCallPermitWhileAwaitingRequestBody() {
        callAwaitingRequestBody?.suspendCallPermit(loadLimiter)
    }

    /**
     * Replays messages that were buffered by [dispatchOrDefer] while over [runningLimit], now that a slot
     * has freed up. Stops as soon as the next queued message is a new request that would exceed the limit
     * again, leaving it (and everything after it) queued for the next call.
     */
    private fun drainPending(context: ChannelHandlerContext) {
        dispatchPendingMessages(context)
        suspendCallPermitWhileAwaitingRequestBody()
    }

    private fun dispatchPendingMessages(context: ChannelHandlerContext) {
        while (true) {
            val next = pendingMessages.firstOrNull() ?: return
            if (next is HttpRequest && state.activeRequests.value >= runningLimit) return
            if (next is HttpRequest && !acquireCallPermit()) {
                waitForCallPermit(context)
                return
            }
            pendingMessages.removeFirst()
            dispatchMessage(context, next)
        }
    }

    private fun enqueuePending(context: ChannelHandlerContext, message: Any): Boolean {
        if (pendingMessages.size >= MAX_PENDING_MESSAGES) {
            ReferenceCountUtil.release(message)
            context.close()
            return false
        }
        pendingMessages.addLast(message)
        return true
    }

    private fun acquireCallPermit(): Boolean {
        if (hasReservedCallPermit) {
            hasReservedCallPermit = false
            return true
        }
        if (loadLimiter.tryAcquireCall()) return true
        return false
    }

    private fun waitForCallPermit(context: ChannelHandlerContext) {
        if (isWaitingForCallPermit) return
        isWaitingForCallPermit = true
        val waiter = loadLimiter.awaitCall(
            context.executor(),
            Runnable {
                if (!isWaitingForCallPermit || !context.channel().isActive) {
                    loadLimiter.releaseCall()
                    return@Runnable
                }
                isWaitingForCallPermit = false
                waitingCallPermit = null
                callPermitTimeout?.cancel(false)
                callPermitTimeout = null
                hasReservedCallPermit = true
                drainPending(context)
            }
        )
        if (waiter == null) {
            isWaitingForCallPermit = false
            respondOverloaded(context)
            return
        }
        if (isWaitingForCallPermit) {
            waitingCallPermit = waiter
            callPermitTimeout = context.executor().schedule(
                { onCallPermitTimeout(context) },
                overloadQueueTimeout.inWholeNanoseconds,
                TimeUnit.NANOSECONDS
            )
        }
    }

    private fun onCallPermitTimeout(context: ChannelHandlerContext) {
        if (!isWaitingForCallPermit) return
        isWaitingForCallPermit = false
        waitingCallPermit?.let(loadLimiter::cancelCallWaiter)
        waitingCallPermit = null
        callPermitTimeout = null
        respondOverloaded(context)
    }

    private fun respondOverloaded(context: ChannelHandlerContext) {
        while (pendingMessages.isNotEmpty()) {
            ReferenceCountUtil.release(pendingMessages.removeFirst())
        }
        handlerJob.children.forEach { it.cancel(CancellationException("Global call limit exceeded")) }
        context.writeAndFlush(SERVICE_UNAVAILABLE_RESPONSE.copy())
            .addListener(ChannelFutureListener.CLOSE)
    }

    override fun channelInactive(context: ChannelHandlerContext) {
        onConnectionClose(context)
        context.fireChannelInactive()
    }

    override fun handlerRemoved(context: ChannelHandlerContext) {
        if (::handlerJob.isInitialized) {
            val isUpgraded = context.channel().isActive
            for (requestJob in handlerJob.children) {
                if (!isUpgraded || requestJob !is NettyRequestCoroutine) continue
                requestJob.http1Call?.suspendCallPermit(loadLimiter)
            }
            handlerJob.complete()
        }
        callAwaitingRequestBody = null
    }

    private fun onConnectionClose(context: ChannelHandlerContext) {
        if (context.channel().isActive) {
            return
        }
        isWaitingForCallPermit = false
        waitingCallPermit?.let(loadLimiter::cancelCallWaiter)
        waitingCallPermit = null
        callPermitTimeout?.cancel(false)
        callPermitTimeout = null
        if (hasReservedCallPermit) {
            hasReservedCallPermit = false
            loadLimiter.releaseCall()
        }
        callAwaitingRequestBody = null
        while (pendingMessages.isNotEmpty()) {
            ReferenceCountUtil.release(pendingMessages.removeFirst())
        }
        for (requestJob in handlerJob.children) {
            if (requestJob !is NettyRequestCoroutine) continue
            requestJob.http1Call?.onConnectionClosed()
        }
        handlerJob.complete()
    }

    @Suppress("OverridingDeprecatedMember")
    override fun exceptionCaught(context: ChannelHandlerContext, cause: Throwable) {
        when (cause) {
            is IOException -> {
                // Cancellation of in-flight calls and completion of handlerJob is left to
                // onConnectionClose(), triggered by the channelInactive() that follows this close():
                // that path invokes each call's HttpRequestCloseHandlerKey callback (giving opted-in
                // calls their specific ConnectionClosedException cause) before touching handlerJob,
                // so doing it here too would race a generic cause against that specific one.
                environment.log.trace("I/O operation failed", cause)
                context.close()
            }

            is ReadTimeoutException -> {
                if (handlerJob.children.none { it is NettyRequestCoroutine }) {
                    context.fireExceptionCaught(cause)
                    return
                }
                environment.log.debug {
                    "Response read timed out, respond 408 and close connection ${context.channel().remoteAddress()}"
                }
                val calls = handlerJob.children.mapNotNull { (it as? NettyRequestCoroutine)?.http1Call }.toList()
                context.respond408RequestTimeoutHttp1(calls)
                val timeoutCancellation = CancellationException(cause)
                handlerJob.children.forEach { it.cancel(timeoutCancellation) }
            }

            is WriteTimeoutException -> {
                environment.log.debug {
                    "Response write timed out, closing connection to ${context.channel().remoteAddress()}"
                }
                val timeoutCancellation = CancellationException(cause)
                handlerJob.children.forEach { it.cancel(timeoutCancellation) }
                context.close()
            }

            else -> {
                // See the IOException branch above: cleanup is left to the channelInactive()/
                // onConnectionClose() that follows this close().
                context.close()
            }
        }
    }

    override fun channelReadComplete(context: ChannelHandlerContext?) {
        state.isChannelReadCompleted.compareAndSet(expect = false, update = true)
        suspendCallPermitWhileAwaitingRequestBody()
        responseWriter.flushIfNeeded()
        super.channelReadComplete(context)
    }

    private fun handleRequest(context: ChannelHandlerContext, message: HttpRequest) {
        val callExecutor = resolveCallExecutor(context)
        val application = applicationProvider()

        // check for reload before re-using handlerJob
        if (application !== channelApplication) {
            // no connection should outlive the application it was serving
            handlerJob.cancel(CancellationException("Application has been reloaded"))
            handlerJob = SupervisorJob(application.coroutineContext[Job])
            responseWriter.coroutineContext = handlerJob
        }

        // Building the coroutine context is quite expensive, so we cache most of the elements.
        val baseContext = when {
            application === channelApplication && channelCoroutineContext !== EmptyCoroutineContext ->
                channelCoroutineContext

            else -> {
                val newContext = application.coroutineContext +
                    userContext +
                    CurrentContext(context, callExecutor) +
                    CallHandlerCoroutineName +
                    handlerJob
                channelApplication = application
                channelCoroutineContext = newContext
                newContext
            }
        }
        // The request coroutine is both the call's Job and the coroutine running the pipeline (one object per
        // call). It is attached to handlerJob right away, so it must be completed on every exit path below.
        val callCoroutine = NettyRequestCoroutine(baseContext)
        val call = try {
            prepareCallFromRequest(context, message, callContext = callCoroutine.context)
        } catch (cause: Throwable) {
            loadLimiter.releaseCall()
            callCoroutine.resumeWith(Result.failure(cause))
            throw cause
        }
        callCoroutine.invokeOnCompletion { call.releaseCallPermit(loadLimiter) }
        callCoroutine.http1Call = call
        if (message !is LastHttpContent) {
            callAwaitingRequestBody = call
        }

        try {
            // Fire channel read for custom handlers added to the pipeline
            context.fireChannelRead(call)

            // Reserve response slot synchronously on the I/O thread for proper ordering
            responseWriter.processResponse(call)

            // Defer coroutine start to the next event loop tick so that channelReadComplete() fires first.
            // This allows the response pipeline to detect that the request body is still being received and flush headers
            // early instead of buffering them, which is required when the client waits for response headers
            // before sending the request body.
            // Dispatching to the call executor also ensures user handler code does not run on the I/O worker
            // event loop. When resolveCallExecutor is pinned directly to context.executor() (shareWorkGroup),
            // calls that never suspend skip that hop entirely and run on the I/O thread instead; calls that do
            // suspend still resume on that same thread via NettyDispatcher.
            callCoroutine.launchOn(callExecutor) {
                try {
                    if (!call.request.isValid()) {
                        call.respondError400BadRequest()
                        return@launchOn
                    }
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

    /**
     * Returns netty application call with [message] as a request
     * and channel for request body
     */
    private fun prepareCallFromRequest(
        context: ChannelHandlerContext,
        message: HttpRequest,
        callContext: CoroutineContext
    ): NettyHttp1ApplicationCall {
        val requestBodyChannel = when {
            message is LastHttpContent && !message.content().isReadable -> null

            message.method() === HttpMethod.GET &&
                !HttpUtil.isContentLengthSet(message) &&
                !HttpUtil.isTransferEncodingChunked(message) -> {
                skipEmpty = true
                null
            }

            else -> prepareRequestContentChannel(context, message)
        }
        return NettyHttp1ApplicationCall(
            application = applicationProvider(),
            context = context,
            httpRequest = message,
            requestBodyChannel = requestBodyChannel,
            engineContext = engineContext,
            coroutineContext = callContext
        )
    }

    private fun prepareRequestContentChannel(
        context: ChannelHandlerContext,
        message: HttpRequest
    ): ByteReadChannel {
        val bodyHandler = context.pipeline().get(RequestBodyHandler::class.java)
        val result = bodyHandler.newChannel()

        if (message is HttpContent) {
            bodyHandler.channelRead(context, message)
        }

        return result
    }

    private fun callReadIfNeeded(context: ChannelHandlerContext) {
        if (state.activeRequests.value < runningLimit) {
            context.read()
            state.skippedRead.value = false
        } else {
            state.skippedRead.value = true
        }
    }

    private companion object {
        private const val MAX_PENDING_MESSAGES = 128
        private const val TINY_REQUEST_CHUNK_ALLOWANCE = 4096
        private const val MIN_AVERAGE_REQUEST_CHUNK_BYTES = 16L
        private val REQUEST_DECODER_FAILURE = CancellationException("Request decoder failed")
        private val REQUEST_HEADER_LIMIT_REACHED = CancellationException("Request header limit exceeded")
        private val SERVICE_UNAVAILABLE_RESPONSE = DefaultFullHttpResponse(
            HttpVersion.HTTP_1_1,
            HttpResponseStatus.SERVICE_UNAVAILABLE
        ).apply {
            headers().set(HttpHeaderNames.CONTENT_LENGTH, 0)
            headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
            headers().set(HttpHeaderNames.RETRY_AFTER, "1")
        }
    }
}

/**
 * A no-op tail handler that swallows [NettyHttp1ApplicationCall] messages forwarded by
 * [NettyHttp1Handler.handleRequest] via [ChannelHandlerContext.fireChannelRead]. Its sole purpose is to
 * prevent Netty's default tail handler from logging a "Discarded inbound message ... at the tail of the
 * pipeline" warning. Non-call messages are propagated unchanged so they can reach Netty's tail and be
 * released/handled normally.
 */
@ChannelHandler.Sharable
internal object NettyHttp1ApplicationCallSink : ChannelInboundHandlerAdapter() {
    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        if (msg is NettyHttp1ApplicationCall) return
        ctx.fireChannelRead(msg)
    }
}
