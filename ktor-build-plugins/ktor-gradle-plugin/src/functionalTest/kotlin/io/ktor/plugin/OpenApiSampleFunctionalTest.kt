/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin

import com.autonomousapps.kit.GradleBuilder.build
import com.autonomousapps.kit.Source
import org.jetbrains.kotlin.compiler.plugin.devkit.test.assertOutputContains
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

internal class OpenApiSampleFunctionalTest : AbstractKtorGradlePluginFunctionalTest() {
    override fun sources(): List<Source> =
        listOf(
            source(
                """
                import io.ktor.server.application.*
                import io.ktor.server.response.*
                import io.ktor.server.routing.*

                fun Application.module() {
                    routing {
                        /**
                         * @response 200 [String] The user identifier.
                         */
                        get("/users/{id}") {
                            call.respondText(call.parameters["id"] ?: "unknown")
                        }
                    }
                }
                """,
                fileNameWithoutExtension = "Application",
                packageName = "io.ktor.samples.openapi",
            ),
        )

    override fun StringBuilder.onBuildScript() {
        addKtorDependencies(
            "ktor-server-core",
            "ktor-server-cio",
        )
    }

    override fun pluginConfigBlock(): String =
        """
        ktor {
            openApi {
                enabled = true
                debug = true
                codeInferenceEnabled = true
                onlyCommented = false
            }
        }
        """.trimIndent()

    @Test
    fun `OpenAPI inference compiles with its companion library`() {
        val result = build(gradleProject.rootDir, "compileKotlin")
        result.assertOutputContains("BUILD SUCCESSFUL")

        assertTrue(File(gradleProject.rootDir, "build/ktor-compiler-debug.log").isFile)
    }
}
