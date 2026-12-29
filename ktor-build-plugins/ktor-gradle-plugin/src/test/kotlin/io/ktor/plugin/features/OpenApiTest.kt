/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin.features

import io.ktor.plugin.applyKtorPlugin
import io.ktor.plugin.createProject
import org.gradle.api.Project
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenApiTest {

    @Test
    fun `testImplementation dependency does not satisfy main compilation`() {
        val project = projectWithRoutingOpenApiDependency("testImplementation")

        assertFalse(project.hasRoutingAnnotateDependency())
    }

    @Test
    fun `runtimeOnly dependency does not satisfy main compilation`() {
        val project = projectWithRoutingOpenApiDependency("runtimeOnly")

        assertFalse(project.hasRoutingAnnotateDependency())
    }

    @Test
    fun `implementation dependency satisfies main compilation`() {
        val project = projectWithRoutingOpenApiDependency("implementation")

        assertTrue(project.hasRoutingAnnotateDependency())
    }

    @Test
    fun `compileOnly dependency satisfies main compilation`() {
        val project = projectWithRoutingOpenApiDependency("compileOnly")

        assertTrue(project.hasRoutingAnnotateDependency())
    }

    private fun projectWithRoutingOpenApiDependency(configurationName: String): Project {
        val project = createProject()
        project.applyKtorPlugin()
        project.dependencies.add(configurationName, "io.ktor:ktor-server-routing-openapi:1.0")
        return project
    }
}
