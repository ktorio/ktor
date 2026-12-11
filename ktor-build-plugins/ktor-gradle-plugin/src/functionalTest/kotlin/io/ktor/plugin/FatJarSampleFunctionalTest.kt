/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin

import com.autonomousapps.kit.GradleBuilder.build
import com.autonomousapps.kit.Source
import org.jetbrains.kotlin.compiler.plugin.devkit.test.assertOutputContains
import kotlin.test.Test
import kotlin.test.assertTrue

internal class FatJarSampleFunctionalTest : AbstractKtorGradlePluginFunctionalTest() {
    override fun sources(): List<Source> =
        listOf(
            source(
                "fun main() { println(\"Fat jar sample\") }",
                fileNameWithoutExtension = "Application",
                packageName = "io.ktor.samples.fatjar",
            ),
        )

    override fun StringBuilder.onBuildScript() {
        appendLine("application.mainClass = \"io.ktor.samples.fatjar.ApplicationKt\"")
    }

    override fun pluginConfigBlock(): String =
        """
        ktor {
            fatJar {
                archiveFileName = "fat.jar"
            }
        }
        """.trimIndent()

    @Test
    fun `fat jar is assembled`() {
        val result = build(gradleProject.rootDir, "buildFatJar")
        result.assertOutputContains("BUILD SUCCESSFUL")

        assertTrue(gradleProject.rootDir.resolve("build/libs/fat.jar").isFile)
    }
}
