/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.plugin.internal

import org.gradle.api.Project

internal fun Project.whenKotlinPluginApplied(
    block: (KotlinPluginType) -> Unit,
) {
    whenKotlinJvmApplied { block(KotlinPluginType.JVM) }
    whenKotlinMultiplatformApplied { block(KotlinPluginType.Multiplatform) }
}

internal fun Project.whenKotlinMultiplatformApplied(block: () -> Unit) {
    pluginManager.withPlugin(KMP_PLUGIN_ID) { block() }
}

internal fun Project.whenKotlinJvmApplied(block: () -> Unit) {
    pluginManager.withPlugin(KOTLIN_JVM_PLUGIN_ID) { block() }
}

internal enum class KotlinPluginType {
    JVM,
    Multiplatform,
}
