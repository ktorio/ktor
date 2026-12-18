/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package ktorbuild.targets

import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.testmetadata.gradle.TestTagsExtension
import org.testmetadata.gradle.requireTagSelection

/** Convention plugin id applied by [configureFlakyTests]. */
internal const val FLAKY_TESTS_PLUGIN_ID = "ktorbuild.project.flaky-tests"

// Opt-in per module (not applied project-wide): only modules with `@Flaky` usages need the plugin.
internal fun Project.configureFlakyTests() {
    pluginManager.apply("io.ktor.test.metadata")
    extensions.configure<TestTagsExtension> {
        excludeByDefault("flaky")
    }
}

private val SELECTABLE_TEST_TASKS = listOf(
    "jvmTest", "jsNodeTest", "wasmJsNodeTest", "linuxX64Test", "macosArm64Test", "mingwX64Test",
)

/**
 * Registers `<tag>JvmTest`, `<tag>JsNodeTest`, ... — one per [SELECTABLE_TEST_TASKS] entry, each
 * depending on that task in every subproject that applies [FLAKY_TESTS_PLUGIN_ID], tag-filtered to
 * [tag]. Lets CI (the `ktor-build` repo's `FlakyTestBuild.kt`) run tag-selected tests across
 * opted-in modules without hand-maintaining its own module list.
 *
 * Each registered task requires `-PtestTags.include=$tag` via [requireTagSelection]: the selection
 * is a build-wide Gradle property, not something a task can force onto its dependencies by itself,
 * so a caller who forgets the flag would otherwise silently get those dependencies' *default*
 * exclusion - the opposite of what a tag-selecting task promises - with no failure.
 */
internal fun Project.wireTagAggregationTasks(tag: String) {
    val taskPrefix = tag.replaceFirstChar(Char::uppercase)
    for (taskName in SELECTABLE_TEST_TASKS) {
        tasks.register("$taskPrefix${taskName.replaceFirstChar(Char::uppercase)}") {
            group = "verification"
            description = "Runs `$taskName`, tag-filtered to `$tag` (-PtestTags.include=$tag), " +
                "in every module that applies $FLAKY_TESTS_PLUGIN_ID."
            requireTagSelection(tag)
            dependsOn(
                provider {
                    subprojects.forEach { evaluationDependsOn(it.path) }
                    subprojects.filter { it.pluginManager.hasPlugin(FLAKY_TESTS_PLUGIN_ID) }
                        .mapNotNull { it.tasks.findByName(taskName) }
                },
            )
        }
    }
}
