/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.winhttp.internal

import io.ktor.http.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.windows.*
import platform.winhttp.*
import kotlin.test.*

@OptIn(ExperimentalForeignApi::class)
class WinHttpCallbackContextTest {
    @Test
    fun closingRetainsContextUntilFinalCallback() {
        val context = WinHttpCallbackContext()
        val pointer = context.contextValue
        var completions = 0
        context.on(WinHttpCallbackStatus.SendRequestComplete) { _, _ -> completions++ }

        try {
            winHttpCallback(null, pointer, WINHTTP_CALLBACK_STATUS_SENDREQUEST_COMPLETE.convert(), null, 0u)
            assertEquals(1, completions)

            context.close()
            assertFalse(context.isDisposed)
            winHttpCallback(null, pointer, WINHTTP_CALLBACK_STATUS_SENDREQUEST_COMPLETE.convert(), null, 0u)
            assertEquals(1, completions)

            winHttpCallback(null, pointer, WINHTTP_CALLBACK_STATUS_HANDLE_CLOSING.convert(), null, 0u)
            assertTrue(context.isDisposed)
        } finally {
            // Also covers cleanup after an assertion failure, before the final callback.
            context.dispose()
        }
    }

    @Test
    fun requestClosingDoesNotDispatchIntoWebSocket() {
        val request = WinHttpCallbackContext()
        val webSocket = WinHttpCallbackContext()
        val requestPointer = request.contextValue
        val webSocketPointer = webSocket.contextValue
        var errors = 0
        var frames = 0
        webSocket.on(WinHttpCallbackStatus.RequestError) { _, _ -> errors++ }
        webSocket.on(WinHttpCallbackStatus.ReadComplete) { _, _ -> frames++ }

        try {
            request.close()
            winHttpCallback(null, requestPointer, WINHTTP_CALLBACK_STATUS_REQUEST_ERROR.convert(), null, 0u)
            winHttpCallback(null, requestPointer, WINHTTP_CALLBACK_STATUS_HANDLE_CLOSING.convert(), null, 0u)
            assertTrue(request.isDisposed)
            assertFalse(webSocket.isDisposed)

            winHttpCallback(null, webSocketPointer, WINHTTP_CALLBACK_STATUS_READ_COMPLETE.convert(), null, 0u)
            assertEquals(0, errors)
            assertEquals(1, frames)

            webSocket.close()
            winHttpCallback(null, webSocketPointer, WINHTTP_CALLBACK_STATUS_HANDLE_CLOSING.convert(), null, 0u)
            assertTrue(webSocket.isDisposed)
        } finally {
            request.dispose()
            webSocket.dispose()
        }
    }

    @Test
    fun failedHandleCreationCanReleaseUnattachedContext() {
        val context = WinHttpCallbackContext()
        context.dispose()
        context.dispose()
        assertTrue(context.isDisposed)
    }

    @Test
    fun closingCancelsAllPendingOperations() = runBlocking {
        val context = WinHttpCallbackContext()
        try {
            val readers = List(2) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        val operation = WinHttpContinuation(continuation) { context.unregister(it) }
                        continuation.invokeOnCancellation { context.unregister(operation) }
                        context.register(operation)
                    }
                }
            }
            context.close()
            withTimeout(1_000) { readers.joinAll() }
            assertTrue(readers.all { it.isCancelled })
            // Kotlin waiters are cancelled immediately; the native context is still retained.
            assertFalse(context.isDisposed)
        } finally {
            context.dispose()
        }
    }

    @Test
    fun closingUnsentNativeRequestReleasesContext() = runBlocking {
        val session = WinHttpOpen(
            null,
            WINHTTP_ACCESS_TYPE_NO_PROXY.convert(),
            null,
            null,
            WINHTTP_FLAG_ASYNC.convert()
        ) ?: error("Unable to create WinHttp session")
        val hConnect = platform.winhttp.WinHttpConnect(session, "localhost", 80u.toUShort(), 0u)
            ?: run {
                WinHttpCloseHandle(session)
                error("Unable to create WinHttp connection")
            }
        val connection = WinHttpConnect(hConnect)
        try {
            repeat(25) {
                val request = connection.openRequest(HttpMethod.Get, Url("http://localhost/"), null)
                    ?: error("Unable to open WinHttp request")
                val context = WinHttpCallbackContext()
                try {
                    context.install(request)
                } catch (cause: Throwable) {
                    WinHttpCloseHandle(request)
                    context.dispose()
                    throw cause
                }

                // No SendRequest call: install must already bind the context to the handle.
                context.close()
                assertFalse(context.isDisposed)
                assertNotEquals(0, WinHttpCloseHandle(request))
                withTimeout(5_000) {
                    while (!context.isDisposed) delay(1)
                }
            }
        } finally {
            connection.close()
            WinHttpCloseHandle(session)
        }
    }
}
