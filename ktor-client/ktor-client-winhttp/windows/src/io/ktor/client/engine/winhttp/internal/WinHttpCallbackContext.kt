/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.winhttp.internal

import kotlinx.atomicfu.*
import kotlinx.cinterop.*
import platform.windows.*
import platform.winhttp.*

/** A context belongs to exactly one native handle, including after a WebSocket upgrade. */
@OptIn(ExperimentalForeignApi::class)
internal class WinHttpCallbackContext {
    private val reference = StableRef.create(this)
    private val closing = atomic(false)
    private val disposed = atomic(false)
    private val handlers = atomic<Map<UInt, WinHttpStatusHandler>>(emptyMap())

    val contextValue: DWORD_PTR get() = reference.asCPointer().rawValue.toLong().convert()
    val isDisposed: Boolean get() = disposed.value

    fun install(hRequest: COpaquePointer) = memScoped {
        // Install the context before callbacks, including for a request closed before SendRequest.
        val context = alloc<DWORD_PTRVar> { value = contextValue }
        if (WinHttpSetOption(
                hRequest,
                WINHTTP_OPTION_CONTEXT_VALUE.convert(),
                context.ptr,
                sizeOf<DWORD_PTRVar>().convert()
            ) == 0
        ) {
            throw getWinHttpException("Unable to set request context")
        }

        val notifications = (WINHTTP_CALLBACK_FLAG_ALL_COMPLETIONS or WINHTTP_CALLBACK_FLAG_HANDLES).convert<UInt>()
        val previous = WinHttpSetStatusCallback(hRequest, staticCFunction(::winHttpCallback), notifications, 0.convert())
        if (previous?.rawValue?.toLong() == -1L) {
            throw getWinHttpException("Unable to set request callback")
        }
    }

    fun on(status: WinHttpCallbackStatus, handler: WinHttpStatusHandler) {
        handlers.update { it + (status.value to handler) }
    }

    fun dispatch(status: DWORD, info: LPVOID?, length: DWORD) {
        if (status == WINHTTP_CALLBACK_STATUS_HANDLE_CLOSING.convert<UInt>()) {
            dispose()
            return
        }
        if (closing.value) return

        handlers.value[status]?.invoke(info, length)
    }

    fun close() {
        closing.value = true
        handlers.value = emptyMap()
    }

    /** Called only by HANDLE_CLOSING, or when no native handle acquired this context. */
    fun dispose() {
        if (!disposed.compareAndSet(expect = false, update = true)) return
        close()
        reference.dispose()
    }
}
