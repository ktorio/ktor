/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.test

import org.testmetadata.TestMetadata

/**
 * Marks a test (method or class) as flaky (non-deterministic).
 *
 * Flaky tests are **excluded from the default test run** and stay tracked in Develocity instead of
 * being deleted or silently retried.
 *
 * This is a [TestMetadata]-tagged annotation: the TestMetadata compiler plugin resolves, for every
 * test, every `@Flaky` usage that applies to it — directly, via an overridden function, via a
 * superclass, or via an enclosing class — and tags it `flaky` accordingly. Tagging works the same
 * way on every target (JVM, Native, JS, Wasm), unlike the old JUnit-condition-plus-name-token
 * convention it replaces, so a module only needs to apply the `io.ktor.test.metadata` Gradle plugin and
 * declare `testTags { excludeByDefault("flaky") }` once for the tag to be honored everywhere.
 *
 * Selection is driven by `-PtestTags.include` / `-PtestTags.exclude`, applied to every target's
 * normal test task:
 *
 * | Command                                                     | Runs                    |
 * |---------------------------------------------------------------|----------------------|
 * | `./gradlew :module:jvmTest`                                 | everything except flaky |
 * | `./gradlew :module:jsNodeTest -PtestTags.include=flaky`     | flaky only              |
 * | `./gradlew :module:macosArm64Test -PtestTags.exclude=`      | everything              |
 *
 * ### Flakiness confined to one engine
 *
 * This annotation quarantines a whole test method, which can't see which engine `clientTests`
 * would have picked. Annotating a `clientTests` method that only flips on one engine therefore
 * drops the coverage for every *other* engine and every other target too.
 *
 * Until `ClientLoader` can express the scope directly, split the test and quarantine only the
 * affected engine:
 *
 * ```
 * @Test
 * fun testEcho() = clientTests(except("WinHttp")) { echo() }
 *
 * @Flaky("KTOR-1234")
 * @Test
 * fun testEchoOnWinHttp() = clientTests(only("WinHttp")) { echo() }
 *
 * private fun TestClientBuilder<*>.echo() { test { client -> /* ... */ } }
 * ```
 *
 * Use `platform:Engine` patterns (`only("jvm:CIO")`) when the flakiness is specific to one platform's
 * build of an engine, so the others keep running.
 *
 * Prefer fixing flakiness over marking; when marking, always link the tracking issue.
 *
 * @property ticket The YouTrack issue tracking the flakiness, e.g. `"KTOR-1234"`.
 */
@TestMetadata(tags = ["flaky"])
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
annotation class Flaky(val ticket: String)
