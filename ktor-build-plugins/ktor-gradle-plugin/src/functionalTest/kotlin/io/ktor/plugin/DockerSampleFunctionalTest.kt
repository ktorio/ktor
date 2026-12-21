/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin

import com.autonomousapps.kit.GradleBuilder.build
import com.autonomousapps.kit.Source
import org.jetbrains.kotlin.compiler.plugin.devkit.test.assertOutputContains
import kotlin.test.Test

internal class DockerSampleFunctionalTest : AbstractKtorGradlePluginFunctionalTest() {
    override fun sources(): List<Source> =
        listOf(
            source(
                "fun main() { println(\"Docker sample\") }",
                fileNameWithoutExtension = "Application",
                packageName = "io.ktor.samples.docker",
            ),
        )

    override fun StringBuilder.onBuildScript() {
        appendLine("application.mainClass = \"io.ktor.samples.docker.ApplicationKt\"")
    }

    override fun pluginConfigBlock(): String =
        """
        ktor {
            docker {
                jreVersion = JavaVersion.VERSION_17
                localImageName = "sample-docker-image"
                imageTag = "my-docker-sample"
            }
        }
        """.trimIndent()

    @Test
    fun `docker tasks are registered`() {
        val result = build(gradleProject.rootDir, "tasks")
        result.assertOutputContains("buildImage")
        result.assertOutputContains("publishImageToLocalRegistry")
    }
}
