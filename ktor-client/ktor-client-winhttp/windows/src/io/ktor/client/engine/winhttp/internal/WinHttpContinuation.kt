/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.winhttp.internal

import kotlinx.coroutines.*
import kotlin.coroutines.*

/** Allows only one of the racing native completion/error callbacks to complete an operation. */
internal class WinHttpContinuation<T>(
    private val continuation: CancellableContinuation<T>,
    private val onComplete: (WinHttpContinuation<T>) -> Unit = {}
) : Continuation<T> {
    override val context: CoroutineContext get() = continuation.context

    val isActive: Boolean get() = continuation.isActive

    @OptIn(InternalCoroutinesApi::class)
    override fun resumeWith(result: Result<T>) {
        val token = result.fold(
            onSuccess = { continuation.tryResume(it, idempotent = null) },
            onFailure = { continuation.tryResumeWithException(it) }
        ) ?: return

        onComplete(this)
        continuation.completeResume(token)
    }

    fun cancel() {
        continuation.cancel(CancellationException("WinHttp handle closed"))
        onComplete(this)
    }
}
