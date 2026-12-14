/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.test

/**
 * Keeps a retry loop from retrying deterministic failures.
 *
 * Assertion failures are deterministic, so retrying them cannot turn them green — it only hides a
 * real bug behind a "flaky" verdict. Once one is recorded, [hasFailure] tells the enclosing retry
 * loop to stop — as `retryTest`'s `shouldRetry` predicate, or as part of a `recover` callback's
 * decision whether to rethrow.
 *
 * [record] can safely see the cause of the whole attempt — including one surfaced only once
 * `runTest` finishes awaiting a structured child the test body launched but didn't join — because it
 * excludes `kotlinx.coroutines.test`'s own `UncompletedCoroutinesError` by name: that class is
 * `internal` to `kotlinx-coroutines-test`, so a name check is the only way to recognize it from here.
 * It is an [AssertionError] too, but signals a hang (the dispatch/overall timeout), not a failed
 * assertion, and must stay retryable.
 * Used by [runTestWithData] and by `BaseTest.runTest`.
 */
class DeterministicFailureGuard {
    private var failure: Throwable? = null

    /** `true` once a deterministic failure has been recorded, so further attempts are pointless. */
    val hasFailure: Boolean get() = failure != null

    /** Records [cause] as deterministic when it is an [AssertionError] other than a `runTest` timeout. */
    fun record(cause: Throwable) {
        if (cause is AssertionError && cause::class.simpleName != "UncompletedCoroutinesError") {
            failure = cause
        }
    }
}
