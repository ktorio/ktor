/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.apache5

import io.ktor.client.call.*
import io.ktor.client.engine.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.utils.io.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import org.apache.hc.client5.http.async.methods.ConfigurableHttpRequest
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.core5.http.HttpRequest
import org.apache.hc.core5.http.nio.AsyncEntityProducer
import org.apache.hc.core5.http.nio.AsyncRequestProducer
import org.apache.hc.core5.http.nio.DataStreamChannel
import org.apache.hc.core5.http.nio.support.BasicRequestProducer
import org.apache.hc.core5.util.Timeout
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

@Suppress("FunctionName")
@OptIn(InternalAPI::class)
internal fun ApacheRequestProducer(
    requestData: HttpRequestData,
    config: Apache5EngineConfig,
    callContext: CoroutineContext,
    socketTimeout: SocketTimeoutWatchdog,
): AsyncRequestProducer {
    val content = requestData.body
    var length: String? = null
    var type: String? = null

    mergeHeaders(requestData.headers, content) { key, value ->
        when (key) {
            HttpHeaders.ContentLength -> length = value
            HttpHeaders.ContentType -> type = value
        }
    }

    val supportsRequestBody = requestData.method.supportsRequestBody
    val hasContent = !requestData.body.isEmpty()
    val contentLength = length?.toLong() ?: -1
    val isChunked = contentLength == -1L && supportsRequestBody && hasContent

    return BasicRequestProducer(
        setupRequest(requestData, config),
        if (!hasContent && !supportsRequestBody) {
            null
        } else {
            ApacheRequestEntityProducer(requestData, callContext, contentLength, type, isChunked, socketTimeout)
        }
    )
}

@OptIn(InternalAPI::class)
private fun setupRequest(requestData: HttpRequestData, config: Apache5EngineConfig): HttpRequest = with(requestData) {
    val request = ConfigurableHttpRequest(method.value, url.toURI())

    val secure = url.protocol.isSecure()
    mergeHeaders(headers, body) { key, value ->
        when {
            key == HttpHeaders.ContentLength -> {}
            key == HttpHeaders.ContentType -> {}
            secure && key.equals(HttpHeaders.ProxyAuthorization, ignoreCase = true) -> {}
            else -> request.addHeader(key, value)
        }
    }

    with(config) {
        request.config = RequestConfig.custom()
            .setRedirectsEnabled(followRedirects)
            .setConnectionRequestTimeout(connectionRequestTimeout, TimeUnit.MILLISECONDS)
            .setupTimeouts(requestData, config)
            .customRequest()
            .setContentCompressionEnabled(false)
            .build()
    }

    return request
}

/**
 * The response timeout holds the socket timeout of the exchange.
 * Apache applies it to the socket only for HTTP/1.1, so [SocketTimeoutWatchdog] also enforces it for every protocol.
 */
private fun RequestConfig.Builder.setupTimeouts(
    requestData: HttpRequestData,
    config: Apache5EngineConfig,
): RequestConfig.Builder = apply {
    val timeout = requestData.getCapabilityOrNull(HttpTimeoutCapability)
    @Suppress("DEPRECATION")
    timeout?.connectTimeoutMillis?.let { setConnectTimeout(it.toTimeout()) }
    val socketTimeoutMillis = timeout?.socketTimeoutMillis ?: config.socketTimeout.toLong()
    setResponseTimeout(socketTimeoutMillis.toTimeout())
}

internal fun Long.toTimeout(): Timeout =
    when (this) {
        HttpTimeoutConfig.INFINITE_TIMEOUT_MS -> Timeout.INFINITE
        else -> Timeout.ofMilliseconds(this)
    }

internal class ApacheRequestEntityProducer(
    private val requestData: HttpRequestData,
    callContext: CoroutineContext,
    private val contentLength: Long,
    private val contentType: String?,
    private val isChunked: Boolean,
    private val socketTimeout: SocketTimeoutWatchdog,
) : AsyncEntityProducer, CoroutineScope {

    private val waitingForContent = atomic(false)
    private val producerJob = Job()
    override val coroutineContext: CoroutineContext = callContext + producerJob

    private val channel: ByteReadChannel = getChannel(callContext, requestData.body)

    @OptIn(DelicateCoroutinesApi::class)
    private fun getChannel(callContext: CoroutineContext, body: OutgoingContent): ByteReadChannel = when (body) {
        is OutgoingContent.ByteArrayContent -> ByteReadChannel(body.bytes())

        is OutgoingContent.ProtocolUpgrade -> throw UnsupportedContentTypeException(body)

        is OutgoingContent.NoContent -> ByteReadChannel.Empty

        is OutgoingContent.ReadChannelContent -> body.readFrom()

        is OutgoingContent.WriteChannelContent -> GlobalScope.writer(callContext, autoFlush = true) {
            body.writeTo(channel)
        }.channel

        is OutgoingContent.ContentWrapper -> getChannel(callContext, body.delegate())
    }

    init {
        producerJob.invokeOnCompletion { cause ->
            channel.cancel(cause)
        }
    }

    override fun releaseResources() {
        channel.cancel()
        producerJob.complete()
    }

    override fun available(): Int = channel.availableForRead

    override fun produce(channel: DataStreamChannel) {
        var result: Int
        do {
            result = this.channel.readAvailable { buffer: ByteBuffer ->
                channel.write(buffer)
            }
            if (result > 0) socketTimeout.onActivity()
        } while (result > 0)

        if (this.channel.isClosedForRead) {
            this.channel.closedCause?.let { throw it }
            channel.endStream()
            return
        }

        if (result == -1 && !waitingForContent.getAndSet(true)) {
            launch(Dispatchers.Unconfined) {
                try {
                    this@ApacheRequestEntityProducer.channel.awaitContent()
                } finally {
                    waitingForContent.value = false
                    channel.requestOutput()
                }
            }
        }
    }

    override fun getContentLength(): Long = contentLength

    override fun getContentType(): String? = contentType

    override fun getContentEncoding(): String? = null

    override fun isChunked(): Boolean = isChunked

    override fun getTrailerNames(): Set<String> = emptySet()

    override fun isRepeatable(): Boolean = false

    override fun failed(cause: Exception) {
        val mappedCause = mapCause(cause, requestData)
        channel.cancel(mappedCause)
        producerJob.completeExceptionally(mappedCause)
    }
}
