/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.test

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.verify.assertTrue
import java.io.File
import kotlin.test.Test

private const val FLAKY_ANNOTATION = "Flaky"

private val FLAKY_TICKET_PATTERN = Regex("""[A-Z]+-\d+""")

private const val FLAKY_TESTS_PLUGIN_ID = "ktorbuild.project.flaky-tests"

/** Enforces conventions on `@Flaky` usages. */
class FlakyConventionTest {

    @Test
    fun `Flaky ticket references a tracked issue`() {
        val flakyUsages = Konsist.scopeFromProject()
            .files
            .flatMap { file ->
                file.classes(includeNested = true, includeLocal = true) +
                    file.functions(includeNested = true, includeLocal = true)
            }
            .flatMap { it.annotations }
            .filter { it.name == FLAKY_ANNOTATION }

        flakyUsages.assertTrue(
            additionalMessage = "@Flaky's ticket argument must be a YouTrack issue id like 'KTOR-1234'.",
        ) { annotation ->
            val ticket = annotation.arguments.firstOrNull()?.value ?: return@assertTrue false
            FLAKY_TICKET_PATTERN.matches(ticket)
        }
    }

    // Without the plugin, `@Flaky` is inert metadata: the test still runs in the default gate.
    @Test
    fun `Flaky usages live in a module that applies the flaky-tests plugin`() {
        val flakyUsages = Konsist.scopeFromProject()
            .files
            .flatMap { file ->
                file.classes(includeNested = true, includeLocal = true) +
                    file.functions(includeNested = true, includeLocal = true)
            }
            .filter { declaration -> declaration.annotations.any { it.name == FLAKY_ANNOTATION } }

        flakyUsages.assertTrue(
            additionalMessage = "This module must apply id(\"$FLAKY_TESTS_PLUGIN_ID\") in its " +
                "build.gradle.kts for `@Flaky` to be excluded from the default test run and picked up " +
                "by the quarantine build.",
        ) { declaration -> moduleAppliesFlakyTestsPlugin(declaration.path) }
    }
}

/** Walks up from [filePath] to the nearest `build.gradle.kts`, the file's enclosing module. */
private fun moduleAppliesFlakyTestsPlugin(filePath: String): Boolean {
    var dir = File(filePath).parentFile
    while (dir != null) {
        val buildFile = File(dir, "build.gradle.kts")
        if (buildFile.isFile) {
            return buildFile.readText().contains(FLAKY_TESTS_PLUGIN_ID)
        }
        dir = dir.parentFile
    }
    return false
}
