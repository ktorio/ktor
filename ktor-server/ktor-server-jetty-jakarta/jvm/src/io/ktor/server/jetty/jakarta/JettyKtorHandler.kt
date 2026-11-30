/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.jetty.jakarta

import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.*
import io.ktor.util.cio.*
import io.ktor.util.pipeline.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import org.eclipse.jetty.http.HttpException
import org.eclipse.jetty.http.HttpStatus
import org.eclipse.jetty.http2.HTTP2Connection
import org.eclipse.jetty.server.Handler
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.util.Callback
import java.io.EOFException
import java.net.SocketException
import java.nio.channels.ClosedChannelException
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

private val JettyCallHandlerCoroutineName = CoroutineName("jetty-call-handler")
private val JettyKtorCounter = AtomicLong()
private const val THREAD_KEEP_ALIVE_TIME = 1L

@OptIn(InternalAPI::class)
internal class JettyKtorHandler(
    private val environment: ApplicationEnvironment,
    private val configuration: JettyApplicationEngineBase.Configuration,
    private val pipeline: EnginePipeline,
    private val applicationProvider: () -> Application
) : Handler.Abstract() {
    private val environmentName = configuration.connectors.joinToString("-") { it.port.toString() }
    private val queue: BlockingQueue<Runnable> = SynchronousQueue()
    private val rejectedExecutionHandler =
        // Always run on caller thread when pool is full or during shutdown.
        // Unlike `ThreadPoolExecutor.CallerRunsPolicy` which discards tasks during shutdown,
        // this ensures cancellation can propagate through the dispatcher.
        RejectedExecutionHandler { r, _ -> r.run() }
    private val executor = ThreadPoolExecutor(
        configuration.callGroupSize,
        configuration.callGroupSize * 8,
        THREAD_KEEP_ALIVE_TIME,
        TimeUnit.MINUTES,
        queue,
        { r -> Thread(r, "ktor-jetty-$environmentName-${JettyKtorCounter.incrementAndGet()}") },
        rejectedExecutionHandler
    )
    private val dispatcher = executor.asCoroutineDispatcher()
    private val handlerContext: CoroutineContext = dispatcher +
        DefaultUncaughtExceptionHandler(environment.log) +
        JettyCallHandlerCoroutineName

    override fun destroy() {
        try {
            super.destroy()
            executor.shutdownNow()
        } finally {
            handlerContext.cancel()
        }
    }

    override fun handle(
        request: Request,
        response: Response,
        callback: Callback,
    ): Boolean {
        try {
            val application = applicationProvider()

            val closeSignal = CompletableDeferred<Unit>()
            val callbackCompleted = AtomicBoolean(false)
            fun completeCallback(action: () -> Unit) {
                if (callbackCompleted.compareAndSet(false, true)) {
                    closeSignal.cancel()
                    action()
                }
            }

            val onRequestFailure: (Throwable?) -> Unit = { cause ->
                if (cause.isTransportDisconnect()) closeSignal.complete(Unit)
            }
            request.addFailureListener(onRequestFailure)
            // Jetty skips registration if the failure is already recorded. Check the stream after
            // registering so an earlier reset is also observed, without reading request content.
            val connection = request.connectionMetaData.connection
            if (connection is HTTP2Connection) {
                request.id.toIntOrNull()?.let { streamId ->
                    val stream = connection.session.getStream(streamId)
                    val endPoint = connection.endPoint
                    if (
                        stream == null || stream.isReset ||
                        (stream.isResetOrFailed && (endPoint.isInputShutdown || endPoint.isOutputShutdown))
                    ) {
                        closeSignal.complete(Unit)
                    }
                }
            }

            val job = application.launch(handlerContext) {
                val call = JettyApplicationCall(
                    application,
                    request,
                    response,
                    executor = executor,
                    userContext = application.coroutineContext,
                    coroutineContext = currentCoroutineContext(),
                    idleTimeout = configuration.idleTimeout
                )
                call.onRequestFailure = onRequestFailure
                call.attributes.put(HttpRequestCloseSignalKey, closeSignal)

                try {
                    pipeline.execute(call)
                    completeCallback { callback.succeeded() }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    completeCallback { tryWriteError(response, request, callback, cancelled) }
                } catch (channelFailed: ChannelIOException) {
                    completeCallback { callback.failed(channelFailed) }
                } catch (error: Throwable) {
                    logError(call, error)
                    completeCallback { tryWriteError(response, request, callback, error) }
                }
            }

            request.addIdleTimeoutListener { timeoutException ->
                job.cancel(CancellationException("Jetty idle timeout expired", timeoutException))
                completeCallback { tryWriteError(response, request, callback, timeoutException) }
                // Returning true indicates that the idle timeout should be handled by the container as a fatal failure.
                true
            }
        } catch (ex: Throwable) {
            environment.log.error("Application cannot fulfill the request", ex)
            Response.writeError(request, response, callback, HttpStatus.INTERNAL_SERVER_ERROR_500, ex.message, ex)
        }

        return true
    }

    private fun tryWriteError(
        response: Response,
        request: Request,
        callback: Callback,
        throwable: Throwable
    ) {
        if (response.isCommitted || runCatching {
                Response.writeError(
                    request,
                    response,
                    callback,
                    HttpStatus.INTERNAL_SERVER_ERROR_500,
                    throwable.message,
                    throwable
                )
            }.isFailure
        ) {
            callback.failed(throwable)
        }
    }
}

private fun Throwable?.isTransportDisconnect(): Boolean = when (this) {
    // Jetty's HTTP parser can report a protocol error as a subtype of EOFException.
    is HttpException -> false

    is EOFException, is SocketException, is ClosedChannelException -> true

    else -> false
}
