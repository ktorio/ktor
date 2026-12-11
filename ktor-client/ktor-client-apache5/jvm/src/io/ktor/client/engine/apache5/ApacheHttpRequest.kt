/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.apache5

import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.util.date.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import org.apache.hc.client5.http.ConnectTimeoutException
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.concurrent.FutureCallback
import org.apache.hc.core5.http.message.StatusLine
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.coroutines.CoroutineContext

@OptIn(InternalAPI::class)
internal suspend fun CloseableHttpAsyncClient.sendRequest(
    requestData: HttpRequestData,
    config: Apache5EngineConfig,
    callContext: CoroutineContext,
): HttpResponseData {
    val requestTime = GMTDate()

    val bodyConsumer = ApacheResponseConsumer(callContext, requestData)
    val responseConsumer = BasicResponseConsumer(bodyConsumer)
    val request = ApacheRequestProducer(requestData, config, callContext, bodyConsumer.socketTimeout)
    val context = HttpClientContext.create().also { bodyConsumer.socketTimeout.attachTo(it) }

    val callback = object : FutureCallback<Unit> {
        override fun failed(exception: Exception) {}
        override fun completed(result: Unit) {}
        override fun cancelled() {}
    }

    val future = execute(request, responseConsumer, null, context, callback)!!
    bodyConsumer.attachFuture(future)

    try {
        val rawResponse = responseConsumer.responseDeferred.await()

        val statusLine = StatusLine(rawResponse)
        val status = HttpStatusCode(statusLine.statusCode, statusLine.reasonPhrase ?: "")
        val version = with(statusLine.protocolVersion) {
            HttpProtocolVersion.fromValue(protocol, major, minor)
        }

        val rawHeaders = rawResponse.headers.filter {
            it.name != null || it.name.isNotBlank()
        }.groupBy(
            { it.name },
            { it.value ?: "" }
        )

        val headers = HeadersImpl(rawHeaders)
        val body: Any = requestData.attributes.getOrNull(ResponseAdapterAttributeKey)
            ?.adapt(requestData, status, headers, bodyConsumer.responseChannel, requestData.body, callContext)
            ?: bodyConsumer.responseChannel

        return HttpResponseData(status, requestTime, headers, version, body, callContext)
    } catch (cause: Exception) {
        future.cancel(true)
        val mappedCause = mapCause(cause, requestData)
        callContext.cancel(CancellationException("Failed to execute request.", mappedCause))
        throw mappedCause
    }
}

internal fun mapCause(exception: Exception, requestData: HttpRequestData): Exception = when (exception) {
    is ConnectTimeoutException -> ConnectTimeoutException(requestData, exception)
    is ConnectException if exception.isTimeoutException() -> ConnectTimeoutException(requestData, exception)
    is SocketTimeoutException -> SocketTimeoutException(requestData, exception)
    else -> exception
}
