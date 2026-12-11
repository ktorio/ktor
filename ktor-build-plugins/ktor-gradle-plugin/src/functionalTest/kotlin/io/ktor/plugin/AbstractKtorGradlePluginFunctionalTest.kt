/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin

import com.autonomousapps.kit.gradle.Plugin
import com.autonomousapps.kit.gradle.Repositories
import com.autonomousapps.kit.gradle.Repository
import org.jetbrains.kotlin.compiler.plugin.devkit.test.AbstractDevKitGradleProject

internal abstract class AbstractKtorGradlePluginFunctionalTest : AbstractDevKitGradleProject() {
    protected val ktorVersion: String = System.getProperty("ktor.version")
        ?: error("The Ktor version test property is not set")

    override val pluginUnderTest: Plugin = Plugin("io.ktor.plugin", ktorVersion)

    override fun repositories(defaults: List<Repository>): Repositories =
        Repositories((defaults + Repository.MAVEN_LOCAL).distinct().toMutableList())

    protected fun StringBuilder.addKtorDependencies(vararg modules: String) {
        appendLine("dependencies {")
        modules.forEach { module ->
            appendLine("    implementation(\"io.ktor:$module:$ktorVersion\")")
        }
        appendLine("}")
    }
}
