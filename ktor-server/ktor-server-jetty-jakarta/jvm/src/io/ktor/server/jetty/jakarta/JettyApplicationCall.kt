/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.jetty.jakarta

import io.ktor.http.Headers
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.RequestConnectionPoint
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.OutputStreamContent
import io.ktor.http.parseQueryString
import io.ktor.http.withEmptyStringForValuelessKeys
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.*
import io.ktor.server.jetty.jakarta.JettyWebsocketConnection.Companion.upgradeAndAwait
import io.ktor.server.request.RequestCookies
import io.ktor.server.request.encodeParameters
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.ResponseHeaders
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.*
import io.ktor.utils.io.pool.ByteBufferPool
import kotlinx.coroutines.suspendCancellableCoroutine
import org.eclipse.jetty.http.HttpException
import org.eclipse.jetty.http.HttpHeader
import org.eclipse.jetty.io.Content
import org.eclipse.jetty.io.EndPoint
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.util.Callback
import java.io.EOFException
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.util.concurrent.Executor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

internal val bufferPool = ByteBufferPool(bufferSize = 32_768)
internal val emptyBuffer = ByteBuffer.allocate(0)

@InternalAPI
public class JettyApplicationCall(
    application: Application,
    jettyRequest: Request,
    jettyResponse: Response,
    private val executor: Executor,
    private val userContext: CoroutineContext,
    override val coroutineContext: CoroutineContext,
    private val idleTimeout: Duration?
) : BaseApplicationCall(application) {

    override val request: JettyApplicationRequest =
        JettyApplicationRequest(jettyRequest)
    private val endPoint: EndPoint = jettyRequest.connectionMetaData.connection.endPoint

    override val response: JettyApplicationResponse = JettyApplicationResponse(endPoint, jettyResponse)

    init {
        putResponseAttribute()
    }

    /**
     * Cancels the call through [HttpRequestCloseHandlerKey] when Jetty reports a transport disconnect.
     * Jetty reports failures to its request failure listener, pending reads, or pending write callbacks.
     */
    internal fun onRequestFailure(cause: Throwable?) {
        if (cause.isTransportDisconnect(endPoint)) {
            attributes.getOrNull(HttpRequestCloseHandlerKey)?.invoke()
        }
    }

    @InternalAPI
    public inner class JettyApplicationRequest(request: Request) : BaseApplicationRequest(this) {
        internal var upgraded: Boolean = false

        private val requestBodyChannel: ByteReadChannel by lazy {
            if (upgraded) return@lazy ByteReadChannel.Empty
            call.bodyReader(request, call.application.log, idleTimeout, ::onRequestFailure).channel
        }

        override val cookies: RequestCookies = object : RequestCookies(this@JettyApplicationRequest) {
            override fun fetchCookies(): Map<String, String> =
                Request.getCookies(request).associate { it.name to it.value }
        }

        override val engineHeaders: Headers = JettyHeaders(request)

        override val engineReceiveChannel: ByteReadChannel get() = requestBodyChannel

        override val local: RequestConnectionPoint = JettyConnectionPoint(request)

        @OptIn(InternalAPI::class)
        override val queryParameters: Parameters by lazy {
            encodeParameters(rawQueryParameters)
                .withEmptyStringForValuelessKeys()
        }

        override val rawQueryParameters: Parameters by lazy(LazyThreadSafetyMode.NONE) {
            val queryString = request.httpURI.query ?: return@lazy Parameters.Empty
            parseQueryString(queryString, decode = false)
        }
    }

    @InternalAPI
    public inner class JettyApplicationResponse(
        private val endpoint: EndPoint,
        private val response: Response,
    ) : BaseApplicationResponse(this@JettyApplicationCall) {

        private val failureAwareResponse: Response by lazy {
            object : Response.Wrapper(response.request, response) {
                override fun write(last: Boolean, content: ByteBuffer?, callback: Callback) {
                    super.write(
                        last,
                        content,
                        object : Callback.Nested(callback) {
                            override fun failed(cause: Throwable?) {
                                // Jetty may report a transport failure only to the pending write callback.
                                try {
                                    onRequestFailure(cause)
                                } finally {
                                    super.failed(cause)
                                }
                            }
                        }
                    )
                }
            }
        }

        private fun responseForWrite(): Response =
            if (attributes.contains(HttpRequestCloseHandlerKey)) failureAwareResponse else response

        @Volatile
        private var completed: Boolean = false

        init {
            pipeline.intercept(ApplicationSendPipeline.Engine) {
                if (completed) return@intercept
                completed = true

                if (responseBodyJob.isInitialized()) {
                    responseBodyJob.value.apply {
                        runCatching {
                            channel.flushAndClose()
                        }
                        join()
                    }
                    return@intercept
                }

                try {
                    if (!response.isCommitted) {
                        suspendCancellableCoroutine { continuation ->
                            responseForWrite().write(true, emptyBuffer, continuation.asCallback())
                        }
                    }
                } catch (cause: Throwable) {
                    throw ChannelWriteException(exception = cause)
                }
            }
        }

        private val responseBodyJob: Lazy<ReaderJob> = lazy {
            call.bodyWriter(responseForWrite())
        }

        override val headers: ResponseHeaders = object : ResponseHeaders() {
            override fun engineAppendHeader(name: String, value: String) {
                response.headers.add(name, value)
            }

            override fun getEngineHeaderNames(): List<String> =
                response.headers.fieldNamesCollection.toList()

            override fun getEngineHeaderValues(name: String): List<String> =
                response.headers.getValuesList(name)
        }

        override suspend fun respondUpgrade(upgrade: OutgoingContent.ProtocolUpgrade) {
            // 1. Mark request / response as complete
            completed = true
            request.upgraded = true

            // 2. Close body writing job
            if (responseBodyJob.isInitialized()) {
                responseBodyJob.value.channel.flushAndClose()
                responseBodyJob.value.join()
            }

            // 3. Close response output
            suspendCancellableCoroutine { continuation ->
                responseForWrite().write(true, emptyBuffer, continuation.asCallback())
            }

            // 4. Redirect socket I/O to jetty connection
            val websocketConnection = JettyWebsocketConnection(
                endpoint,
                bufferPool,
                call.coroutineContext,
                executor
            )

            // 5. Handle the websocket upgrade
            upgrade.upgradeAndAwait(
                websocketConnection,
                userContext
            )
        }

        override suspend fun respondFromBytes(bytes: ByteArray) {
            suspendCancellableCoroutine { continuation ->
                responseForWrite().write(true, ByteBuffer.wrap(bytes), continuation.asCallback())
            }
        }

        override suspend fun respondNoContent(content: OutgoingContent.NoContent) {
            // Jetty sets `Content-Length` to the written size if the first write is the last one,
            // so don't mark it as last when the length is intentionally omitted (204, 304, HEAD).
            // The response is completed by the handler callback then.
            val last = response.headers.contains(HttpHeader.CONTENT_LENGTH)
            suspendCancellableCoroutine { continuation ->
                responseForWrite().write(last, emptyBuffer, continuation.asCallback())
            }
        }

        @OptIn(InternalAPI::class)
        override suspend fun respondWriteChannelContent(content: OutgoingContent.WriteChannelContent) {
            when (content) {
                is OutputStreamContent -> Content.Sink.asOutputStream(responseForWrite()).use { stream ->
                    content.writeTo(stream)
                }

                else -> super.respondWriteChannelContent(content)
            }
        }

        override suspend fun responseChannel(): ByteWriteChannel =
            responseBodyJob.value.channel

        override fun setStatus(statusCode: HttpStatusCode) {
            response.status = statusCode.value
        }
    }
}

private fun Throwable?.isTransportDisconnect(endPoint: EndPoint): Boolean = when (this) {
    // Jetty reports an HTTP/1 body cut short by the client and a malformed body with the same early EOF exception.
    // Only a disconnect shuts down the connection's input.
    is HttpException -> this is EOFException && endPoint.isInputShutdown

    is EOFException, is SocketException, is ClosedChannelException -> true

    else -> false
}
