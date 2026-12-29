/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.plugins.sse

import io.ktor.client.network.sockets.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.sse.*
import io.ktor.util.*
import io.ktor.util.logging.*
import io.ktor.utils.io.*
import io.ktor.utils.io.CancellationException
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds

@OptIn(InternalAPI::class)
@Deprecated("It should be marked with `@InternalAPI`, please use `ClientSSESession` instead")
public class DefaultClientSSESession(
    content: SSEClientContent,
    private var input: ByteReadChannel,
    override val coroutineContext: CoroutineContext
) : SSESession {
    private var lastEventId: String? = null
    private var reconnectionTimeMillis = content.reconnectionTime.inWholeMilliseconds
    private val showCommentEvents = content.showCommentEvents
    private val showRetryEvents = content.showRetryEvents
    private val maxReconnectionAttempts = content.maxReconnectionAttempts
    private var needToReconnect = maxReconnectionAttempts > 0
    private val bodyBuffer: BodyBuffer = content.bufferPolicy.toBodyBuffer()
    private val initialRequest = content.initialRequest
    private val clientForReconnection = initialRequest.attributes[SSEClientForReconnectionAttr]
    private val callContext = content.callContext

    private val closed = atomic(false)

    override fun bodyBuffer(): ByteArray = bodyBuffer.toByteArray()

    public constructor(
        content: SSEClientContent,
        input: ByteReadChannel
    ) : this(content, input, content.callContext + Job() + CoroutineName("DefaultClientSSESession"))

    override val incoming: Flow<ServerSentEvent> = flow {
        // inner while for parsing events of current input (=connection), and when the current input is closed,
        // we have an outer while to obtain new input
        while (this@DefaultClientSSESession.coroutineContext.isActive) {
            while (this@DefaultClientSSESession.coroutineContext.isActive) {
                val event = input.tryParseEvent() ?: break

                if (event.isCommentsEvent() && !showCommentEvents) continue
                if (event.isRetryEvent() && !showRetryEvents) continue

                bodyBuffer.appendEvent(event)
                emit(event)
            }

            if (needToReconnect) {
                doReconnection()
            } else {
                break
            }
        }
    }.catch { cause ->
        if (cause is CancellationException) {
            return@catch
        }

        LOGGER.trace { "Error during SSE session processing: $cause" }
        throw cause
    }.onCompletion { cause ->
        close()

        if (cause != null && cause !is CancellationException) {
            throw SSEClientException(cause = cause, message = cause.message)
        }
    }

    init {
        coroutineContext.job.invokeOnCompletion {
            close()
        }
    }

    private suspend fun doReconnection() = coroutineScope {
        val sessionContext = this@DefaultClientSSESession.coroutineContext
        val handle = sessionContext.job.invokeOnCompletion { cause ->
            val cause = cause as? CancellationException ?: CancellationException("SSE session was cancelled", cause)
            this@coroutineScope.cancel(cause)
        }
        try {
            withContext(sessionContext.minusKey(Job)) {
                reconnect()
            }
        } finally {
            handle.dispose()
        }
    }

    private suspend fun reconnect() {
        var retries = 1
        while (retries <= maxReconnectionAttempts) {
            try {
                input.cancel()

                delay(reconnectionTimeMillis.milliseconds)

                val reconnectionRequest = getRequestForReconnection()
                LOGGER.trace {
                    "Sending SSE request ${reconnectionRequest.url} (attempt ${retries + 1}/${maxReconnectionAttempts + 1})"
                }

                val reconnectionResponse = clientForReconnection.execute(reconnectionRequest).response
                LOGGER.trace { "Receive response for reconnection SSE request to ${reconnectionRequest.url}" }
                checkResponse(reconnectionResponse)

                if (reconnectionResponse.status == HttpStatusCode.NoContent) {
                    needToReconnect = false
                }

                input = reconnectionResponse.rawContent
                return
            } catch (cause: SSEClientException) {
                throw cause
            } catch (cause: Throwable) {
                currentCoroutineContext().ensureActive()
                if (retries == maxReconnectionAttempts) {
                    LOGGER.trace {
                        "Max retries ($maxReconnectionAttempts) reached for SSE reconnection, closing session"
                    }
                    throw cause
                }
                LOGGER.trace { "SSE reconnection attempt ${retries + 1} failed" }
                retries++
            }
        }
    }

    private fun getRequestForReconnection() = HttpRequestBuilder().takeFrom(initialRequest).apply {
        attributes.remove(sseRequestAttr)
        attributes.put(SSEReconnectionRequestAttr, true)

        lastEventId?.let {
            headers.append(HttpHeaders.LastEventID, it)
        }
    }

    private fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return

        coroutineContext.cancel()
        input.cancel()
        callContext.cancel()
    }

    private suspend fun ByteReadChannel.tryParseEvent(): ServerSentEvent? =
        try {
            parseEvent()
        } catch (cause: IOException) {
            val rootCause = cause.rootCause
            if (rootCause is SocketTimeoutException) {
                throw rootCause
            }

            // this is expected when the server disconnects
            null
        }

    private suspend fun ByteReadChannel.parseEvent(): ServerSentEvent? {
        var data: CharSequence? = null
        var comments: CharSequence? = null
        var eventType: String? = null
        var curRetry: Long? = null
        var lastEventId: String? = this@DefaultClientSSESession.lastEventId

        var line: String
        do {
            line = readLineWithSave() ?: return null
        } while (line.isBlank())

        while (true) {
            val value = line.fieldValue()
            when {
                line.isBlank() -> {
                    this@DefaultClientSSESession.lastEventId = lastEventId

                    val event = ServerSentEvent(
                        data?.toString(),
                        eventType,
                        lastEventId,
                        curRetry,
                        comments?.toString(),
                    )

                    if (!event.isEmpty()) {
                        return event
                    }
                }

                line.startsWith(COLON) -> comments = comments.joinLine(value)
                line.isField("event") -> eventType = value
                line.isField("data") -> data = data.joinLine(value)

                line.isField("retry") -> {
                    value.toLongOrNull()?.let {
                        reconnectionTimeMillis = it
                        curRetry = it
                    }
                }

                line.isField("id") -> if (!value.contains(NULL)) {
                    lastEventId = value
                }
            }
            line = readLineWithSave() ?: return null
        }
    }

    private suspend fun ByteReadChannel.readLineWithSave(): String? {
        return readLine(lineEnding = LineEnding.Lenient)
            ?.also(bodyBuffer::appendLine)
    }

    private fun ServerSentEvent.isEmpty() =
        data == null && id == null && event == null && retry == null && comments == null

    private fun ServerSentEvent.isCommentsEvent() =
        data == null && event == null && id == null && retry == null && comments != null

    private fun ServerSentEvent.isRetryEvent() =
        data == null && event == null && id == null && comments == null && retry != null
}

private const val NULL = "\u0000"

private fun String.isField(name: String): Boolean =
    startsWith(name) && (length == name.length || this[name.length] == ':')

/** Returns the part after the colon without the single leading space, or an empty string if there is no colon. */
@OptIn(InternalAPI::class)
private fun String.fieldValue(): String {
    val colonIndex = indexOf(COLON)
    if (colonIndex < 0) return ""

    val valueIndex = colonIndex + 1
    return substring(if (startsWith(SPACE, valueIndex)) valueIndex + 1 else valueIndex)
}

/**
 * Joins lines with [END_OF_LINE]. The first line is returned as is, without copying it;
 * the following lines are collected in a [StringBuilder].
 */
@OptIn(InternalAPI::class)
private fun CharSequence?.joinLine(line: String): CharSequence = when (this) {
    null -> line
    is StringBuilder -> append(END_OF_LINE).append(line)
    else -> StringBuilder(this).append(END_OF_LINE).append(line)
}
