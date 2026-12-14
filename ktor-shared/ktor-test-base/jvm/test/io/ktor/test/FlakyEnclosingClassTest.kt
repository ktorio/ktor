/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.test

import org.junit.jupiter.api.Nested
import kotlin.test.Test

/**
 * Covers [Flaky] on an enclosing class applying to its `@Nested` JUnit test classes, now resolved
 * by the TestMetadata compiler plugin at compile time. `@Nested` is JUnit-specific, so this fixture
 * stays JVM-only (see [FlakySelectionTest] for the cross-platform inheritance cases).
 *
 * KNOWN GAP (found during the Milestone 2 Phase 1 migration, not yet filed upstream): unlike plain
 * class-, method- and superclass-level tagging (all verified correct), the `flaky` tag on this
 * enclosing class is honored by `-PtestTags.include=flaky` (the nested test IS selected) but *not*
 * by the default exclude-by-default run (the nested test still runs). No non-fixture Ktor code
 * currently combines `@Flaky` with a `@Nested` enclosing class, so this isn't a regression, but
 * re-check this fixture once the gap is fixed upstream.
 */
@Flaky("KTOR-9796")
class FlakyEnclosingClassTest {
    @Nested
    inner class NestedFixture {
        @Test
        fun `Flaky on the enclosing class is honored for nested tests`() = Unit
    }
}
