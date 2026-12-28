/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.winhttp.internal

import io.ktor.utils.io.core.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.winhttp.*
import kotlin.coroutines.*

@OptIn(ExperimentalForeignApi::class)
internal suspend inline fun <T> Closeable.closeableCoroutine(
    state: WinHttpCallbackContext,
    errorMessage: String,
    crossinline block: (WinHttpContinuation<T>) -> Unit
): T = suspendCancellableCoroutine { continuation ->
    if (!continuation.isActive) {
        close()
        return@suspendCancellableCoroutine
    }

    val callback = WinHttpContinuation(continuation) { state.unregister(it) }
    continuation.invokeOnCancellation {
        state.unregister(callback)
        close()
    }
    state.register(callback)

    state.on(WinHttpCallbackStatus.RequestError) { statusInfo, _ ->
        val result = statusInfo!!.reinterpret<WINHTTP_ASYNC_RESULT>().pointed
        callback.resumeWithException(getWinHttpException(errorMessage, result.dwError))
    }

    state.on(WinHttpCallbackStatus.SecureFailure) { statusInfo, _ ->
        val securityCode = statusInfo!!.reinterpret<UIntVar>().pointed.value
        callback.resumeWithException(getWinHttpException(errorMessage, securityCode))
    }

    try {
        if (continuation.isActive) block(callback)
    } catch (cause: Throwable) {
        callback.resumeWithException(cause)
    }
}
