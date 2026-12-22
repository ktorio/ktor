/*
* Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
*/

package io.ktor.client.engine.okhttp

import io.ktor.client.call.*
import io.ktor.client.engine.*
import io.ktor.client.io.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.sse.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.util.*
import io.ktor.util.date.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.internal.http.HttpMethod
import okio.BufferedSource
import okio.use
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

@OptIn(InternalAPI::class, DelicateCoroutinesApi::class)
public class OkHttpEngine(override val config: OkHttpConfig) : HttpClientEngineBase("ktor-okhttp") {
    override val supportedCapabilities: Set<HttpClientEngineCapability<*>> =
        setOf(HttpTimeoutCapability, WebSocketCapability, SSECapability)

    private val requestsJob: CoroutineContext

    override val coroutineContext: CoroutineContext

    /**
     * Cache that keeps least recently used [OkHttpClient] instances.
     */
    private val clientCache = createLRUCache(::createOkHttpClient, {}, config.clientCacheSize)

    init {
        configurePlatform()

        val parent = super.coroutineContext.job
        requestsJob = SilentSupervisor(parent)
        coroutineContext = super.coroutineContext + requestsJob

        GlobalScope.launch(super.coroutineContext, start = CoroutineStart.ATOMIC) {
            try {
                requestsJob.job.join()
            } finally {
                clientCache.forEach { (_, client) ->
                    client.connectionPool.evictAll()
                    client.dispatcher.executorService.shutdown()
                }
            }
        }
    }

    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val callContext = callContext()
        val engineRequest = data.convertToOkHttpRequest(callContext, config)

        val requestEngine = clientCache[data.getCapabilityOrNull(HttpTimeoutCapability)]
            ?: error("OkHttpClient can't be constructed because HttpTimeout plugin is not installed")

        return when {
            data.isUpgradeRequest() -> executeWebSocketRequest(requestEngine, engineRequest, callContext, data)
            else -> executeHttpRequest(requestEngine, engineRequest, callContext, data)
        }
    }

    override fun close() {
        super.close()
        (requestsJob[Job] as CompletableJob).complete()
    }

    private suspend fun executeWebSocketRequest(
        engine: OkHttpClient,
        engineRequest: Request,
        callContext: CoroutineContext,
        requestData: HttpRequestData,
    ): HttpResponseData {
        val requestTime = GMTDate()
        val wsConfig = requestData.attributes[WEBSOCKETS_KEY]
        val session = OkHttpWebsocketSession(
            engine = engine,
            webSocketFactory = config.webSocketFactory ?: engine,
            engineRequest = engineRequest,
            coroutineContext = callContext,
            wsConfig = wsConfig,
        ).apply { start() }

        val originResponse = session.originResponse.await()

        // On a failed handshake, expose the materialized response body. Otherwise the
        // response body is the session itself.
        val responseBody: Any = session.failedHandshakeBody?.let { ByteReadChannel(it) } ?: session

        return buildResponseData(originResponse, requestTime, responseBody, callContext, requestData)
    }

    private suspend fun executeHttpRequest(
        engine: OkHttpClient,
        engineRequest: Request,
        callContext: CoroutineContext,
        requestData: HttpRequestData
    ): HttpResponseData {
        val requestTime = GMTDate()
        val response = engine.execute(engineRequest, requestData, callContext)

        val body = response.body
        // ResponseBody.close() may perform blocking I/O, so run it on the engine dispatcher instead of the
        // thread completing callContext. Register the child now so requestsJob waits for cleanup during shutdown.
        CoroutineScope(requestsJob + dispatcher + CoroutineName("okhttp-response-body-close"))
            .launch(start = CoroutineStart.ATOMIC) {
                try {
                    callContext.job.join()
                } finally {
                    runCatching { body.close() }
                }
            }

        val responseContent = if (response.mayHaveBody()) {
            body.source().toChannel(callContext, requestData)
        } else {
            ByteReadChannel.Empty
        }
        return buildResponseData(response, requestTime, responseContent, callContext, requestData)
    }

    private fun buildResponseData(
        response: Response,
        requestTime: GMTDate,
        body: Any,
        callContext: CoroutineContext,
        requestData: HttpRequestData
    ): HttpResponseData {
        val status = HttpStatusCode(response.code, response.message)
        val version = response.protocol.fromOkHttp()
        val headers = response.headers.fromOkHttp()
        val responseBody: Any = when (body) {
            is ByteReadChannel ->
                requestData.attributes
                    .getOrNull(ResponseAdapterAttributeKey)
                    ?.adapt(requestData, status, headers, body, requestData.body, callContext)
                    ?: body

            else -> body
        }

        return HttpResponseData(status, requestTime, headers, version, responseBody, callContext)
    }

    private companion object {
        /**
         * It's an artificial prototype object to be used to create actual clients and eliminate the following issue:
         * https://github.com/square/okhttp/issues/3372.
         */
        val okHttpClientPrototype: OkHttpClient by lazy {
            OkHttpClient.Builder().build()
        }
    }

    private fun createOkHttpClient(timeoutExtension: HttpTimeoutConfig?): OkHttpClient {
        val builder = (config.preconfigured ?: okHttpClientPrototype).newBuilder()
        if (config.preconfigured == null) {
            builder.dispatcher(Dispatcher())
        }
        builder.apply(config.config)
        if (!config.webSocketCompressionEnabled) {
            builder.addInterceptor(WebSocketCompressionInterceptor)
        }
        config.proxy?.let { builder.proxy(it) }
        config.dns?.let { builder.dns(it) }
        timeoutExtension?.let {
            builder.setupTimeoutAttributes(it)
        }

        return builder.build()
    }
}

private object WebSocketCompressionInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val isWebSocketUpgrade = request.header(HttpHeaders.Upgrade).equals("websocket", ignoreCase = true)
        if (!isWebSocketUpgrade) return chain.proceed(request)

        val extensionOffers = request.headers(HttpHeaders.SecWebSocketExtensions)
        val hasPermessageDeflateOffer = extensionOffers.any { headerValue ->
            headerValue.split(',').any { it.isPermessageDeflateOffer() }
        }
        if (!hasPermessageDeflateOffer) return chain.proceed(request)

        val filteredOffers = extensionOffers.mapNotNull { headerValue ->
            val remainingOffers = headerValue.split(',')
                .map { it.trim() }
                .filterNot { it.isPermessageDeflateOffer() }
            remainingOffers.takeIf { it.isNotEmpty() }?.joinToString(", ")
        }

        val builder = request.newBuilder().removeHeader(HttpHeaders.SecWebSocketExtensions)
        for (headerValue in filteredOffers) {
            builder.addHeader(HttpHeaders.SecWebSocketExtensions, headerValue)
        }
        val outgoingRequest = builder.build()
        return chain.proceed(outgoingRequest)
    }

    private fun String.isPermessageDeflateOffer(): Boolean {
        val extensionName = substringBefore(';').trim()
        return extensionName.equals("permessage-deflate", ignoreCase = true)
    }
}

private fun Response.mayHaveBody(): Boolean =
    request.method != "HEAD" && code !in 100..199 && code != HttpStatusCode.NoContent.value &&
        code != HttpStatusCode.NotModified.value

@OptIn(DelicateCoroutinesApi::class, InternalCoroutinesApi::class, InternalAPI::class)
private fun BufferedSource.toChannel(context: CoroutineContext, requestData: HttpRequestData): ByteReadChannel {
    val responseChannel = ByteChannel()
    return GlobalScope.writer(context, responseChannel) {
        use { source ->
            var lastRead = 0
            while (source.isOpen && context.isActive && lastRead >= 0) {
                val bytesWritten = responseChannel.writeAvailable { buffer ->
                    lastRead = try {
                        source.read(buffer)
                    } catch (cause: Throwable) {
                        val cancelOrCloseCause =
                            runCatching { context.job.getCancellationException() }.getOrDefault(cause)
                        throw mapExceptions(cancelOrCloseCause, requestData)
                    }
                }
                responseChannel.rethrowCloseCauseIfNeeded()
                if (bytesWritten == -1) break

                responseChannel.flushWriteBuffer()
                if (!responseChannel.hasFreeSpace) responseChannel.flush()
            }
        }
    }.channel
}

private fun mapExceptions(cause: Throwable, request: HttpRequestData): Throwable = when (cause) {
    is java.net.SocketTimeoutException -> SocketTimeoutException(request, cause)
    else -> cause
}

@OptIn(InternalAPI::class)
private fun HttpRequestData.convertToOkHttpRequest(callContext: CoroutineContext, config: OkHttpConfig): Request {
    val builder = Request.Builder()

    with(builder) {
        url(url.toString())

        val secure = url.protocol.isSecure()
        forEachHeader { key, value ->
            if (secure && key.equals(HttpHeaders.ProxyAuthorization, ignoreCase = true)) return@forEachHeader
            addHeader(key, value)
        }

        val bodyBytes = if (HttpMethod.permitsRequestBody(method.value)) {
            body.convertToOkHttpBody(callContext, config)
        } else {
            null
        }

        method(method.value, bodyBytes)
    }

    return builder.build()
}

@OptIn(DelicateCoroutinesApi::class)
internal fun OutgoingContent.convertToOkHttpBody(
    callContext: CoroutineContext,
    config: OkHttpConfig,
): RequestBody = when (this) {
    is OutgoingContent.ByteArrayContent -> bytes().let {
        it.toRequestBody(contentType.toString().toMediaTypeOrNull(), 0, it.size)
    }

    is OutgoingContent.ReadChannelContent -> {
        StreamRequestBody(
            callContext,
            contentLength,
            config.duplexStreamingEnabled,
        ) { readFrom() }
    }

    is OutgoingContent.WriteChannelContent -> {
        StreamRequestBody(
            callContext,
            contentLength,
            config.duplexStreamingEnabled,
        ) {
            GlobalScope.writer(callContext) { writeTo(channel) }.channel
        }
    }

    is OutgoingContent.NoContent -> ByteArray(0).toRequestBody(null, 0, 0)

    is OutgoingContent.ContentWrapper -> delegate().convertToOkHttpBody(callContext, config)

    is OutgoingContent.ProtocolUpgrade -> throw UnsupportedContentTypeException(this)
}

/** Update [OkHttpClient.Builder] setting timeout configuration taken from [HttpTimeoutConfig]. */
@OptIn(InternalAPI::class)
private fun OkHttpClient.Builder.setupTimeoutAttributes(
    timeoutAttributes: HttpTimeoutConfig
): OkHttpClient.Builder {
    timeoutAttributes.connectTimeoutMillis?.let {
        connectTimeout(convertLongTimeoutToLongWithInfiniteAsZero(it), TimeUnit.MILLISECONDS)
    }
    timeoutAttributes.socketTimeoutMillis?.let {
        readTimeout(convertLongTimeoutToLongWithInfiniteAsZero(it), TimeUnit.MILLISECONDS)
        writeTimeout(convertLongTimeoutToLongWithInfiniteAsZero(it), TimeUnit.MILLISECONDS)
    }
    return this
}
