/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.test

import kotlin.test.Test

/**
 * Exercises the two ways a test method can pick up the `flaky` tag from a class-level [Flaky],
 * now resolved by the TestMetadata compiler plugin at compile time instead of a JVM-only
 * `FlakyTestCondition` (JUnit extension) or `_flaky`-suffixed name convention.
 *
 * Living in `common/test`, these are compiled - and must be selected correctly - on every target
 * `ktor-test-base` builds for, not just the JVM. The test bodies are empty: the point of each one
 * is to be *selected* correctly by `testTags`, not to assert anything at runtime.
 * `FlakyConventionTest` separately enforces that `@Flaky`'s ticket argument looks like a tracked
 * issue.
 */
@Flaky("KTOR-9796")
open class FlakyBaseClassFixture {
    @Test
    fun `class level Flaky is inherited by subclasses`() = Unit
}

/** Covers a subclass inheriting its base class's [Flaky], from a different file than it's declared in. */
class FlakyInheritedClassTest : FlakyBaseClassFixture()

class FlakyAnnotatedMethodTest {
    @Flaky("KTOR-9796")
    @Test
    fun `method level Flaky is honored`() = Unit
}
