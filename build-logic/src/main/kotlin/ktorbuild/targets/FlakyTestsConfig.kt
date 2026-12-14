/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package ktorbuild.targets

import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.testmetadata.gradle.TestTagsExtension

/** Convention plugin id applied by [configureFlakyTests]. */
internal const val FLAKY_TESTS_PLUGIN_ID = "ktorbuild.project.flaky-tests"

// Opt-in per module (not applied project-wide): only modules with `@Flaky` usages need the plugin.
internal fun Project.configureFlakyTests() {
    pluginManager.apply("io.ktor.test.metadata")
    extensions.configure<TestTagsExtension> {
        excludeByDefault("flaky")
    }
}

private val FLAKY_SELECTABLE_TEST_TASKS = listOf(
    "jvmTest", "jsNodeTest", "wasmJsNodeTest", "linuxX64Test", "macosArm64Test", "mingwX64Test",
)

/**
 * Registers `flakyJvmTest`, `flakyJsNodeTest`, ... — one per [FLAKY_SELECTABLE_TEST_TASKS] entry,
 * each depending on that task in every subproject that applies [FLAKY_TESTS_PLUGIN_ID]. Lets CI
 * (the `ktor-build` repo's `FlakyTestBuild.kt`) run `@Flaky` tests across opted-in modules without
 * hand-maintaining its own module list.
 *
 * Must run after every subproject is evaluated — see the `gradle.projectsEvaluated` call site in
 * `ktorbuild.root.gradle.kts`.
 */
internal fun Project.wireFlakyTestAggregationTasks() {
    val flakyModules = subprojects.filter { it.pluginManager.hasPlugin(FLAKY_TESTS_PLUGIN_ID) }
    for (taskName in FLAKY_SELECTABLE_TEST_TASKS) {
        tasks.register("flaky${taskName.replaceFirstChar(Char::uppercase)}") {
            group = "verification"
            description = "Runs `$taskName`, tag-filtered to @Flaky (-PtestTags.include=flaky), " +
                "in every module that applies $FLAKY_TESTS_PLUGIN_ID."
            dependsOn(flakyModules.mapNotNull { it.tasks.findByName(taskName) })
        }
    }
}
