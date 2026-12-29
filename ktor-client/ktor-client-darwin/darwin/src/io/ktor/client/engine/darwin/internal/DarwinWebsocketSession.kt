/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.darwin.internal

import io.ktor.client.engine.darwin.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.util.date.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import io.ktor.websocket.*
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.convert
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.io.readByteArray
import platform.Foundation.*
import platform.darwin.NSInteger
import platform.posix.EMSGSIZE
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@OptIn(InternalAPI::class, UnsafeNumber::class, ExperimentalForeignApi::class)
internal class DarwinWebsocketSession(
    private val callContext: CoroutineContext,
    private val task: NSURLSessionWebSocketTask,
    channelsConfig: WebSocketChannelsConfig,
    private val requestData: HttpRequestData,
) : WebSocketSession {

    private val requestTime: GMTDate = GMTDate()
    val response = CompletableDeferred<HttpResponseData>()

    private val _incoming = Channel.from<Frame>(channelsConfig.incoming)
    private val _outgoing = Channel.from<Frame>(channelsConfig.outgoing)
    private val socketJob = Job(callContext[Job])
    override val coroutineContext: CoroutineContext = callContext + socketJob

    override var masking: Boolean
        get() = true
        set(value) {
            if (!value) throw WebSocketException("Masking switch is not supported in Darwin engine.")
        }

    @OptIn(ExperimentalForeignApi::class)
    override var maxFrameSize: Long
        get() = task.maximumMessageSize.convert()
        set(value) {
            task.setMaximumMessageSize(value.convert())
        }

    override fun checksMaxMessageSize(): Boolean = true

    override val incoming: ReceiveChannel<Frame>
        get() = _incoming

    override val outgoing: SendChannel<Frame>
        get() = _outgoing

    override val extensions: List<WebSocketExtension<*>>
        get() = emptyList()

    init {
        launch {
            receiveMessages()
        }
        launch {
            sendMessages()
        }
        coroutineContext.job.invokeOnCompletion { cause ->
            if (cause != null && cause !is CancellationException) {
                val code = CloseReason.Codes.INTERNAL_ERROR.code.convert<NSInteger>()
                task.cancelWithCloseCode(code, "Client failed".toByteArray().toNSData())
            }
            _incoming.close(cause)
            _outgoing.cancel(cause = cause as? CancellationException ?: CancellationException(cause))
        }
    }

    private suspend fun receiveMessages() {
        while (true) {
            val message = try {
                task.receiveMessage()
            } catch (cause: FrameTooBigException) {
                if (!response.isCompleted) throw cause
                closeFrameTooBig(cause)
                return
            }
            val frame = when (message.type) {
                NSURLSessionWebSocketMessageTypeData ->
                    Frame.Binary(true, message.data()!!.toByteArray())

                NSURLSessionWebSocketMessageTypeString ->
                    Frame.Text(true, message.string()!!.toByteArray())

                else -> throw IllegalArgumentException("Unknown message $message")
            }
            _incoming.send(frame)
        }
    }

    private fun receiveFrame(frame: Frame) {
        val result = _incoming.trySend(frame)
        if (result.isSuccess || result.isClosed) return

        launch(start = CoroutineStart.UNDISPATCHED) {
            _incoming.send(frame)
        }
    }

    private suspend fun sendMessages() {
        _outgoing.consumeEach { frame ->
            when (frame.frameType) {
                FrameType.TEXT -> {
                    suspendCancellableCoroutine { continuation ->
                        task.sendMessage(
                            NSURLSessionWebSocketMessage(
                                frame.data.decodeToString(
                                    0,
                                    0 + frame.data.size
                                )
                            )
                        ) { error ->
                            if (error == null) {
                                continuation.resume(Unit)
                            } else {
                                continuation.resumeWithException(DarwinHttpRequestException(error))
                            }
                        }
                    }
                }

                FrameType.BINARY -> {
                    suspendCancellableCoroutine { continuation ->
                        task.sendMessage(NSURLSessionWebSocketMessage(frame.data.toNSData())) { error ->
                            if (error == null) {
                                continuation.resume(Unit)
                            } else {
                                continuation.resumeWithException(DarwinHttpRequestException(error))
                            }
                        }
                    }
                }

                FrameType.CLOSE -> {
                    val data = buildPacket { writeFully(frame.data) }
                    val code = data.readShort().convert<NSInteger>()
                    val reason = data.readByteArray()
                    task.cancelWithCloseCode(code, reason.toNSData())
                    return@sendMessages
                }

                FrameType.PING -> {
                    val payload = frame.readBytes()
                    task.sendPingWithPongReceiveHandler { error ->
                        if (error != null) {
                            cancel("Error receiving pong", DarwinHttpRequestException(error))
                            return@sendPingWithPongReceiveHandler
                        }
                        receiveFrame(Frame.Pong(payload))
                    }
                }

                else -> {
                    throw IllegalArgumentException("Unknown frame type: $frame")
                }
            }
        }
    }

    override suspend fun flush() {}

    @Deprecated(
        "Use cancel() instead.",
        ReplaceWith("cancel()", "kotlinx.coroutines.cancel"),
        DeprecationLevel.ERROR
    )
    override fun terminate() {
        task.cancelWithCloseCode(CloseReason.Codes.NORMAL.code.convert(), null)
        coroutineContext.cancel()
    }

    fun didOpen(protocol: String?) {
        val headers = if (protocol != null) headersOf(HttpHeaders.SecWebSocketProtocol, protocol) else Headers.Empty

        val response = HttpResponseData(
            HttpStatusCode.SwitchingProtocols,
            requestTime,
            headers,
            HttpProtocolVersion.HTTP_1_1,
            this,
            callContext
        )
        this.response.complete(response)
    }

    fun didComplete(error: NSError?) {
        if (error == null) {
            socketJob.cancel()
            return
        }

        val nsResponse = task.response() as? NSHTTPURLResponse
        if (nsResponse != null && nsResponse.statusCode.toInt() != HttpStatusCode.SwitchingProtocols.value) {
            // Server rejected the upgrade.
            // We don't have the response body. We proceed without the body, so that the rest of the response
            // is available in WebSocketHandshakeException.response when it's thrown in WebSockets plugin.
            val status = HttpStatusCode.fromValue(nsResponse.statusCode.toInt())
            val response = HttpResponseData(
                status,
                requestTime,
                nsResponse.readHeaders(requestData.method, status, requestData.attributes),
                HttpProtocolVersion.HTTP_1_1,
                ByteReadChannel.Empty,
                callContext
            )
            this.response.complete(response)
            socketJob.complete()
            return
        }

        val exception = convertWebsocketError(error)
        // The session is already handed over to the user, so the error is reported through it
        // instead of failing the call
        if (exception is FrameTooBigException && response.isCompleted) {
            closeFrameTooBig(exception)
            return
        }
        response.completeExceptionally(exception)
        socketJob.completeExceptionally(exception)
    }

    private fun closeFrameTooBig(cause: FrameTooBigException) {
        _incoming.close(cause)
        val reason = CloseReason.truncated(CloseReason.Codes.TOO_BIG, cause.message)
        task.cancelWithCloseCode(reason.code.convert(), reason.message.toByteArray().toNSData())
        socketJob.cancel()
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun didClose(
        code: NSURLSessionWebSocketCloseCode,
        reason: NSData?,
        webSocketTask: NSURLSessionWebSocketTask
    ) {
        val closeReason =
            CloseReason(code.toShort(), reason?.toByteArray()?.let { it.decodeToString(0, 0 + it.size) } ?: "")
        if (!_incoming.isClosedForSend) {
            _incoming.trySend(Frame.Close(closeReason))
        }
        socketJob.cancel()
        webSocketTask.cancelWithCloseCode(code, reason)
    }
}

@OptIn(UnsafeNumber::class)
private suspend fun NSURLSessionWebSocketTask.receiveMessage(): NSURLSessionWebSocketMessage =
    suspendCancellableCoroutine {
        receiveMessageWithCompletionHandler { message, error ->
            if (error != null) {
                if (
                    // The handshake was rejected: let didComplete complete with the response data
                    // so that WebSockets plugin can throw WebSocketHandshakeException (KTOR-9729)
                    // or so Auth plugin can handle the failure (KTOR-7363)
                    hasFailedHandshake() ||
                    // KTOR-6198 We want to set correct close code and reason on
                    // URLSession:webSocketTask:didCloseWithCode:reason:
                    (this.closeCode != NSURLSessionWebSocketCloseCodeInvalid)
                ) {
                    it.cancel()
                    return@receiveMessageWithCompletionHandler
                }

                it.resumeWithException(convertWebsocketError(error))
                return@receiveMessageWithCompletionHandler
            }
            if (message == null) {
                it.resumeWithException(IllegalArgumentException("Received null message"))
                return@receiveMessageWithCompletionHandler
            }

            it.resume(message)
        }
    }

@OptIn(UnsafeNumber::class)
@Suppress("REDUNDANT_CALL_OF_CONVERSION_METHOD")
internal fun NSURLSessionTask.getStatusCode() = (response() as NSHTTPURLResponse?)?.statusCode?.toInt()

private fun NSURLSessionWebSocketTask.hasFailedHandshake() = when (getStatusCode()) {
    null, HttpStatusCode.SwitchingProtocols.value -> false
    else -> true
}

@OptIn(UnsafeNumber::class, ExperimentalForeignApi::class)
private fun convertWebsocketError(error: NSError): Exception = when {
    (error.domain == NSPOSIXErrorDomain || error.domain == "kNWErrorDomainPOSIX") &&
        error.code.convert<Int>() == EMSGSIZE -> {
        FrameTooBigException(frameSize = -1L, DarwinHttpRequestException(error))
    }

    else -> DarwinHttpRequestException(error)
}
