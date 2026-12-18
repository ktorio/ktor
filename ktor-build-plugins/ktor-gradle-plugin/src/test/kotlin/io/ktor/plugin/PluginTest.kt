/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin

import io.ktor.plugin.KtorGradlePlugin.Companion.VERSION
import io.ktor.plugin.features.CompilerPlugin
import io.ktor.plugin.features.KtorExtension
import io.ktor.plugin.features.OpenApiExtension
import io.ktor.plugin.features.getExtension
import io.ktor.plugin.internal.*
import org.gradle.api.plugins.ApplicationPlugin
import org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion
import kotlin.test.*
import io.ktor.plugin.KtorGradlePlugin.Companion.VERSION as KTOR_VERSION

class PluginTest {

    private val project = createProject()

    @BeforeTest
    fun setup() {
        project.applyKtorPlugin()
    }

    @Test
    fun `plugin creates all public tasks`() {
        val expectedTasks = listOf(
            "buildFatJar",
            "publishImageToLocalRegistry",
            "publishImage",
            "buildImage",
            "runDocker",
//            "buildNativeImage" // KTOR-4596 Disable Native image related tasks
        )
        for (taskName in expectedTasks) {
            val task = assertNotNull(project.tasks.findByName(taskName), "Task $taskName not found")
            assertEquals("Ktor", task.group)
        }
    }

    @Test
    fun `plugin applies application plugin`() {
        assertTrue(project.plugins.hasPlugin(ApplicationPlugin::class.java))
    }

    @Test
    fun `plugin adds development mode in application args`() = with(project) {
        ktor {
            development.set(true)
        }

        application {
            applicationDefaultJvmArgs = listOf("-Dsome.prop=value")
        }

        evaluate()
        assertContentEquals(
            listOf("-Dsome.prop=value", "-Dio.ktor.development=true"),
            application.applicationDefaultJvmArgs
        )
    }

    @Test
    fun `plugin uses system property as the default value for development mode`() = with(project) {
        System.setProperty("io.ktor.development", "true")

        evaluate()
        assertEquals("-Dio.ktor.development=true", application.applicationDefaultJvmArgs.single())
    }

    @Test
    fun `plugin doesn't override development mode if it was specified manually before`() = with(project) {
        application {
            applicationDefaultJvmArgs = listOf("-Dio.ktor.development=false")
        }

        ktor {
            development.set(true)
        }

        evaluate()
        assertEquals("-Dio.ktor.development=false", application.applicationDefaultJvmArgs.single())
    }

    @Test
    fun `plugin doesn't override development mode if it was specified manually after`() = with(project) {
        ktor {
            development.set(true)
        }

        application {
            applicationDefaultJvmArgs = listOf("-Dio.ktor.development=false")
        }

        evaluate()
        assertEquals("-Dio.ktor.development=false", application.applicationDefaultJvmArgs.single())
    }

    @Test
    fun `compiler plugin is applied on Kotlin 2_2_0 or newer`() {
        val kotlinVersion = io.ktor.plugin.internal.KotlinVersion.parse(project.getKotlinPluginVersion())
        assertTrue(
            kotlinVersion >= io.ktor.plugin.internal.KotlinVersion.V2_2_0,
            "Test precondition: this test must run with Kotlin >= 2.2.0, but got $kotlinVersion"
        )
        assertTrue(
            project.plugins.hasPlugin(CompilerPlugin::class.java),
            "CompilerPlugin must be applied on supported Kotlin versions"
        )
    }

    @Test
    fun `plugin does not add any dependencies except the bom file`() {
        val deps = project.configurations
            .filter { it.name !in setOf("kotlinBuildToolsApiClasspath", "ktorCompilerPlugin") }
            .flatMap { it.dependencies }
            .filterNot { it.group == "org.jetbrains.kotlin" && it.name.startsWith("kotlin-build-tools-") }
        assertEquals(1, deps.size, "Expected only the Ktor BOM dependency, but got: $deps")
        val bom = deps.single()
        assertEquals("io.ktor", bom.group)
        assertEquals("ktor-bom", bom.name)
    }

    @Test
    fun `plugin adds the OpenAPI companion library when OpenAPI is enabled`() {
        project.extensions.getByType(KtorExtension::class.java)
            .getExtension<OpenApiExtension>()
            .enabled.set(true)

        project.evaluate()

        val routingDependency = project.configurations
            .getByName("implementation")
            .dependencies
            .single { it.group == "io.ktor" && it.name == "ktor-server-routing-openapi" }
        assertEquals(VERSION, routingDependency.version)
    }
}
