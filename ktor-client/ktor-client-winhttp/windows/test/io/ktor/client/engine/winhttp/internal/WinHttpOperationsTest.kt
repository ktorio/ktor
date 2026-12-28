/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client.engine.winhttp.internal

import kotlinx.coroutines.*
import kotlin.test.*

class WinHttpOperationsTest {
    @Test
    fun closeCancelsConcurrentWaiters() = runBlocking {
        val operations = WinHttpOperations()
        val readers = List(2) { pending(operations) }

        operations.close()

        withTimeout(1_000) { readers.joinAll() }
        assertTrue(readers.all { it.isCancelled })
    }

    @Test
    fun registrationAfterCloseCannotSuspendForever() = runBlocking {
        val operations = WinHttpOperations()
        operations.close()

        val reader = pending(operations)

        withTimeout(1_000) { reader.join() }
        assertTrue(reader.isCancelled)
    }

    @Test
    fun closingRacesWithOperationRegistration() = runBlocking {
        repeat(100) {
            val operations = WinHttpOperations()
            val ready = CompletableDeferred<WinHttpContinuation<Unit>>()
            val reader = async(start = CoroutineStart.UNDISPATCHED) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    ready.complete(WinHttpContinuation(continuation) { operations.unregister(it) })
                }
            }
            val operation = ready.await()
            awaitAll(
                async(Dispatchers.Default) { operations.register(operation) },
                async(Dispatchers.Default) { operations.close() }
            )
            withTimeout(1_000) { reader.join() }
            assertTrue(reader.isCancelled)
        }
    }

    @Test
    fun completedOperationsAreRemovedBeforeClosing() = runBlocking {
        val operations = WinHttpOperations()
        var completions = 0
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine<Int> { continuation ->
                val operation = WinHttpContinuation(continuation) {
                    completions++
                    operations.unregister(it)
                }
                operations.register(operation)
                operation.resumeWith(Result.success(42))
            }
        }
        assertEquals(42, result.await())

        operations.close()

        assertEquals(1, completions)
    }

    private fun CoroutineScope.pending(operations: WinHttpOperations): Deferred<Unit> =
        async(start = CoroutineStart.UNDISPATCHED) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val operation = WinHttpContinuation(continuation) { operations.unregister(it) }
                continuation.invokeOnCancellation { operations.unregister(operation) }
                operations.register(operation)
            }
        }
}
