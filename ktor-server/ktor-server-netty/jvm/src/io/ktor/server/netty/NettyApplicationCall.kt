/*
 * Copyright 2014-2019 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty

import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.*
import io.ktor.utils.io.*
import io.netty.buffer.ByteBuf
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import io.netty.util.ReferenceCountUtil
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job

public abstract class NettyApplicationCall(
    application: Application,
    public val context: ChannelHandlerContext,
    private val requestMessage: Any,
) : BaseApplicationCall(application) {

    public abstract override val request: NettyApplicationRequest
    public abstract override val response: NettyApplicationResponse

    internal lateinit var previousCallFinished: ChannelPromise

    /**
     * Set success when the response is ready to read or failed if a response is cancelled
     */
    internal lateinit var finishedEvent: ChannelPromise

    @Volatile
    internal var lastResponseWrite: ChannelFuture? = null

    @OptIn(InternalAPI::class)
    internal fun onConnectionClosed() {
        if (lastResponseWrite?.isSuccess == true) return
        attributes.getOrNull(HttpRequestCloseHandlerKey)?.invoke()
    }

    /**
     * Tracks the lifetime of the response write on the Netty I/O thread.
     *
     * This Job is a child of the call's coroutine [Job] (see [coroutineContext]), so the call's
     * coroutine remains "completing" — and is awaited by the parent application Job during graceful
     * shutdown — until the response is fully written. This removes the need to suspend on
     * [Job.join] from the application thread at the end of each call (for example, the
     * [io.ktor.server.netty.NettyApplicationEngine] AFTER_CALL_PHASE interceptor).
     *
     * Initialized via [initResponseWriteJob] on the Netty I/O thread synchronously after call
     * construction (from `processResponse`) and before the user handler coroutine is launched.
     * The deferred initialization is required because subclasses bind [coroutineContext] in their
     * own primary constructor, after the base class constructor has finished.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.netty.NettyApplicationCall.responseWriteJob)
     */
    public lateinit var responseWriteJob: Job
        private set

    private lateinit var completableResponseWriteJob: CompletableJob

    /**
     * Initializes [responseWriteJob] as a child of the call's coroutine [Job]. Called synchronously
     * on the Netty I/O thread right after the call is constructed and before the user handler
     * coroutine is launched, so the field is safely published to all subsequent readers via the
     * handler-dispatch happens-before edge.
     */
    internal fun initResponseWriteJob() {
        val callJob = coroutineContext[Job]
        val job = Job(parent = callJob)
        job.invokeOnCompletion { onResponseWriteCompleted() }
        completableResponseWriteJob = job
        responseWriteJob = job
    }

    /**
     * Marks [responseWriteJob] as successfully completed. Used on the normal (non-error) path once the
     * response write has been dispatched, so completion goes through [CompletableJob.complete]'s fast
     * path instead of the cancellation machinery that [Job.cancel] always incurs.
     */
    internal fun completeResponseWriteJob() {
        completableResponseWriteJob.complete()
    }

    private val messageReleased = atomic(false)
    private val callPermitState = atomic(CALL_PERMIT_HELD)
    private val activeRequestSlotReleased = atomic(false)

    internal var isByteBufferContent = false

    internal fun releaseCallPermit(loadLimiter: NettyLoadLimiter) {
        if (callPermitState.getAndSet(CALL_PERMIT_RELEASED) == CALL_PERMIT_HELD) {
            loadLimiter.releaseCall()
        }
    }

    internal fun suspendCallPermit(loadLimiter: NettyLoadLimiter) {
        if (callPermitState.compareAndSet(expect = CALL_PERMIT_HELD, update = CALL_PERMIT_SUSPENDED)) {
            loadLimiter.releaseCall()
        }
    }

    internal fun resumeCallPermit(loadLimiter: NettyLoadLimiter) {
        if (callPermitState.value != CALL_PERMIT_SUSPENDED) return
        loadLimiter.forceAcquireCall()
        if (!callPermitState.compareAndSet(expect = CALL_PERMIT_SUSPENDED, update = CALL_PERMIT_HELD)) {
            loadLimiter.releaseCall()
        }
    }

    internal fun releaseActiveRequestSlot(state: NettyHttpHandlerState, context: ChannelHandlerContext) {
        if (activeRequestSlotReleased.compareAndSet(expect = false, update = true)) {
            state.onLastResponseMessage(context)
        }
    }

    /**
     * Returns http content object with [buf] content if [isByteBufferContent] is false,
     * [buf] otherwise.
     */
    internal open fun prepareMessage(buf: ByteBuf, isLastContent: Boolean): Any {
        return buf
    }

    /**
     * Returns the 'end of content' http marker if [isByteBufferContent] is false,
     * null otherwise
     */
    internal open fun prepareEndOfStreamMessage(lastTransformed: Boolean): Any? {
        return null
    }

    /**
     * Add [MessageToByteEncoder] to the channel handler pipeline if http upgrade is supported,
     * [IllegalStateException] otherwise
     */
    internal open fun upgrade(dst: ChannelHandlerContext) {
        throw IllegalStateException("Already upgraded")
    }

    internal abstract fun isContextCloseRequired(): Boolean

    /**
     * Flushes written response data right before the channel is closed by the response pipeline.
     * Protocol-specific implementations may piggyback their end-of-stream signal on this flush.
     *
     * [lastFuture] is the future of the last response write. It may still be pending (for example,
     * queued behind flow control) when this is called, so implementations that send an explicit
     * end-of-stream signal on the underlying channel (rather than through this context) must wait
     * for it to complete first, or risk racing ahead of not-yet-transmitted data.
     */
    internal open fun flushBeforeClose(context: ChannelHandlerContext, lastFuture: ChannelFuture) {
        context.flush()
    }

    /**
     * Marks the call as ready to finish, without suspending the calling coroutine.
     *
     * The response writer runs on the Netty I/O thread and signals completion through
     * [responseWriteJob]; because that job is a child of the call's coroutine [Job], the call
     * naturally remains "completing" until the write finishes — there is no need to join here.
     * Per-call cleanup (request close + request message release) is performed by
     * [onResponseWriteCompleted] when [responseWriteJob] completes (registered as an
     * `invokeOnCompletion` handler in [initResponseWriteJob]).
     *
     * Throws if [NettyApplicationResponse.ensureResponseSent] fails. In that case the failure is
     * propagated through [finishedEvent] and the response write job is cancelled so cleanup still
     * runs via the registered completion handler.
     */
    internal fun finish() {
        try {
            response.ensureResponseSent()
        } catch (cause: Throwable) {
            finishedEvent.setFailure(cause)
            // Cancelling the job drives `onResponseWriteCompleted` via invokeOnCompletion.
            responseWriteJob.cancel()
            throw cause
        }
    }

    private fun onResponseWriteCompleted() {
        request.close()
        releaseRequestMessage()
    }

    internal fun dispose() {
        response.close()
        request.close()
        releaseRequestMessage()
    }

    private fun releaseRequestMessage() {
        if (messageReleased.compareAndSet(expect = false, update = true)) {
            ReferenceCountUtil.release(requestMessage)
        }
    }

    private companion object {
        private const val CALL_PERMIT_HELD = 0
        private const val CALL_PERMIT_SUSPENDED = 1
        private const val CALL_PERMIT_RELEASED = 2
    }
}
