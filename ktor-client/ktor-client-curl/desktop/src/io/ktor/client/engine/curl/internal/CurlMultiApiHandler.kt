/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.curl.internal

import io.ktor.client.engine.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import io.ktor.utils.io.locks.*
import kotlinx.cinterop.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import libcurl.*
import platform.posix.getenv
import platform.posix.size_tVar

@OptIn(ExperimentalForeignApi::class)
private class RequestHolder(
    val responseCompletable: CompletableDeferred<CurlSuccess>,
    val requestHeaders: CPointer<curl_slist>,
    val responseDataRef: StableRef<CurlResponseBuilder>,
    val requestWrapper: StableRef<CurlRequestBodyData>,
    val responseWrapper: StableRef<CurlResponseBodyData>,
) {
    fun dispose() {
        curl_slist_free_all(requestHeaders)
        responseDataRef.dispose()
        requestWrapper.dispose()
        responseWrapper.dispose()
    }
}

private class PendingWebSocketSend(
    val flags: Int,
    val data: ByteArray,
    val completionHandler: CompletableDeferred<Unit>,
) {
    var offset = 0
}

@OptIn(InternalAPI::class, ExperimentalForeignApi::class)
internal class CurlMultiApiHandler : Closeable {
    private val activeHandles = mutableMapOf<EasyHandle, RequestHolder>()
    private val pendingWebSocketSends = mutableMapOf<EasyHandle, PendingWebSocketSend>()
    private val cancelledHandles = mutableSetOf<Pair<EasyHandle, Throwable>>()

    private val multiHandle: MultiHandle = curl_multi_init()
        ?: throw RuntimeException("Could not initialize curl multi handle")

    private val easyHandlesToUnpauseLock = SynchronizedObject()
    private val easyHandlesToUnpause = mutableListOf<EasyHandle>()

    override fun close() {
        if (activeHandles.isNotEmpty() || cancelledHandles.isNotEmpty()) handleCompleted()
        for ((handle, holder) in activeHandles) {
            failPendingWebSocketSend(handle, null)
            cleanupEasyHandle(handle)
            holder.dispose()
        }

        activeHandles.clear()
        curl_multi_cleanup(multiHandle).verify()
    }

    fun scheduleRequest(request: CurlRequestData, deferred: CompletableDeferred<CurlSuccess>): EasyHandle {
        val easyHandle = curl_easy_init()
            ?: run {
                curl_slist_free_all(request.headers)
                error("Could not initialize an easy handle")
            }

        val bodyStartedReceiving = CompletableDeferred<Unit>()
        val responseBody = if (request.isUpgradeRequest) {
            val wsConfig = request.attributes[WEBSOCKETS_KEY]
            CurlWebSocketResponseBody(
                easyHandle,
                wsConfig.channelsConfig.incoming,
                wsConfig.maxFrameSize,
            )
        } else {
            CurlHttpResponseBody(request.callContext) {
                unpauseEasyHandle(easyHandle)
            }
        }
        val responseData = CurlResponseBuilder(request, bodyStartedReceiving, responseBody)
        val responseDataRef = responseData.toStableRef()
        val responseWrapper = responseBody.toStableRef()
        val requestWrapper = CurlRequestBodyData(
            body = request.content,
            callContext = request.callContext,
            onUnpause = { unpauseEasyHandle(easyHandle) },
        ).toStableRef()
        val requestHolder = RequestHolder(
            deferred,
            request.headers,
            responseDataRef,
            requestWrapper,
            responseWrapper,
        )

        bodyStartedReceiving.invokeOnCompletion {
            val result = collectSuccessResponse(easyHandle) ?: return@invokeOnCompletion
            activeHandles[easyHandle]!!.responseCompletable.complete(result)
        }

        try {
            setupMethod(easyHandle, request.method, request.contentLength)
            setupUploadContent(easyHandle, requestWrapper.asCPointer())

            easyHandle.apply {
                option(CURLOPT_URL, request.url)
                option(CURLOPT_HTTPHEADER, request.headers)
                option(CURLOPT_HEADERFUNCTION, staticCFunction(::onHeadersReceived))
                option(CURLOPT_HEADERDATA, responseDataRef.asCPointer())
                option(CURLOPT_WRITEFUNCTION, staticCFunction(::onBodyChunkReceived))
                option(CURLOPT_WRITEDATA, responseWrapper.asCPointer())
                option(CURLOPT_PRIVATE, responseDataRef.asCPointer())
                option(CURLOPT_ACCEPT_ENCODING, "")
                request.connectTimeout?.let {
                    if (it != HttpTimeoutConfig.INFINITE_TIMEOUT_MS) {
                        option(CURLOPT_CONNECTTIMEOUT_MS, request.connectTimeout)
                    } else {
                        option(CURLOPT_CONNECTTIMEOUT_MS, Long.MAX_VALUE)
                    }
                }

                request.proxy?.let { proxy ->
                    option(CURLOPT_PROXY, fixProxyUrl(proxy.toString(), proxy.type))
                    option(CURLOPT_SUPPRESS_CONNECT_HEADERS, 1L)
                    if (request.forceProxyTunneling) {
                        option(CURLOPT_HTTPPROXYTUNNEL, 1L)
                    }
                }

                if (!request.sslVerify) {
                    option(CURLOPT_SSL_VERIFYPEER, 0L)
                    option(CURLOPT_SSL_VERIFYHOST, 0L)
                }
                request.caPath?.let { option(CURLOPT_CAPATH, it) }
                request.caInfo?.let { option(CURLOPT_CAINFO, it) }
            }

            curl_multi_add_handle(multiHandle, easyHandle).verify()
        } catch (cause: Throwable) {
            try {
                try {
                    responseData.responseBody.close(cause)
                } finally {
                    responseData.headersBytes.close()
                }
            } finally {
                curl_easy_cleanup(easyHandle)
                requestHolder.dispose()
            }
            throw cause
        }

        activeHandles[easyHandle] = requestHolder
        return easyHandle
    }

    private fun fixProxyUrl(url: String, proxyType: ProxyType): String {
        return if (proxyType == ProxyType.SOCKS) url.replaceFirst("socks://", "socks5h://") else url
    }

    fun cancelRequest(easyHandle: EasyHandle, responseCompletable: CompletableDeferred<CurlSuccess>, cause: Throwable) {
        // The handle may have completed and its address may now belong to a new request.
        if (activeHandles[easyHandle]?.responseCompletable !== responseCompletable) return
        cancelledHandles += Pair(easyHandle, cause)
    }

    fun cancelWebSocket(websocket: CurlWebSocketResponseBody, cause: Throwable) {
        val easyHandle = websocket.easyHandle
        val handler = activeHandles[easyHandle] ?: return
        if (handler.responseWrapper.get() !== websocket) return
        removeEasyHandle(easyHandle, cause)
    }

    fun perform(transfersRunning: IntVarOf<Int>) {
        if (activeHandles.isEmpty()) return

        // Process cancelled handles before performing to prevent them from blocking curl_multi_poll.
        if (cancelledHandles.isNotEmpty()) {
            handleCompleted()
        }

        if (activeHandles.isEmpty()) return

        retryPendingWebSocketSends()

        synchronized(easyHandlesToUnpauseLock) {
            var handle = easyHandlesToUnpause.removeFirstOrNull()
            while (handle != null) {
                if (handle in activeHandles) curl_easy_pause(handle, CURLPAUSE_CONT)
                handle = easyHandlesToUnpause.removeFirstOrNull()
            }
        }
        curl_multi_perform(multiHandle, transfersRunning.ptr).verify()
        if (transfersRunning.value != 0) {
            val timeout = when {
                pendingWebSocketSends.isEmpty() -> pollTimeout
                else -> minOf(pollTimeout, PENDING_SEND_POLL_TIMEOUT_MS)
            }
            curl_multi_poll(multiHandle, null, 0.toUInt(), timeout, null).verify()
        }
        if (transfersRunning.value < activeHandles.size) {
            handleCompleted()
        }
    }

    fun hasHandlers(): Boolean = activeHandles.isNotEmpty()

    private fun setupMethod(
        easyHandle: EasyHandle,
        method: String,
        size: Long
    ) {
        easyHandle.apply {
            when (method) {
                "GET" -> option(CURLOPT_HTTPGET, 1L)

                "PUT" -> {
                    option(CURLOPT_PUT, 1L)
                    option(CURLOPT_INFILESIZE_LARGE, size)
                }

                "POST" -> {
                    option(CURLOPT_POST, 1L)
                    option(CURLOPT_POSTFIELDSIZE_LARGE, size)
                }

                "HEAD" -> option(CURLOPT_NOBODY, 1L)

                else -> {
                    if (size > 0) {
                        option(CURLOPT_POST, 1L)
                        option(CURLOPT_POSTFIELDSIZE_LARGE, size)
                    }
                    option(CURLOPT_CUSTOMREQUEST, method)
                }
            }
        }
    }

    private fun setupUploadContent(easyHandle: EasyHandle, requestPointer: COpaquePointer) {
        easyHandle.apply {
            option(CURLOPT_READDATA, requestPointer)
            option(CURLOPT_READFUNCTION, staticCFunction(::onBodyChunkRequested))
        }
    }

    private fun handleCompleted() {
        for ((easyHandle, cause) in cancelledHandles) {
            removeEasyHandle(easyHandle, cause)
        }
        cancelledHandles.clear()

        memScoped {
            do {
                val messagesLeft = alloc<IntVar>()
                val messagePtr = curl_multi_info_read(multiHandle, messagesLeft.ptr)
                val message = messagePtr?.pointed ?: continue

                val easyHandle = message.easy_handle
                    ?: error("Got a null easy handle from the message")

                try {
                    val result = processCompletedEasyHandle(message.msg, easyHandle, message.data.result)
                    val deferred = activeHandles[easyHandle]!!.responseCompletable
                    if (deferred.isCompleted) {
                        // already completed with partial response
                        continue
                    }
                    when (result) {
                        is CurlSuccess -> deferred.complete(result)
                        is CurlFail -> deferred.completeExceptionally(result.cause)
                    }
                } finally {
                    failPendingWebSocketSend(easyHandle, cause = null)
                    activeHandles.remove(easyHandle)!!.dispose()
                }
            } while (messagesLeft.value != 0)
        }
    }

    private fun removeEasyHandle(easyHandle: EasyHandle, cause: Throwable) {
        val handler = activeHandles.remove(easyHandle) ?: return
        try {
            failPendingWebSocketSend(easyHandle, cause)
            processCancelledEasyHandle(easyHandle, cause)
        } finally {
            handler.responseCompletable.completeExceptionally(cause)
            handler.dispose()
        }
    }

    private fun processCancelledEasyHandle(easyHandle: EasyHandle, cause: Throwable): CurlFail = memScoped {
        try {
            val responseDataRef = alloc<COpaquePointerVar>()
            easyHandle.apply { getInfo(CURLINFO_PRIVATE, responseDataRef.ptr) }
            val responseBuilder = responseDataRef.value!!.fromCPointer<CurlResponseBuilder>()
            try {
                return CurlFail(cause)
            } finally {
                responseBuilder.responseBody.close(cause)
                responseBuilder.headersBytes.close()
            }
        } finally {
            cleanupEasyHandle(easyHandle)
        }
    }

    private fun processCompletedEasyHandle(
        message: CURLMSG?,
        easyHandle: EasyHandle,
        result: CURLcode
    ): CurlResponseData = memScoped {
        try {
            val responseDataRef = alloc<COpaquePointerVar>()
            val httpStatusCode = alloc<LongVar>()
            val proxyCode = alloc<CURLproxycode.Var>()

            easyHandle.apply {
                getInfo(CURLINFO_RESPONSE_CODE, httpStatusCode.ptr)
                getInfo(CURLINFO_PRIVATE, responseDataRef.ptr)
                getInfo(CURLINFO_PROXY_ERROR, proxyCode.ptr)
            }

            val responseBuilder = responseDataRef.value!!.fromCPointer<CurlResponseBuilder>()
            try {
                collectFailedResponse(
                    message = message,
                    request = responseBuilder.request,
                    result = result,
                    httpStatusCode = httpStatusCode.value,
                    proxyCode = proxyCode.value
                ) ?: collectSuccessResponse(easyHandle)!!
            } finally {
                val responseBody = responseBuilder.responseBody
                // A body cut short by a transfer error must fail instead of looking complete
                val bodyCause = if (result != CURLE_OK && responseBody is CurlHttpResponseBody) {
                    IOException("Response body is incomplete. Reason: ${result.errorMessage}")
                } else {
                    null
                }
                responseBody.close(bodyCause)
                responseBuilder.headersBytes.close()
            }
        } finally {
            cleanupEasyHandle(easyHandle)
        }
    }

    private fun collectFailedResponse(
        message: CURLMSG?,
        request: CurlRequestData,
        result: CURLcode,
        httpStatusCode: Long,
        proxyCode: CURLproxycode,
    ): CurlFail? {
        if (message != CURLMSG.CURLMSG_DONE) {
            return CurlFail(
                IllegalStateException("Request $request failed: $message")
            )
        }

        if (httpStatusCode != 0L) {
            return null
        }

        if (result == CURLE_OPERATION_TIMEDOUT) {
            return CurlFail(ConnectTimeoutException(request.url, request.connectTimeout))
        }

        val errorMessage = result.errorMessage

        if (result == CURLE_PEER_FAILED_VERIFICATION) {
            return CurlFail(
                IllegalStateException(
                    "TLS verification failed for request: $request. Reason: $errorMessage"
                )
            )
        }

        if (result == CURLE_PROXY && proxyCode != CURLproxycode.CURLPX_OK) {
            return CurlFail(
                IllegalStateException("Proxy handshake error for request: $request. Reason: $proxyCode")
            )
        }

        return CurlFail(
            IllegalStateException("Connection failed for request: $request. Reason: $errorMessage")
        )
    }

    private fun collectSuccessResponse(easyHandle: EasyHandle): CurlSuccess? = memScoped {
        val responseDataRef = alloc<COpaquePointerVar>()
        val httpProtocolVersion = alloc<LongVar>()
        val httpStatusCode = alloc<LongVar>()

        easyHandle.apply {
            getInfo(CURLINFO_RESPONSE_CODE, httpStatusCode.ptr)
            getInfo(CURLINFO_HTTP_VERSION, httpProtocolVersion.ptr)
            getInfo(CURLINFO_PRIVATE, responseDataRef.ptr)
        }

        if (httpStatusCode.value == 0L) {
            // if error happened, it will be handled in collectCompleted
            return@memScoped null
        }

        val responseBuilder = responseDataRef.value!!.fromCPointer<CurlResponseBuilder>()
        with(responseBuilder) {
            val headers = headersBytes.build().readByteArray()

            CurlSuccess(
                httpStatusCode.value.toInt(),
                httpProtocolVersion.value,
                headers,
                responseBody
            )
        }
    }

    fun wakeup() {
        curl_multi_wakeup(multiHandle)
    }

    fun sendWebSocketFrame(
        websocket: CurlWebSocketResponseBody,
        flags: Int,
        data: ByteArray,
        completionHandler: CompletableDeferred<Unit>
    ) {
        val easyHandle = websocket.easyHandle
        // The connection may be gone, and its handle address may now belong to a new request.
        if (activeHandles[easyHandle]?.responseWrapper?.get() !== websocket) {
            completionHandler.complete(Unit)
            return
        }
        if (easyHandle in pendingWebSocketSends) {
            val cause = IllegalStateException("Another WebSocket frame is being sent")
            completionHandler.completeExceptionally(cause)
            return
        }

        val pending = PendingWebSocketSend(flags, data, completionHandler)
        pendingWebSocketSends[easyHandle] = pending
        continueWebSocketSend(easyHandle, pending)
    }

    private fun retryPendingWebSocketSends() {
        if (pendingWebSocketSends.isEmpty()) return
        for ((easyHandle, pending) in pendingWebSocketSends.entries.toList()) {
            continueWebSocketSend(easyHandle, pending)
        }
    }

    private fun continueWebSocketSend(easyHandle: EasyHandle, pending: PendingWebSocketSend) {
        try {
            if (!trySendWebSocketFrame(easyHandle, pending)) return
            pendingWebSocketSends.remove(easyHandle)
            pending.completionHandler.complete(Unit)
        } catch (cause: Throwable) {
            removeEasyHandle(easyHandle, cause)
        }
    }

    private fun failPendingWebSocketSend(easyHandle: EasyHandle, cause: Throwable?) {
        val completionHandler = pendingWebSocketSends.remove(easyHandle)?.completionHandler ?: return
        if (cause == null) completionHandler.complete(Unit) else completionHandler.completeExceptionally(cause)
    }

    /**
     * Writes the remaining part of the frame.
     *
     * @return `true` if the whole frame is written, `false` if the socket is not writable yet (`CURLE_AGAIN`).
     */
    private fun trySendWebSocketFrame(easyHandle: EasyHandle, pending: PendingWebSocketSend): Boolean = memScoped {
        val data = pending.data
        val sent = alloc<size_tVar>()
        data.usePinned { pinned ->
            while (true) {
                val offset = pending.offset
                val bufferStart = if (data.isNotEmpty()) pinned.addressOf(offset) else null
                val remaining = if (data.isNotEmpty()) data.size - offset else 0

                val isContinuation = pending.offset > 0
                val flags = if (isContinuation) pending.flags or CURLWS_OFFSET else pending.flags
                val flagSize = if (isContinuation) 0 else data.size.convert<Long>()
                sent.value = 0u

                val status = curl_ws_send(
                    curl = easyHandle,
                    buffer_arg = bufferStart,
                    buflen = remaining.convert(),
                    sent = sent.ptr,
                    fragsize = flagSize,
                    flags = flags.convert(),
                )

                pending.offset += sent.value.toInt()
                when (status) {
                    CURLE_OK -> if (data.isEmpty() || pending.offset == data.size) return@memScoped true
                    CURLE_AGAIN -> return@memScoped false
                    else -> status.verify()
                }
            }
        }
        false
    }

    private fun unpauseEasyHandle(easyHandle: EasyHandle) {
        synchronized(easyHandlesToUnpauseLock) {
            easyHandlesToUnpause.add(easyHandle)
        }
        curl_multi_wakeup(multiHandle)
    }

    private fun cleanupEasyHandle(easyHandle: EasyHandle) {
        curl_multi_remove_handle(multiHandle, easyHandle).verify()
        curl_easy_cleanup(easyHandle)
    }

    private companion object {
        private const val DEFAULT_POLL_TIMEOUT_MS = 100
        private const val PENDING_SEND_POLL_TIMEOUT_MS = 10
        val pollTimeout by lazy { getenv("KTOR_CURL_POLL_TIMEOUT")?.toKString()?.toInt() ?: DEFAULT_POLL_TIMEOUT_MS }
    }
}
