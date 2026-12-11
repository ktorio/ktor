/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin.features

import io.ktor.plugin.generated.PluginInfo
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.compiler.plugin.devkit.DevKitSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption

internal class CompilerPlugin : DevKitSupportPlugin(PluginInfo.PLUGIN_INFO) {
    private companion object {
        const val ENABLED = "openApiEnabled"
        const val DEBUG = "openApiDebug"
        const val CODE_INFERENCE = "openApiCodeInference"
        const val ONLY_COMMENTED = "openApiOnlyCommented"
        const val LOG_DIR = "openApiLogDir"
    }

    override fun Project.applyToCompilation(
        kotlinCompilation: KotlinCompilation<*>,
    ): Provider<List<SubpluginOption>> {
        val ktorExtension = extensions.getByType(KtorExtension::class.java)
        val extension = ktorExtension.getExtension<OpenApiExtension>()

        return provider {
            buildList {
                ktorOption(ENABLED, extension.enabled.getOrElse(false))
                ktorOption(CODE_INFERENCE, extension.codeInferenceEnabled.getOrElse(false))
                ktorOption(ONLY_COMMENTED, extension.onlyCommented.getOrElse(false))
                ktorOption(DEBUG, extension.debug.getOrElse(false))
                ktorOption(LOG_DIR, layout.buildDirectory.get().asFile.absolutePath)
            }
        }
    }

    override fun Project.shouldAddRuntimeDependency(): Boolean =
        extensions.getByType(KtorExtension::class.java)
            .getExtension<OpenApiExtension>()
            .enabled.getOrElse(false)

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean {
        val project = kotlinCompilation.target.project
        try {
            val ktorExtension = kotlinCompilation.target.project.extensions.findByType(KtorExtension::class.java)
                ?: return false
            val openApiExtension = ktorExtension.getExtension<OpenApiExtension>()
            return openApiExtension.enabled.getOrElse(false)
        } catch (e: Exception) {
            project.logger.warn("Failed to check if OpenAPI is enabled: ${e.message}")
            return false
        }
    }
}

private fun <T : Any> MutableList<SubpluginOption>.ktorOption(key: String, value: T?) {
    if (value == null) return
    add(SubpluginOption(key, value.toString()))
}
