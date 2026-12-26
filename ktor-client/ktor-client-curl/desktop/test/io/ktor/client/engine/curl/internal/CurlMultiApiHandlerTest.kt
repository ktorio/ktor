/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.curl.internal

import io.ktor.util.*
import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import libcurl.CURLWS_BINARY
import libcurl.curl_slist_append
import kotlin.coroutines.cancellation.CancellationException
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.*

@OptIn(ExperimentalForeignApi::class)
internal class CurlMultiApiHandlerTest {

    @OptIn(ExperimentalNativeApi::class, NativeRuntimeApi::class)
    @Test
    fun `cancelling a request releases its stable response data`() {
        CurlMultiApiHandler().use { handler ->
            val requestReference = scheduleAndCancel(handler)

            repeat(10) {
                GC.collect()
                if (requestReference.get() == null) return
            }

            assertNull(requestReference.get())
        }
    }

    @Test
    fun `cancellation for a previous request with the same handle is ignored`() {
        CurlMultiApiHandler().use { handler ->
            val response = CompletableDeferred<CurlSuccess>()
            val easyHandle = handler.scheduleRequest(testRequest(), response)
            val staleCause = CancellationException("Stale cancellation")
            var completionCause: Throwable? = null
            response.invokeOnCompletion { completionCause = it }

            handler.cancelRequest(easyHandle, CompletableDeferred(), staleCause)
            memScoped {
                handler.perform(alloc<IntVar>())
            }

            assertNotSame(staleCause, completionCause)
        }
    }

    @Test
    fun `frame for a previous websocket with the same handle is ignored`() {
        CurlMultiApiHandler().use { handler ->
            val response = CompletableDeferred<CurlSuccess>()
            val easyHandle = handler.scheduleRequest(testRequest(), response)
            val staleWebsocket = CurlWebSocketResponseBody(easyHandle, ChannelConfig.UNLIMITED, Long.MAX_VALUE)
            val sendCompletion = CompletableDeferred<Unit>()

            handler.sendWebSocketFrame(staleWebsocket, CURLWS_BINARY, ByteArray(1), sendCompletion)

            assertTrue(sendCompletion.isCompleted)
            assertFalse(response.isCompleted)
        }
    }

    @OptIn(ExperimentalNativeApi::class)
    private fun scheduleAndCancel(handler: CurlMultiApiHandler): WeakReference<CurlRequestData> {
        val request = testRequest()
        val requestReference = WeakReference(request)
        val response = CompletableDeferred<CurlSuccess>()
        val easyHandle = handler.scheduleRequest(request, response)
        val cancellationCause = CancellationException("Test cancellation")
        var completionCause: Throwable? = null
        response.invokeOnCompletion { completionCause = it }

        handler.cancelRequest(easyHandle, response, cancellationCause)
        memScoped {
            handler.perform(alloc<IntVar>())
        }

        assertSame(cancellationCause, completionCause)
        return requestReference
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun testRequest() = CurlRequestData(
        protocol = "http",
        url = "http://127.0.0.1:1/",
        method = "GET",
        headers = checkNotNull(curl_slist_append(null, "Expect:")),
        proxy = null,
        content = ByteReadChannel.Empty,
        contentLength = 0,
        connectTimeout = null,
        callContext = Job(),
        isUpgradeRequest = false,
        forceProxyTunneling = false,
        sslVerify = true,
        caInfo = null,
        caPath = null,
        attributes = Attributes(),
    )
}
