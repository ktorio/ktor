/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.test.base

import io.ktor.test.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestResult
import kotlin.time.Duration

expect abstract class BaseTest() {
    open val timeout: Duration

    open fun beforeTest()
    open fun afterTest()

    fun collectUnhandledException(error: Throwable) // TODO: better name?

    fun runTest(
        timeout: Duration = DEFAULT_TEST_TIMEOUT,
        retries: Int = DEFAULT_RETRIES,
        block: suspend CoroutineScope.() -> Unit
    ): TestResult
}

/**
 * The retry, guard and lifecycle scaffolding shared by the [BaseTest.runTest] actuals.
 *
 * Only the coroutine context differs between targets, so that part stays in the actual and arrives
 * here as [runAttempt] — the platform's `runTestWithRealTime` call. Everything else is identical:
 * an assertion failure of the attempt is recorded and ends the retry loop, so a deterministic
 * failure is reported by the attempt that produced it instead of being masked as flakiness.
 *
 * The recording happens in [shouldRetry], not around the call to [block] inside [runAttempt]: a
 * structured child launched by [block] can fail only after [block] itself returns, once `runAttempt`
 * is done awaiting that child. `retryTest`'s per-platform actual still delivers that cause to
 * [shouldRetry], so that is the only place that reliably classifies every failure of the attempt, not
 * just [block]'s own. `runTest`'s own timeout error is an `AssertionError` too, but
 * [DeterministicFailureGuard.record] excludes it by name, so it stays retryable.
 */
internal fun BaseTest.runTestAttempts(
    retries: Int,
    runAttempt: (block: suspend CoroutineScope.() -> Unit) -> TestResult,
    block: suspend CoroutineScope.() -> Unit,
): TestResult {
    val guard = DeterministicFailureGuard()
    return retryTest(retries, shouldRetry = { cause ->
        guard.record(cause)
        !guard.hasFailure
    }) { retry ->
        runAttempt {
            if (retry > 0) println("[Retry $retry/$retries]")
            beforeTest()
            try {
                block()
            } finally {
                afterTest()
            }
        }
    }
}
