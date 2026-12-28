/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.winhttp.internal

import kotlinx.coroutines.*
import kotlin.coroutines.*
import kotlin.test.*

class WinHttpContinuationTest {
    @Test
    fun errorThenLateSuccess() = runBlocking {
        val ready = CompletableDeferred<WinHttpContinuation<Int>>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { suspendCancellableCoroutine<Int> { ready.complete(WinHttpContinuation(it)) } }
        }
        val callback = ready.await()
        val failure = IllegalStateException("Request failed")

        callback.resumeWithException(failure)
        callback.resume(42)

        val actual = result.await().exceptionOrNull()
        assertIs<IllegalStateException>(actual)
        assertEquals(failure.message, actual.message)
    }

    @Test
    fun successThenLateError() = runBlocking {
        val ready = CompletableDeferred<WinHttpContinuation<Int>>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine<Int> { ready.complete(WinHttpContinuation(it)) }
        }
        val callback = ready.await()

        callback.resume(42)
        callback.resumeWithException(IllegalStateException("Late failure"))

        assertEquals(42, result.await())
    }

    @Test
    fun duplicateSuccess() = runBlocking {
        val ready = CompletableDeferred<WinHttpContinuation<Int>>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine<Int> { ready.complete(WinHttpContinuation(it)) }
        }
        val callback = ready.await()

        callback.resume(42)
        callback.resume(43)

        assertEquals(42, result.await())
    }

    @Test
    fun completionAfterCancellation() = runBlocking {
        val ready = CompletableDeferred<WinHttpContinuation<Int>>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine<Int> { ready.complete(WinHttpContinuation(it)) }
        }
        val callback = ready.await()

        result.cancel()
        callback.resume(42)
        callback.resumeWithException(IllegalStateException("Late failure"))
        result.join()

        assertTrue(result.isCancelled)
    }

    @Test
    fun concurrentSuccessAndError() = runBlocking {
        repeat(100) {
            val ready = CompletableDeferred<WinHttpContinuation<Int>>()
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { suspendCancellableCoroutine<Int> { ready.complete(WinHttpContinuation(it)) } }
            }
            val callback = ready.await()
            val failure = IllegalStateException("Request failed")

            val success = async(Dispatchers.Default) { callback.resume(42) }
            val error = async(Dispatchers.Default) { callback.resumeWithException(failure) }
            awaitAll(success, error)

            val outcome = result.await()
            if (outcome.isSuccess) {
                assertEquals(42, outcome.getOrNull())
            } else {
                val actual = outcome.exceptionOrNull()
                assertIs<IllegalStateException>(actual)
                assertEquals(failure.message, actual.message)
            }
        }
    }
}
